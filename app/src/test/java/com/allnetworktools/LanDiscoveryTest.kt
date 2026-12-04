package com.allnetworktools

import com.allnetworktools.data.net.Icmp
import com.allnetworktools.data.net.LanCategory
import com.allnetworktools.data.net.LanDevice
import com.allnetworktools.data.net.LanSighting
import com.allnetworktools.data.net.LanSweep
import com.allnetworktools.data.net.LanTarget
import com.allnetworktools.data.net.LanVia
import com.allnetworktools.data.net.Mdns
import com.allnetworktools.data.net.NameRank
import com.allnetworktools.data.net.Wsd
import com.allnetworktools.data.net.ssdpService
import com.allnetworktools.ui.theme.Sym
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The LAN sweep: what its questions look like, what the answers say, and a real sweep of this machine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class LanDiscoveryTest {
    /** Writes DNS messages the way responders do, compression pointers included. */
    private class DnsWriter {
        private val b = ArrayList<Byte>()
        val size get() = b.size
        fun u8(v: Int) { b += v.toByte() }
        fun u16(v: Int) { u8(v shr 8); u8(v) }
        fun label(s: String) { val x = s.toByteArray(); u8(x.size); x.forEach { b += it } }
        fun name(n: String) { n.split('.').forEach(::label); u8(0) }
        fun ptr(at: Int) = u16(0xC000 or at)
        fun head(answers: Int, additional: Int = 0) { u16(0); u16(0x8400); u16(0); u16(answers); u16(0); u16(additional) }
        /** A record's type, class, TTL and data, its length filled in afterwards. */
        fun rr(type: Int, data: DnsWriter.() -> Unit) {
            u16(type); u16(0x8001); u16(0); u16(120)
            val at = size
            u16(0)
            data()
            val len = size - at - 2
            b[at] = (len shr 8).toByte(); b[at + 1] = len.toByte()
        }
        fun bytes() = b.toByteArray()
    }

    @Test
    fun questionsAreLegacyUnicastQueries() {
        val q = Mdns.query(listOf("_googlecast._tcp.local" to Mdns.PTR, Mdns.reverse("192.168.1.23") to Mdns.PTR))
        val m = Mdns.parse(q)!!
        assertFalse(m.response)
        assertEquals(listOf("_googlecast._tcp.local", "23.1.168.192.in-addr.arpa"), m.questions)
        // Plain class IN: sent from any port but 5353, responders answer straight back to it.
        assertEquals(0, q[q.size - 2].toInt()); assertEquals(1, q[q.size - 1].toInt())
        assertEquals("192.168.1.23", Mdns.ipOfReverse("23.1.168.192.in-addr.arpa"))
        assertNull(Mdns.ipOfReverse("300.1.168.192.in-addr.arpa"))
        assertNull(Mdns.ipOfReverse("_googlecast._tcp.local"))
    }

    /** A Cast device's answer: its name is in TXT, its address behind the SRV target, not the sender's. */
    @Test
    fun castAnswerGivesItsNameAndAddress() {
        val w = DnsWriter()
        w.head(answers = 1, additional = 3)
        val typeAt = w.size
        w.name("_googlecast._tcp.local")
        val localAt = typeAt + 1 + "_googlecast".length + 1 + "_tcp".length
        var instanceAt = 0
        var hostAt = 0
        w.rr(Mdns.PTR) { instanceAt = size; label("Chromecast-0123456789abcdef0123456789abcdef"); ptr(typeAt) }
        w.ptr(instanceAt); w.rr(Mdns.SRV) { u16(0); u16(0); u16(8009); hostAt = size; label("a1b2c3"); ptr(localAt) }
        w.ptr(instanceAt); w.rr(Mdns.TXT) { label("fn=Salon"); label("md=Chromecast") }
        w.ptr(hostAt); w.rr(Mdns.A) { u8(192); u8(168); u8(1); u8(23) }
        val m = Mdns.parse(w.bytes())!!
        assertTrue(m.response)
        assertEquals(4, m.records.size)
        val s = Mdns.sightings(m, "192.168.1.99")
        val cast = s.single { it.service == "_googlecast._tcp" }
        assertEquals("192.168.1.23", cast.ip)
        assertEquals("Salon", cast.name)
        assertEquals(NameRank.Owner, cast.rank)
        assertTrue(s.any { it.ip == "192.168.1.23" && it.rank == NameRank.Host })
        assertTrue(s.none { it.ip == "192.168.1.99" })
    }

    /** Asked for the name of an address, an Apple device (or its sleep proxy) answers with its host name. */
    @Test
    fun reverseAnswerNamesTheAddress() {
        val w = DnsWriter()
        w.head(answers = 1)
        w.name("23.1.168.192.in-addr.arpa"); w.rr(Mdns.PTR) { name("iPhone-de-Lea.local") }
        val s = Mdns.sightings(Mdns.parse(w.bytes())!!, "192.168.1.23").single()
        assertEquals(LanSighting("192.168.1.23", LanVia.Mdns, name = "iPhone-de-Lea", rank = NameRank.Host), s)
    }

    @Test
    fun serviceWithoutItsAddressIsTheSenders() {
        val w = DnsWriter()
        w.head(answers = 1)
        val typeAt = w.size
        w.name("_companion-link._tcp.local"); w.rr(Mdns.PTR) { label("Léa's iPhone"); ptr(typeAt) }
        val s = Mdns.sightings(Mdns.parse(w.bytes())!!, "192.168.1.40").single()
        assertEquals("192.168.1.40", s.ip)
        assertEquals("Léa's iPhone", s.name)
        assertEquals(NameRank.Owner, s.rank)
        assertEquals("_companion-link._tcp", s.service)
    }

    @Test
    fun serviceListGivesTheTypesToAskFor() {
        val w = DnsWriter()
        w.head(answers = 1)
        w.name(Mdns.SERVICES); w.rr(Mdns.PTR) { name("_spotify-connect._tcp.local") }
        val m = Mdns.parse(w.bytes())!!
        assertEquals(listOf("_spotify-connect._tcp"), Mdns.types(m))
        assertTrue(Mdns.sightings(m, "192.168.1.50").isEmpty())
        // A query carries no news (its known answers may be stale): only its sender counts.
        assertTrue(Mdns.sightings(Mdns.parse(Mdns.query(listOf(Mdns.SERVICES to Mdns.PTR)))!!, "192.168.1.50").isEmpty())
    }

    @Test
    fun brokenPacketsAreDropped() {
        assertNull(Mdns.parse(ByteArray(5)))
        // A name pointing at itself.
        val loop = DnsWriter().apply { head(answers = 1); ptr(12); rr(Mdns.A) { u8(1); u8(2); u8(3); u8(4) } }.bytes()
        assertNull(Mdns.parse(loop))
        // Data longer than the packet.
        val cut = DnsWriter().apply { head(answers = 1); name("a.local"); rr(Mdns.A) { u8(1); u8(2); u8(3); u8(4) } }.bytes()
        assertNull(Mdns.parse(cut.copyOf(cut.size - 2)))
        val rnd = Random(7)
        repeat(3000) { Mdns.parse(ByteArray(rnd.nextInt(0, 120)) { rnd.nextInt().toByte() }) }
    }

    @Test
    fun namesWorthShowing() {
        assertEquals("Salon", Mdns.readable("Salon"))
        assertNull(Mdns.readable("0123456789abcdef0123"))
        assertNull(Mdns.readable("aa:bb:cc:dd:ee:ff"))
        assertNull(Mdns.readable("3f2504e0-4f89-11d3-9a0c-0305e82c3301"))
        assertEquals("Cuisine", Mdns.instanceName("AABBCCDDEEFF@Cuisine", "_raop._tcp", emptyMap()).first)
        assertEquals("Salon", Mdns.instanceName("70-35-60-63.1 Salon", "_sleep-proxy._udp", emptyMap()).first)
        assertEquals("Google-Nest-Mini", Mdns.instanceName("Google-Nest-Mini-0123456789abcdef0123456789abcdef", "_googlecast._tcp", emptyMap()).first)
        assertNull(Mdns.instanceName("40:B0:76:11:22:33@fe80::1", "_apple-mobdev2._tcp", emptyMap()).first)
        assertEquals("salon-pc", Mdns.instanceName("salon-pc [9a:a1:48:8d:11:e1]", "_workstation._tcp", emptyMap()).first)
    }

    @Test
    fun wsDiscoveryAndSsdpTellWhatADeviceIs() {
        val probe = String(Wsd.probe("1234"), Charsets.UTF_8)
        assertTrue("discovery/Probe" in probe && "urn:uuid:1234" in probe)
        assertEquals("_workstation._wsd", Wsd.service("<wsd:Types>wsdp:Device pub:Computer</wsd:Types>"))
        assertEquals("_printer._wsd", Wsd.service("<d:Types>wsdp:Device wprt:PrintDeviceType</d:Types>"))
        assertEquals("_onvif._wsd", Wsd.service("<Types>dn:NetworkVideoTransmitter tds:Device</Types>"))
        assertNull(Wsd.service("<wsd:Hello/>"))
        assertEquals("_upnp-media", ssdpService("HTTP/1.1 200 OK\r\nST: urn:dial-multiscreen-org:service:dial:1\r\n"))
        assertEquals("_sonos", ssdpService("NOTIFY * HTTP/1.1\r\nNT: urn:schemas-upnp-org:device:ZonePlayer:1\r\n"))
        assertNull(ssdpService("HTTP/1.1 200 OK\r\nST: upnp:rootdevice\r\n"))
    }

    @Test
    fun pingSocketEcho() {
        val e = Icmp.echo(3)
        assertEquals(8, e[0].toInt())
        assertEquals(3, Icmp.seq(e))
        val reply = e.copyOf().also { it[0] = 0 }
        assertTrue(Icmp.isReply(reply, reply.size))
        assertFalse(Icmp.isReply(e, e.size))
    }

    /** What the new answers say a device is. */
    @Test
    fun deviceKinds() {
        assertEquals(LanCategory.Media, LanDevice("192.168.1.5", services = setOf("_upnp-media")).kind.third)
        assertEquals(Sym.Laptop, LanDevice("192.168.1.6", services = setOf("_workstation._wsd")).kind.first)
        assertEquals(Sym.Print, LanDevice("192.168.1.7", services = setOf("_printer._wsd")).kind.first)
        // A Mac receives AirPlay too: its name tells it from a TV.
        assertEquals(Sym.Laptop, LanDevice("192.168.1.8", mdnsName = "MacBook Pro de Léa", services = setOf("_airplay._tcp")).kind.first)
        assertEquals(Sym.Tv, LanDevice("192.168.1.9", mdnsName = "Salon", services = setOf("_airplay._tcp")).kind.first)
        assertEquals(Sym.Smartphone, LanDevice("192.168.1.10", services = setOf("_apple-mobdev2._tcp")).kind.first)
    }

    @Test
    fun localAddresses() {
        assertTrue(LanTarget.isLan("192.168.1.5"))
        assertTrue(LanTarget.isLan("10.20.30.40"))
        assertFalse(LanTarget.isLan("169.254.3.4"))
        assertFalse(LanTarget.isLan("8.8.8.8"))
        assertFalse(LanTarget.isLan("not an address"))
    }

    /** A real sweep of this machine: its closed ports refuse the connections, so it is found, at once. */
    @Test
    fun sweepFindsWhatAnswers() {
        val seen = mutableListOf<LanSighting>()
        var last = 0f
        val t0 = System.currentTimeMillis()
        val r = LanSweep(
            listOf("127.0.0.1"), null, { true }, { true }, listen = false, reverse = false, iface = null,
            onSighting = { seen += it }, onProgress = { last = it },
        ).run()
        assertTrue(seen.any { it.ip == "127.0.0.1" && it.via == LanVia.Tcp && it.ms != null })
        assertEquals(0, r.tried)
        assertTrue(r.silent.isEmpty())
        assertEquals(1f, last)
        assertTrue(System.currentTimeMillis() - t0 < 8000)
    }

    /** What is out of the scan is not reported, however loud. */
    @Test
    fun sweepKeepsToItsScope() {
        val seen = mutableListOf<LanSighting>()
        LanSweep(
            listOf("127.0.0.1"), null, { false }, { false }, listen = false, reverse = false, iface = null, untilFound = true,
            onSighting = { seen += it },
        ).run()
        assertTrue(seen.isEmpty())
    }
}
