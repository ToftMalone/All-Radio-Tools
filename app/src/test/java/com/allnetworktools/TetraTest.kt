package com.allnetworktools

import com.allnetworktools.data.sdr.Tetra
import com.allnetworktools.data.sdr.TetraDemod
import com.allnetworktools.data.sdr.TetraEvent
import com.allnetworktools.data.sdr.TetraProof

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class TetraTest {
    private val sync = Tetra.Sync(colour = 13, timeslot = 1, frame = 18, multiframe = 5, mcc = 208, mnc = 1234)

    @Test fun motherCodeMatchesMayhemTable() {
        // next_output of Mayhem's tetra_viterbi.cpp
        val table = arrayOf(intArrayOf(0, 15), intArrayOf(11, 4), intArrayOf(6, 9), intArrayOf(13, 2), intArrayOf(5, 10), intArrayOf(14, 1), intArrayOf(3, 12), intArrayOf(8, 7),
            intArrayOf(15, 0), intArrayOf(4, 11), intArrayOf(9, 6), intArrayOf(2, 13), intArrayOf(10, 5), intArrayOf(1, 14), intArrayOf(12, 3), intArrayOf(7, 8))
        for (s in 0 until 16) for (u in 0..1) assertEquals("state $s bit $u", table[s][u], Tetra.outputs(s, u))
    }

    @Test fun blocksRoundTripAndCorrectErrors() {
        val rnd = Random(3)
        for (t in listOf(Tetra.BSCH, Tetra.SCH_HD, Tetra.SCH_F)) {
            val info = IntArray(t.type1) { rnd.nextInt(2) }
            val coded = Tetra.encodeBlock(t, info, 0x1234567)
            assertEquals(t.type5, coded.size)
            // A few bit errors spread over the block are corrected.
            for (k in 0 until coded.size / 40) coded[(k * 37 + 5) % coded.size] = coded[(k * 37 + 5) % coded.size] xor 1
            assertTrue(Tetra.decodeBlock(t, coded, 0x1234567)!!.contentEquals(info))
            // The wrong scrambling fails the CRC.
            assertNull(Tetra.decodeBlock(t, Tetra.encodeBlock(t, info, 0x1234567), 3))
        }
    }

    @Test fun syncParsesBack() {
        val b = Tetra.decodeBlock(Tetra.BSCH, Tetra.encodeBlock(Tetra.BSCH, Tetra.syncBits(sync), Tetra.SCRAMB_BSCH), Tetra.SCRAMB_BSCH)
        assertEquals(sync, Tetra.parseSync(b!!))
    }

    private fun sysInfo(la: Int, enc: Boolean): IntArray {
        val b = IntArray(124)
        b[0] = 1; b[1] = 0 // MAC-BROADCAST
        for (i in 0 until 14) b[82 + i] = (la shr (13 - i)) and 1
        b[122] = if (enc) 1 else 0
        return b
    }

    private fun stream(slots: Int, offsetHz: Double = 0.0, noise: Float = 0f): Pair<FloatArray, FloatArray> {
        val sc = Tetra.cellScrambling(sync.mcc, sync.mnc, sync.colour)
        val bits = ArrayList<Int>()
        for (s in 0 until slots) {
            val slot = if (s % 18 == 3) Tetra.syncSlot(sync, sysInfo(4321, true), Random(s.toLong()))
            else Tetra.normalSlot(sc, null, sysInfo(4321, true), Random(s.toLong()))
            slot.forEach { bits += it }
        }
        val (re, im) = Tetra.modulate(bits.toIntArray(), TetraDemod.SPS, offsetHz)
        if (noise > 0f) { val r = Random(9); for (i in re.indices) { re[i] += noise * r.nextGaussian().toFloat(); im[i] += noise * r.nextGaussian().toFloat() } }
        return re to im
    }

    @Test fun demodulatorFindsTheCellAndDecodesItsBlocks() {
        val events = ArrayList<TetraEvent>()
        val d = TetraDemod { events += it }
        val (re, im) = stream(60, offsetHz = 300.0, noise = 0.05f)
        d.feed(re, im, re.size)
        val cell = events.filterIsInstance<TetraEvent.Cell>().firstOrNull()
        assertNotNull(cell)
        assertEquals(208, cell!!.sync.mcc)
        assertEquals(1234, cell.sync.mnc)
        val blocks = events.filterIsInstance<TetraEvent.Block>()
        assertTrue("blocks ${blocks.size}", blocks.count { it.ok } >= 40)
        assertTrue(blocks.count { !it.ok } <= 2)
        assertEquals(Tetra.Mac.SysInfo(4321, true), blocks.first { it.ok }.mac)
    }

    @Test fun proofFindsTetraNotNoise() {
        val (re, im) = stream(20, offsetHz = -400.0, noise = 0.1f)
        assertTrue(TetraProof.count(re, im, re.size) >= 8)
        val r = Random(4)
        val nr = FloatArray(re.size) { r.nextGaussian().toFloat() }
        val ni = FloatArray(re.size) { r.nextGaussian().toFloat() }
        assertTrue(TetraProof.count(nr, ni, nr.size) <= 1)
    }

    /** The whole chain from the radio's bytes: tuned a quarter of the rate below, the carrier 1.5 kHz off. */
    @Test fun receiverFromRadioBytes() {
        val rate = com.allnetworktools.data.sdr.TetraReceiver.SAMPLE_RATE
        val sps = rate / Tetra.SYMBOL_RATE
        val sc = Tetra.cellScrambling(sync.mcc, sync.mnc, sync.colour)
        val bits = (0 until 40).flatMap { s ->
            (if (s % 18 == 2) Tetra.syncSlot(sync, sysInfo(77, false), Random(s.toLong())) else Tetra.normalSlot(sc, null, sysInfo(77, false), Random(s.toLong()))).toList()
        }.toIntArray()
        val (re, im) = Tetra.modulate(bits, sps, rate / 4.0 + 1_500.0)
        val peak = re.indices.maxOf { kotlin.math.hypot(re[it].toDouble(), im[it].toDouble()) }
        val r = Random(7)
        val bytes = ByteArray(2 * re.size)
        for (i in re.indices) {
            bytes[2 * i] = (re[i] / peak * 50 + r.nextGaussian() * 3).toInt().coerceIn(-127, 127).toByte()
            bytes[2 * i + 1] = (im[i] / peak * 50 + r.nextGaussian() * 3).toInt().coerceIn(-127, 127).toByte()
        }
        val events = ArrayList<com.allnetworktools.data.sdr.TetraEvent>()
        val rx = com.allnetworktools.data.sdr.TetraReceiver { events += it }
        var off = 0
        while (off < bytes.size) { val n = minOf(131072, bytes.size - off); rx.feed(bytes.copyOfRange(off, off + n), n); off += n }
        assertEquals(1234, events.filterIsInstance<com.allnetworktools.data.sdr.TetraEvent.Cell>().first().sync.mnc)
        val blocks = events.filterIsInstance<com.allnetworktools.data.sdr.TetraEvent.Block>()
        assertTrue("ok ${blocks.count { it.ok }} bad ${blocks.count { !it.ok }}", blocks.count { it.ok } >= 25)
        assertEquals(Tetra.Mac.SysInfo(77, false), blocks.first { it.ok }.mac)
    }
}
