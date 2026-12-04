package com.allnetworktools.data.net

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.UUID

/** How a device made itself known during a LAN sweep: each is an answer from the device itself. */
enum class LanVia { Ping, Tcp, NetBios, Mdns, Ssdp, Wsd, Llmnr }

/**
 * One sign that a device holds [ip]: what answered, how fast, and what it told about itself (an open port, a name, a
 * service). [rank] says how good a name [name] is, so a better one replaces it (see [NameRank]).
 */
data class LanSighting(
    val ip: String,
    val via: LanVia,
    val ms: Float? = null,
    val port: Int? = null,
    val name: String? = null,
    val rank: Int = 0,
    val service: String? = null,
)

/** How telling a device name is: the name its owner gave it beats a host name, which beats a NetBIOS one. */
object NameRank {
    const val NetBios = 1
    const val Host = 2
    const val Instance = 3
    const val Friendly = 4
    const val Owner = 5
}

/** ICMP echo through a ping socket: the kernel fills in the identifier and the checksum. */
object Icmp {
    fun echo(seq: Int, payload: Int = 24): ByteArray = ByteArray(8 + payload).also { b ->
        b[0] = 8
        b[6] = (seq shr 8).toByte(); b[7] = seq.toByte()
        for (i in 8 until b.size) b[i] = (0x20 + i).toByte()
    }

    fun isReply(b: ByteArray, n: Int): Boolean = n >= 8 && b[0].toInt() == 0

    fun seq(b: ByteArray): Int = ((b[6].toInt() and 0xFF) shl 8) or (b[7].toInt() and 0xFF)
}

/**
 * Multicast DNS (RFC 6762) and DNS-SD (RFC 6763): the questions the sweep asks and what the answers say. Asked from
 * any port but 5353, a question is a "legacy unicast" one: responders answer straight back to that port, so nothing
 * multicast has to be received.
 */
object Mdns {
    const val PORT = 5353
    const val A = 1
    const val PTR = 12
    const val TXT = 16
    const val SRV = 33
    const val SERVICES = "_services._dns-sd._udp.local"
    val Group: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))

    /** The service types asked straight away; [SERVICES] lists the others a network has. */
    val Types = listOf(
        "_device-info._tcp", "_companion-link._tcp", "_apple-mobdev2._tcp", "_airplay._tcp", "_raop._tcp", "_sleep-proxy._udp",
        "_googlecast._tcp", "_spotify-connect._tcp", "_sonos._tcp", "_amzn-wplay._tcp", "_androidtvremote2._tcp", "_nvstream._tcp",
        "_hap._tcp", "_hap._udp", "_homekit._tcp", "_matter._tcp", "_matterc._udp", "_meshcop._udp", "_hue._tcp",
        "_home-assistant._tcp", "_esphomelib._tcp", "_shelly._tcp", "_wled._tcp", "_elg._tcp", "_mqtt._tcp", "_miio._udp",
        "_ipp._tcp", "_ipps._tcp", "_printer._tcp", "_pdl-datastream._tcp", "_uscan._tcp", "_scanner._tcp", "_privet._tcp",
        "_smb._tcp", "_afpovertcp._tcp", "_adisk._tcp", "_nfs._tcp", "_ssh._tcp", "_sftp-ssh._tcp", "_workstation._tcp",
        "_http._tcp", "_https._tcp", "_rtsp._tcp", "_daap._tcp", "_touch-able._tcp", "_airport._tcp", "_googlezone._tcp",
    )

    data class Record(
        val name: List<String>,
        val type: Int,
        val target: List<String> = emptyList(),
        val address: String? = null,
        val port: Int = 0,
        val txt: Map<String, String> = emptyMap(),
    ) {
        val key: String get() = keyOf(name)
    }

    data class Message(val id: Int, val response: Boolean, val questions: List<String>, val records: List<Record>)

    fun keyOf(labels: List<String>): String = labels.joinToString(".").lowercase()

    /** "5.1.168.192.in-addr.arpa": the name a device answers with its host name. */
    fun reverse(ip: String): String = ip.split('.').reversed().joinToString(".") + ".in-addr.arpa"

    /** The address a reverse name stands for, or null. */
    fun ipOfReverse(name: String): String? {
        val parts = name.lowercase().removeSuffix(".in-addr.arpa").split('.')
        if (parts.size != 4 || parts.any { p -> p.toIntOrNull()?.let { it !in 0..255 } != false }) return null
        return parts.reversed().joinToString(".")
    }

    /** A query for [questions] (name, type). */
    fun query(questions: List<Pair<String, Int>>, id: Int = 0): ByteArray =
        queryLabels(questions.map { (name, type) -> name.trimEnd('.').split('.') to type }, id)

    /** A query for [questions] given as labels: a service instance's own label may hold dots. */
    fun queryLabels(questions: List<Pair<List<String>, Int>>, id: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf((id shr 8).toByte(), id.toByte(), 0, 0, (questions.size shr 8).toByte(), questions.size.toByte(), 0, 0, 0, 0, 0, 0))
        questions.forEach { (labels, type) ->
            labels.forEach { label ->
                val b = label.toByteArray(Charsets.UTF_8).let { if (it.size > 63) it.copyOf(63) else it }
                out.write(b.size); out.write(b)
            }
            out.write(0)
            out.write(byteArrayOf((type shr 8).toByte(), type.toByte(), 0, 1))
        }
        return out.toByteArray()
    }

    /** The message in the first [len] bytes of [raw]; null when it is not DNS or is cut short. */
    fun parse(raw: ByteArray, len: Int = raw.size): Message? = try {
        parseStrict(raw, len.coerceAtMost(raw.size))
    } catch (_: RuntimeException) {
        null
    }

    private fun parseStrict(raw: ByteArray, len: Int): Message? {
        if (len < 12) return null
        fun u8(p: Int): Int {
            if (p >= len) throw IndexOutOfBoundsException()
            return raw[p].toInt() and 0xFF
        }
        fun u16(p: Int) = (u8(p) shl 8) or u8(p + 1)
        fun name(start: Int): Pair<List<String>, Int> {
            val labels = ArrayList<String>()
            var p = start
            var end = -1
            var jumps = 0
            while (true) {
                val l = u8(p)
                when {
                    l == 0 -> { p++; break }
                    l and 0xC0 == 0xC0 -> {
                        if (end < 0) end = p + 2
                        p = ((l and 0x3F) shl 8) or u8(p + 1)
                        if (++jumps > 32) throw IllegalStateException("loop")
                    }
                    l and 0xC0 != 0 -> throw IllegalStateException("label")
                    else -> {
                        if (p + 1 + l > len) throw IndexOutOfBoundsException()
                        labels += String(raw, p + 1, l, Charsets.UTF_8)
                        p += 1 + l
                        if (labels.size > 64) throw IllegalStateException("long")
                    }
                }
            }
            return labels to (if (end >= 0) end else p)
        }
        val id = u16(0)
        val flags = u16(2)
        val qd = u16(4)
        val rr = u16(6) + u16(8) + u16(10)
        var p = 12
        val questions = ArrayList<String>()
        repeat(qd) {
            val (n, e) = name(p)
            questions += keyOf(n)
            p = e + 4
        }
        val records = ArrayList<Record>()
        repeat(rr) {
            val (n, e) = name(p)
            val type = u16(e)
            val size = u16(e + 8)
            val d = e + 10
            if (d + size > len) throw IndexOutOfBoundsException()
            when (type) {
                A -> if (size == 4) records += Record(n, A, address = "${u8(d)}.${u8(d + 1)}.${u8(d + 2)}.${u8(d + 3)}")
                PTR -> records += Record(n, PTR, target = name(d).first)
                SRV -> if (size >= 7) records += Record(n, SRV, port = u16(d + 4), target = name(d + 6).first)
                TXT -> records += Record(n, TXT, txt = txt(raw, d, size))
            }
            p = d + size
        }
        return Message(id, flags and 0x8000 != 0, questions, records)
    }

    private fun txt(raw: ByteArray, start: Int, size: Int): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var p = start
        while (p < start + size) {
            val l = raw[p].toInt() and 0xFF
            if (p + 1 + l > start + size) break
            val s = String(raw, p + 1, l, Charsets.UTF_8)
            if (s.isNotEmpty()) out.putIfAbsent(s.substringBefore('=').lowercase(), s.substringAfter('=', ""))
            p += 1 + l
        }
        return out
    }

    /** "_googlecast._tcp" for "Salon._googlecast._tcp.local", or null. */
    fun typeOf(labels: List<String>): String? {
        if (labels.size < 3 || labels.last().lowercase() != "local") return null
        val proto = labels[labels.size - 2].lowercase()
        val service = labels[labels.size - 3].lowercase()
        if (proto != "_tcp" && proto != "_udp" || !service.startsWith("_")) return null
        return "$service.$proto"
    }

    /** The service types [m] lists in answer to [SERVICES]. */
    fun types(m: Message): List<String> =
        m.records.filter { it.type == PTR && it.key == SERVICES }.mapNotNull { typeOf(it.target) }

    /**
     * What a response says about devices: the addresses its A records and reverse names give, with the host name, and
     * the services of each one, with their names. A service without its address in the message is the sender's.
     */
    fun sightings(m: Message, from: String): List<LanSighting> {
        if (!m.response) return emptyList()
        val out = ArrayList<LanSighting>()
        val addresses = HashMap<String, MutableSet<String>>()
        m.records.filter { it.type == A }.forEach { r ->
            addresses.getOrPut(r.key) { LinkedHashSet() } += r.address!!
            out += LanSighting(r.address, LanVia.Mdns, name = hostName(r.name), rank = NameRank.Host)
        }
        val srv = m.records.filter { it.type == SRV }.associateBy { it.key }
        val txt = m.records.filter { it.type == TXT }.associateBy { it.key }
        fun where(instance: String): Set<String> =
            srv[instance]?.let { addresses[keyOf(it.target)] }?.takeIf { it.isNotEmpty() } ?: setOf(from)
        val seen = HashSet<String>()
        fun instance(labels: List<String>) {
            val key = keyOf(labels)
            val type = typeOf(labels) ?: return
            if (!seen.add(key) || labels.size < 4) return
            val (name, rank) = instanceName(labels.first(), type, txt[key]?.txt.orEmpty())
            where(key).forEach { ip -> out += LanSighting(ip, LanVia.Mdns, name = name, rank = if (name == null) 0 else rank, service = type) }
        }
        m.records.forEach { r ->
            when {
                r.type == PTR && r.key.endsWith(".in-addr.arpa") ->
                    ipOfReverse(r.key)?.let { ip -> out += LanSighting(ip, LanVia.Mdns, name = hostName(r.target), rank = NameRank.Host) }
                r.type == PTR && r.key != SERVICES -> instance(r.target)
                r.type == SRV || r.type == TXT -> instance(r.name)
            }
        }
        return out
    }

    /** "iPhone-de-Lea" for "iPhone-de-Lea.local"; null for an identifier rather than a name. */
    fun hostName(labels: List<String>): String? = labels.firstOrNull()?.let(::readable)

    /** The name to show for a service instance, and how telling it is. */
    fun instanceName(label: String, type: String, txt: Map<String, String>): Pair<String?, Int> = when (type) {
        "_googlecast._tcp" -> txt["fn"]?.let(::readable)?.let { it to NameRank.Owner }
            ?: (readable(label.replace(CastId, "")) to NameRank.Instance)
        "_companion-link._tcp", "_device-info._tcp" -> readable(label) to NameRank.Owner
        "_raop._tcp" -> readable(label.substringAfter('@')) to NameRank.Friendly
        "_airplay._tcp", "_spotify-connect._tcp", "_sonos._tcp", "_hap._tcp", "_homekit._tcp", "_amzn-wplay._tcp",
        "_androidtvremote2._tcp" -> readable(label) to NameRank.Friendly
        // "70-35-60-63.1 Salon": the sleep proxy's metrics, then its name.
        "_sleep-proxy._udp" -> readable(label.replace(ProxyMetrics, "")) to NameRank.Instance
        // A MAC address, an identifier: not a name.
        "_apple-mobdev2._tcp", "_rdlink._tcp", "_matter._tcp", "_matterc._udp", "_meshcop._udp" -> null to 0
        // Avahi adds the MAC address to a computer's name: "salon-pc [9a:a1:48:8d:11:e1]".
        "_workstation._tcp" -> readable(label.replace(MacSuffix, "")) to NameRank.Instance
        else -> readable(label) to NameRank.Instance
    }

    private val IdLike = Regex("^[0-9a-fA-F:\\-_.]{12,}$")
    private val CastId = Regex("-[0-9a-fA-F]{32}$")
    private val ProxyMetrics = Regex("^[0-9]+(-[0-9]+)*\\.[0-9]+\\s+")
    private val MacSuffix = Regex("\\s*\\[[0-9a-fA-F:]{17}]$")

    /** The text as a name, or null when it is empty or an identifier (a UUID, a MAC address, hexadecimal). */
    fun readable(s: String): String? {
        val t = s.trim().filter { it.code >= 32 }
        if (t.isEmpty() || t.length > 63) return null
        if (IdLike.matches(t)) return null
        val hex = t.count { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (t.length >= 16 && hex >= t.length - 2) return null
        return t
    }
}

/** WS-Discovery (Windows computers, printers and scanners, ONVIF cameras): a probe all of them answer. */
object Wsd {
    const val PORT = 3702
    val Group: InetAddress = InetAddress.getByAddress(byteArrayOf(239.toByte(), 255.toByte(), 255.toByte(), 250.toByte()))

    fun probe(id: String = UUID.randomUUID().toString()): ByteArray = (
        """<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" """ +
            """xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery">""" +
            """<soap:Header><wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To>""" +
            """<wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action>""" +
            """<wsa:MessageID>urn:uuid:$id</wsa:MessageID></soap:Header><soap:Body><wsd:Probe/></soap:Body></soap:Envelope>"""
        ).toByteArray(Charsets.UTF_8)

    private val TypesTag = Regex("<(?:[A-Za-z0-9_]+:)?Types>([^<]*)<")

    /** What the types of an answer say the device is: a camera, a printer, a scanner or a computer. */
    fun service(xml: String): String? {
        val types = TypesTag.findAll(xml).joinToString(" ") { it.groupValues[1] }
        return when {
            "NetworkVideoTransmitter" in types -> "_onvif._wsd"
            "Print" in types -> "_printer._wsd"
            "Scan" in types -> "_scanner._wsd"
            "Computer" in types -> "_workstation._wsd"
            else -> null
        }
    }
}

/** What an SSDP answer or announcement says the device is: a TV or streamer, a Sonos speaker. */
fun ssdpService(text: String): String? = when {
    "dial-multiscreen" in text || "MediaRenderer" in text -> "_upnp-media"
    "ZonePlayer" in text -> "_sonos"
    else -> null
}
