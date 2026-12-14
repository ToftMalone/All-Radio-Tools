package com.allnetworktools

import com.allnetworktools.data.net.DnsClient
import com.allnetworktools.data.net.DnsType
import com.allnetworktools.data.net.lanResolverOrder
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class ReverseDnsTest {
    @Test
    fun reverseNameAndResolvers() {
        assertEquals("5.1.168.192.in-addr.arpa", DnsClient.reverseName("192.168.1.5"))
        // the router first, then private DNS servers only, no duplicates, no loopback, no 0.0.0.0
        assertEquals(listOf("192.168.15.1", "10.0.0.53"), lanResolverOrder("192.168.15.1", listOf("192.168.15.1", "8.8.8.8", "10.0.0.53", "127.0.0.1")))
        assertEquals(listOf("192.168.1.2"), lanResolverOrder("0.0.0.0", listOf("1.1.1.1", "192.168.1.2")))
    }

    @Test
    fun parsesAPtrAnswer() {
        // the question for 5.1.168.192.in-addr.arpa, and one PTR answer "nas-salon.lan" pointing back at it
        val q = DnsClient.query(DnsClient.reverseName("192.168.1.5"), DnsType.PTR)
        val out = ByteArrayOutputStream()
        out.write(q, 0, 2); out.write(byteArrayOf(0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0))
        out.write(q, 12, q.size - 12)
        out.write(byteArrayOf(0xC0.toByte(), 12, 0, 12, 0, 1, 0, 0, 0, 60))
        val name = byteArrayOf(9) + "nas-salon".toByteArray() + byteArrayOf(3) + "lan".toByteArray() + byteArrayOf(0)
        out.write(byteArrayOf(0, name.size.toByte())); out.write(name)
        val a = DnsClient.parse(out.toByteArray(), 1f)
        assertEquals("PTR", a.records.single().type)
        assertEquals("nas-salon.lan", a.records.single().value)
    }
}
