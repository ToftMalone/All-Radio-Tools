package com.allnetworktools

import com.allnetworktools.data.sdr.DjiFlightTracker
import com.allnetworktools.data.sdr.DroneIdPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DroneID content, on frames from the recordings Ruhr-Universität Bochum made public (their serial numbers were altered). */
class DroneIdPacketTest {
    private fun hex(s: String) = ByteArray(173).also { b -> s.chunked(2).forEachIndexed { i, x -> b[i] = x.toInt(16).toByte() } }
    private val flying = "5810026e03f31f53656375726553746f726167653f0000135b1300e8028900810012000000f9ff00000442dc12016180010000fc3a730009af1100105b1300eb0289003f00000000000000000000000000000000000000000035c9"
    private val noFix = "5810021203131f5379735365635761734865726520000000000000000000000000000000000000000067255429bad57f0100001e038900195a130000000000000000003f00000000000000000000000000000000000000000057f5"

    @Test fun aMini2InFlight() {
        val f = DroneIdPacket.parse(hex(flying)) as DroneIdPacket.Flight
        assertEquals("SecureStorage?", f.serial)
        assertEquals("Mini 2", f.model)
        assertEquals(51.446889, f.lat!!, 1e-5)
        assertEquals(7.267964, f.lon!!, 1e-5)
        assertEquals(129.0, f.altitudeM!!, 0.0)
        assertEquals(1.8, f.heightM!!, 1e-9)
        assertEquals(0.07, f.speedMs, 1e-9)
        assertEquals(169.0, f.headingDeg, 1e-9)
        assertEquals(43.268283, f.pilotLat!!, 1e-5)
        assertEquals(6.640128, f.pilotLon!!, 1e-5)
        assertEquals(51.446906, f.homeLat!!, 1e-5)
        assertEquals(7.267947, f.homeLon!!, 1e-5)
        assertTrue(f.motorsOn && f.inAir)
    }

    @Test fun aMini2WithoutPosition() {
        val f = DroneIdPacket.parse(hex(noFix)) as DroneIdPacket.Flight
        assertEquals("SysSecWasHere", f.serial)
        assertNull(f.lat); assertNull(f.lon); assertNull(f.homeLat); assertNull(f.altitudeM)
        assertEquals(51.447198, f.pilotLat!!, 1e-5)
        assertTrue(f.motorsOn)
        assertFalse(f.inAir)
    }

    @Test fun whatIsNotOneIsLeft() {
        assertNull(DroneIdPacket.parse(ByteArray(173)))
        assertNull(DroneIdPacket.parse(hex(flying).also { it[30] = 7 }))
        assertNull(DroneIdPacket.parse(ByteArray(173) { -1 }))
        val b = ByteArray(173)
        b[0] = 0x87.toByte(); b[1] = 0x10
        "INFP".toByteArray().copyInto(b, 2)
        for (i in 6 until 0x88) b[i] = (i * 91).toByte()
        val c = DroneIdPacket.crc16(b, 0x88)
        b[0x88] = c.toByte(); b[0x89] = (c shr 8).toByte()
        assertEquals(DroneIdPacket.Encrypted, DroneIdPacket.parse(b))
    }

    @Test fun flightsAreKeptBySerial() {
        val t = DjiFlightTracker()
        t.add(DroneIdPacket.parse(hex(flying))!!, 2444.5, 20.0, 1_000)
        t.add(DroneIdPacket.Serial("SecureStorage?"), 2429.5, 21.0, 2_000)
        t.add(DroneIdPacket.parse(hex(noFix))!!, 2444.5, 9.0, 3_000)
        val l = t.list(4_000)
        assertEquals(listOf("SysSecWasHere", "SecureStorage?"), l.map { it.serial })
        assertEquals("DJI Mini 2", l[1].name)
        assertEquals(2, l[1].messages)
        assertTrue(l[1].asDrone().located)
        assertTrue(t.list(400_000).isEmpty())
    }
}
