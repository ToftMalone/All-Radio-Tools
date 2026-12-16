package com.allnetworktools.data.net

import android.annotation.SuppressLint
import com.allnetworktools.R
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.SecCheck
import com.allnetworktools.util.Deadline
import com.allnetworktools.util.S
import com.allnetworktools.util.readAtMost
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * What one open port turned out to be: the [service], the software recognised behind it, the risks seen, and what it
 * says about the device ([title]: a web page title, an authentication realm or a certificate's organisation; [system]).
 */
data class ServiceResult(
    val port: Int,
    val service: String,
    val banner: String? = null,
    val products: List<Product> = emptyList(),
    val findings: List<SecCheck> = emptyList(),
    val title: String? = null,
    val system: String? = null,
    /** What the SSH server offers before any login, and what a TLS service accepts: read to confirm or rule out flaws. */
    val ssh: SshAlgos? = null,
    val tls: TlsSupport? = null,
)

/** A device's UPnP description: who made it and what it is. */
data class UpnpInfo(val friendlyName: String?, val manufacturer: String?, val modelName: String?, val modelNumber: String?)

/**
 * Talks to each open port just enough to learn what runs there: the welcome line, a web page's headers, a protocol
 * handshake. Where a service is dangerous without a password (FTP, Redis, MQTT, Memcached, SNMP), it tries the
 * anonymous login a stranger would, reads its answer and leaves. Nothing is ever written or changed.
 */
object ServiceProbes {
    private const val CONNECT_MS = 1500
    private const val READ_MS = 1500
    /** The most one probe may take, however slowly the device answers: its connections are closed then. */
    const val PROBE_MS = 20_000L

    val TlsPorts = setOf(443, 4443, 5001, 8443, 9443, 10443)
    private val HttpPorts = Net.HttpPorts + setOf(1400, 1880, 2869, 5357, 7547, 8001, 8123, 49152, 49153, 49154, 49155, 49156, 49157) - TlsPorts

    suspend fun probe(ip: String, port: Int): ServiceResult = runInterruptible(Dispatchers.IO) { probeNow(ip, port) }

    /** [probe] on this thread, within [PROBE_MS]. */
    fun probeNow(ip: String, port: Int, ms: Long = PROBE_MS): ServiceResult = Deadline.run(ms) {
        runCatching { probeBlocking(ip, port) }.getOrElse { ServiceResult(port, Services.name(port)) }
    }

    private fun probeBlocking(ip: String, port: Int): ServiceResult = when (port) {
        21 -> ftp(ip, port)
        22 -> ssh(ip, port)
        23 -> ServiceResult(
            port, "telnet",
            findings = listOfNotNull(
                IntruderChecks.telnet(ip, port)?.let { defaultLogin("Telnet", it) },
                SecCheck(CheckLevel.Bad, S(R.string.da_telnet_title), S(R.string.telnet_credentials_sent_in_clear), S(R.string.da_telnet_fix)),
            ),
        )
        25, 587 -> passive(ip, port).let { b -> ServiceResult(port, Services.name(port), b, listOfNotNull(Fingerprint.smtp(b))) }
        445 -> smb(ip, port)
        554 -> rtsp(ip, port)
        1883 -> mqtt(ip, port)
        2375 -> docker(ip, port)
        3306 -> mysql(ip, port)
        3389 -> ServiceResult(port, Services.name(port), findings = listOf(SecCheck(CheckLevel.Warn, S(R.string.da_rdp_title), S(R.string.remote_desktop_exposed), S(R.string.da_rdp_fix))))
        5555 -> ServiceResult(port, "adb", findings = listOf(SecCheck(CheckLevel.Bad, S(R.string.da_adb_title), S(R.string.adb_debugging_open_takeover_possible), S(R.string.da_adb_fix))))
        5900, 5901, 5902 -> vnc(ip, port)
        6379 -> redis(ip, port)
        9100 -> ServiceResult(port, Services.name(port), findings = listOf(SecCheck(CheckLevel.Info, S(R.string.da_print_title), S(R.string.da_print_detail), S(R.string.da_print_fix))))
        11211 -> memcached(ip, port)
        27017 -> ServiceResult(port, Services.name(port), findings = listOf(SecCheck(CheckLevel.Warn, S(R.string.da_db_title), S(R.string.database_reachable_without_authentication), S(R.string.da_db_fix))))
        in TlsPorts -> http(ip, port, tls = true)?.let { withTls(ip, it) } ?: ServiceResult(port, Services.name(port))
        in HttpPorts -> http(ip, port, tls = false) ?: ServiceResult(port, Services.name(port))
        else -> generic(ip, port)
    }

    // ---- sockets ---------------------------------------------------------------------------------

    private fun connect(ip: String, port: Int): Socket = Deadline.track(Socket()).apply {
        connect(InetSocketAddress(InetAddress.getByName(ip), port), CONNECT_MS)
        soTimeout = READ_MS
    }

    /** Whatever arrives within the read timeout, up to [max] bytes. */
    private fun Socket.readSome(max: Int = 4096): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        try {
            while (out.size() < max && System.currentTimeMillis() < Deadline.at()) {
                val n = getInputStream().read(buf, 0, minOf(buf.size, max - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
                if (getInputStream().available() == 0) break
            }
        } catch (_: SocketTimeoutException) {
        }
        return out.toByteArray()
    }

    private fun Socket.send(text: String) = getOutputStream().apply { write(text.toByteArray(Charsets.ISO_8859_1)); flush() }

    private fun ascii(b: ByteArray) = String(b, Charsets.ISO_8859_1)

    private fun firstLine(b: ByteArray): String? = ascii(b).lineSequence().firstOrNull()?.trim()?.filter { it.code in 32..126 }?.take(120)?.ifEmpty { null }

    /** A welcome line, for services that speak first. */
    private fun passive(ip: String, port: Int): String? = connect(ip, port).use { firstLine(it.readSome(1024)) }

    /** An FTP / SMTP reply, which may span several "220-" lines before the last "220 " one. */
    private fun Socket.reply(): String {
        val sb = StringBuilder()
        repeat(20) {
            val chunk = ascii(readSome(4096))
            if (chunk.isEmpty()) return sb.toString()
            sb.append(chunk)
            val last = sb.lines().lastOrNull { it.isNotBlank() } ?: ""
            if (Regex("^\\d{3} ").containsMatchIn(last)) return sb.toString()
        }
        return sb.toString()
    }

    // ---- protocols -------------------------------------------------------------------------------

    private fun generic(ip: String, port: Int): ServiceResult {
        val b = runCatching { passive(ip, port) }.getOrNull()
        return when {
            b == null -> http(ip, port, tls = false) ?: ServiceResult(port, Services.name(port))
            b.startsWith("SSH-") -> ssh(ip, port, b)
            b.startsWith("220") -> ServiceResult(port, Services.name(port), b, listOfNotNull(Fingerprint.ftp(b) ?: Fingerprint.smtp(b)))
            else -> ServiceResult(port, Services.name(port), b)
        }
    }

    private fun ssh(ip: String, port: Int, known: String? = null): ServiceResult {
        val hs = Handshakes.ssh(ip, port)
        val b = hs?.first ?: known ?: passive(ip, port)
        val algos = hs?.second
        val findings = buildList {
            if (b != null && (b.startsWith("SSH-1.") && !b.startsWith("SSH-1.99"))) {
                add(SecCheck(CheckLevel.Bad, S(R.string.da_ssh1_title), S(R.string.da_ssh1_detail), S(R.string.da_ssh1_fix)))
            }
            if (b != null && b.startsWith("SSH-")) IntruderChecks.ssh(ip, port)?.let { add(0, defaultLogin("SSH", it)) }
            if (algos != null) {
                if (algos.terrapin) add(SecCheck(CheckLevel.Warn, S(R.string.da_terrapin_title), S(R.string.da_terrapin_detail), S(R.string.da_terrapin_fix)))
                val weak = (algos.weak + algos.cbc).distinct()
                if (weak.isNotEmpty()) add(SecCheck(CheckLevel.Warn, S(R.string.da_ssh_weak_title), S(R.string.da_ssh_weak_detail, weak.joinToString(", ")), S(R.string.da_ssh_weak_fix)))
            }
        }
        return ServiceResult(port, "ssh", b, listOfNotNull(Fingerprint.ssh(b)), findings, system = Fingerprint.sshSystem(b), ssh = algos)
    }

    /** An expired certificate, a short RSA key, or a SHA-1 / MD5 signature. */
    fun certChecks(c: X509Certificate?, now: Long = System.currentTimeMillis()): List<SecCheck> {
        if (c == null) return emptyList()
        return buildList {
            if (c.notAfter.time < now) {
                add(SecCheck(CheckLevel.Warn, S(R.string.da_cert_expired_title), S(R.string.da_cert_expired_detail, java.text.DateFormat.getDateInstance().format(c.notAfter)), S(R.string.da_cert_fix)))
            }
            val rsa = (c.publicKey as? java.security.interfaces.RSAPublicKey)?.modulus?.bitLength()
            if (rsa != null && rsa < 2048) add(SecCheck(CheckLevel.Warn, S(R.string.da_cert_key_title), S(R.string.da_cert_key_detail, rsa), S(R.string.da_cert_fix)))
            val alg = c.sigAlgName.orEmpty().uppercase()
            if ("MD5" in alg || "SHA1" in alg || "SHA-1" in alg) add(SecCheck(CheckLevel.Warn, S(R.string.da_cert_sig_title), S(R.string.da_cert_sig_detail, c.sigAlgName), S(R.string.da_cert_fix)))
        }
    }

    /** A factory password that worked: the session was closed right away. */
    private fun defaultLogin(service: String, pair: Pair<String, String>) =
        SecCheck(CheckLevel.Bad, S(R.string.da_default_login_title), S(R.string.da_default_login_detail, service, pair.first, pair.second.ifEmpty { "—" }), S(R.string.da_default_login_fix))

    /** The TLS versions and ciphers of a service that answered over HTTPS, each with its own ClientHello. */
    private fun withTls(ip: String, r: ServiceResult): ServiceResult {
        val t = Handshakes.tls(ip, r.port)
        val findings = buildList {
            if (t.ssl3) add(SecCheck(CheckLevel.Bad, S(R.string.da_sslv3_title), S(R.string.da_sslv3_detail), S(R.string.da_sslv3_fix)))
            if (t.rc4) add(SecCheck(CheckLevel.Bad, S(R.string.da_rc4_title), S(R.string.da_rc4_detail), S(R.string.da_rc4_fix)))
            if (t.tripleDes) add(SecCheck(CheckLevel.Warn, S(R.string.da_3des_title), S(R.string.da_3des_detail), S(R.string.da_3des_fix)))
            if (t.rsaExport || t.dheExport) add(SecCheck(CheckLevel.Bad, S(R.string.da_export_title), S(R.string.da_export_detail), S(R.string.da_export_fix)))
            if (t.insecureReneg) add(SecCheck(CheckLevel.Warn, S(R.string.da_reneg_title), S(R.string.da_reneg_detail), S(R.string.da_reneg_fix)))
            if (t.old.isNotEmpty()) add(SecCheck(CheckLevel.Warn, S(R.string.da_oldtls_title), S(R.string.da_oldtls_detail, t.old.joinToString(", ")), S(R.string.da_oldtls_fix)))
        }
        return r.copy(tls = t, findings = r.findings + findings)
    }

    private fun ftp(ip: String, port: Int): ServiceResult = connect(ip, port).use { s ->
        val welcome = s.reply()
        val first = welcome.lineSequence().firstOrNull()?.trim()
        val product = Fingerprint.ftp(welcome)
        val findings = mutableListOf(SecCheck(CheckLevel.Warn, S(R.string.da_ftp_title), S(R.string.ftp_credentials_sent_in_clear), S(R.string.da_ftp_fix)))
        if (welcome.startsWith("220")) {
            s.send("USER anonymous\r\n")
            var r = s.reply()
            if (r.startsWith("331")) {
                s.send("PASS anonymous@example.com\r\n")
                r = s.reply()
            }
            if (r.startsWith("230")) findings.add(0, SecCheck(CheckLevel.Bad, S(R.string.da_ftp_anon_title), S(R.string.da_ftp_anon_detail), S(R.string.da_ftp_anon_fix)))
            runCatching { s.send("QUIT\r\n") }
            if (!r.startsWith("230")) IntruderChecks.ftp(ip, port)?.let { findings.add(0, defaultLogin("FTP", it)) }
        }
        ServiceResult(port, "ftp", first, listOfNotNull(product), findings)
    }

    // ---- web ---------------------------------------------------------------------------------------

    /** Only to read a device's own web page: its certificate is never trusted for anything, nor anything sent to it. */
    internal val trustAllFactory: SSLSocketFactory get() = trustAll

    private val trustAll: SSLSocketFactory by lazy {
        val tm = @SuppressLint("CustomX509TrustManager") object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }.socketFactory
    }

    /** GET / and read the headers and the page title; null when the port does not speak HTTP. */
    fun http(ip: String, port: Int, tls: Boolean): ServiceResult? {
        val raw = connect(ip, port)
        var certOrg: String? = null
        var cert: X509Certificate? = null
        val text = try {
            val s = if (tls) (trustAll.createSocket(raw, ip, port, true) as SSLSocket).also { ss ->
                ss.soTimeout = READ_MS
                ss.startHandshake()
                cert = ss.session.peerCertificates.firstOrNull() as? X509Certificate
                cert?.subjectX500Principal?.name?.let { dn ->
                    certOrg = Regex("""(?:^|,)O=([^,]+)""").find(dn)?.groupValues?.get(1) ?: Regex("""(?:^|,)CN=([^,]+)""").find(dn)?.groupValues?.get(1)
                }
            } else raw
            s.use {
                it.send("GET / HTTP/1.1\r\nHost: $ip\r\nUser-Agent: AllRadioTools\r\nAccept: */*\r\nConnection: close\r\n\r\n")
                ascii(it.getInputStream().readUntilQuiet(48_000))
            }
        } finally {
            runCatching { raw.close() }
        }
        if (!text.startsWith("HTTP/")) return null
        val head = text.substringBefore("\r\n\r\n")
        fun h(name: String) = head.lineSequence().firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()?.ifEmpty { null }
        val server = h("Server")
        val powered = h("X-Powered-By")
        val realm = h("WWW-Authenticate")?.let { Regex("""realm="([^"]+)"""").find(it)?.groupValues?.get(1) }
        val title = Regex("""<title[^>]*>\s*([^<]{1,120}?)\s*</title>""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.let(::unescape)
        val products = (Fingerprint.web(server) + Fingerprint.web(powered)).distinctBy { it.label }
        val status = head.lineSequence().first().substringAfter(' ').take(40)
        val basic = status.startsWith("401") && h("WWW-Authenticate")?.startsWith("Basic", ignoreCase = true) == true
        val login = if (basic) IntruderChecks.httpBasic(ip, port, tls) else null
        val banner = listOfNotNull(server, powered, "HTTP $status").joinToString(" · ")
        return ServiceResult(
            port, if (tls) "https" else "http", banner, products,
            findings = listOfNotNull(login?.let { defaultLogin(if (tls) "HTTPS" else "HTTP", it) }) + IotPanels.check(ip, port, tls, status, text) + certChecks(cert),
            title = realm ?: title?.takeIf { it.isNotBlank() } ?: certOrg,
        )
    }

    /** Reads until the peer closes, [max] bytes, nothing more comes for a moment, or the probe's time is up. */
    private fun java.io.InputStream.readUntilQuiet(max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        try {
            while (out.size() < max && System.currentTimeMillis() < Deadline.at()) {
                val n = read(buf, 0, minOf(buf.size, max - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
            }
        } catch (_: SocketTimeoutException) {
        } catch (_: java.io.IOException) {
        }
        return out.toByteArray()
    }

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").trim()

    /** Stream paths of the common camera makers, tried without a password: only the answer's status is read, never the video. */
    val RtspPaths = listOf(
        "/", "/live", "/stream1", "/h264", "/live/ch00_0", "/11", "/Streaming/Channels/101",
        "/cam/realmonitor?channel=1&subtype=0", "/onvif1", "/videoMain", "/live.sdp", "/av0_0",
    )

    private fun rtspStatus(ip: String, port: Int, path: String): Int? = runCatching {
        connect(ip, port).use { s ->
            s.send("DESCRIBE rtsp://$ip:$port$path RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\nUser-Agent: AllRadioTools\r\n\r\n")
            ascii(s.readSome(2048)).lineSequence().firstOrNull()?.let { Regex("RTSP/1\\.0 (\\d{3})").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        }
    }.getOrNull()

    private fun rtsp(ip: String, port: Int): ServiceResult {
        val server = runCatching {
            connect(ip, port).use { s ->
                s.send("OPTIONS rtsp://$ip:$port/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AllRadioTools\r\n\r\n")
                ascii(s.readSome()).lineSequence().firstOrNull { it.startsWith("Server:", true) }?.substringAfter(':')?.trim()
            }
        }.getOrNull()
        // The first path that answers anything but "not found" tells whether a password is asked.
        var open: String? = null
        for (path in RtspPaths) {
            val code = rtspStatus(ip, port, path) ?: break
            if (code == 200) { open = path; break }
            if (code == 401 || code == 403) break
        }
        val finding = if (open != null) SecCheck(CheckLevel.Bad, S(R.string.da_rtsp_open_title), S(R.string.da_rtsp_open_detail, "rtsp://$ip:$port$open"), S(R.string.da_rtsp_open_fix))
        else SecCheck(CheckLevel.Info, S(R.string.da_rtsp_title), S(R.string.da_rtsp_detail), S(R.string.da_rtsp_fix))
        return ServiceResult(port, "rtsp", server, findings = listOf(finding), title = server)
    }

    private fun docker(ip: String, port: Int): ServiceResult {
        val body = runCatching {
            connect(ip, port).use { s ->
                s.send("GET /version HTTP/1.0\r\nHost: $ip\r\n\r\n")
                ascii(s.getInputStream().readUntilQuiet(16_000))
            }
        }.getOrNull().orEmpty()
        val version = Regex(""""Version"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
        return if (version != null) {
            ServiceResult(port, "docker", "Docker $version", listOf(Product("Docker", version)), listOf(SecCheck(CheckLevel.Bad, S(R.string.da_docker_title), S(R.string.da_docker_detail), S(R.string.da_docker_fix))))
        } else {
            ServiceResult(port, Services.name(port))
        }
    }

    // ---- file sharing, remote screens ----------------------------------------------------------------

    /** An SMB1 "negotiate" offering only NT LM 0.12: a server that accepts it still speaks SMB 1. */
    val Smb1Negotiate: ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x2F,
        0xFF.toByte(), 0x53, 0x4D, 0x42, 0x72, 0x00, 0x00, 0x00, 0x00, 0x18, 0x53, 0xC8.toByte(),
        // PID high, signature, reserved, TID: 14 bytes.
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00, 0x00, 0x00,
        0x00, 0x0C, 0x00, 0x02,
    ) + "NT LM 0.12".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    /** Whether a reply to [Smb1Negotiate] accepted the dialect. */
    fun acceptsSmb1(r: ByteArray): Boolean {
        if (r.size < 4 + 32 + 3) return false
        val smb = r.copyOfRange(4, r.size)
        if (smb[0] != 0xFF.toByte() || smb[1] != 0x53.toByte() || smb[2] != 0x4D.toByte() || smb[3] != 0x42.toByte()) return false
        if (smb[4] != 0x72.toByte()) return false
        if (smb[5].toInt() != 0 || smb[6].toInt() != 0 || smb[7].toInt() != 0 || smb[8].toInt() != 0) return false
        val wordCount = smb[32].toInt() and 0xFF
        if (wordCount == 0) return false
        val dialect = (smb[33].toInt() and 0xFF) or ((smb[34].toInt() and 0xFF) shl 8)
        return dialect != 0xFFFF
    }

    private fun smb(ip: String, port: Int): ServiceResult {
        val v1 = runCatching { connect(ip, port).use { s -> s.getOutputStream().write(Smb1Negotiate); acceptsSmb1(s.readSome(1024)) } }.getOrDefault(false)
        val findings = buildList {
            add(SecCheck(CheckLevel.Info, S(R.string.da_smb_title), S(R.string.file_sharing_exposed_on_the_network), S(R.string.da_smb_fix)))
            if (v1) add(0, SecCheck(CheckLevel.Bad, S(R.string.da_smb1_title), S(R.string.da_smb1_detail), S(R.string.da_smb1_fix)))
            if (v1 && IntruderChecks.ms17010(ip) == true) add(0, SecCheck(CheckLevel.Bad, S(R.string.da_eternalblue_title), S(R.string.da_eternalblue_detail), S(R.string.da_eternalblue_fix)))
        }
        return ServiceResult(port, "smb", if (v1) "SMB 1, 2, 3" else "SMB 2/3", findings = findings)
    }

    /** The RFB handshake up to the list of security types: type 1 means no password at all. */
    private fun vnc(ip: String, port: Int): ServiceResult = connect(ip, port).use { s ->
        val hello = ascii(s.readSome(12))
        if (!hello.startsWith("RFB ")) return@use ServiceResult(port, "vnc", firstLine(hello.toByteArray(Charsets.ISO_8859_1)))
        val minor = hello.drop(8).take(3).toIntOrNull() ?: 3
        val reply = if (minor >= 8) "RFB 003.008\n" else if (minor >= 7) "RFB 003.007\n" else "RFB 003.003\n"
        s.send(reply)
        val r = s.readSome(64)
        val types: List<Int> = when {
            r.isEmpty() -> emptyList()
            minor < 7 -> if (r.size >= 4) listOf(((r[0].toInt() and 0xFF) shl 24) or ((r[1].toInt() and 0xFF) shl 16) or ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)) else emptyList()
            else -> (r[0].toInt() and 0xFF).let { n -> (1..n).mapNotNull { r.getOrNull(it)?.toInt()?.and(0xFF) } }
        }
        val findings = if (1 in types) listOf(SecCheck(CheckLevel.Bad, S(R.string.da_vnc_open_title), S(R.string.da_vnc_open_detail), S(R.string.da_vnc_open_fix)))
        else listOf(SecCheck(CheckLevel.Warn, S(R.string.da_vnc_title), S(R.string.vnc_exposed_check_the_password), S(R.string.da_vnc_fix)))
        ServiceResult(port, "vnc", hello.trim(), findings = findings)
    }

    // ---- databases and brokers ------------------------------------------------------------------------

    private fun redis(ip: String, port: Int): ServiceResult = connect(ip, port).use { s ->
        s.send("PING\r\n")
        val pong = ascii(s.readSome(256)).trim()
        if (!pong.startsWith("+PONG")) {
            return@use ServiceResult(port, "redis", pong.take(80).ifEmpty { null }, findings = listOf(SecCheck(CheckLevel.Info, S(R.string.da_redis_auth_title), S(R.string.da_redis_auth_detail))))
        }
        s.send("INFO server\r\n")
        val info = ascii(s.getInputStream().readAtMostQuiet(8192))
        val version = Regex("""redis_version:([0-9.]+)""").find(info)?.groupValues?.get(1)
        runCatching { s.send("QUIT\r\n") }
        ServiceResult(port, "redis", version?.let { "Redis $it" }, listOfNotNull(Fingerprint.redis(version)), listOf(SecCheck(CheckLevel.Bad, S(R.string.da_redis_open_title), S(R.string.da_redis_open_detail), S(R.string.da_redis_open_fix))))
    }

    private fun java.io.InputStream.readAtMostQuiet(max: Int): ByteArray = try { readAtMost(max) } catch (_: SocketTimeoutException) { ByteArray(0) }

    private fun memcached(ip: String, port: Int): ServiceResult = connect(ip, port).use { s ->
        s.send("stats\r\n")
        val stats = ascii(s.readSome(8192))
        val version = Regex("""STAT version ([0-9.]+)""").find(stats)?.groupValues?.get(1)
        runCatching { s.send("quit\r\n") }
        if (version == null) return@use ServiceResult(port, "memcached")
        ServiceResult(port, "memcached", "Memcached $version", listOfNotNull(Fingerprint.memcached(version)), listOf(SecCheck(CheckLevel.Bad, S(R.string.da_memcached_title), S(R.string.da_memcached_detail), S(R.string.da_memcached_fix))))
    }

    /** An MQTT 3.1.1 CONNECT with no user name nor password, from the client "art-audit". */
    val MqttConnect: ByteArray = byteArrayOf(0x10, 21, 0x00, 0x04, 'M'.code.toByte(), 'Q'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 0x04, 0x02, 0x00, 0x3C, 0x00, 0x09) +
        "art-audit".toByteArray(Charsets.US_ASCII)

    private fun mqtt(ip: String, port: Int): ServiceResult = connect(ip, port).use { s ->
        s.getOutputStream().write(MqttConnect)
        val r = s.readSome(16)
        val accepted = r.size >= 4 && r[0] == 0x20.toByte() && r[3].toInt() == 0
        if (accepted) runCatching { s.getOutputStream().write(byteArrayOf(0xE0.toByte(), 0x00)) }
        val findings = if (accepted) listOf(SecCheck(CheckLevel.Bad, S(R.string.da_mqtt_open_title), S(R.string.da_mqtt_open_detail), S(R.string.da_mqtt_open_fix)))
        else listOf(SecCheck(CheckLevel.Good, S(R.string.da_mqtt_auth_title), S(R.string.da_mqtt_auth_detail)))
        ServiceResult(port, "mqtt", findings = findings)
    }

    /** The server's greeting: MySQL and MariaDB name their version before any login. */
    private fun mysql(ip: String, port: Int): ServiceResult = connect(ip, port).use { s ->
        val r = s.readSome(512)
        val version = if (r.size > 6 && r[4].toInt() == 0x0A) ascii(r.copyOfRange(5, r.size)).substringBefore('\u0000') else null
        ServiceResult(port, "mysql", version, listOfNotNull(Fingerprint.mysql(version)), listOf(SecCheck(CheckLevel.Warn, S(R.string.da_db_title), S(R.string.da_mysql_detail), S(R.string.da_db_fix))))
    }

    // ---- UDP ---------------------------------------------------------------------------------------

    private fun udp(ip: String, port: Int, query: ByteArray, timeoutMs: Int = 1200): ByteArray? = runCatching {
        Deadline.track(DatagramSocket()).use { s ->
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(ip)
            repeat(2) {
                s.send(DatagramPacket(query, query.size, addr, port))
                val buf = ByteArray(2048)
                val p = DatagramPacket(buf, buf.size)
                try {
                    s.receive(p)
                    return@runCatching buf.copyOf(p.length)
                } catch (_: SocketTimeoutException) {
                }
            }
            null
        }
    }.getOrNull()

    /** SNMP v1 GetRequest for sysDescr.0 with [community]. */
    fun snmpGet(community: String): ByteArray {
        val c = community.toByteArray(Charsets.US_ASCII)
        val pdu = byteArrayOf(
            0xA0.toByte(), 0x1C, 0x02, 0x04, 0x41, 0x52, 0x54, 0x01, 0x02, 0x01, 0x00, 0x02, 0x01, 0x00,
            0x30, 0x0E, 0x30, 0x0C, 0x06, 0x08, 0x2B, 0x06, 0x01, 0x02, 0x01, 0x01, 0x01, 0x00, 0x05, 0x00,
        )
        val body = byteArrayOf(0x02, 0x01, 0x00, 0x04, c.size.toByte()) + c + pdu
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    val SnmpGetSysDescr: ByteArray = snmpGet("public")

    /** The sysDescr in an SNMP answer, "" when the device answered without one; null when it is not an answer. */
    fun snmpSysDescr(r: ByteArray): String? {
        if (r.isEmpty() || r[0] != 0x30.toByte() || r.none { it == 0xA2.toByte() }) return null
        val oid = byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x02, 0x01, 0x01, 0x01, 0x00)
        val at = (0..r.size - oid.size).firstOrNull { i -> oid.indices.all { r[i + it] == oid[it] } } ?: return ""
        var i = at + oid.size
        if (i >= r.size || r[i] != 0x04.toByte()) return ""
        i++
        var len = r.getOrNull(i)?.toInt()?.and(0xFF) ?: return ""
        i++
        if (len and 0x80 != 0) {
            // Long form: a sysDescr never needs more than 2 length bytes; more could make the length negative.
            val n = len and 0x7F
            if (n !in 1..2) return ""
            len = 0
            repeat(n) { len = (len shl 8) or (r.getOrNull(i)?.toInt()?.and(0xFF) ?: return ""); i++ }
        }
        if (len < 0 || len > r.size - i) return ""
        return String(r, i, len, Charsets.UTF_8).filter { it.code >= 32 || it == ' ' }.trim()
    }

    /** Whether the device answers SNMP to the community "public", and its description if so. */
    fun snmp(ip: String): ServiceResult? = runCatching { Deadline.run(PROBE_MS) { snmpBlocking(ip) } }.getOrNull()

    private fun snmpBlocking(ip: String): ServiceResult? {
        val pub = udp(ip, 161, SnmpGetSysDescr)?.let(::snmpSysDescr)
        // "private" is the community usually allowed to change settings; only read with it, never written.
        val priv = udp(ip, 161, snmpGet("private"))?.let(::snmpSysDescr)
        if (pub == null && priv == null) return null
        val descr = pub ?: priv.orEmpty()
        return ServiceResult(
            161, "snmp", descr.ifEmpty { null },
            findings = listOfNotNull(
                if (priv != null) SecCheck(CheckLevel.Bad, S(R.string.da_snmp_private_title), S(R.string.da_snmp_private_detail), S(R.string.da_snmp_fix)) else null,
                if (pub != null) SecCheck(CheckLevel.Bad, S(R.string.da_snmp_title), S(R.string.da_snmp_detail), S(R.string.da_snmp_fix)) else null,
            ),
            system = descr.take(120).ifEmpty { null },
        )
    }

    /** A DNS TXT query for "version.bind" in the CHAOS class: most servers answer with their name and version. */
    val VersionBind: ByteArray = byteArrayOf(0x41, 0x52, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 7) +
        "version".toByteArray(Charsets.US_ASCII) + byteArrayOf(4) + "bind".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0x00, 0x10, 0x00, 0x03)

    /** The text of the first TXT answer, or null. */
    fun txtAnswer(r: ByteArray): String? {
        if (r.size < 12) return null
        val answers = ((r[6].toInt() and 0xFF) shl 8) or (r[7].toInt() and 0xFF)
        if (answers == 0) return null
        var i = 12
        fun skipName() {
            while (i < r.size) {
                val l = r[i].toInt() and 0xFF
                if (l == 0) { i++; return }
                if (l and 0xC0 == 0xC0) { i += 2; return }
                i += 1 + l
            }
        }
        skipName(); i += 4
        skipName()
        if (i + 10 > r.size) return null
        val type = ((r[i].toInt() and 0xFF) shl 8) or (r[i + 1].toInt() and 0xFF)
        if (type != 16) return null
        i += 10
        val len = r.getOrNull(i)?.toInt()?.and(0xFF) ?: return null
        if (i + 1 + len > r.size) return null
        return String(r, i + 1, len, Charsets.US_ASCII).trim().ifEmpty { null }
    }

    /** The DNS server of [ip], when it says what it is. */
    fun dnsVersion(ip: String): ServiceResult? = runCatching {
        Deadline.run(PROBE_MS) {
            udp(ip, 53, VersionBind)?.let(::txtAnswer)?.let { txt -> ServiceResult(53, "domain", txt, listOfNotNull(Fingerprint.dns(txt))) }
        }
    }.getOrNull()

    // ---- UPnP --------------------------------------------------------------------------------------

    /**
     * Fetches a UPnP description, only from the device itself (a private address it gave on the network): a redirect is
     * not followed, it could send the phone anywhere else (itself, the router).
     */
    fun upnp(ip: String, location: String, ms: Long = PROBE_MS): UpnpInfo? = runCatching {
        val url = java.net.URL(location)
        if (url.protocol != "http" || url.host != ip) return null
        val xml = Deadline.run(ms) {
            val c = url.openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 2000; c.readTimeout = 2500; c.instanceFollowRedirects = false
            try { if (Deadline.connect(c).responseCode != 200) null else c.inputStream.use { it.readAtMost(65_536) }.toString(Charsets.UTF_8) } finally { c.disconnect() }
        } ?: return null
        fun tag(t: String) = Regex("<$t>\\s*([^<]{1,100}?)\\s*</$t>").find(xml)?.groupValues?.get(1)?.let(::unescape)?.ifEmpty { null }
        UpnpInfo(tag("friendlyName"), tag("manufacturer"), tag("modelName"), tag("modelNumber")).takeIf { it.manufacturer != null || it.modelName != null || it.friendlyName != null }
    }.getOrNull()
}
