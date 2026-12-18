package com.allnetworktools

import com.allnetworktools.data.sdr.Tetra
import com.allnetworktools.data.sdr.TetraDemod
import com.allnetworktools.data.sdr.TetraEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * TETRA downlink in noise: how many of a cell's signalling blocks are read as the carrier weakens. Blocks are decoded
 * with soft decisions, and once the cell's synchronisation burst gave the slot timing a training sequence is taken with
 * a few more errors where a slot's lies.
 */
class TetraSensitivityTest {
    private val sync = Tetra.Sync(colour = 13, timeslot = 1, frame = 18, multiframe = 5, mcc = 208, mnc = 1234)

    private fun sysInfo(): IntArray { val b = IntArray(124); b[0] = 1; for (i in 0 until 14) b[82 + i] = (4321 shr (13 - i)) and 1; return b }

    private fun slots(n: Int): IntArray {
        val sc = Tetra.cellScrambling(sync.mcc, sync.mnc, sync.colour)
        val bits = ArrayList<Int>()
        for (s in 0 until n) (if (s % 18 == 3) Tetra.syncSlot(sync, sysInfo(), Random(s.toLong())) else Tetra.normalSlot(sc, null, sysInfo(), Random(s.toLong()))).forEach { bits += it }
        return bits.toIntArray()
    }

    /**
     * The events of [slots] slots (one synchronisation burst every 18) under complex noise of rms [noise] per component
     * (the burst's symbols have unit energy at 4 samples each), then [tail] samples of noise alone.
     */
    private fun events(slots: Int, noise: Float, seed: Long, tail: Int = 4000): List<TetraEvent> {
        val (re0, im0) = Tetra.modulate(slots(slots), TetraDemod.SPS, 250.0)
        val re = re0.copyOf(re0.size + tail); val im = im0.copyOf(im0.size + tail)
        val r = Random(seed)
        for (i in re.indices) { re[i] += noise * r.nextGaussian().toFloat(); im[i] += noise * r.nextGaussian().toFloat() }
        val events = ArrayList<TetraEvent>()
        val d = TetraDemod { events += it }
        d.feed(re, im, re.size)
        d.feed(FloatArray(4000), FloatArray(4000), 4000)
        return events
    }

    private fun ok(e: List<TetraEvent>) = e.filterIsInstance<TetraEvent.Block>().count { it.ok && it.counted }

    /**
     * 180 slots, Es/N0 about 6.4 dB (noise 0.34): 22 and 31 of them were read with hard decisions and a training
     * sequence taken with one error at most, 118 and 117 now. At 0.30 (7.4 dB), seed 7: 163 now. Half the blocks are
     * read at about 1.5 dB less signal than before (noise 0.35 against 0.30).
     */
    @Test fun weakCellIsRead() {
        val at34 = (1..2).map { ok(events(180, 0.34f, it.toLong())) }
        println("TETRA 0.34: $at34 of 180")
        assertTrue("0.34: $at34", at34.all { it >= 110 })
        val at30 = ok(events(180, 0.30f, 7))
        println("TETRA 0.30: $at30 of 180")
        assertTrue("0.30: $at30", at30 >= 155)
    }

    /**
     * Once the slot timing is known, ten seconds of noise alone give no block, no cell and no traffic, and hardly any
     * damaged block: the looser training check is off once nothing decodes, and a burst it let through is passed on
     * only when its block decodes (it gave some 40 traffic events and 55 damaged blocks before).
     */
    @Test fun noiseAfterTheCellGivesNothing() {
        for (seed in 1..3L) {
            val e = events(40, 0.05f, seed, tail = 72_000 * 10)
            val blocks = e.filterIsInstance<TetraEvent.Block>()
            val bad = blocks.count { !it.ok && it.counted }
            println("TETRA noise, seed $seed: ${e.count { it is TetraEvent.Traffic }} traffic, $bad damaged")
            assertEquals(0, e.count { it is TetraEvent.Traffic })
            assertTrue("damaged $bad", bad <= 20)
            // 40 slots: three synchronisation bursts; what comes after the carrier is gone is nothing that passes a CRC.
            assertEquals(3, e.count { it is TetraEvent.Cell })
            assertTrue("intact ${blocks.count { it.ok }}", blocks.count { it.ok } <= 40)
            assertTrue(blocks.filter { it.ok }.all { it.mac == Tetra.Mac.SysInfo(4321, false) })
        }
    }
}
