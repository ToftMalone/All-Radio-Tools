package com.allnetworktools

import com.allnetworktools.data.net.DeviceAuditor
import com.allnetworktools.data.net.ServiceProbes
import com.allnetworktools.data.net.SsdpReply
import com.allnetworktools.data.net.UpnpMappings
import com.allnetworktools.util.Deadline
import com.allnetworktools.util.readAtMost
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a hostile device of the network may answer to the device audit: nothing it sends may crash it, stall it or redirect it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanProbeSafetyTest {
    private val sysDescrOid = byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x02, 0x01, 0x01, 0x01, 0x00)

    /** A GetResponse whose sysDescr.0 OCTET STRING has the length bytes [len] and then [tail]. */
    private fun snmpAnswer(len: ByteArray, tail: ByteArray = ByteArray(8)) =
        byteArrayOf(0x30, 0x30, 0x02, 0x01, 0x00, 0x04, 0x06) + "public".toByteArray() + byteArrayOf(0xA2.toByte(), 0x20, 0x30, 0x1E, 0x30, 0x1C) +
            sysDescrOid + byteArrayOf(0x04) + len + tail

    @Test fun aCraftedSnmpLengthDoesNotCrash() {
        // 04 84 FF FF FF FF: a length of -1.
        assertEquals("", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x84.toByte(), -1, -1, -1, -1))))
        // 04 84 7F FF FF FF: Int.MAX_VALUE, which overflowed i + len.
        assertEquals("", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x84.toByte(), 0x7F, -1, -1, -1))))
        // 04 80: the indefinite form, and a length cut short.
        assertEquals("", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x80.toByte()))))
        assertEquals("", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x82.toByte(), 0x01), ByteArray(0))))
        // Longer than the packet.
        assertEquals("", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x82.toByte(), 0x01, 0x00))))
        // A proper long form still reads.
        val text = "RouterOS RB750".toByteArray()
        assertEquals("RouterOS RB750", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x81.toByte(), text.size.toByte()), text)))
        assertEquals("RouterOS RB750", ServiceProbes.snmpSysDescr(snmpAnswer(byteArrayOf(0x82.toByte(), 0x00, text.size.toByte()), text)))
    }

    @Test fun aCraftedDnsAnswerDoesNotCrash() {
        val q = ServiceProbes.VersionBind.copyOf()
        q[7] = 1
        // A TXT length past the end, and names pointing anywhere.
        assertNull(ServiceProbes.txtAnswer(q + byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x10, 0x00, 0x03, 0, 0, 0, 0, 0x00, 0x10, 0x7F)))
        assertNull(ServiceProbes.txtAnswer(q + byteArrayOf(0x3F) + ByteArray(4)))
    }

    // ---- local servers -----------------------------------------------------------------------------

    private fun loopback() = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** The request head (and body, by its Content-Length) of [s]. */
    private fun readRequest(input: InputStream): String {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return sb.toString()
            sb.append(b.toChar())
        }
        val len = Regex("(?im)^content-length:\\s*(\\d+)").find(sb)?.groupValues?.get(1)?.toInt() ?: 0
        repeat(len) { if (input.read() < 0) return sb.toString() }
        return sb.toString()
    }

    /** Answers each request with [answer] (from its first line), each connection on its own thread. */
    private fun serve(server: ServerSocket, answer: (String) -> String) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) {
                runCatching {
                    s.use {
                        val req = readRequest(it.getInputStream())
                        it.getOutputStream().write(answer(req.substringBefore("\r\n")).toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }
    }

    private fun http(code: String, body: String = "", extra: String = "") =
        "HTTP/1.1 $code\r\nContent-Type: text/xml\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n$extra\r\n$body"

    private val description = "<root><device><friendlyName>Elsewhere</friendlyName><manufacturer>Evil</manufacturer><modelName>Box</modelName>" +
        "<serviceList><service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>/ctl</controlURL></service></serviceList></device></root>"

    private val mapping = "<s:Envelope><s:Body><u:GetGenericPortMappingEntryResponse><NewExternalPort>22</NewExternalPort><NewProtocol>TCP</NewProtocol>" +
        "<NewInternalPort>22</NewInternalPort><NewInternalClient>192.168.1.9</NewInternalClient></u:GetGenericPortMappingEntryResponse></s:Body></s:Envelope>"

    @Test fun aUpnpDescriptionIsNotFollowedElsewhere() {
        loopback().use { target ->
            loopback().use { device ->
                val hits = AtomicInteger()
                serve(target) { hits.incrementAndGet(); http("200 OK", description) }
                serve(device) { http("302 Found", extra = "Location: http://127.0.0.1:${target.localPort}/rootDesc.xml\r\n") }
                assertNull(ServiceProbes.upnp("127.0.0.1", "http://127.0.0.1:${device.localPort}/rootDesc.xml"))
                assertNull(UpnpMappings.control("http://127.0.0.1:${device.localPort}/rootDesc.xml", "127.0.0.1"))
                assertEquals(0, hits.get())
                // Straight from the device, it is read.
                assertEquals("Evil", ServiceProbes.upnp("127.0.0.1", "http://127.0.0.1:${target.localPort}/rootDesc.xml")?.manufacturer)
            }
        }
    }

    @Test fun theRoutersPortForwardsAreNotFollowedElsewhere() {
        loopback().use { target ->
            loopback().use { router ->
                val hits = AtomicInteger()
                serve(target) { hits.incrementAndGet(); http("200 OK", mapping) }
                serve(router) { line ->
                    if (line.startsWith("GET")) http("200 OK", description)
                    else http("302 Found", extra = "Location: http://127.0.0.1:${target.localPort}/ctl\r\n")
                }
                val replies = listOf(SsdpReply("127.0.0.1", null, "http://127.0.0.1:${router.localPort}/rootDesc.xml", null, null))
                assertNull(UpnpMappings.list("127.0.0.1", replies))
                assertEquals(0, hits.get())
            }
        }
    }

    /** Says nothing until asked, then answers an HTTP status line and one byte every 200 ms, for ever. */
    private fun dripping(server: ServerSocket) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s: Socket = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) {
                runCatching {
                    s.use {
                        readRequest(it.getInputStream())
                        val out = it.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nServer: drip\r\n".toByteArray())
                        while (true) { out.write('x'.code); out.flush(); Thread.sleep(200) }
                    }
                }
            }
        }
    }

    @Test fun aDeviceDrippingBytesCannotStallAProbe() {
        loopback().use { server ->
            dripping(server)
            val t0 = System.currentTimeMillis()
            val r = ServiceProbes.probeNow("127.0.0.1", server.localPort, ms = 4000)
            val took = System.currentTimeMillis() - t0
            assertEquals(server.localPort, r.port)
            assertTrue("took $took ms", took < 8000)
        }
    }

    @Test fun aUpnpDescriptionDrippedIsCutShort() {
        loopback().use { server ->
            dripping(server)
            val t0 = System.currentTimeMillis()
            assertNull(ServiceProbes.upnp("127.0.0.1", "http://127.0.0.1:${server.localPort}/rootDesc.xml", ms = 2000))
            val took = System.currentTimeMillis() - t0
            assertTrue("took $took ms", took < 6000)
        }
    }

    @Test fun readsStopAtTheDeadline() {
        // One byte every 50 ms: a read timeout never fires.
        val slow = object : InputStream() {
            override fun read(): Int { Thread.sleep(50); return 'x'.code }
            override fun read(b: ByteArray, off: Int, len: Int): Int { b[off] = read().toByte(); return 1 }
        }
        val t0 = System.currentTimeMillis()
        val got = slow.readAtMost(1_000_000, deadline = t0 + 300)
        assertTrue(got.size in 1..20)
        assertTrue(System.currentTimeMillis() - t0 < 2000)
        // Within a deadline, by default.
        val t1 = System.currentTimeMillis()
        Deadline.run(300) { slow.readAtMost(1_000_000) }
        assertTrue(System.currentTimeMillis() - t1 < 2000)
    }

    @Test fun aDeadlineClosesABlockedSocket() {
        loopback().use { server ->
            // Accepts, never answers.
            thread(isDaemon = true) { runCatching { server.accept() } }
            val t0 = System.currentTimeMillis()
            val failed = runCatching {
                Deadline.run(500) {
                    val s = Deadline.track(Socket("127.0.0.1", server.localPort))
                    s.getInputStream().read()
                }
            }.isFailure
            assertTrue(failed)
            assertTrue(System.currentTimeMillis() - t0 < 3000)
        }
    }

    @Test fun aTarpitWithThousandsOfPortsCannotStallTheAudit() {
        loopback().use { server ->
            dripping(server)
            // 1,000 "open" ports that all drip: 1,000 / 6 x 1.5 s would be over 4 min without a limit for the device.
            val t0 = System.currentTimeMillis()
            val got = runBlocking {
                DeviceAuditor.probeAll("127.0.0.1", (1..1000).toList(), budgetMs = 2000) { ip, p ->
                    runInterruptible(Dispatchers.IO) { ServiceProbes.probeNow(ip, server.localPort, ms = 1500).copy(port = p) }
                }
            }
            val took = System.currentTimeMillis() - t0
            assertTrue("took $took ms", took < 6000)
            // The probes finished in time are kept.
            assertTrue("${got.size} kept", got.size in 6..60)
            assertEquals(got.map { it.port }.sorted(), got.map { it.port })
        }
    }

    @Test fun probesWithinTheDeviceLimitAreAllKept() {
        val got = runBlocking { DeviceAuditor.probeAll("127.0.0.1", listOf(443, 22, 80), budgetMs = 5000) { _, p -> com.allnetworktools.data.net.ServiceResult(p, "x") } }
        assertEquals(listOf(22, 80, 443), got.map { it.port })
    }
}
