package com.allnetworktools.data.net

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Every TCP port of a device, in a minute or two: hundreds of connections in flight at once on one thread (non-blocking
 * sockets and a selector), where one blocking connection per port would take hours. A port is open when the connection
 * is accepted, and it is closed right away; nothing is sent.
 */
object PortSweep {
    const val ALL_PORTS = 65_535

    /**
     * The open ports of [ip] among [ports]: [window] connections at most at once, each waiting [timeoutMs] for an
     * answer. [onProgress] gets the share done (0 to 1) a few times a second. Fewer connections are kept in flight when
     * the system runs out of file descriptors.
     */
    suspend fun open(
        ip: String,
        ports: IntRange = 1..ALL_PORTS,
        window: Int = 384,
        timeoutMs: Long = 500,
        onProgress: (Float) -> Unit = {},
    ): Set<Int> = runInterruptible(Dispatchers.IO) {
        val addr = InetAddress.getByName(ip)
        val total = ports.last - ports.first + 1
        val found = sortedSetOf<Int>()
        val pending = HashMap<SelectionKey, Long>()
        var limit = window
        var next = ports.first
        var done = 0
        var lastReport = 0L
        val selector = Selector.open()
        fun close(k: SelectionKey) {
            k.cancel(); runCatching { k.channel().close() }; done++
        }
        try {
            while (true) {
                while (pending.size < limit && next <= ports.last) {
                    val ch = try {
                        SocketChannel.open()
                    } catch (_: IOException) {
                        // Out of file descriptors: go on with what is already in flight.
                        limit = maxOf(8, pending.size)
                        break
                    }
                    val port = next++
                    try {
                        ch.configureBlocking(false)
                        if (ch.connect(InetSocketAddress(addr, port))) {
                            found += port; ch.close(); done++
                        } else {
                            val k = ch.register(selector, SelectionKey.OP_CONNECT, port)
                            pending[k] = System.nanoTime() + timeoutMs * 1_000_000
                        }
                    } catch (_: IOException) {
                        runCatching { ch.close() }; done++
                    }
                }
                if (pending.isEmpty() && next > ports.last) break
                selector.select(40)
                val ready = selector.selectedKeys().iterator()
                while (ready.hasNext()) {
                    val k = ready.next(); ready.remove()
                    if (pending.remove(k) == null) continue
                    try {
                        if ((k.channel() as SocketChannel).finishConnect()) found += k.attachment() as Int
                    } catch (_: IOException) {
                        // Refused or unreachable: closed.
                    }
                    close(k)
                }
                val now = System.nanoTime()
                val late = pending.entries.iterator()
                while (late.hasNext()) {
                    val (k, deadline) = late.next()
                    if (deadline < now) { late.remove(); close(k) }
                }
                if (Thread.interrupted()) throw InterruptedException()
                if (now - lastReport > 250_000_000) {
                    lastReport = now
                    onProgress(done / total.toFloat())
                }
            }
        } finally {
            pending.keys.forEach { runCatching { it.channel().close() } }
            runCatching { selector.close() }
        }
        onProgress(1f)
        found
    }
}
