package com.allnetworktools

import com.allnetworktools.data.sdr.DjiDetection
import com.allnetworktools.data.sdr.DjiFlight
import com.allnetworktools.data.sdr.DjiLink
import com.allnetworktools.data.sdr.Held
import com.allnetworktools.data.sdr.LinkSighting
import com.allnetworktools.data.sdr.djiDrones
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DjiDronesTest {
    private fun link(khz: Int, mhz: Double, at: Long = 10) = DjiLink(LinkSighting(mhz, 1.0, khz, 10.0, 12.0), listOf(1.0), 1, at)
    private fun flight(s: String) = DjiFlight(s, null, 2444.5, listOf(9.0), 1, 2, 20)
    private fun id(encrypted: Boolean, confirmed: Boolean = true) = DjiDetection(3, confirmed, 2429.5, 8.0, listOf(8.0), listOf(2429.5), 3, 30, encrypted)

    @Test fun oneDroneHeardInSeveralWaysIsOneLine() {
        val d = djiDrones(emptyList(), listOf(link(30, 2440.0, 5), link(30, 5790.0)), id(true)).single()
        assertEquals(listOf(24, 58), d.bands)
        assertEquals(5790.0, d.lastMhz, 0.0)
        assertTrue(d.encrypted)
        assertEquals(1L, d.firstSeenMs)
        assertEquals(30L, d.lastSeenMs)
        // The link of its generation belongs to the drone that says who it is, and its unread bursts too.
        val f = djiDrones(listOf(flight("A")), listOf(link(15, 5790.0)), id(false)).single()
        assertEquals("A", f.key)
        assertEquals(1, f.links.size)
    }

    @Test fun twoGenerationsAreTwoDrones() {
        assertEquals(setOf(15, 30), djiDrones(emptyList(), listOf(link(30, 5200.0), link(15, 5790.0)), null).map { it.spacingKHz }.toSet())
        assertEquals(2, djiDrones(listOf(flight("A")), listOf(link(30, 5200.0)), id(true)).size)
        assertEquals(2, djiDrones(listOf(flight("A"), flight("B")), listOf(link(15, 5790.0)), null).size)
        assertTrue(djiDrones(emptyList(), emptyList(), id(false, confirmed = false)).isEmpty())
        assertEquals("dji-id", djiDrones(emptyList(), emptyList(), id(false)).single().key)
    }

    @Test fun whatIsLostStaysAWhileAndComesBackAsItself() {
        val h = Held<DjiLink>({ it.lastSeenMs }, { a, b -> a.last.spacingKHz == b.last.spacingKHz }) { a, b -> b.copy(firstSeenMs = minOf(a.firstSeenMs, b.firstSeenMs)) }
        h.update(listOf(link(30, 5200.0, 1_000)), 1_000)
        assertEquals(1, h.update(emptyList(), 100_000).size)
        val back = h.update(listOf(link(30, 5210.0, 150_000).copy(firstSeenMs = 140_000)), 150_000).single()
        assertEquals(1L, back.firstSeenMs)
        assertEquals(5210.0, back.last.centreMhz, 0.0)
        assertTrue(h.update(emptyList(), 400_000).isEmpty())
    }
}
