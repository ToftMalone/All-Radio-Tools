package com.allnetworktools

import com.allnetworktools.data.Gateways
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class GatewaysTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun skipsTheAnyAddressRoute() {
        // issue #34: a default route through 0.0.0.0 listed before the real one
        val routes = listOf(true to ip("0.0.0.0"), false to ip("192.168.15.0"), true to ip("192.168.15.1"), true to ip("fe80::1"))
        assertEquals("192.168.15.1", Gateways.ipv4(routes))
    }

    @Test
    fun fallsBackToTheLease() {
        // 192.168.15.1 as the DHCP lease stores it (little-endian)
        val lease = 192 or (168 shl 8) or (15 shl 16) or (1 shl 24)
        assertEquals("192.168.15.1", Gateways.ipv4(listOf(true to ip("0.0.0.0")), lease))
        assertNull(Gateways.ipv4(emptyList(), 0))
        assertNull(Gateways.ipv4OfLease(0))
    }
}
