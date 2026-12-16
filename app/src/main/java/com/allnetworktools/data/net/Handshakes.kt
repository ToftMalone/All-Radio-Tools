package com.allnetworktools.data.net

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * The algorithms an SSH server offers in its first message (KEXINIT), read before any login: they show whether
 * Terrapin (CVE-2023-48795) applies and which old algorithms it still accepts.
 */
data class SshAlgos(val kex: List<String>, val hostKeys: List<String>, val ciphers: List<String>, val macs: List<String>) {
    /** OpenSSH's "strict key exchange", the fix for Terrapin. */
    val strictKex: Boolean get() = "kex-strict-s-v00@openssh.com" in kex

    /** Terrapin needs ChaCha20-Poly1305, or a CBC cipher with an encrypt-then-MAC, and no strict key exchange. */
    val terrapin: Boolean get() = !strictKex &&
        ("chacha20-poly1305@openssh.com" in ciphers || (ciphers.any { it.endsWith("-cbc") } && macs.any { it.endsWith("-etm@openssh.com") }))

    val cbc: List<String> get() = ciphers.filter { it.endsWith("-cbc") || it == "rijndael-cbc@lysator.liu.se" }

    /** Algorithms broken or deprecated for years. */
    val weak: List<String> get() = (
        kex.filter { it == "diffie-hellman-group1-sha1" || it == "diffie-hellman-group-exchange-sha1" || it == "gss-group1-sha1-*" } +
            ciphers.filter { it.startsWith("arcfour") || it == "3des-cbc" || it == "blowfish-cbc" || it == "cast128-cbc" || it == "des-cbc" || it == "none" } +
            macs.filter { it.startsWith("hmac-md5") || it.endsWith("-96") || it == "none" } +
            hostKeys.filter { it == "ssh-dss" }
        ).distinct()
}

/** What a TLS service accepts, each found with a ClientHello alone; null where it was not tried. */
data class TlsSupport(
    val ssl3: Boolean,
    val tls10: Boolean,
    val tls11: Boolean,
    val tripleDes: Boolean,
    val rc4: Boolean,
    /** RSA export ciphers (FREAK) and Diffie-Hellman export ciphers (Logjam), 40 to 512 bits. */
    val rsaExport: Boolean = false,
    val dheExport: Boolean = false,
    /** The ServerHello lacks the renegotiation_info extension (RFC 5746): renegotiation is not protected. */
    val insecureReneg: Boolean = false,
) {
    val old: List<String> get() = listOfNotNull(if (tls10) "TLS 1.0" else null, if (tls11) "TLS 1.1" else null)
}

/** Handshakes that stop as soon as the server has said what it accepts: nothing is logged into, nothing is exploited. */
object Handshakes {
    private const val TIMEOUT = 2500

    private fun connect(ip: String, port: Int) = com.allnetworktools.util.Deadline.track(Socket()).apply {
        connect(InetSocketAddress(InetAddress.getByName(ip), port), TIMEOUT)
        soTimeout = TIMEOUT
    }

    // ---- SSH ---------------------------------------------------------------------------------------

    /** The server's identification line and its KEXINIT; null when the port does not speak SSH 2. */
    fun ssh(ip: String, port: Int): Pair<String, SshAlgos?>? = runCatching {
        connect(ip, port).use { s ->
            val input = DataInputStream(s.getInputStream())
            // A server may send other lines before its identification (RFC 4253, 4.2).
            var ident: String? = null
            var lines = 0
            while (ident == null && lines++ < 10) {
                val line = readLine(input) ?: return@use null
                if (line.startsWith("SSH-")) ident = line
            }
            val id = ident ?: return@use null
            s.getOutputStream().apply { write("SSH-2.0-AllRadioTools\r\n".toByteArray(Charsets.US_ASCII)); flush() }
            val algos = runCatching {
                val len = input.readInt()
                if (len !in 16..65_536) return@runCatching null
                val packet = ByteArray(len).also { input.readFully(it) }
                parseKexinit(packet)
            }.getOrNull()
            id to algos
        }
    }.getOrNull()

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (out.size() < 512) {
            val b = input.read()
            if (b < 0) return if (out.size() > 0) out.toString(Charsets.ISO_8859_1.name()) else null
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    /** Reads a binary packet's payload (padding length, then SSH_MSG_KEXINIT = 20, cookie, name-lists). */
    fun parseKexinit(packet: ByteArray): SshAlgos? {
        if (packet.size < 2 + 16) return null
        if (packet[1].toInt() != 20) return null
        var i = 2 + 16
        val lists = mutableListOf<List<String>>()
        repeat(8) {
            if (i + 4 > packet.size) return null
            val n = ((packet[i].toInt() and 0xFF) shl 24) or ((packet[i + 1].toInt() and 0xFF) shl 16) or ((packet[i + 2].toInt() and 0xFF) shl 8) or (packet[i + 3].toInt() and 0xFF)
            i += 4
            if (n < 0 || i + n > packet.size) return null
            lists += String(packet, i, n, Charsets.US_ASCII).split(',').filter { it.isNotEmpty() }
            i += n
        }
        // kex, host keys, ciphers client→server, server→client, MACs client→server, server→client.
        return SshAlgos(lists[0], lists[1], (lists[2] + lists[3]).distinct(), (lists[4] + lists[5]).distinct())
    }

    // ---- TLS ---------------------------------------------------------------------------------------

    private val CbcSuites = listOf(0xC013, 0xC014, 0xC009, 0xC00A, 0x002F, 0x0035, 0x0033, 0x0039, 0x000A, 0x0005, 0x0004)
    private val TripleDesSuites = listOf(0xC012, 0xC008, 0x0016, 0x000A)
    private val Rc4Suites = listOf(0xC011, 0xC007, 0x0005, 0x0004)
    private val RsaExportSuites = listOf(0x0003, 0x0006, 0x0008, 0x0062, 0x0064)
    private val DheExportSuites = listOf(0x0011, 0x0014, 0x0063, 0x0065)
    private val ModernSuites = listOf(0xC02F, 0xC030, 0xC02B, 0xC02C, 0xC013, 0xC014, 0x009C, 0x009D, 0x002F, 0x0035)

    /** A ClientHello for [version] (0x0300 SSL 3.0 … 0x0303 TLS 1.2) offering [suites]. */
    fun clientHello(version: Int, suites: List<Int>): ByteArray {
        val body = ByteArrayOutputStream()
        fun u8(v: Int) = body.write(v and 0xFF)
        fun u16(v: Int) { u8(v shr 8); u8(v) }
        u16(version)
        body.write(ByteArray(32).also { SecureRandom().nextBytes(it) })
        u8(0)
        val all = suites + 0x00FF
        u16(all.size * 2); all.forEach { u16(it) }
        u8(1); u8(0)
        if (version >= 0x0301) {
            val ext = ByteArrayOutputStream()
            fun e16(v: Int) { ext.write(v shr 8 and 0xFF); ext.write(v and 0xFF) }
            // Supported groups and point formats, for the ECDHE suites.
            e16(0x000A); e16(8); e16(6); e16(0x0017); e16(0x0018); e16(0x001D)
            e16(0x000B); e16(2); ext.write(1); ext.write(0)
            if (version >= 0x0303) {
                val sigs = listOf(0x0401, 0x0501, 0x0601, 0x0403, 0x0503, 0x0201, 0x0203)
                e16(0x000D); e16(2 + sigs.size * 2); e16(sigs.size * 2); sigs.forEach { e16(it) }
            }
            val e = ext.toByteArray()
            u16(e.size); body.write(e)
        }
        val b = body.toByteArray()
        val hs = byteArrayOf(0x01, (b.size shr 16).toByte(), (b.size shr 8).toByte(), b.size.toByte()) + b
        val recordVersion = if (version == 0x0300) 0x0300 else 0x0301
        return byteArrayOf(0x16, (recordVersion shr 8).toByte(), recordVersion.toByte(), (hs.size shr 8).toByte(), hs.size.toByte()) + hs
    }

    /** The version a ServerHello chose, or null for an alert, a closed connection or anything else. */
    fun serverHelloVersion(r: ByteArray): Int? {
        if (r.size < 11 || r[0] != 0x16.toByte() || r[5] != 0x02.toByte()) return null
        return ((r[9].toInt() and 0xFF) shl 8) or (r[10].toInt() and 0xFF)
    }

    /** Whether the server answers a ClientHello for [version] with [suites] by accepting that very version. */
    private fun accepts(ip: String, port: Int, version: Int, suites: List<Int>, sameVersion: Boolean = true): Boolean = runCatching {
        connect(ip, port).use { s ->
            s.getOutputStream().apply { write(clientHello(version, suites)); flush() }
            val head = ByteArray(11)
            var n = 0
            try {
                while (n < head.size) {
                    val r = s.getInputStream().read(head, n, head.size - n)
                    if (r < 0) break
                    n += r
                }
            } catch (_: SocketTimeoutException) {
            }
            val v = serverHelloVersion(head.copyOf(n)) ?: return@use false
            !sameVersion || v == version
        }
    }.getOrDefault(false)

    /** The whole ServerHello handshake message for a TLS 1.2 ClientHello, or null. */
    private fun serverHello(ip: String, port: Int): ByteArray? = runCatching {
        connect(ip, port).use { s ->
            s.getOutputStream().apply { write(clientHello(0x0303, ModernSuites)); flush() }
            val input = DataInputStream(s.getInputStream())
            val head = ByteArray(5).also { input.readFully(it) }
            if (head[0] != 0x16.toByte()) return@use null
            val len = ((head[3].toInt() and 0xFF) shl 8) or (head[4].toInt() and 0xFF)
            if (len !in 4..16_384) return@use null
            val rec = ByteArray(len).also { input.readFully(it) }
            if (rec[0] != 0x02.toByte()) return@use null
            val hl = ((rec[1].toInt() and 0xFF) shl 16) or ((rec[2].toInt() and 0xFF) shl 8) or (rec[3].toInt() and 0xFF)
            if (4 + hl > rec.size) return@use null
            rec.copyOfRange(4, 4 + hl)
        }
    }.getOrNull()

    /** Whether a ServerHello body (version, random, session id, suite, compression, extensions) carries extension [type]. */
    fun hasExtension(hello: ByteArray, type: Int): Boolean {
        var i = 2 + 32
        if (i >= hello.size) return false
        i += 1 + (hello[i].toInt() and 0xFF)
        i += 2 + 1
        if (i + 2 > hello.size) return false
        val end = minOf(hello.size, i + 2 + (((hello[i].toInt() and 0xFF) shl 8) or (hello[i + 1].toInt() and 0xFF)))
        i += 2
        while (i + 4 <= end) {
            val t = ((hello[i].toInt() and 0xFF) shl 8) or (hello[i + 1].toInt() and 0xFF)
            val l = ((hello[i + 2].toInt() and 0xFF) shl 8) or (hello[i + 3].toInt() and 0xFF)
            if (t == type) return true
            i += 4 + l
        }
        return false
    }

    fun tls(ip: String, port: Int): TlsSupport = TlsSupport(
        ssl3 = accepts(ip, port, 0x0300, CbcSuites),
        tls10 = accepts(ip, port, 0x0301, CbcSuites),
        tls11 = accepts(ip, port, 0x0302, CbcSuites),
        tripleDes = accepts(ip, port, 0x0303, TripleDesSuites, sameVersion = false),
        rc4 = accepts(ip, port, 0x0303, Rc4Suites, sameVersion = false),
        rsaExport = accepts(ip, port, 0x0301, RsaExportSuites, sameVersion = false),
        dheExport = accepts(ip, port, 0x0301, DheExportSuites, sameVersion = false),
        insecureReneg = serverHello(ip, port)?.let { !hasExtension(it, 0xFF01) } ?: false,
    )
}
