package com.allnetworktools

import com.allnetworktools.data.sdr.Tetra
import com.allnetworktools.data.sdr.TetraBlocks
import com.allnetworktools.data.sdr.TetraDemod
import com.allnetworktools.data.sdr.TetraEvent
import com.allnetworktools.data.sdr.TetraReceiver
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.SplittableRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * TETRA downlink in noise: how many of a cell's signalling blocks are read as the carrier weakens. The symbols are read
 * on a followed phase, the steps between them and the block's code in turns.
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
     * read at about 1.5 dB less signal than before (noise 0.35 against 0.30). On a followed phase: 176 and 177, and
     * 177.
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
     * damaged block: a slot counts only when its training sequence is there beyond doubt (it gave some 40 traffic
     * events and 55 damaged blocks at first).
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

    /**
     * The downlink of a cell as it is sent: in frame 18 the synchronisation burst with its frequency correction field,
     * its timeslot by the multiframe; half slots and full slots in turn elsewhere. Every block's location area is its
     * slot's number. [foreign]: the blocks of the other slots are of someone else, or encrypted.
     */
    private fun cell(from: Int, n: Int, foreign: Boolean = false): IntArray {
        val sc = Tetra.cellScrambling(sync.mcc, sync.mnc, sync.colour)
        val bits = IntArray(n * Tetra.SLOT_BITS)
        for (k in 0 until n) {
            val s = from + k; val r = Random(s.toLong())
            val tn = s % 4 + 1; val fn = s / 4 % 18 + 1; val mn = s / 72 % 60 + 1
            val full = s % 2 == 0
            val info = IntArray(if (full) Tetra.SCH_F.type1 else Tetra.SCH_HD.type1).also { b -> b[0] = 1; for (i in 0 until 14) b[82 + i] = (s shr (13 - i)) and 1 }
            val slot = when {
                fn == 18 && tn == 4 - (mn + 1) % 4 -> Tetra.syncSlot(Tetra.Sync(sync.colour, tn, fn, mn, sync.mcc, sync.mnc), info.copyOf(Tetra.SCH_HD.type1), r)
                    .also { b -> for (i in 0 until 80) b[Tetra.SB_BLOCK1 - 80 + i] = if (i < 8 || i >= 72) 1 else 0 }
                full -> Tetra.normalSlot(sc, info, null, r)
                else -> Tetra.normalSlot(sc, null, info, r)
            }
            if (foreign && fn != 18) for (i in 0 until 216) { slot[Tetra.NB_BLOCK1 + i] = r.nextInt(2); slot[Tetra.SB_BLOCK2 + i] = r.nextInt(2) }
            slot.copyInto(bits, k * Tetra.SLOT_BITS)
        }
        return bits
    }

    /**
     * What the receiver says of [bits] as the radio hands them over, the carrier [offHz] off tune at an Es/N0 of [esN0]
     * dB in noise of 20 steps rms, then [tail] seconds of noise alone. Only the timeslots up to [sent] are sent, and
     * the synchronisation bursts, each burst with a phase of its own.
     */
    private fun received(bits: IntArray, esN0: Double, offHz: Double = 0.0, seed: Long = 1, sent: Int = 4, tail: Double = 0.02, receiver: (TetraReceiver) -> Unit = {}): List<TetraEvent> {
        val sps = TetraReceiver.SAMPLE_RATE / Tetra.SYMBOL_RATE.toInt()
        val (re, im) = Tetra.modulate(bits, sps, offHz)
        val r = SplittableRandom(seed)
        val slot = sps * Tetra.SLOT_BITS / 2
        val on = BooleanArray(bits.size / Tetra.SLOT_BITS) { k -> k % 4 < sent || Tetra.Y_SYNC.indices.all { bits[k * Tetra.SLOT_BITS + Tetra.SB_BLOCK1 + 120 + it] == Tetra.Y_SYNC[it] } }
        // A symbol's energy is 1 in the samples of [Tetra.modulate], and that of the noise is its variance.
        val noise = 20.0; val amp = (noise * sqrt(2 * 10.0.pow(esN0 / 10))).toFloat()
        val n = re.size + (tail * TetraReceiver.SAMPLE_RATE).toInt()
        val buf = ByteArray(2 * n)
        var turn = 0; var was = true
        for (i in 0 until n) {
            var x = 0f; var y = 0f
            if (i < re.size) {
                val now = on[((i - 4 * sps).coerceAtLeast(0) / slot).coerceAtMost(on.size - 1)]
                if (now && !was) turn = r.nextInt(8)
                was = now
                if (now) { x = re[i] * amp; y = im[i] * amp }
            }
            // A quarter of the rate up, where the radio leaves the carrier.
            val a = PI / 2 * (i and 3) + PI / 4 * turn
            val c = cos(a).toFloat(); val s = sin(a).toFloat()
            buf[2 * i] = (x * c - y * s + noise * r.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
            buf[2 * i + 1] = (x * s + y * c + noise * r.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
        }
        val events = ArrayList<TetraEvent>()
        val rx = TetraReceiver { events += it }
        rx.feed(buf, buf.size)
        receiver(rx)
        return events
    }

    private fun areas(e: List<TetraEvent>) = e.filterIsInstance<TetraEvent.Block>().filter { it.ok }.flatMap { it.macs }.filterIsInstance<Tetra.Mac.SysInfo>().map { it.locationArea }

    /**
     * From the radio's bytes, half the blocks are read at an Es/N0 of 3.5 dB, where 6.3 to 6.8 were needed; and as well
     * with a crystal 20 ppm off (7.8 kHz at 390 MHz), where the channel's filter cut the carrier before it was centred
     * and blocks were lost at any level. Here at 5 dB: 139 to 141 of 142, where none was read before.
     */
    @Test fun weakCellIsReadOnAndOffTune() {
        for (off in listOf(0.0, 7_800.0, -7_800.0)) {
            val got = areas(received(cell(66, 144), 5.0, off)).distinct().count { it in 68 until 210 }
            println("TETRA 5 dB, $off Hz off: $got of 142")
            assertTrue("$off Hz off: $got", got >= 130)
        }
    }

    /**
     * Six seconds of a cell at 1.5 dB, where few synchronisation bursts read alone: added up, they name it each time.
     * (Nothing was read before: half the cells were named in six seconds at some 4.3 dB.)
     */
    @Test fun theCellIsNamedFromSeveralBurstsTooWeakAlone() {
        val got = (1L..3L).map { received(cell(60, 72 * 6), 1.5, seed = it).filterIsInstance<TetraEvent.Cell>() }
        println("TETRA 1.5 dB, cells: ${got.map { it.size }}")
        assertTrue("${got.map { it.size }}", got.count { it.isNotEmpty() } >= 2)
        for (c in got.flatten()) assertEquals(listOf(208, 1234, 13, 18), listOf(c.sync.mcc, c.sync.mnc, c.sync.colour, c.sync.frame))
    }

    /**
     * A carrier sent in one slot of four, each burst with a phase of its own: the 71 blocks that follow the first
     * symbols are all read at 5 dB, where none was before, and at 25. The slots keep their place through the silences:
     * every synchronisation burst reads, and no traffic comes from a slot that was not sent.
     */
    @Test fun aCarrierThatStopsBetweenItsSlotsIsRead() {
        for (es in listOf(5.0, 25.0)) {
            val e = received(cell(68, 288), es, 3_000.0, sent = 1)
            val got = areas(e).distinct().count { it % 4 == 0 }
            val cells = e.count { it is TetraEvent.Cell }
            val traffic = e.count { it is TetraEvent.Traffic }
            println("TETRA one slot in four, $es dB: $got of 71, $cells cells, $traffic traffic")
            assertTrue("$es dB: $got", got >= 66)
            assertTrue("$es dB: $cells", cells >= if (es < 10) 3 else 4)
            assertEquals(0, traffic)
        }
    }

    /**
     * Twenty seconds of noise after a cell's last slot give nothing (13 damaged blocks and a traffic slot before); and
     * among six seconds of someone else's blocks, as an encrypted or a neighbour's would be, only the cell's own are
     * read, those of frame 18.
     */
    @Test fun nothingComesFromNoiseNorFromBlocksOfSomethingElse() {
        val noise = received(cell(68, 8), 15.0, tail = 20.0)
        println("TETRA noise: ${noise.groupingBy { it::class.simpleName }.eachCount()}")
        assertEquals(1, noise.count { it is TetraEvent.Cell })
        assertEquals(0, noise.count { it is TetraEvent.Traffic })
        assertTrue(noise.filterIsInstance<TetraEvent.Block>().let { b -> b.size <= 8 && b.all { it.ok } })
        val foreign = received(cell(68, 72 * 6, foreign = true), 6.0)
        println("TETRA foreign: ${areas(foreign).size} read, ${foreign.groupingBy { it::class.simpleName }.eachCount()}")
        assertTrue(areas(foreign).isNotEmpty())
        assertTrue("${areas(foreign)}", areas(foreign).all { it / 4 % 18 == 17 })
        assertEquals(areas(foreign).size, foreign.filterIsInstance<TetraEvent.Block>().count { it.ok })
    }

    /**
     * The phase followed slips by a quarter of a turn in the middle of a block, as in a short fade: the code mends the
     * one step it spoils, and the block is not refused for it.
     */
    @Test fun aBlockOnAPhaseThatSlippedIsRead() {
        val code = Tetra.cellScrambling(208, 1234, 13)
        val r = SplittableRandom(5)
        val info = IntArray(Tetra.SCH_F.type1) { r.nextInt(2) }
        val slot = Tetra.normalSlot(code, info, null, java.util.Random(5))
        val blocks = TetraBlocks()
        var q = 0
        for (k in 0 until TetraBlocks.SYMBOLS) {
            if (k > 0) q += TetraBlocks.quarters(slot[2 * k - 2], slot[2 * k - 1])
            if (k == 60) q++
            for (a in 0 until 4) blocks.points[4 * k + a] = 20f * cos(PI / 2 * (q - a)).toFloat()
        }
        assertArrayEquals(info, blocks.read(TetraBlocks.Place(Tetra.SCH_F, Tetra.NB_BLOCK1, 216, Tetra.SB_BLOCK2), code))
    }

    /**
     * A carrier far over the radio's range, cut square, is read like any other: it draws a line of its own in the middle
     * of the channel, which was taken for the carrier's.
     */
    @Test fun aCarrierTooStrongForTheRadioIsRead() {
        val e = received(cell(66, 72), 52.0, 1_000.0) { assertEquals(1_000.0, it.offsetHz, 20.0) }
        val got = areas(e).distinct().count { it in 68 until 138 }
        println("TETRA 52 dB: $got of 70")
        assertTrue("$got", got >= 68)
    }

    /**
     * The level told is the carrier's own, and its offset with the radio's: 1.1 dB and 900 Hz were missing 7.8 kHz off
     * tune, and 58 Hz on tune.
     */
    @Test fun theLevelAndTheOffsetAreTheCarriers() {
        // What [received] sends at 12 dB: twice the noise's variance times 15.8, over the 128 samples of a symbol, of a
        // full scale of 128.
        val sent = 10 * log10(2 * 400 * 10.0.pow(1.2) / 128 / (128 * 128))
        for (off in listOf(0.0, 7_800.0)) received(cell(68, 72), 12.0, off) { rx ->
            val level = rx.takePowerDb()
            println("TETRA level %.2f dB for %.2f, offset %.1f Hz for %.0f".format(level, sent, rx.offsetHz, off))
            assertEquals(sent, level, 0.8)
            assertEquals(off, rx.offsetHz, 20.0)
        }
    }
}
