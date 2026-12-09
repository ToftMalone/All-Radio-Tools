package com.allnetworktools

import com.allnetworktools.data.sdr.Hfdl
import com.allnetworktools.data.sdr.HfdlDecoder
import com.allnetworktools.data.sdr.HfdlMessage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class HfdlTest {
    @Test
    fun fcsAndLayers() {
        assertEquals(0x906E, Hfdl.fcs("123456789".toByteArray()))
        for (m1 in 0..7) {
            val pos = Hfdl.interleave(m1)
            assertEquals(pos.size, pos.toSet().size)
        }
        val pdu = Hfdl.spdu(7, true, 1234, 0b1011)
        for (m1 in intArrayOf(0, 1, 2, 3)) {
            val r = Hfdl.rate(m1)
            val s = Hfdl.burstSymbols(m1, pdu)
            val scr = Hfdl.scrambler(r.blocks * Hfdl.DATA_LEN)
            val soft = FloatArray(Hfdl.codedBits(m1))
            var di = 0
            for (b in 0 until r.blocks) for (k in 0 until Hfdl.DATA_LEN) {
                val y = s[Hfdl.PREKEY + Hfdl.PRE_LEN + b * Hfdl.BLOCK_LEN + k] * scr[di].toFloat()
                Hfdl.softBits(r.bitsPerSym, y, 1f, soft, di * r.bitsPerSym); di++
            }
            val out = Hfdl.decodeSoft(m1, soft)
            assertTrue("rate $m1", pdu.contentEquals(out.copyOf(pdu.size)))
        }
    }

    @Test
    fun parsesPdus() {
        val sq = Hfdl.parse(Hfdl.spdu(7, true, 1234, 0b1011, other = listOf(Triple(3, true, 0b11))))!!.single()
        assertEquals(HfdlMessage.Kind.Squitter, sq.kind)
        assertEquals("Shannon", sq.station?.name)
        assertEquals(1234, sq.frameIndex)
        assertEquals(listOf(11384, 10081, 8843), sq.activeKhz)
        assertEquals(listOf(3 to listOf(17985, 15025)), sq.heard)

        val up = Hfdl.parse(Hfdl.mpduUp(7, 12, listOf(Hfdl.logonConfirm(0x4CA2B1, 12))))!!.single()
        assertEquals(HfdlMessage.Kind.LogonConfirm, up.kind)
        assertEquals(0x4CA2B1, up.icao)
        assertEquals(12, up.acId)

        val down = Hfdl.parse(Hfdl.mpduDown(7, 12, listOf(
            Hfdl.unnumbered(Hfdl.perfData("EI123", 53.25, -20.5, 3600 + 62, 7, 2)),
            Hfdl.unnumbered(Hfdl.acarsHfnpdu(".EI-ABC", "H1", '2', "M01AEI123 POS N53150W020300")),
        )))!!
        assertEquals(2, down.size)
        assertEquals(HfdlMessage.Kind.Performance, down[0].kind)
        assertEquals("EI123", down[0].flight)
        assertEquals(53.25, down[0].lat!!, 1e-3)
        assertEquals(-20.5, down[0].lon!!, 1e-3)
        assertEquals(3662, down[0].utcSec)
        assertEquals(HfdlMessage.Kind.Acars, down[1].kind)
        assertEquals("EI-ABC", down[1].acars?.registration)
        assertEquals("H1", down[1].acars?.label)

        val broken = Hfdl.spdu(7, true, 1, 1).also { it[10] = 1 }
        assertNull(Hfdl.parse(broken))
    }

    @Test
    fun decodesBursts() {
        val got = ArrayList<HfdlMessage>()
        val dec = HfdlDecoder(8942) { got.add(it) }
        val rnd = Random(5)
        val bursts = listOf(
            0 to Hfdl.spdu(7, true, 321, 0b101),
            2 to Hfdl.mpduDown(7, 12, listOf(Hfdl.unnumbered(Hfdl.perfData("EI123", 53.25, -20.5, 3600, 7, 2)))),
            1 to Hfdl.mpduUp(7, 12, listOf(Hfdl.logonConfirm(0x4CA2B1, 12))),
        )
        for ((i, b) in bursts.withIndex()) {
            val (re, im) = Hfdl.modulate(b.first, b.second, offsetHz = 37.0 - 20 * i, lead = 0.3 + 0.1 * i)
            for (k in re.indices) { re[k] += (rnd.nextFloat() - 0.5f) * 0.12f; im[k] += (rnd.nextFloat() - 0.5f) * 0.12f }
            var off = 0
            while (off < re.size) {
                val n = minOf(1000, re.size - off)
                dec.feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n)
                off += n
            }
        }
        val tail = FloatArray(12_000)
        dec.feed(tail, tail.copyOf(), tail.size)
        assertEquals(3, got.size)
        assertEquals(HfdlMessage.Kind.Squitter, got[0].kind)
        assertEquals(321, got[0].frameIndex)
        assertEquals(300, got[0].bps)
        assertEquals(HfdlMessage.Kind.Performance, got[1].kind)
        assertEquals(1200, got[1].bps)
        assertNotNull(got[1].lat)
        assertEquals(HfdlMessage.Kind.LogonConfirm, got[2].kind)
        assertEquals(0x4CA2B1, got[2].icao)
        assertEquals(8942, got[2].freqKhz)
    }
}
