package com.allnetworktools

import com.allnetworktools.data.net.DnsClient
import com.allnetworktools.data.net.DnsType
import com.allnetworktools.data.net.WakeOnLan
import com.allnetworktools.data.net.subnetHosts
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Parser checks against real responses captured from Cloudflare's resolver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class NetLogicTest {
    private fun b64(s: String) = Base64.getDecoder().decode(s)

    @Test
    fun parsesARecords() {
        val a = DnsClient.parse(b64("EjSBgAABAAYAAAAAB2FuZHJvaWQDY29tAAABAAHADAABAAEAAADkAATAstppwAwAAQABAAAA5AAEwLLaasAMAAEAAQAAAOQABMCy2pPADAABAAEAAADkAATAstpnwAwAAQABAAAA5AAEwLLaY8AMAAEAAQAAAOQABMCy2mg="), 12f)
        assertEquals(0, a.rcode)
        assertEquals(6, a.records.size)
        assertEquals("A", a.records[0].type)
        assertEquals("192.178.218.105", a.records[0].value)
        assertEquals(228L, a.records[0].ttl)
    }

    @Test
    fun parsesMxWithCompressedName() {
        val a = DnsClient.parse(b64("EjSBgAABAAEAAAAABmdvb2dsZQNjb20AAA8AAcAMAA8AAQAAAM0ACQAKBHNtdHDADA=="), 1f)
        assertEquals(listOf("10 smtp.google.com"), a.records.map { it.value })
    }

    @Test
    fun reportsNxDomain() {
        val a = DnsClient.parse(b64("EjSBgwABAAAAAQAAEG5vbmV4aXN0ZW50LXp6MXEDY29tAAABAAHAHQAGAAEAAAOEAD0BYQxndGxkLXNlcnZlcnMDbmV0AAVuc3RsZAx2ZXJpc2lnbi1ncnPAHWq6W+cAAAcIAAADhAAJOoAAAAOE"), 1f)
        assertEquals("NXDOMAIN", a.rcodeName)
        assertTrue(a.records.isEmpty())
    }

    @Test
    fun parsesCnameChain() {
        val a = DnsClient.parse(b64("EjSBgAABAAIAAAAAA3d3dwZnaXRodWIDY29tAAABAAHADAAFAAEAAA3zAALAEMAQAAEAAQAAAB8ABIxScgM="), 1f)
        assertEquals(listOf("CNAME" to "github.com", "A" to "140.82.114.3"), a.records.map { it.type to it.value })
    }

    @Test
    fun encodesQuery() {
        val q = DnsClient.query("android.com", DnsType.AAAA)
        assertEquals(12 + 13 + 4, q.size)
        assertEquals(28, q[q.size - 3].toInt())
    }

    @Test
    fun subnetOfA24() {
        val hosts = subnetHosts("192.168.1.42", 24)
        assertEquals(254, hosts.size)
        assertEquals("192.168.1.1", hosts.first())
        assertEquals("192.168.1.254", hosts.last())
    }

    @Test
    fun widerSubnetsAreSweptUpToThe20AroundUs() {
        val h22 = subnetHosts("192.168.2.42", 22)
        assertEquals(1022, h22.size)
        assertEquals("192.168.0.1", h22.first())
        assertEquals("192.168.3.254", h22.last())
        assertEquals("192.168.0.0/22", com.allnetworktools.data.net.subnetLabel("192.168.2.42", 22))
        assertEquals("10.0.32.1", subnetHosts("10.0.37.9", 16).first())
        assertEquals(4094, subnetHosts("10.0.37.9", 16).size)
        assertEquals("10.0.32.0/20", com.allnetworktools.data.net.subnetLabel("10.0.37.9", 16))
        assertEquals("192.168.1.0/24", com.allnetworktools.data.net.subnetLabel("192.168.1.42", null))
    }

    /** Silent devices found through ARP, only where empty addresses do fail as "no route to host". */
    @Test
    fun arpPassIsOnlyTrustedWhenEmptyAddressesFail() {
        val trusted = { t: Int, u: Int, p: Int -> com.allnetworktools.data.net.LanScanner.arpTrusted(t, u, p) }
        assertTrue(trusted(240, 236, 4))
        assertTrue(trusted(240, 240, 0))
        // A router answering ARP for part of the range: too many silent ones to be real devices.
        assertFalse(trusted(240, 170, 70))
        assertFalse(trusted(240, 2, 3))
        // Nothing ever reported unreachable (a VPN, a stack that only times out): every address would look taken.
        assertFalse(trusted(240, 0, 240))
        assertFalse(trusted(240, 20, 220))
    }

    /** The full port sweep finds the listening ports among closed ones, on this machine. */
    @Test
    fun portSweepFindsListeningPorts() = kotlinx.coroutines.runBlocking {
        java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { a ->
            java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { b ->
                val lo = minOf(a.localPort, b.localPort) - 300
                val hi = maxOf(a.localPort, b.localPort) + 300
                var last = 0f
                val open = com.allnetworktools.data.net.PortSweep.open("127.0.0.1", lo.coerceAtLeast(1)..hi.coerceAtMost(65535), window = 64, onProgress = { last = it })
                assertTrue(a.localPort in open && b.localPort in open)
                assertEquals(1f, last)
            }
        }
    }

    @Test
    fun netbiosNodeStatus() {
        val q = com.allnetworktools.data.net.LanScanner.NbStat
        assertEquals(50, q.size)
        assertEquals(0x21, q[q.size - 3].toInt())
        fun entry(name: String, suffix: Int, group: Boolean) =
            name.padEnd(15).toByteArray(Charsets.US_ASCII) + byteArrayOf(suffix.toByte(), (if (group) 0x84 else 0x04).toByte(), 0x00)
        val head = ByteArray(56) + byteArrayOf(3)
        val answer = head + entry("WORKGROUP", 0, true) + entry("PC-SALON", 0x20, false) + entry("PC-SALON", 0, false)
        assertEquals("PC-SALON", com.allnetworktools.data.net.LanScanner.nbName(answer))
        assertNull(com.allnetworktools.data.net.LanScanner.nbName(ByteArray(20)))
    }

    /** A network typed for the LAN scan (double NAT): address and prefix, private only, a /20 at most. */
    @Test
    fun lanTargets() {
        val sorted = listOf("10.0.1.5", "10.0.0.200", "10.0.0.9").map { com.allnetworktools.data.net.LanDevice(it) }.sortedBy { it.order }
        assertEquals(listOf("10.0.0.9", "10.0.0.200", "10.0.1.5"), sorted.map { it.ip })
        val (t, e) = com.allnetworktools.data.net.LanTarget.parse(" 192.168.0.37 / 24 ")
        assertEquals(null, e)
        assertEquals("192.168.0.0/24", t!!.label)
        assertEquals(254, t.hosts.size)
        assertEquals("192.168.0.1", t.hosts.first()); assertEquals("192.168.0.254", t.hosts.last())
        assertTrue(t.contains("192.168.0.1")); assertFalse(t.contains("192.168.1.1"))
        // One address alone: its /24.
        assertEquals("10.1.2.0/24", com.allnetworktools.data.net.LanTarget.parse("10.1.2.3").first!!.label)
        val wide = com.allnetworktools.data.net.LanTarget.parse("172.20.0.0/20").first!!
        assertEquals(4094, wide.hosts.size)
        assertEquals("172.20.15.254", wide.hosts.last())
        assertEquals("100.64.0.0/22", com.allnetworktools.data.net.LanTarget.parse("100.64.1.9/22").first!!.label)
        val err = { s: String -> com.allnetworktools.data.net.LanTarget.parse(s).second }
        assertEquals(com.allnetworktools.data.net.LanTarget.Error.TooLarge, err("10.0.0.0/16"))
        assertEquals(com.allnetworktools.data.net.LanTarget.Error.NotPrivate, err("8.8.8.0/24"))
        assertEquals(com.allnetworktools.data.net.LanTarget.Error.NotPrivate, err("172.32.0.0/24"))
        for (bad in listOf("", "192.168.1", "192.168.1.300/24", "192.168.1.0/31", "abc", "192.168.1.0/")) assertEquals(bad, com.allnetworktools.data.net.LanTarget.Error.Invalid, err(bad))
    }

    @Test
    fun parsesMacAddresses() {
        assertEquals("a4:3e:51:7c:2a:9f", WakeOnLan.format(WakeOnLan.parseMac("A4-3E-51-7C-2A-9F")!!))
        assertNull(WakeOnLan.parseMac("a4:3e:51"))
        assertNull(WakeOnLan.parseMac("zz:3e:51:7c:2a:9f"))
    }
}
