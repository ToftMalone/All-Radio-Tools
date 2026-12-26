package com.allnetworktools

import com.allnetworktools.data.AuditGroup
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.DefaultSsid
import com.allnetworktools.data.DnsVerdict
import com.allnetworktools.data.LinkSnapshot
import com.allnetworktools.data.NearbyProtection
import com.allnetworktools.data.TlsVerdict
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiAudit
import com.allnetworktools.data.WifiAuditInput
import com.allnetworktools.data.WifiConnection
import com.allnetworktools.data.net.Cpe
import com.allnetworktools.data.net.DeviceReport
import com.allnetworktools.data.net.Fingerprint
import com.allnetworktools.data.net.LanDevice
import com.allnetworktools.data.net.Nvd
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.data.net.ServiceProbes
import com.allnetworktools.data.net.ServiceResult
import com.allnetworktools.data.net.Severity
import com.allnetworktools.data.net.Ssdp
import com.allnetworktools.R
import com.allnetworktools.util.S
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class AuditTest {
    // ---- Wi-Fi network audit ------------------------------------------------------------------------

    private val conn = WifiConnection("Maison", "a4:3e:51:00:00:01", -50, 5180, null, null, 6, "WPA3-Personnel (SAE)", "192.168.1.2", 24, "192.168.1.254", emptyList(), null, null, NearbyProtection.Wpa3)
    private val link = LinkSnapshot(true, "192.168.1.254", emptyList(), listOf("192.168.1.254"), "192.168.1.254", true, "dns.google", true, false)
    private fun ap(ssid: String, bssid: String, rssi: Int, sec: String, caps: String) = WifiAp(ssid, bssid, rssi, 5180, 80, sec, 6, 5210, caps)

    private fun input(
        scan: List<WifiAp>? = listOf(ap("Maison", "a4:3e:51:00:00:01", -50, "WPA3", "[RSN-SAE-CCMP][MFPR][ESS]")),
        hop: String? = "192.168.1.254",
        dns: DnsVerdict? = DnsVerdict(null, emptyList()),
        tls: TlsVerdict? = TlsVerdict(null),
        igd: Boolean? = false,
        c: WifiConnection = conn,
    ) = WifiAuditInput(c, scan, link, setOf(443), hop, dns, tls, igd)

    private fun titles(g: List<AuditGroup>, k: AuditGroup.Kind) = g.first { it.kind == k }.checks.map { it.title }

    @Test fun aCleanNetworkScoresFull() {
        val g = WifiAudit.groups(input())
        assertEquals(listOf(AuditGroup.Kind.Encryption, AuditGroup.Kind.Rogue, AuditGroup.Kind.Mitm, AuditGroup.Kind.Router), g.map { it.kind })
        assertEquals(100, WifiAudit.score(g))
        assertTrue(S(R.string.wa_rogue_ok_title) in titles(g, AuditGroup.Kind.Rogue))
        assertTrue(S(R.string.wa_dns_ok_title) in titles(g, AuditGroup.Kind.Mitm))
        assertTrue(S(R.string.wa_upnp_off_title) in titles(g, AuditGroup.Kind.Router))
    }

    @Test fun flagsTheAttacksAndSaysWhatToDo() {
        val scan = listOf(
            ap("Maison", "a4:3e:51:00:00:01", -60, "WPA3", "[RSN-SAE-CCMP][MFPR][ESS]"),
            ap("Maison", "02:11:22:33:44:55", -40, "Ouvert", "[ESS]"),
        )
        val g = WifiAudit.groups(
            input(
                scan = scan, hop = "192.168.1.37", igd = true,
                dns = DnsVerdict(null, listOf(Triple("dns.google", "8.8.8.8, 8.8.4.4", "192.168.1.37"))),
                tls = TlsVerdict("www.google.com"),
            ),
        )
        val all = g.flatMap { it.checks }
        val bad = all.filter { it.level == CheckLevel.Bad }.map { it.title }
        assertTrue(S(R.string.same_name_no_password) in bad)
        assertTrue(S(R.string.a_device_is_in_the_middle) in bad)
        assertTrue(S(R.string.wa_dns_fake_title) in bad)
        assertTrue(S(R.string.wa_tls_bad_title) in bad)
        assertTrue(all.first { it.title == S(R.string.wa_upnp_title) }.level == CheckLevel.Warn)
        // Every risk says what to do about it.
        all.filter { it.level == CheckLevel.Bad }.forEach { assertTrue(it.title, it.fix != null) }
        assertTrue(WifiAudit.score(g) < 20)
    }

    @Test fun withoutAScanTheAccessPointsAreNotCompared() {
        val g = WifiAudit.groups(input(scan = null))
        assertEquals(listOf(S(R.string.wa_rogue_noscan_title)), titles(g, AuditGroup.Kind.Rogue))
    }

    @Test fun seesAHiddenNetworkAndWpa1() {
        val g = WifiAudit.groups(input(scan = listOf(ap("", "a4:3e:51:00:00:01", -50, "WPA", "[WPA-PSK-TKIP][ESS]")), c = conn.copy(security = "WPA2-Personnel (PSK)", protection = NearbyProtection.Wpa2)))
        val t = titles(g, AuditGroup.Kind.Encryption)
        assertTrue(S(R.string.wa_hidden_title) in t)
        assertTrue(S(R.string.wa_wpa1_title) in t)
        assertTrue(S(R.string.tkip_encryption) in t)
    }

    @Test fun recognisesFactoryNetworkNames() {
        listOf("TP-Link_3A7F", "Livebox-1C2D", "NETGEAR42", "Freebox-7A2C", "FRITZ!Box 7590 XY", "SFR_A2B8", "Bbox-12AB34CD", "dlink-5G", "Vodafone-ABCD").forEach {
            assertTrue(it, DefaultSsid.model(it) != null)
        }
        listOf("Maison", "Chez Paul", "Livebox de Marie", "TP-Link de la cuisine", "Freebox du salon").forEach {
            assertNull(it, DefaultSsid.model(it))
        }
    }

    // ---- software and versions ------------------------------------------------------------------------

    @Test fun readsSshBanners() {
        val o = Fingerprint.ssh("SSH-2.0-OpenSSH_8.2p1 Ubuntu-4ubuntu0.5")!!
        assertEquals("OpenSSH 8.2p1", o.display)
        assertEquals("cpe:2.3:a:openbsd:openssh:8.2:p1:*:*:*:*:*:*", o.cpes.single().name)
        assertEquals("Ubuntu", Fingerprint.sshSystem("SSH-2.0-OpenSSH_8.2p1 Ubuntu-4ubuntu0.5"))
        assertEquals("cpe:2.3:a:openbsd:openssh:9.6:*:*:*:*:*:*:*", Fingerprint.ssh("SSH-2.0-OpenSSH_9.6")!!.cpes.single().name)
        val d = Fingerprint.ssh("SSH-2.0-dropbear_2019.78")!!
        assertTrue(d.embedded)
        assertEquals("dropbear_ssh_project", d.cpes.single().vendor)
    }

    @Test fun readsWebServerHeaders() {
        val p = Fingerprint.web("Apache/2.4.41 (Ubuntu) OpenSSL/1.1.1f PHP/7.4.3")
        assertEquals(listOf("Apache httpd 2.4.41", "OpenSSL 1.1.1f", "PHP 7.4.3"), p.map { it.display })
        assertEquals(2, Fingerprint.web("nginx/1.18.0").single().cpes.size)
        assertEquals("MiniUPnPd 2.1", Fingerprint.web("Linux/3.4 UPnP/1.0 MiniUPnPd/2.1").single().display)
        assertEquals("libupnp 1.6.6", Fingerprint.web("Linux/2.6 UPnP/1.0 Portable SDK for UPnP devices/1.6.6").single().display)
        assertEquals("Jetty 9.4.31", Fingerprint.web("Jetty(9.4.31.v20200723)").single().display)
        assertEquals("RomPager 4.07", Fingerprint.web("Allegro-Software-RomPager/4.07").single().display)
        assertEquals("Boa", Fingerprint.web("Boa").single().label)
        assertTrue(Fingerprint.web("Microsoft-HTTPAPI/2.0").isEmpty())
    }

    @Test fun readsOtherGreetings() {
        assertEquals("ProFTPD 1.3.5e", Fingerprint.ftp("220 ProFTPD 1.3.5e Server (Debian)")!!.display)
        assertEquals("e", Fingerprint.ftp("220 ProFTPD 1.3.5e Server")!!.cpes.single().update)
        assertEquals("vsftpd 3.0.3", Fingerprint.ftp("220 (vsFTPd 3.0.3)")!!.display)
        assertEquals("MariaDB 10.5.12", Fingerprint.mysql("5.5.5-10.5.12-MariaDB-1:10.5.12+maria~focal")!!.display)
        assertEquals("MySQL 5.7.33", Fingerprint.mysql("5.7.33-0ubuntu0.18.04.1")!!.display)
        assertEquals("dnsmasq 2.80", Fingerprint.dns("dnsmasq-2.80")!!.display)
        assertEquals("Exim 4.92", Fingerprint.smtp("220 mail.example.com ESMTP Exim 4.92 Mon, 1 Jan")!!.display)
    }

    @Test fun ordersVersionsLikeTheirMakers() {
        assertTrue(Fingerprint.compareVersions("8.2p1", "8.9") < 0)
        assertTrue(Fingerprint.compareVersions("9.3p2", "9.3") > 0)
        assertTrue(Fingerprint.compareVersions("1.3.5", "1.3.5e") < 0)
        assertTrue(Fingerprint.compareVersions("2.80", "2.83") < 0)
        assertTrue(Fingerprint.compareVersions("10.6p2", "9.9") > 0)
        assertEquals(0, Fingerprint.compareVersions("2.4.41", "2.4.41"))
    }

    // ---- the NVD's answers ------------------------------------------------------------------------------

    private val nvdJson = """
        {"resultsPerPage":3,"vulnerabilities":[
         {"cve":{"id":"CVE-2023-38408","vulnStatus":"Modified","descriptions":[{"lang":"es","value":"x"},{"lang":"en","value":"ssh-agent before 9.3p2"}],
          "metrics":{"cvssMetricV31":[{"cvssData":{"baseScore":9.8,"baseSeverity":"CRITICAL"}}]},
          "configurations":[{"nodes":[{"cpeMatch":[
            {"vulnerable":true,"criteria":"cpe:2.3:a:openbsd:openssh:*:*:*:*:*:*:*:*","versionEndExcluding":"9.3"},
            {"vulnerable":true,"criteria":"cpe:2.3:a:openbsd:openssh:9.3:p1:*:*:*:*:*:*"}]}]}]}},
         {"cve":{"id":"CVE-2026-123158","cisaExploitAdd":"2026-11-09","descriptions":[{"lang":"en","value":"musl race"}],
          "metrics":{"cvssMetricV40":[{"cvssData":{"baseScore":8.1,"baseSeverity":"HIGH"}}],"cvssMetricV31":[{"cvssData":{"baseScore":7.0,"baseSeverity":"HIGH"}}]},
          "configurations":[{"nodes":[{"cpeMatch":[{"vulnerable":true,"criteria":"cpe:2.3:a:openbsd:openssh:*:*:*:*:*:*:*:*","versionEndIncluding":"10.6p1"}]}]}]}},
         {"cve":{"id":"CVE-2007-2768","descriptions":[{"lang":"en","value":"OPIE"}],"metrics":{"cvssMetricV2":[{"cvssData":{"baseScore":4.3},"baseSeverity":"MEDIUM"}]}}}
        ]}
    """.trimIndent()

    @Test fun readsTheNvdAnswer() {
        val list = Nvd.parse(nvdJson, Cpe("openbsd", "openssh", "8.2", "p1"))
        assertEquals(3, list.size)
        val (a, b, c) = list
        assertEquals(Severity.Critical, a.severity); assertEquals(9.8, a.score!!, 0.01); assertFalse(a.kev)
        assertEquals("ssh-agent before 9.3p2", a.summary)
        assertEquals("9.3", a.fixedIn)
        assertTrue(b.kev); assertEquals(8.1, b.score!!, 0.01)
        assertEquals("> 10.6p1", b.fixedIn)
        assertEquals(Severity.Medium, c.severity); assertNull(c.fixedIn)
        val v = ProductVulns(Fingerprint.ssh("SSH-2.0-OpenSSH_8.2p1")!!, list)
        assertEquals(Severity.Critical, v.worst)
        assertEquals(1, v.exploited)
        assertEquals("> 10.6p1", v.fixedIn)
        assertEquals("https://nvd.nist.gov/vuln/detail/CVE-2023-38408", a.url)
    }

    // ---- protocol handshakes ------------------------------------------------------------------------------

    @Test fun buildsAndReadsTheHandshakes() {
        assertEquals(4 + 47, ServiceProbes.Smb1Negotiate.size)
        val smb1 = ByteArray(4) + byteArrayOf(0xFF.toByte(), 0x53, 0x4D, 0x42, 0x72, 0, 0, 0, 0) + ByteArray(23) + byteArrayOf(17, 0, 0) + ByteArray(40)
        assertTrue(ServiceProbes.acceptsSmb1(smb1))
        val refused = ByteArray(4) + byteArrayOf(0xFF.toByte(), 0x53, 0x4D, 0x42, 0x72, 0, 0, 0, 0) + ByteArray(23) + byteArrayOf(1, 0xFF.toByte(), 0xFF.toByte()) + ByteArray(4)
        assertFalse(ServiceProbes.acceptsSmb1(refused))
        assertFalse(ServiceProbes.acceptsSmb1(ByteArray(4) + byteArrayOf(0xFE.toByte(), 0x53, 0x4D, 0x42) + ByteArray(60)))
        assertEquals(23, ServiceProbes.MqttConnect.size)
        assertEquals(43, ServiceProbes.SnmpGetSysDescr.size)

        // A GetResponse carrying sysDescr.0 = "RouterOS RB750".
        val text = "RouterOS RB750".toByteArray()
        val oid = byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x02, 0x01, 0x01, 0x01, 0x00)
        val resp = byteArrayOf(0x30, 0x30, 0x02, 0x01, 0x00, 0x04, 0x06) + "public".toByteArray() + byteArrayOf(0xA2.toByte(), 0x20, 0x30, 0x1E, 0x30, 0x1C) + oid + byteArrayOf(0x04, text.size.toByte()) + text
        assertEquals("RouterOS RB750", ServiceProbes.snmpSysDescr(resp))
        assertNull(ServiceProbes.snmpSysDescr(byteArrayOf(0x30, 0x02, 0x00, 0x00)))

        // version.bind: header with one answer, the question, then a TXT record pointing back at it.
        val q = ServiceProbes.VersionBind.copyOf()
        q[2] = 0x85.toByte(); q[3] = 0x80.toByte(); q[7] = 1
        val txt = "dnsmasq-2.80".toByteArray()
        val answer = q + byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x10, 0x00, 0x03, 0, 0, 0, 0, 0x00, (txt.size + 1).toByte(), txt.size.toByte()) + txt
        assertEquals("dnsmasq-2.80", ServiceProbes.txtAnswer(answer))
    }

    @Test fun readsUpnpAnswers() {
        val r = Ssdp.parse("192.168.1.254", "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=120\r\nST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\nLOCATION: http://192.168.1.254:5000/rootDesc.xml\r\nSERVER: Linux/3.4 UPnP/1.0 MiniUPnPd/2.1\r\n\r\n")!!
        assertEquals("http://192.168.1.254:5000/rootDesc.xml", r.location)
        assertEquals("Linux/3.4 UPnP/1.0 MiniUPnPd/2.1", r.server)
        assertNull(Ssdp.parse("192.168.1.254", "NOTIFY * HTTP/1.1\r\n\r\n"))
    }

    @Test fun ranksADeviceByItsWorstFinding() {
        val ssh = Fingerprint.ssh("SSH-2.0-OpenSSH_8.2p1")!!
        val r = DeviceReport(LanDevice("192.168.1.9"), listOf(ServiceResult(22, "ssh", products = listOf(ssh))), done = true)
        assertEquals(CheckLevel.Good, r.risk(emptyMap()))
        val all = mapOf(ssh.key to ProductVulns(ssh, Nvd.parse(nvdJson, ssh.cpes.single())))
        // ssh-agent's flaw is a client tool's: set aside. The two others can only be checked by attacking: "to check",
        // which never makes a device more than "to improve".
        assertEquals(2, r.cveCount(all))
        assertEquals(CheckLevel.Warn, r.risk(all))
    }

    // ---- confirmed, to check, not applicable ------------------------------------------------------------

    private fun cve(id: String, summary: String, vector: com.allnetworktools.data.net.Vector = com.allnetworktools.data.net.Vector.Network, sev: Severity = Severity.High) =
        com.allnetworktools.data.net.Cve(id, 7.5, sev, false, summary, null, vector)

    private val openssh = Fingerprint.ssh("SSH-2.0-OpenSSH_8.2p1")!!
    private val vulnerableSsh = com.allnetworktools.data.net.SshAlgos(listOf("curve25519-sha256", "diffie-hellman-group1-sha1"), listOf("ssh-ed25519", "ssh-dss"), listOf("chacha20-poly1305@openssh.com", "aes128-cbc"), listOf("hmac-sha2-256-etm@openssh.com", "hmac-md5"))
    private val fixedSsh = vulnerableSsh.copy(kex = vulnerableSsh.kex + "kex-strict-s-v00@openssh.com")

    @Test fun sortsEachVulnerability() {
        fun v(c: com.allnetworktools.data.net.Cve, f: com.allnetworktools.data.net.DeviceFacts = com.allnetworktools.data.net.DeviceFacts()) =
            com.allnetworktools.data.net.Applicability.assess(c, openssh, f)

        val terrapin = cve("CVE-2023-48795", "The SSH transport protocol with certain OpenSSH extensions…")
        assertEquals(com.allnetworktools.data.net.CveVerdict.Confirmed, v(terrapin, com.allnetworktools.data.net.DeviceFacts(ssh = vulnerableSsh)).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.NotApplicable, v(terrapin, com.allnetworktools.data.net.DeviceFacts(ssh = fixedSsh)).verdict)
        // Without a handshake, the version alone: to check.
        assertEquals(com.allnetworktools.data.net.CveVerdict.ToCheck, v(terrapin).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.NotApplicable, v(cve("CVE-1", "sshd allows privilege escalation", com.allnetworktools.data.net.Vector.Local)).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.NotApplicable, v(cve("CVE-2", "scp in OpenSSH through 8.3p1 allows command injection in the scp.c toremote function")).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.ToCheck, v(cve("CVE-3", "sshd in OpenSSH 6.2 through 8.x, when certain non-default configurations are used, allows privilege escalation")).verdict)
        assertEquals(com.allnetworktools.data.net.Reason.Configuration, v(cve("CVE-3", "when certain non-default configurations are used")).reason)
        assertEquals(com.allnetworktools.data.net.Reason.Distro, v(cve("CVE-4", "sshd in OpenSSH before 9.8 allows remote attackers to run code"), com.allnetworktools.data.net.DeviceFacts(distro = true)).reason)
        assertEquals(com.allnetworktools.data.net.CveVerdict.ToCheck, v(cve("CVE-5", "sshd in OpenSSH before 9.8 allows remote attackers to run code")).verdict)
        val tls = com.allnetworktools.data.net.TlsSupport(ssl3 = true, tls10 = true, tls11 = false, tripleDes = false, rc4 = false)
        assertEquals(com.allnetworktools.data.net.CveVerdict.Confirmed, v(cve("CVE-2014-3566", "SSL 3.0 POODLE"), com.allnetworktools.data.net.DeviceFacts(tls = tls)).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.NotApplicable, v(cve("CVE-2016-2183", "3DES Sweet32"), com.allnetworktools.data.net.DeviceFacts(tls = tls)).verdict)
    }

    @Test fun aConfirmedFlawPutsTheDeviceAtRisk() {
        val algos = ServiceResult(22, "ssh", products = listOf(openssh), ssh = vulnerableSsh)
        val r = DeviceReport(LanDevice("192.168.1.9"), listOf(algos), done = true)
        val v = mapOf(openssh.key to ProductVulns(openssh, listOf(cve("CVE-2023-48795", "Terrapin", sev = Severity.High))))
        assertEquals(CheckLevel.Bad, r.risk(v))
        val safe = DeviceReport(LanDevice("192.168.1.9"), listOf(algos.copy(ssh = fixedSsh)), done = true)
        assertEquals(CheckLevel.Good, safe.risk(v))
        assertEquals(0, safe.cveCount(v))
    }

    @Test fun readsTheSshOfferAndBuildsTlsHellos() {
        fun list(vararg names: String): ByteArray = names.joinToString(",").toByteArray().let { b -> byteArrayOf(0, 0, (b.size shr 8).toByte(), b.size.toByte()) + b }
        val packet = byteArrayOf(4, 20) + ByteArray(16) +
            list("curve25519-sha256", "kex-strict-s-v00@openssh.com") + list("ssh-ed25519") +
            list("chacha20-poly1305@openssh.com", "aes256-ctr") + list("chacha20-poly1305@openssh.com", "aes256-ctr") +
            list("hmac-sha2-256-etm@openssh.com") + list("hmac-sha2-256-etm@openssh.com") + list("none") + list("none") + list() + list() + byteArrayOf(0, 0, 0, 0, 0) + ByteArray(4)
        val a = com.allnetworktools.data.net.Handshakes.parseKexinit(packet)!!
        assertTrue(a.strictKex)
        assertFalse(a.terrapin)
        assertEquals(listOf("chacha20-poly1305@openssh.com", "aes256-ctr"), a.ciphers)
        assertTrue(vulnerableSsh.terrapin)
        assertEquals(listOf("diffie-hellman-group1-sha1", "hmac-md5", "ssh-dss"), vulnerableSsh.weak)
        assertEquals(listOf("aes128-cbc"), vulnerableSsh.cbc)
        assertNull(com.allnetworktools.data.net.Handshakes.parseKexinit(byteArrayOf(4, 21) + ByteArray(40)))

        val hello = com.allnetworktools.data.net.Handshakes.clientHello(0x0303, listOf(0xC013))
        assertEquals(0x16, hello[0].toInt())
        assertEquals(hello.size - 5, ((hello[3].toInt() and 0xFF) shl 8) or (hello[4].toInt() and 0xFF))
        assertEquals(1, hello[5].toInt())
        assertEquals(0x0303, ((hello[9].toInt() and 0xFF) shl 8) or (hello[10].toInt() and 0xFF))
        val ssl3 = com.allnetworktools.data.net.Handshakes.clientHello(0x0300, listOf(0x000A))
        assertEquals(0x03, ssl3[1].toInt()); assertEquals(0x00, ssl3[2].toInt())
        val serverHello = byteArrayOf(0x16, 3, 1, 0, 50, 0x02, 0, 0, 46, 3, 1) + ByteArray(40)
        assertEquals(0x0301, com.allnetworktools.data.net.Handshakes.serverHelloVersion(serverHello))
        assertNull(com.allnetworktools.data.net.Handshakes.serverHelloVersion(byteArrayOf(0x15, 3, 1, 0, 2, 2, 40, 0, 0, 0, 0)))
    }

    // ---- what an intruder would try -------------------------------------------------------------------

    @Test fun buildsTheEternalBlueCheck() {
        val I = com.allnetworktools.data.net.IntruderChecks
        val h = I.smbHeader(0x25, tid = 0x0800, uid = 0x0801)
        assertEquals(32, h.size)
        assertEquals(0x25, h[4].toInt())
        assertEquals(0x00, h[24].toInt()); assertEquals(0x08, h[25].toInt())
        assertEquals(0x01, h[28].toInt()); assertEquals(0x08, h[29].toInt())
        for (msg in listOf(I.negotiate(), I.sessionSetup(), I.treeConnect("192.168.1.20", 2048), I.peekNamedPipe(1, 2048))) {
            val len = ((msg[1].toInt() and 0xFF) shl 16) or ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
            assertEquals(msg.size - 4, len)
            // The byte count matches the bytes after it.
            val wc = msg[4 + 32].toInt() and 0xFF
            val at = 4 + 32 + 1 + wc * 2
            val bc = (msg[at].toInt() and 0xFF) or ((msg[at + 1].toInt() and 0xFF) shl 8)
            assertEquals(msg.size - at - 2, bc)
        }
        assertTrue(String(I.treeConnect("192.168.1.20", 1), Charsets.US_ASCII).contains("\\\\192.168.1.20\\IPC$"))
        val answer = I.smbHeader(0x25).also { it[5] = 0x05; it[6] = 0x02; it[7] = 0x00; it[8] = 0xC0.toByte() }
        assertEquals(I.STATUS_INSUFF_SERVER_RESOURCES, I.status(answer))
    }

    @Test fun asksSnmpWithEitherCommunity() {
        val pub = ServiceProbes.snmpGet("public")
        assertEquals(43, pub.size)
        assertEquals(pub.size - 2, pub[1].toInt())
        val priv = ServiceProbes.snmpGet("private")
        assertEquals(44, priv.size)
        assertEquals(priv.size - 2, priv[1].toInt())
        assertTrue(String(priv, Charsets.US_ASCII).contains("private"))
    }

    @Test fun seesTheRenegotiationExtension() {
        // version, random, empty session id, suite, compression, then the extensions.
        fun hello(vararg ext: Int): ByteArray {
            val e = ext.flatMap { listOf((it shr 8).toByte(), it.toByte(), 0, 1, 0) }.toByteArray()
            return byteArrayOf(3, 3) + ByteArray(32) + byteArrayOf(0, 0xC0.toByte(), 0x2F, 0) + byteArrayOf((e.size shr 8).toByte(), e.size.toByte()) + e
        }
        assertTrue(com.allnetworktools.data.net.Handshakes.hasExtension(hello(0x000B, 0xFF01), 0xFF01))
        assertFalse(com.allnetworktools.data.net.Handshakes.hasExtension(hello(0x000B), 0xFF01))
        assertFalse(com.allnetworktools.data.net.Handshakes.hasExtension(byteArrayOf(3, 3) + ByteArray(32) + byteArrayOf(0, 0, 0x2F, 0), 0xFF01))
        val tls = com.allnetworktools.data.net.TlsSupport(false, false, false, false, false, rsaExport = true, insecureReneg = true)
        val f = com.allnetworktools.data.net.DeviceFacts(tls = tls)
        assertEquals(com.allnetworktools.data.net.CveVerdict.Confirmed, com.allnetworktools.data.net.Applicability.assess(cve("CVE-2015-0204", "FREAK"), openssh, f).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.NotApplicable, com.allnetworktools.data.net.Applicability.assess(cve("CVE-2015-4000", "Logjam"), openssh, f).verdict)
        assertEquals(com.allnetworktools.data.net.CveVerdict.Confirmed, com.allnetworktools.data.net.Applicability.assess(cve("CVE-2009-3555", "renegotiation"), openssh, f).verdict)
    }

    // ---- firmware, UPnP forwards, open panels, VPN, report --------------------------------------------

    @Test fun namesTheFirmwareOfADevice() {
        val tp = com.allnetworktools.data.net.FirmwareCpe.from("TP-LINK Technologies Co., Ltd.", "Archer C7")!!
        assertEquals("cpe:2.3:o:tp-link:archer_c7_firmware", tp.cpes.single().prefix)
        assertTrue(tp.cpes.single().anyVersion)
        assertTrue(tp.firmware && tp.lookable)
        assertEquals("cpe:2.3:o:netgear:r7000_firmware", com.allnetworktools.data.net.FirmwareCpe.from("NETGEAR", "R7000")!!.cpes.single().prefix)
        assertEquals("cpe:2.3:o:dlink:dir-842_firmware", com.allnetworktools.data.net.FirmwareCpe.from("D-Link Corporation", "DIR-842")!!.cpes.single().prefix)
        assertNull(com.allnetworktools.data.net.FirmwareCpe.from("TP-Link", "Wireless Router"))
        assertNull(com.allnetworktools.data.net.FirmwareCpe.from("Free", "Freebox Server v7"))
        assertNull(com.allnetworktools.data.net.FirmwareCpe.from("Aztech", "DSL5018EN"))
        assertEquals("cpe:2.3:o:zte:f680_firmware", com.allnetworktools.data.net.FirmwareCpe.from("ZTE Corporation", "F680")!!.cpes.single().prefix)
        val a = com.allnetworktools.data.net.Applicability.assess(cve("CVE-9", "A stack overflow in the httpd of TP-Link Archer C7 allows remote attackers to run code."), tp, com.allnetworktools.data.net.DeviceFacts())
        assertEquals(com.allnetworktools.data.net.CveVerdict.ToCheck, a.verdict)
        assertEquals(com.allnetworktools.data.net.Reason.Firmware, a.reason)
        // Any version: the newest end of range is the firmware to install.
        val json = """{"vulnerabilities":[{"cve":{"id":"CVE-1","descriptions":[{"lang":"en","value":"x"}],"configurations":[{"nodes":[{"cpeMatch":[{"vulnerable":true,"criteria":"cpe:2.3:o:tp-link:archer_c7_firmware:*:*:*:*:*:*:*:*","versionEndExcluding":"150304"}]}]}]}},
            {"cve":{"id":"CVE-2","descriptions":[{"lang":"en","value":"y"}],"configurations":[{"nodes":[{"cpeMatch":[{"vulnerable":true,"criteria":"cpe:2.3:o:tp-link:archer_c7_firmware:*:*:*:*:*:*:*:*","versionEndExcluding":"190725"}]}]}]}}]}"""
        val list = Nvd.parse(json, tp.cpes.single())
        assertEquals("190725", com.allnetworktools.data.net.Applicability.fixedIn(list))
    }

    @Test fun readsTheRoutersPortForwards() {
        val soap = "<s:Envelope><s:Body><u:GetGenericPortMappingEntryResponse><NewRemoteHost></NewRemoteHost><NewExternalPort>8443</NewExternalPort>" +
            "<NewProtocol>TCP</NewProtocol><NewInternalPort>443</NewInternalPort><NewInternalClient>192.168.1.20</NewInternalClient><NewEnabled>1</NewEnabled>" +
            "<NewPortMappingDescription>DS file</NewPortMappingDescription><NewLeaseDuration>0</NewLeaseDuration></u:GetGenericPortMappingEntryResponse></s:Body></s:Envelope>"
        val m = com.allnetworktools.data.net.UpnpMappings.parse(soap)!!
        assertEquals("TCP 8443 → 192.168.1.20:443 (DS file)", m.label)
        assertTrue(m.enabled)
        assertNull(com.allnetworktools.data.net.UpnpMappings.parse("<s:Fault><errorCode>713</errorCode></s:Fault>"))
        assertTrue("<NewPortMappingIndex>3</NewPortMappingIndex>" in com.allnetworktools.data.net.UpnpMappings.envelope("urn:schemas-upnp-org:service:WANIPConnection:1", 3))
        val r = DeviceReport(LanDevice("192.168.1.20"), done = true, forwards = listOf(m))
        assertEquals(CheckLevel.Warn, r.findings.single().level)
        assertTrue(r.findings.single().detail.contains("8443"))
        val g = WifiAudit.groups(input().copy(upnpMappings = listOf(m)))
        assertTrue(g.first { it.kind == AuditGroup.Kind.Router }.checks.any { it.detail.contains("192.168.1.20:443") })
    }

    @Test fun seesOpenHomeAutomationPanels() {
        val tasmota = com.allnetworktools.data.net.IotPanels.check("192.0.2.1", 8081, false, "200 OK", "<html><title>Tasmota</title><body>Main Menu</body>")
        assertEquals(1, tasmota.size)
        assertEquals(CheckLevel.Bad, tasmota.single().level)
        assertTrue(tasmota.single().title.contains("Tasmota"))
        assertTrue(com.allnetworktools.data.net.IotPanels.check("192.0.2.1", 8081, false, "401 Unauthorized", "Tasmota").isEmpty())
        assertTrue(ServiceProbes.certChecks(null).isEmpty())
    }

    private fun vpn(active: Boolean = true, v6: String? = null, real: List<String> = emptyList(), res: String? = "9.9.9.9", resOrg: String? = "Quad9", bypass: String? = null, bypassOrg: String? = null) =
        com.allnetworktools.data.net.VpnLeakResult(active, "tun0", "185.65.134.10", "SE", "Mullvad", res, resOrg, v6, real, bypass, bypassOrg)

    @Test fun findsVpnLeaks() {
        val titles = { r: com.allnetworktools.data.net.VpnLeakResult -> com.allnetworktools.data.net.VpnLeak.checks(r).filter { it.level == CheckLevel.Bad }.map { it.title } }
        assertTrue(titles(vpn()).isEmpty())
        assertEquals(listOf(S(R.string.vpn_off_title)), com.allnetworktools.data.net.VpnLeak.checks(vpn(active = false)).filter { it.level == CheckLevel.Info }.map { it.title }.take(1))
        assertTrue(S(R.string.vpn_v6_leak_title) in titles(vpn(v6 = "2a01:e0a:1:2::99", real = listOf("2a01:e0a:1:2::5"))))
        assertFalse(S(R.string.vpn_v6_leak_title) in titles(vpn(v6 = "2a07:b944::2:1", real = listOf("2a01:e0a:1:2::5"))))
        assertTrue(S(R.string.vpn_dns_leak_title) in titles(vpn(res = "212.27.40.240", resOrg = "Free SAS", bypass = "82.64.1.2", bypassOrg = "Free SAS")))
        // Same address with and without the VPN: a local VPN app (ad blocker) does this on purpose, so it is not called a leak.
        val notunnel = com.allnetworktools.data.net.VpnLeak.checks(vpn(bypass = "185.65.134.10", bypassOrg = "Mullvad")).first { it.title == S(R.string.vpn_notunnel_title) }
        assertEquals(CheckLevel.Warn, notunnel.level)
        // Nothing reached the Internet: no "no leak" verdict is given.
        val offline = com.allnetworktools.data.net.VpnLeak.checks(vpn().copy(exitIp = null, ipv6Exit = null, resolverIp = null))
        assertEquals(listOf(CheckLevel.Good, CheckLevel.Info), offline.map { it.level })
        assertEquals(S(R.string.wa_noinet_title), offline.last().title)
        val maybe = com.allnetworktools.data.net.VpnLeak.checks(vpn(res = "80.10.246.1", resOrg = "Orange")).first { it.title == S(R.string.vpn_dns_maybe_title) }
        assertEquals(CheckLevel.Warn, maybe.level)
    }

    @Test fun writesTheReports() {
        val ssh = Fingerprint.ssh("SSH-2.0-OpenSSH_8.2p1")!!
        val r = DeviceReport(LanDevice("192.168.1.9", mdnsName = "nas"), listOf(ServiceResult(22, "ssh", products = listOf(ssh), ssh = vulnerableSsh)), done = true)
        val v = mapOf(ssh.key to ProductVulns(ssh, listOf(cve("CVE-2023-48795", "Terrapin"))))
        val text = com.allnetworktools.data.AuditReport.text(com.allnetworktools.data.AuditReport.devices(listOf(r), v, "192.168.1.0/24", 0))
        assertTrue(text.contains("nas — 192.168.1.9"))
        assertTrue(text.contains("CVE-2023-48795"))
        assertTrue(text.contains(S(R.string.da_v_confirmed)))
        val wifi = com.allnetworktools.data.AuditReport.text(com.allnetworktools.data.AuditReport.wifi(WifiAudit.groups(input()), "Maison", emptyList(), 0))
        assertTrue(wifi.contains(S(R.string.wa_group_encryption)))
        val pdf = runCatching { com.allnetworktools.data.AuditReport.pdf(com.allnetworktools.data.AuditReport.devices(listOf(r), v, "192.168.1.0/24", 0)) }
        pdf.getOrNull()?.let { assertTrue(it.isNotEmpty()) }
    }
}
