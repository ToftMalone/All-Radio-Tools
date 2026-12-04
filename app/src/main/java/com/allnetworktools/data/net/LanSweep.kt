package com.allnetworktools.data.net

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import java.io.FileDescriptor
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Finds the devices of a network, patiently. A phone asleep on Wi-Fi takes seconds to answer, and may miss the first
 * ARP requests: each address gets four pings over ten seconds and connections that wait five, all on one thread with
 * non-blocking sockets. Meanwhile mDNS, SSDP, WS-Discovery and NetBIOS ask devices to speak up, and what devices say on
 * the network unprompted (their own mDNS, SSDP, WS-Discovery and LLMNR traffic) is listened to. Only an answer from a
 * device counts. An address that got an ARP answer and nothing else is reported apart ([Result.silent]): a router may
 * answer ARP for addresses nobody holds.
 *
 * [targets] are swept. [claimed] says whether an address an mDNS record gives belongs to the scan, [heard] whether an
 * address something came from does. [listen]: listen to the network and ask its services (mDNS, SSDP, WS-Discovery);
 * [reverse]: ask mDNS for the name of each address. [untilFound]: stop at the first answer from a target (one device
 * checked). [onSighting] and [onProgress] (targets done, fractional) are called on the sweep's thread.
 */
class LanSweep(
    targets: List<String>,
    private val selfIp: String?,
    private val claimed: (String) -> Boolean,
    private val heard: (String) -> Boolean,
    private val listen: Boolean,
    private val reverse: Boolean,
    private val iface: NetworkInterface?,
    private val untilFound: Boolean = false,
    /** Up to two more ARP rounds, at 11 and 18 s, for a phone asleep that missed the first ones (1,024 addresses at most). */
    patient: Boolean = true,
    private val onSighting: (LanSighting) -> Unit,
    private val onProgress: (Float) -> Unit = {},
) {
    /** How the addresses that never answered ended: [silent] got an ARP answer and nothing else. */
    data class Result(val tried: Int, val unreachable: Int, val silent: List<String>)

    private enum class Outcome { Answered, Unreachable, Waited, Other }

    private class Target(val ip: String, val addr: InetAddress) {
        var start = 0L
        var admitted = false
        var found = false
        var done = false
        var pings = 0
        val pingAt = LongArray(PingAtMs.size + LateAtMs.size)
        var nb = 0
        var asked = 0
        /** Connections queued or waiting for an answer. */
        var inFlight = 0
        /** First connections not ended yet; -1 before they are made. */
        var firstLeft = -1
        /** When the next chance is due, in ms after the start; 0 for none. */
        var retryAt = 0L
        /** Chances given so far. */
        var retries = 0
        var deep = false
        /** A connection waited out its time: ARP answered, the device did not. */
        var waited = false
        var last: Outcome? = null
    }

    private class Conn(val t: Target, val port: Int, val timeoutMs: Long, val first: Boolean = false, val info: Boolean = false, val retry: Boolean = false) {
        var started = 0L
        var deadline = 0L
    }

    private sealed interface Role {
        data object NbAsk : Role
        data object MdnsAsk : Role
        data object SsdpAsk : Role
        data object WsdAsk : Role
        data class Heard(val via: LanVia) : Role
    }

    private val targets = targets.distinct().filter { it != selfIp }.mapNotNull { ip ->
        runCatching { Target(ip, InetAddress.getByName(ip)) }.getOrNull()
    }
    private val byIp = this.targets.associateBy { it.ip }
    private val window = if (this.targets.size <= 256) 256 else 384
    /** When each new chance is given to an address nobody answered ARP for, in ms after its start. */
    private val chancesAtMs = if (patient && this.targets.size <= 1024) longArrayOf(RetryAtMs) + LateAtMs else longArrayOf(RetryAtMs)
    /** How long an address may take, for the progress shown. */
    private val planMs = if (chancesAtMs.size > 1) chancesAtMs.last() + RetryWaitMs else TargetMs

    private val queue = ArrayDeque<Conn>()
    private val infoQueue = ArrayDeque<Conn>()
    private val pending = HashMap<SelectionKey, Conn>()
    private var maxSockets = 768
    /** Echo replies read by the ping thread: who, which echo, when. */
    private val pings = ConcurrentLinkedQueue<Triple<String, Int, Long>>()
    @Volatile private var running = true
    private val reverseAsk = ArrayList<String>()
    private val typesAsked = HashSet<String>()
    private val typesToAsk = ArrayList<String>()
    private val txtAsked = HashSet<String>()
    private val txtToAsk = ArrayList<List<String>>()
    private var lastQueryAt = 0L
    private var startedAt = 0L
    /** The next target to let in. */
    private var next = 0
    private val buf: ByteBuffer = ByteBuffer.allocate(9000)

    fun run(): Result {
        val selector = Selector.open()
        val channels = ArrayList<DatagramChannel>()
        var pinger: Pinger? = null
        var pingThread: Thread? = null
        try {
            fun udp(role: Role, port: Int = 0, group: InetAddress? = null, ttl: Int? = null): DatagramChannel? = runCatching {
                val ch = DatagramChannel.open(StandardProtocolFamily.INET)
                try {
                    // Other apps (and the system's own mDNS) may listen on the same port: each gets a copy.
                    if (port != 0) ch.setOption(StandardSocketOptions.SO_REUSEADDR, true)
                    ch.bind(InetSocketAddress(port))
                    if (group != null) ch.join(group, iface ?: throw IOException("no interface"))
                    iface?.let { ch.setOption(StandardSocketOptions.IP_MULTICAST_IF, it) }
                    ttl?.let { ch.setOption(StandardSocketOptions.IP_MULTICAST_TTL, it) }
                    ch.configureBlocking(false)
                    ch.register(selector, SelectionKey.OP_READ, role)
                    channels += ch
                    ch
                } catch (e: Exception) {
                    runCatching { ch.close() }
                    throw e
                }
            }.getOrNull()

            val nbCh = udp(Role.NbAsk)
            val mdnsCh = if (listen || reverse) udp(Role.MdnsAsk, ttl = 255) else null
            val ssdpCh = if (listen) udp(Role.SsdpAsk, ttl = 4) else null
            val wsdCh = if (listen) udp(Role.WsdAsk, ttl = 4) else null
            if (listen && iface != null) {
                // What devices say on their own: their queries and announcements are as good a sign as answers.
                udp(Role.Heard(LanVia.Mdns), Mdns.PORT, Mdns.Group)
                udp(Role.Heard(LanVia.Ssdp), 1900, Wsd.Group)
                udp(Role.Heard(LanVia.Wsd), Wsd.PORT, Wsd.Group)
                udp(Role.Heard(LanVia.Llmnr), 5355, LlmnrGroup)
            }
            pinger = runCatching { Pinger() }.getOrNull()
            pingThread = pinger?.let { p ->
                Thread({
                    p.loop({ running }) { ip, seq ->
                        pings += Triple(ip, seq, System.nanoTime())
                        runCatching { selector.wakeup() }
                    }
                }, "lan-ping").apply { isDaemon = true; start() }
            }

            val t0 = System.nanoTime()
            startedAt = t0
            var lastProgress = 0L
            var mdnsRounds = 0
            var ssdpRounds = 0
            var wsdRounds = 0
            while (true) {
                val now = System.nanoTime()
                val elapsed = (now - t0) / 1_000_000
                admit(now)
                for (t in targets) if (t.admitted && !t.done) step(t, now, pinger, nbCh)
                if (listen) {
                    if (mdnsRounds < MdnsRoundsMs.size && elapsed >= MdnsRoundsMs[mdnsRounds]) {
                        mdnsRounds++
                        typesAsked += Mdns.Types
                        mdnsCh?.let { ch -> ask(ch, (listOf(Mdns.SERVICES) + Mdns.Types.map { "$it.local" }).map { split(it) to Mdns.PTR }) }
                        lastQueryAt = now
                    }
                    if (ssdpRounds < SsdpRoundsMs.size && elapsed >= SsdpRoundsMs[ssdpRounds]) {
                        ssdpRounds++
                        ssdpCh?.let { ch -> repeat(2) { send(ch, Ssdp.request(Ssdp.ALL).toByteArray(), Wsd.Group, 1900) } }
                    }
                    if (wsdRounds < WsdRoundsMs.size && elapsed >= WsdRoundsMs[wsdRounds]) {
                        wsdRounds++
                        wsdCh?.let { send(it, Wsd.probe(), Wsd.Group, Wsd.PORT) }
                    }
                }
                if (mdnsCh != null) {
                    if (typesToAsk.isNotEmpty()) {
                        ask(mdnsCh, typesToAsk.map { split("$it.local") to Mdns.PTR })
                        typesToAsk.clear(); lastQueryAt = now
                    }
                    if (txtToAsk.isNotEmpty()) {
                        ask(mdnsCh, txtToAsk.flatMap { listOf(it to Mdns.TXT, it to Mdns.SRV) })
                        txtToAsk.clear(); lastQueryAt = now
                    }
                    if (reverseAsk.isNotEmpty()) {
                        reverseAsk.chunked(16).forEach { c -> send(mdnsCh, Mdns.query(c.map { Mdns.reverse(it) to Mdns.PTR }), Mdns.Group, Mdns.PORT) }
                        reverseAsk.clear()
                    }
                }
                startConnects(selector, now)
                selector.select(if (queue.isNotEmpty() || next < targets.size) 10 else 25)
                val ready = selector.selectedKeys().iterator()
                while (ready.hasNext()) {
                    val k = ready.next(); ready.remove()
                    when (val a = k.attachment()) {
                        is Conn -> connected(k, a)
                        is Role -> if (k.isValid && k.isReadable) read(k.channel() as DatagramChannel, a)
                    }
                }
                val later = System.nanoTime()
                expire(later)
                while (true) {
                    val (ip, seq, at) = pings.poll() ?: break
                    val sentAt = byIp[ip]?.pingAt?.getOrNull(seq - 1)?.takeIf { it in 1..at }
                    see(LanSighting(ip, LanVia.Ping, ms = sentAt?.let { (at - it) / 1e6f }), heardFrom = true)
                }
                if (later - lastProgress > 200_000_000) {
                    lastProgress = later
                    onProgress(progress(later))
                }
                if (Thread.interrupted()) throw InterruptedException()
                if (untilFound && targets.any { it.found }) break
                val swept = targets.all { it.done } && queue.isEmpty() && infoQueue.isEmpty() && pending.isEmpty()
                val listened = !listen || (elapsed >= ListenMs && (later - lastQueryAt) / 1_000_000 >= 1500)
                if (swept && listened || elapsed > MaxMs) break
            }
            onProgress(targets.size.toFloat())
        } finally {
            running = false
            runCatching { pingThread?.join(400) }
            pinger?.close()
            pending.keys.forEach { runCatching { it.channel().close() } }
            channels.forEach { runCatching { it.close() } }
            runCatching { selector.close() }
        }
        val missing = targets.filter { !it.found }
        return Result(
            tried = missing.size,
            unreachable = missing.count { it.last == Outcome.Unreachable },
            silent = missing.filter { it.waited && it.last != Outcome.Unreachable }.map { it.ip },
        )
    }

    /**
     * Lets targets in, one every 10 ms. An empty address costs a few "unreachable" errors when ARP gives up, and the
     * system sends at most 50 at once, then 1,000 a second: past that, an empty address would look like a silent one.
     */
    private fun admit(now: Long) {
        var active = 0
        for (t in targets) if (t.admitted && !t.done) active++
        var allowed = (now - startedAt) / AdmitEveryNs + 1 - next
        while (next < targets.size && active < window && allowed > 0) {
            val t = targets[next++]
            t.admitted = true; t.start = now
            active++; allowed--
        }
    }

    /**
     * One address's schedule: pings at 0, 2.5, 5 and 7.5 s; two connections at once that wait 5 s; NetBIOS and its
     * mDNS name at once and after 5 s. A connection that waits out its time had an ARP answer: the ports a firewall
     * usually lets through are tried too. When both fail with "no route to host", nothing answered ARP: more tries at
     * 4 s, then 11 and 18 s when [patient], for a sleeping phone that missed the requests; the address is empty when
     * the last fails the same way. Done after 10 s (22 s for an empty address when patient), or at the first answer.
     */
    private fun step(t: Target, now: Long, pinger: Pinger?, nbCh: DatagramChannel?) {
        if (t.found) { t.done = true; return }
        val ms = (now - t.start) / 1_000_000
        while (t.pings < PingAtMs.size && ms >= PingAtMs[t.pings]) {
            t.pingAt[t.pings] = now
            t.pings++
            pinger?.send(t.addr, t.pings)
        }
        if (t.firstLeft < 0) {
            t.firstLeft = FirstPorts.size
            FirstPorts.forEach { p -> enqueue(Conn(t, p, FirstWaitMs, first = true)) }
        }
        while (t.nb < NbAtMs.size && ms >= NbAtMs[t.nb]) {
            t.nb++
            nbCh?.let { send(it, LanScanner.NbStat, t.addr, 137) }
        }
        if (reverse) {
            while (t.asked < AskAtMs.size && ms >= AskAtMs[t.asked]) {
                t.asked++
                reverseAsk += t.ip
            }
        }
        if (t.retryAt > 0 && ms >= t.retryAt) {
            t.retryAt = 0
            t.retries++
            enqueue(Conn(t, FirstPorts.first(), RetryWaitMs, retry = true))
            // The late chances ping too, with an echo of their own.
            if (t.retries > 1) {
                val seq = PingAtMs.size + t.retries - 1
                t.pingAt[seq - 1] = now
                pinger?.send(t.addr, seq)
            }
        }
        val empty = t.retries >= chancesAtMs.size && !t.waited && t.last == Outcome.Unreachable
        if (t.inFlight == 0 && t.retryAt == 0L && (ms >= TargetMs || empty)) t.done = true
    }

    private fun enqueue(c: Conn) {
        c.t.inFlight++
        if (c.info) infoQueue.addLast(c) else queue.addLast(c)
    }

    private fun startConnects(selector: Selector, now: Long) {
        while (pending.size < maxSockets) {
            val c = queue.removeFirstOrNull() ?: infoQueue.removeFirstOrNull() ?: break
            if (!c.info && c.t.found) { c.t.inFlight--; continue }
            val ch = try {
                SocketChannel.open()
            } catch (_: IOException) {
                // Out of file descriptors: fewer connections at once.
                maxSockets = maxOf(32, pending.size - 8)
                if (c.info) infoQueue.addFirst(c) else queue.addFirst(c)
                break
            }
            c.started = now
            c.deadline = now + c.timeoutMs * 1_000_000
            try {
                ch.configureBlocking(false)
                if (ch.connect(InetSocketAddress(c.t.addr, c.port))) {
                    runCatching { ch.close() }
                    ended(c, Outcome.Answered, open = true)
                } else {
                    pending[ch.register(selector, SelectionKey.OP_CONNECT, c)] = c
                }
            } catch (e: IOException) {
                runCatching { ch.close() }
                ended(c, outcome(e), open = false)
            }
        }
    }

    private fun connected(k: SelectionKey, c: Conn) {
        if (pending.remove(k) == null) return
        val ch = k.channel() as SocketChannel
        var open = false
        val r = try {
            if (!ch.finishConnect()) {
                pending[k] = c
                return
            }
            open = true
            Outcome.Answered
        } catch (e: IOException) {
            outcome(e)
        }
        k.cancel(); runCatching { ch.close() }
        ended(c, r, open)
    }

    private fun expire(now: Long) {
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val (k, c) = it.next()
            if (c.deadline < now) {
                it.remove()
                k.cancel(); runCatching { k.channel().close() }
                ended(c, Outcome.Waited, open = false)
            }
        }
    }

    private fun ended(c: Conn, o: Outcome, open: Boolean) {
        val t = c.t
        t.inFlight--
        if (o == Outcome.Answered) {
            val ms = (System.nanoTime() - c.started) / 1e6f
            see(LanSighting(t.ip, LanVia.Tcp, ms = if (c.info) null else ms, port = if (open) c.port else null), heardFrom = true)
            return
        }
        if (c.info || t.found) return
        if (c.first) t.firstLeft--
        if (o != Outcome.Other) t.last = o
        if (o == Outcome.Waited) {
            t.waited = true
            if (!t.deep) {
                t.deep = true
                DeepPorts.forEach { p -> enqueue(Conn(t, p, RetryWaitMs)) }
            }
        }
        // No ARP answer in that round: maybe a sleeping phone missed the requests. Another chance a little later.
        val roundOver = (c.first && t.firstLeft == 0) || c.retry
        if (roundOver && !t.waited && t.last == Outcome.Unreachable && t.retryAt == 0L && t.retries < chancesAtMs.size) {
            t.retryAt = chancesAtMs[t.retries]
        }
    }

    /** Refused or reset: the device answered. No route: nothing answered ARP. */
    private fun outcome(e: Throwable): Outcome {
        val m = e.message.orEmpty().lowercase()
        return when {
            e is NoRouteToHostException || "ehostunreach" in m || "no route" in m || "enetunreach" in m || "unreachable" in m -> Outcome.Unreachable
            "refused" in m || "reset" in m -> Outcome.Answered
            e is ConnectException && ("timed out" in m || "etimedout" in m) -> Outcome.Waited
            else -> Outcome.Other
        }
    }

    /** A sign of a device; the first for a target ends its sweep and starts the look at its usual ports. */
    private fun see(s: LanSighting, heardFrom: Boolean) {
        if (s.ip == selfIp) return
        if (!(if (heardFrom) heard(s.ip) else claimed(s.ip))) return
        val t = byIp[s.ip]
        if (t != null && !t.found) {
            t.found = true
            if (!untilFound) InfoPorts.forEach { p -> enqueue(Conn(t, p, InfoWaitMs, info = true)) }
        }
        onSighting(s)
    }

    private fun read(ch: DatagramChannel, role: Role) {
        while (true) {
            buf.clear()
            val from = try {
                ch.receive(buf) as? InetSocketAddress
            } catch (_: IOException) {
                null
            } ?: return
            val ip = from.address?.hostAddress ?: continue
            buf.flip()
            val data = ByteArray(buf.remaining()).also { buf.get(it) }
            when (role) {
                Role.NbAsk -> see(LanSighting(ip, LanVia.NetBios, name = LanScanner.nbName(data), rank = NameRank.NetBios), heardFrom = true)
                Role.MdnsAsk -> mdns(ip, data)
                Role.SsdpAsk -> see(LanSighting(ip, LanVia.Ssdp, service = ssdpService(String(data, Charsets.ISO_8859_1))), heardFrom = true)
                Role.WsdAsk -> see(LanSighting(ip, LanVia.Wsd, service = Wsd.service(String(data, Charsets.UTF_8))), heardFrom = true)
                is Role.Heard -> when (role.via) {
                    LanVia.Mdns -> mdns(ip, data)
                    LanVia.Ssdp -> see(LanSighting(ip, LanVia.Ssdp, service = ssdpService(String(data, Charsets.ISO_8859_1))), heardFrom = true)
                    LanVia.Wsd -> see(LanSighting(ip, LanVia.Wsd, service = Wsd.service(String(data, Charsets.UTF_8))), heardFrom = true)
                    else -> see(LanSighting(ip, role.via), heardFrom = true)
                }
            }
        }
    }

    private fun mdns(from: String, data: ByteArray) {
        val m = Mdns.parse(data) ?: return
        see(LanSighting(from, LanVia.Mdns), heardFrom = true)
        if (!m.response) return
        Mdns.sightings(m, from).forEach { s -> see(s, heardFrom = s.ip == from) }
        if (!listen) return
        Mdns.types(m).forEach { type -> if (typesAsked.add(type)) typesToAsk += type }
        // A Cast device's name is in its TXT record ("fn"): asked for when the answer did not carry it.
        val withTxt = m.records.filter { it.type == Mdns.TXT }.map { it.key }.toSet()
        m.records.filter { it.type == Mdns.PTR && Mdns.typeOf(it.target) in WantTxt }.forEach { r ->
            val key = Mdns.keyOf(r.target)
            if (key !in withTxt && txtAsked.add(key)) txtToAsk += r.target
        }
    }

    private fun split(name: String): List<String> = name.trimEnd('.').split('.')

    private fun ask(ch: DatagramChannel, questions: List<Pair<List<String>, Int>>) {
        questions.chunked(8).forEach { c -> send(ch, Mdns.queryLabels(c), Mdns.Group, Mdns.PORT) }
    }

    private fun send(ch: DatagramChannel, data: ByteArray, to: InetAddress, port: Int) {
        runCatching { ch.send(ByteBuffer.wrap(data), InetSocketAddress(to, port)) }
    }

    private fun progress(now: Long): Float {
        var sum = 0.0
        for (t in targets) sum += when {
            t.done -> 1.0
            t.admitted -> minOf(0.95, (now - t.start) / 1e6 / planMs)
            else -> 0.0
        }
        return sum.toFloat()
    }

    /** ICMP echo for many addresses through one ping socket; the replies are read on their own thread. */
    private class Pinger {
        private val fd: FileDescriptor = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_ICMP)

        init {
            try {
                Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(100))
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        fun send(addr: InetAddress, seq: Int) {
            runCatching { Icmp.echo(seq).let { Os.sendto(fd, it, 0, it.size, 0, addr, 0) } }
        }

        fun loop(running: () -> Boolean, onReply: (String, Int) -> Unit) {
            val b = ByteArray(1500)
            val from = InetSocketAddress(0)
            while (running()) {
                val n = try {
                    Os.recvfrom(fd, b, 0, b.size, 0, from)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) continue else return
                } catch (_: Exception) {
                    return
                }
                val ip = from.address?.hostAddress ?: continue
                if (Icmp.isReply(b, n)) onReply(ip, Icmp.seq(b))
            }
        }

        fun close() {
            runCatching { Os.close(fd) }
        }
    }

    companion object {
        val PingAtMs = longArrayOf(0, 2500, 5000, 7500)
        val NbAtMs = longArrayOf(0, 5000)
        val AskAtMs = longArrayOf(300, 5300)
        const val TargetMs = 10_000L
        const val AdmitEveryNs = 10_000_000L
        const val RetryAtMs = 4000L
        /** The late chances: two more ARP rounds, as a phone asleep may only listen every second or so. */
        val LateAtMs = longArrayOf(11_000, 18_000)
        const val FirstWaitMs = 5000L
        const val RetryWaitMs = 4000L
        const val InfoWaitMs = 1500L
        /** How long the network is listened to, so devices that answer slowly or announce themselves late count. */
        const val ListenMs = 10_500L
        /** A /20 takes about a minute and a half: this only guards against a sweep that would not end. */
        const val MaxMs = 10 * 60_000L
        val MdnsRoundsMs = longArrayOf(0, 3000, 8000)
        val SsdpRoundsMs = longArrayOf(0, 3000, 8000)
        val WsdRoundsMs = longArrayOf(0, 4000)

        /** Tried first: any closed port answers ("refused") on a device without a firewall. */
        val FirstPorts = listOf(80, 445)
        /** Tried when ARP answered but the first ports kept quiet: those a firewall usually lets through. */
        val DeepPorts = listOf(443, 139, 62078, 7000, 8009, 554)
        /** The usual ports of a device found, to tell what it is. */
        val InfoPorts = listOf(80, 443, 22, 445, 139, 62078, 8080, 8008, 7000, 9100, 631, 3389, 8123, 1883, 5000, 5001, 554)
        val WantTxt = setOf("_googlecast._tcp", "_device-info._tcp")
        private val LlmnrGroup: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 252.toByte()))

        /** The interface holding [ip] (the Wi-Fi's), for multicast; null when the system will not say. */
        fun interfaceOf(ip: String): NetworkInterface? =
            runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(ip)) }.getOrNull()
    }
}
