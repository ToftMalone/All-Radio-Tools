package com.allnetworktools

import com.allnetworktools.data.sdr.Zigbee
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Thread15Test {
    private fun psdu(vararg b: Int): ByteArray {
        val d = ByteArray(b.size + 2) { if (it < b.size) b[it].toByte() else 0 }
        val c = Zigbee.crc16(d, b.size)
        d[b.size] = c.toByte(); d[b.size + 1] = (c shr 8).toByte()
        return d
    }

    @Test
    fun threadBeacon() {
        val name = "MyHome".toByteArray().map { it.toInt() } + List(10) { 0 }
        // beacon frame, source short address, PAN 0xFACE; superframe spec with association permit, no GTS, no pending
        val d = psdu(0x00, 0x80, 0x01, 0xCE, 0xFA, 0x00, 0x00, 0xFF, 0xCF, 0x00, 0x00, 0x03, 0x21, *name.toIntArray(), 0xDE, 0xAD, 0x00, 0xBE, 0xEF, 0x00, 0xCA, 0xFE)
        val f = Zigbee.parse(d)!!
        assertEquals("Thread beacon, network \"MyHome\", ext PAN DEAD00BEEF00CAFE, version 2, joining open", f.info)
    }

    @Test
    fun threadMleDiscovery() {
        // data frame, short addresses, no security; IPHC (link-local, NH), UDP NHC ports inline 19788 > 19788, checksum inline, MLE 0xFF + Discovery Request (16)
        val d = psdu(0x41, 0x88, 0x05, 0xCE, 0xFA, 0xFF, 0xFF, 0x01, 0x00,
            0x7E, 0x33, 0xF0, 0x4D, 0x4C, 0x4D, 0x4C, 0x12, 0x34, 0xFF, 0x10, 0x00, 0x00)
        val f = Zigbee.parse(d)!!
        assertTrue(f.info, f.info.startsWith("Thread 6LoWPAN IPHC, UDP 19788 > 19788 MLE, Discovery Request"))
    }

    @Test
    fun wirelessHart() {
        // advertise, broadcast, ASN 0x0000001234 (seq 0x34), join control, 15-channel map
        val d = psdu(0x41, 0x88, 0x34, 0x62, 0x1A, 0xFF, 0xFF, 0x01, 0x00, 0x39,
            0x34, 0x12, 0x00, 0x00, 0x00, 0x05, 0x0F, 0xFF, 0x7F, 0x00, 0x00, 0x11, 0x22, 0x33, 0x44)
        val f = Zigbee.parse(d)!!
        assertEquals("WirelessHART net 0x1A62: Advertise: ASN 4660, 15 channels, from 0x0001", f.info)
        val data = psdu(0x41, 0x88, 0x35, 0x62, 0x1A, 0x02, 0x00, 0x01, 0x00, 0x2F, 0x00, 0x10, 0x34, 0x12, 0x01, 0x00, 0x02, 0x00, 0x01, 0x00, 0x99, 0x11, 0x22, 0x33, 0x44)
        assertTrue(Zigbee.parse(data)!!.info.startsWith("WirelessHART net 0x1A62: Data (process data) 0x0001 > 0x0002, encrypted"))
    }
}
