package com.allnetworktools.data.net

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * What an intruder would try first, stopped as soon as the answer is known: the EternalBlue check, factory passwords.
 * Nothing found is ever used: no payload, no command, no file read; a login that works is closed at once.
 */
object IntruderChecks {
    private const val TIMEOUT = 3000

    private fun connect(ip: String, port: Int) = com.allnetworktools.util.Deadline.track(Socket()).apply {
        connect(InetSocketAddress(InetAddress.getByName(ip), port), TIMEOUT)
        soTimeout = TIMEOUT
    }

    // ---- MS17-010 (EternalBlue) --------------------------------------------------------------------

    /** NT status codes, little-endian, of the PeekNamedPipe answer. */
    const val STATUS_INSUFF_SERVER_RESOURCES = 0xC0000205.toInt()

    /** An SMB1 header: [cmd], NT status codes and long names, then tree, process, user and multiplex ids. */
    fun smbHeader(cmd: Int, tid: Int = 0, uid: Int = 0, mid: Int = 0x0040): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(byteArrayOf(0xFF.toByte(), 0x53, 0x4D, 0x42, cmd.toByte(), 0, 0, 0, 0, 0x18))
        le16(b, 0x4001)
        b.write(ByteArray(12))
        le16(b, tid); le16(b, 0xFEFF); le16(b, uid); le16(b, mid)
        return b.toByteArray()
    }

    private fun le16(b: ByteArrayOutputStream, v: Int) { b.write(v and 0xFF); b.write(v shr 8 and 0xFF) }

    /** Wraps an SMB message in its NetBIOS session header. */
    fun netbios(smb: ByteArray) = byteArrayOf(0, (smb.size shr 16).toByte(), (smb.size shr 8).toByte(), smb.size.toByte()) + smb

    fun negotiate(): ByteArray = netbios(smbHeader(0x72) + byteArrayOf(0, 0x0C, 0, 0x02) + "NT LM 0.12".toByteArray(Charsets.US_ASCII) + byteArrayOf(0))

    /** An anonymous (null) session: no user, no password. */
    fun sessionSetup(): ByteArray {
        val words = byteArrayOf(
            0x0D, 0xFF.toByte(), 0, 0, 0, 0xDF.toByte(), 0xFF.toByte(), 0x02, 0, 0x01, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x40, 0, 0, 0,
        )
        val bytes = byteArrayOf(0) + ".".toByteArray() + byteArrayOf(0) + "Android\u0000AllRadioTools\u0000".toByteArray(Charsets.US_ASCII)
        return netbios(smbHeader(0x73) + words + byteArrayOf(bytes.size.toByte(), (bytes.size shr 8).toByte()) + bytes)
    }

    fun treeConnect(ip: String, uid: Int): ByteArray {
        val bytes = byteArrayOf(0) + "\\\\$ip\\IPC$".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + "?????".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        val words = byteArrayOf(0x04, 0xFF.toByte(), 0, 0, 0, 0, 0, 0x01, 0)
        return netbios(smbHeader(0x75, uid = uid) + words + byteArrayOf(bytes.size.toByte(), (bytes.size shr 8).toByte()) + bytes)
    }

    /** A PeekNamedPipe transaction on file id 0, which no pipe has: an unpatched server answers it differently. */
    fun peekNamedPipe(tid: Int, uid: Int): ByteArray {
        val words = byteArrayOf(
            0x10, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0x4A, 0, 0, 0, 0x4A, 0, 0x02, 0, 0x23, 0, 0, 0,
        )
        val bytes = "\\PIPE\\".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        return netbios(smbHeader(0x25, tid = tid, uid = uid) + words + byteArrayOf(bytes.size.toByte(), 0) + bytes)
    }

    private fun readSmb(input: DataInputStream): ByteArray? {
        val nb = ByteArray(4).also { input.readFully(it) }
        val len = ((nb[1].toInt() and 0xFF) shl 16) or ((nb[2].toInt() and 0xFF) shl 8) or (nb[3].toInt() and 0xFF)
        if (len !in 32..65_536) return null
        val smb = ByteArray(len).also { input.readFully(it) }
        if (smb[0] != 0xFF.toByte() || smb[1] != 0x53.toByte()) return null
        return smb
    }

    fun status(smb: ByteArray): Int = (smb[5].toInt() and 0xFF) or ((smb[6].toInt() and 0xFF) shl 8) or ((smb[7].toInt() and 0xFF) shl 16) or ((smb[8].toInt() and 0xFF) shl 24)
    private fun u16(smb: ByteArray, at: Int) = (smb[at].toInt() and 0xFF) or ((smb[at + 1].toInt() and 0xFF) shl 8)

    /** True when the server is missing MS17-010, false when patched, null when it could not be asked (no SMB 1, no null session). */
    fun ms17010(ip: String): Boolean? = runCatching {
        connect(ip, 445).use { s ->
            val input = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            out.write(negotiate()); out.flush()
            val neg = readSmb(input) ?: return@use null
            if (neg[4] != 0x72.toByte() || status(neg) != 0) return@use null
            out.write(sessionSetup()); out.flush()
            val ses = readSmb(input) ?: return@use null
            if (status(ses) != 0) return@use null
            val uid = u16(ses, 28)
            out.write(treeConnect(ip, uid)); out.flush()
            val tree = readSmb(input) ?: return@use null
            if (status(tree) != 0) return@use null
            val tid = u16(tree, 24)
            out.write(peekNamedPipe(tid, uid)); out.flush()
            val peek = readSmb(input) ?: return@use null
            status(peek) == STATUS_INSUFF_SERVER_RESOURCES
        }
    }.getOrNull()

    // ---- factory passwords -----------------------------------------------------------------------

    /** The three pairs tried, the most common factory ones: few enough not to lock a device out. */
    val Pairs = listOf("admin" to "admin", "root" to "root", "admin" to "")

    /** The pair a web page protected by HTTP Basic accepts, or null. */
    fun httpBasic(ip: String, port: Int, tls: Boolean): Pair<String, String>? = Pairs.firstOrNull { (u, p) ->
        runCatching {
            val url = java.net.URL(if (tls) "https://$ip:$port/" else "http://$ip:$port/")
            val c = url.openConnection() as java.net.HttpURLConnection
            if (c is javax.net.ssl.HttpsURLConnection) {
                c.sslSocketFactory = ServiceProbes.trustAllFactory
                c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            }
            c.connectTimeout = TIMEOUT; c.readTimeout = TIMEOUT; c.instanceFollowRedirects = false
            c.setRequestProperty("Authorization", "Basic " + Base64.encodeToString("$u:$p".toByteArray(), Base64.NO_WRAP))
            c.setRequestProperty("User-Agent", "AllRadioTools")
            try { com.allnetworktools.util.Deadline.connect(c).responseCode in 200..399 } finally { c.disconnect() }
        }.getOrDefault(false)
    }

    /** The pair an FTP server accepts, or null; the session is closed right after. */
    fun ftp(ip: String, port: Int): Pair<String, String>? = Pairs.firstOrNull { (u, p) ->
        runCatching {
            connect(ip, port).use { s ->
                val input = s.getInputStream()
                fun reply(): String {
                    val sb = StringBuilder()
                    val buf = ByteArray(2048)
                    repeat(10) {
                        val n = try { input.read(buf) } catch (_: SocketTimeoutException) { -1 }
                        if (n <= 0) return sb.toString()
                        sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                        if (Regex("(?m)^\\d{3} ").containsMatchIn(sb)) return sb.toString()
                    }
                    return sb.toString()
                }
                if (!reply().startsWith("220")) return@use false
                s.getOutputStream().write("USER $u\r\n".toByteArray())
                var r = reply()
                if (r.startsWith("331")) {
                    s.getOutputStream().write("PASS $p\r\n".toByteArray())
                    r = reply()
                }
                val ok = r.startsWith("230")
                runCatching { s.getOutputStream().write("QUIT\r\n".toByteArray()) }
                ok
            }
        }.getOrDefault(false)
    }

    /** Telnet: refuses every option, waits for the login prompt, tries one pair and looks for a shell prompt. */
    fun telnet(ip: String, port: Int): Pair<String, String>? = Pairs.firstOrNull { (u, p) ->
        runCatching {
            connect(ip, port).use { s ->
                val out = s.getOutputStream()
                val input = s.getInputStream()
                fun readFor(ms: Long): String {
                    val text = StringBuilder()
                    val end = System.currentTimeMillis() + ms
                    val buf = ByteArray(1024)
                    while (System.currentTimeMillis() < end) {
                        s.soTimeout = (end - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                        val n = try { input.read(buf) } catch (_: SocketTimeoutException) { break }
                        if (n < 0) break
                        var i = 0
                        while (i < n) {
                            val b = buf[i].toInt() and 0xFF
                            if (b == 255 && i + 2 < n) {
                                val cmd = buf[i + 1].toInt() and 0xFF
                                val opt = buf[i + 2]
                                // DO → WONT, WILL → DONT: no option is ever agreed.
                                if (cmd == 253) out.write(byteArrayOf(255.toByte(), 252.toByte(), opt))
                                if (cmd == 251) out.write(byteArrayOf(255.toByte(), 254.toByte(), opt))
                                i += 3
                            } else {
                                text.append(b.toChar()); i++
                            }
                        }
                        val t = text.toString().lowercase()
                        if (t.trimEnd().endsWith(":") || t.trimEnd().endsWith("#") || t.trimEnd().endsWith("$") || t.trimEnd().endsWith(">")) break
                    }
                    return text.toString()
                }
                val banner = readFor(4000).lowercase()
                if ("login" !in banner && "user" !in banner) return@use false
                out.write("$u\r\n".toByteArray())
                val ask = readFor(3000).lowercase()
                if ("password" in ask) out.write("$p\r\n".toByteArray())
                val after = readFor(4000).lowercase()
                val refused = listOf("incorrect", "fail", "denied", "invalid", "login:", "bad ", "wrong").any { it in after }
                val shell = after.trimEnd().let { it.endsWith("#") || it.endsWith("$") || it.endsWith(">") || it.endsWith("~") }
                runCatching { out.write("exit\r\n".toByteArray()) }
                !refused && shell
            }
        }.getOrDefault(false)
    }

    /** The pairs tried on SSH: Raspberry Pi OS's old default replaces the empty password, which SSH servers refuse. */
    val SshPairs = listOf("root" to "root", "admin" to "admin", "pi" to "raspberry")

    /** The pair an SSH server accepts, or null; the session is closed as soon as it opens, nothing is run. */
    fun ssh(ip: String, port: Int): Pair<String, String>? = SshPairs.firstOrNull { (u, p) ->
        runCatching {
            val session = com.jcraft.jsch.JSch().getSession(u, ip, port)
            session.setPassword(p.toByteArray())
            session.setConfig("StrictHostKeyChecking", "no")
            session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
            // Old routers and cameras only offer what JSch turns off by default: allowed here, as only a login is tried.
            fun more(key: String, extra: String) = session.setConfig(key, com.jcraft.jsch.JSch.getConfig(key) + "," + extra)
            more("server_host_key", "ssh-rsa,ssh-dss")
            more("kex", "diffie-hellman-group14-sha1,diffie-hellman-group-exchange-sha1,diffie-hellman-group1-sha1")
            more("cipher.s2c", "aes128-cbc,aes256-cbc,3des-cbc")
            more("cipher.c2s", "aes128-cbc,aes256-cbc,3des-cbc")
            more("mac.s2c", "hmac-sha1,hmac-md5")
            more("mac.c2s", "hmac-sha1,hmac-md5")
            session.userInfo = object : com.jcraft.jsch.UserInfo, com.jcraft.jsch.UIKeyboardInteractive {
                override fun getPassphrase(): String? = null
                override fun getPassword(): String = p
                override fun promptPassword(message: String?) = true
                override fun promptPassphrase(message: String?) = false
                override fun promptYesNo(message: String?) = true
                override fun showMessage(message: String?) = Unit
                override fun promptKeyboardInteractive(destination: String?, name: String?, instruction: String?, prompt: Array<out String>?, echo: BooleanArray?): Array<String> =
                    Array(prompt?.size ?: 0) { p }
            }
            try {
                session.connect(6000)
                session.isConnected
            } finally {
                session.disconnect()
            }
        }.getOrDefault(false)
    }
}
