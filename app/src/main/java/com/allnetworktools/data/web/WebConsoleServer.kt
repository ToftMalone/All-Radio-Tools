package com.allnetworktools.data.web

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A small HTTP and WebSocket server (RFC 6455) for the local network, without any library: `GET /` serves [page], `GET
 * /ws` opens a WebSocket. Every request must carry the [token] (`?t=`), so that only whoever was shown the address on
 * the phone gets in. Text messages from the browsers go to [onText]; [sendText] and [sendBinary] go to every browser.
 * A thread per connection: a console has one or two of them.
 */
class WebConsoleServer(
    val token: String = newToken(),
    private val page: () -> ByteArray,
    private val onText: (String) -> Unit,
    private val onClients: (Int) -> Unit = {},
) {
    private var server: ServerSocket? = null
    private val sockets = CopyOnWriteArrayList<Client>()
    @Volatile var port = 0
        private set

    val clients get() = sockets.size

    private inner class Client(val socket: Socket) {
        private val out: OutputStream = socket.getOutputStream()
        private val lock = Any()
        fun send(op: Int, data: ByteArray) {
            synchronized(lock) {
                try { writeFrame(out, op, data) } catch (_: Exception) { close() }
            }
        }
        fun close() {
            runCatching { socket.close() }
            if (sockets.remove(this)) onClients(sockets.size)
        }
    }

    /** Starts listening on [wanted] (the next free port if taken; 0 for any). Returns the port. */
    fun start(wanted: Int = DEFAULT_PORT, bind: InetAddress? = null): Int {
        var s: ServerSocket? = null
        for (p in if (wanted == 0) listOf(0) else (wanted until wanted + 10).toList()) {
            s = runCatching { ServerSocket(p, 8, bind) }.getOrNull()
            if (s != null) break
        }
        val ss = s ?: throw java.io.IOException("no free port from $wanted")
        server = ss
        port = ss.localPort
        Thread({
            while (!ss.isClosed) {
                val c = try { ss.accept() } catch (_: SocketException) { break }
                Thread({ serve(c) }, "web-console-conn").apply { isDaemon = true }.start()
            }
        }, "web-console").apply { isDaemon = true }.start()
        return port
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        sockets.forEach { it.close() }
    }

    fun sendText(s: String) { val b = s.toByteArray(Charsets.UTF_8); sockets.forEach { it.send(OP_TEXT, b) } }

    fun sendBinary(b: ByteArray) = sockets.forEach { it.send(OP_BINARY, b) }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 0
            val input = BufferedInputStream(socket.getInputStream())
            val head = readHead(input) ?: run { socket.close(); return }
            val lines = head.split("\r\n")
            val parts = lines.first().split(" ")
            if (parts.size < 2 || parts[0] != "GET") return respond(socket, 405, "text/plain", "method not allowed".toByteArray())
            val target = parts[1]
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            if (!same(query["t"] ?: "", token)) return respond(socket, 403, "text/plain", "forbidden: open the address shown on the phone".toByteArray())
            when (path) {
                "/" -> respond(socket, 200, "text/html; charset=utf-8", page())
                "/ws" -> {
                    val key = headers["sec-websocket-key"]
                    if (key == null || headers["upgrade"]?.lowercase() != "websocket") return respond(socket, 400, "text/plain", "websocket expected".toByteArray())
                    val out = socket.getOutputStream()
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept(key)}\r\n\r\n").toByteArray())
                    out.flush()
                    val c = Client(socket)
                    sockets += c
                    onClients(sockets.size)
                    readFrames(input, c)
                }
                else -> respond(socket, 404, "text/plain", "not found".toByteArray())
            }
        } catch (_: Exception) {
            runCatching { socket.close() }
        }
    }

    private fun readFrames(input: InputStream, c: Client) {
        val message = ByteArrayOutputStream()
        var messageOp = 0
        try {
            while (true) {
                val b0 = input.read()
                val b1 = input.read()
                if (b0 < 0 || b1 < 0) break
                val fin = b0 and 0x80 != 0
                val op = b0 and 0x0F
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = ((input.read() shl 8) or input.read()).toLong()
                else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or input.read().toLong() } }
                if (len > MAX_MESSAGE) break
                val mask = if (b1 and 0x80 != 0) ByteArray(4) { input.read().toByte() } else null
                val data = readFully(input, len.toInt()) ?: break
                if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                when (op) {
                    OP_CLOSE -> { c.send(OP_CLOSE, ByteArray(0)); break }
                    OP_PING -> c.send(OP_PONG, data)
                    OP_PONG -> {}
                    else -> {
                        if (op != 0) { messageOp = op; message.reset() }
                        message.write(data)
                        if (message.size() > MAX_MESSAGE) break
                        if (fin) {
                            if (messageOp == OP_TEXT) runCatching { onText(message.toString(Charsets.UTF_8.name())) }
                            message.reset()
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        c.close()
    }

    private fun respond(socket: Socket, code: Int, type: String, body: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Method Not Allowed" }
        runCatching {
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(body)
            out.flush()
        }
        runCatching { socket.close() }
    }

    companion object {
        const val DEFAULT_PORT = 8080
        const val OP_TEXT = 1
        const val OP_BINARY = 2
        const val OP_CLOSE = 8
        const val OP_PING = 9
        const val OP_PONG = 10
        private const val MAX_MESSAGE = 64 * 1024L

        /** A random token: 64 bits, in letters and digits that read well aloud. */
        fun newToken(): String {
            val abc = "abcdefghjkmnpqrstuvwxyz23456789"
            val r = SecureRandom()
            return String(CharArray(12) { abc[r.nextInt(abc.length)] })
        }

        fun accept(key: String): String =
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))

        /** Compares in a time that does not depend on where the strings differ. */
        fun same(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

        /** A server frame: final, never masked. */
        fun writeFrame(out: OutputStream, op: Int, data: ByteArray) {
            val h = ByteArrayOutputStream(10)
            h.write(0x80 or op)
            when {
                data.size < 126 -> h.write(data.size)
                data.size < 65_536 -> { h.write(126); h.write(data.size ushr 8); h.write(data.size and 0xFF) }
                else -> { h.write(127); for (i in 7 downTo 0) h.write(((data.size.toLong() ushr (8 * i)) and 0xFF).toInt()) }
            }
            out.write(h.toByteArray())
            out.write(data)
            out.flush()
        }

        private fun readFully(input: InputStream, n: Int): ByteArray? {
            val b = ByteArray(n)
            var o = 0
            while (o < n) {
                val r = input.read(b, o, n - o)
                if (r < 0) return null
                o += r
            }
            return b
        }

        /** The request line and headers, up to the empty line; null past 8 kB. */
        private fun readHead(input: InputStream): String? {
            val b = ByteArrayOutputStream()
            var last4 = 0
            while (true) {
                val c = input.read()
                if (c < 0) return null
                b.write(c)
                last4 = (last4 shl 8) or c
                if (last4 == 0x0D0A0D0A) return b.toString(Charsets.ISO_8859_1.name()).trimEnd()
                if (b.size() > 8192) return null
            }
        }
    }
}
