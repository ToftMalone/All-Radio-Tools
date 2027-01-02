package com.allnetworktools

import com.allnetworktools.data.sdr.CpmReader
import com.allnetworktools.data.sdr.CpmShape
import com.allnetworktools.data.sdr.CpmSync
import com.allnetworktools.data.sdr.CpmWatch
import com.allnetworktools.data.sdr.IqTape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs

/** The phase-tracking reader of FSK, GMSK and 4-level FSK: how few bits it gets wrong in noise, and what it withstands. */
class CpmTest {
    private val gmsk = CpmShape.gaussian(0.5, 0.4)
    private val dmr = CpmShape.rrc(0.27, 0.2)

    /** Wrong bits between two symbols: the sign and the outer pair for four levels. */
    private fun wrong(a: Int, b: Int, levels: Int) =
        if (levels == 2) (if (a != b) 1 else 0) else (if ((a < 2) != (b < 2)) 1 else 0) + (if ((a == 0 || a == 3) != (b == 0 || b == 3)) 1 else 0)

    /** The share of wrong bits over [bursts] of 200 symbols, their timing and phase any. */
    private fun errors(
        shape: CpmShape, air: CpmAir, ebN0: Double, bursts: Int = 100, sps: Double = 5.0, offTurns: Double = 0.0, late: Double = 0.0,
        back: Boolean = false, reader: CpmReader = CpmReader(shape), wider: Float = 0f,
    ): Double {
        val rnd = Random(4)
        val n = 200
        val bits = if (shape.levels == 4) 2 else 1
        val soft = FloatArray(n * bits)
        var bad = 0
        repeat(bursts) {
            val d = ByteArray(n + 8) { rnd.nextInt(shape.levels).toByte() }
            val at = 4 * sps + rnd.nextDouble() * sps
            val size = ((n + 12) * sps).toInt()
            val (re, im) = air.draw(d, sps, at, size, offTurns * 2 * PI / sps, rnd.nextDouble() * 6.28)
            CpmAir.noise(re, im, ebN0, sps, bits, rnd)
            val from = at + late * sps + if (back) (n - 1) * sps else 0.0
            assertEquals(n, reader.read(re, im, size, from, sps, 0.0, n, soft, back = back, wider = wider))
            for (k in 0 until n) {
                val s = reader.symbols[k].toInt()
                bad += wrong(s, d[if (back) n - 1 - k else k].toInt(), shape.levels)
                if (bits == 1) assertEquals(s == 1, soft[k] > 0)
                else { assertEquals(s >= 2, soft[2 * k] > 0); assertEquals(s == 0 || s == 3, soft[2 * k + 1] > 0) }
            }
        }
        return bad.toDouble() / (bursts * n * bits)
    }

    /**
     * GMSK (BT 0.4) at 5 dB a bit: a coherent receiver gets some 1.3 % of the bits wrong; the best discriminator, with the timing,
     * the carrier and the levels given to it, 8.6 %, and needs 8.6 dB for 2 %.
     */
    @Test fun gmskNearACoherentReceiver() {
        val e = errors(gmsk, CpmAir.gaussian(0.5, 0.4), 5.0)
        assertTrue("$e", e < 0.021)
    }

    /** DMR's 4-level FSK at 5 dB a bit: the same discriminator gets 5.3 % wrong. */
    @Test fun fourLevelsNearACoherentReceiver() {
        val e = errors(dmr, CpmAir.rrc(0.27, 0.2), 5.0, bursts = 50)
        assertTrue("$e", e < 0.024)
    }

    /** A modulation index of one, as the RS41 radiosonde's, and Bluetooth's 0.32. */
    @Test fun otherIndexes() {
        val one = errors(CpmShape.gaussian(1.0, 0.5), CpmAir.gaussian(1.0, 0.5), 7.0, sps = 10.4)
        assertTrue("h 1: $one", one < 0.011)
        val third = errors(CpmShape.gaussian(0.32, 0.5), CpmAir.gaussian(0.32, 0.5), 8.0, sps = 4.0)
        assertTrue("h 0.32: $third", third < 0.014)
    }

    @Test fun readsBackwardsAndAtTwoSamplesASymbol() {
        val air = CpmAir.gaussian(0.5, 0.4)
        val back = errors(gmsk, air, 5.0, back = true)
        assertTrue("backwards $back", back < 0.021)
        val two = errors(gmsk, air, 5.0, sps = 2.5)
        assertTrue("2.5 samples a symbol $two", two < 0.022)
    }

    /** A fifth of a symbol late, and a carrier 0.3 % of a turn a symbol off: the clock and the carrier are followed. */
    @Test fun followsTheClockAndTheCarrier() {
        val air = CpmAir.gaussian(0.5, 0.4)
        val late = errors(gmsk, air, 6.0, late = 0.2)
        assertTrue("late $late", late < 0.011)
        val off = errors(gmsk, air, 6.0, offTurns = 0.003)
        assertTrue("off $off", off < 0.012)
    }

    /** A sender whose deviation is 10 % short: followed where asked, and little is lost when it is known. */
    @Test fun followsTheDeviation() {
        val air = CpmAir.gaussian(0.45, 0.4)
        val still = errors(gmsk, air, 6.0)
        val followed = errors(gmsk, air, 6.0, reader = CpmReader(gmsk, hold = 8.0, stretch = 0.02f))
        val known = errors(gmsk, air, 6.0, wider = (-0.05 * PI).toFloat())
        assertTrue("trusted $still, followed $followed, known $known", followed < still / 3 && known < 0.011)
    }

    /**
     * Samples that start with the first symbol and stop with the last one, either way through them: these two lack the phase before or after them, and
     * lose some for it, but those beside them hardly anything, and none is said to be surer than the others.
     */
    @Test fun readsFromTheFirstSampleToTheLast() {
        val plain = CpmShape.gaussian(0.5)
        for ((shape, air) in listOf(gmsk to CpmAir.gaussian(0.5, 0.4), plain to CpmAir.gaussian(0.5), dmr to CpmAir.rrc(0.27, 0.2))) for (back in listOf(false, true)) {
            val rnd = Random(5)
            val n = 40; val sps = 5.0; val size = (n * sps).toInt()
            val bits = if (shape.levels == 4) 2 else 1
            val reader = CpmReader(shape)
            val soft = FloatArray(n * bits)
            val bad = IntArray(n); var surest = 0f
            repeat(300) {
                val d = ByteArray(n + 12) { rnd.nextInt(shape.levels).toByte() }
                val at = (sps - 1) / 2
                val (re, im) = air.draw(d, sps, at - 6 * sps, size, phase = rnd.nextDouble() * 6.28)
                CpmAir.noise(re, im, 6.0, sps, bits, rnd)
                assertEquals(n, reader.read(re, im, size, if (back) size - 1 - at else at, sps, 0.0, n, soft, back = back))
                for (k in 0 until n) bad[k] += wrong(reader.symbols[k].toInt(), d[6 + if (back) n - 1 - k else k].toInt(), shape.levels)
                for (v in soft) surest = maxOf(surest, abs(v))
            }
            val share = bad.map { it / (300.0 * bits) }
            val inside = share.subList(3, n - 3).average()
            val what = "levels ${shape.levels}, backwards $back: first ${share.take(2)}, inside $inside, last ${share.takeLast(2)}, surest bit $surest"
            assertTrue(what, inside < 0.012 && share[0] < 0.1 && share[1] < 0.05 && share[n - 2] < 0.03 && share[n - 1] < 0.1 && surest < 100)
        }
    }

    /** A Manchester code is its own opposite backwards in time: it reads the same either way, off tune too. */
    @Test fun readsAManchesterCodeBothWays() {
        val reader = CpmReader(CpmShape.manchester(2.0, 0.5))
        val sps = 5.0; val n = 100
        val soft = FloatArray(n)
        for (back in listOf(false, true)) {
            val rnd = Random(6)
            var bad = 0
            repeat(40) {
                // Two half bits for each bit, the higher tone first for a one.
                val d = ByteArray(n + 4) { rnd.nextInt(2).toByte() }
                val halves = ByteArray(2 * d.size) { if (it % 2 == 0) d[it / 2] else (1 - d[it / 2]).toByte() }
                val at = (3 + rnd.nextDouble()) * sps
                val size = ((n + 8) * sps).toInt()
                val turn = 0.05 * 2 * PI / sps * it / 40; val off = 0.005 * 2 * PI / sps
                val (re, im) = CpmAir.gaussian(1.0, 0.5).draw(halves, sps / 2, at - 2.25 * sps, size, turn + off, rnd.nextDouble() * 6.28)
                CpmAir.noise(re, im, 7.0, sps, 1, rnd)
                reader.read(re, im, size, at + if (back) (n - 1) * sps else 0.0, sps, turn, n, soft, back = back)
                for (k in 0 until n) if (reader.symbols[k] != d[2 + if (back) n - 1 - k else k]) bad++
                assertEquals(off, reader.endTurn - turn, off / 2)
            }
            assertTrue("backwards $back: $bad of ${40 * n}", bad < 40 * n * 0.015)
        }
    }

    /** Nothing asked for, nothing heard, a carrier far from where it was said to be: no reading at all, but no nonsense either. */
    @Test fun withstandsNothingToRead() {
        val soft = FloatArray(3000)
        val none = FloatArray(4000)
        assertEquals(0, CpmReader(CpmShape.gaussian(0.5)).read(none, none, 4000, 100.0, 5.0, 0.0, 0, soft))
        val reader = CpmReader(gmsk, hold = 32.0)
        var checks = 0
        reader.read(none, none, 4000, 100.0, 5.0, 0.0, 200, soft)
        assertEquals(0, reader.mend(0, 200) { checks++; true })
        val rnd = Random(7)
        val d = ByteArray(3000) { rnd.nextInt(2).toByte() }
        val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(d, 2.5, 5.0, 7500, turn = 0.35 * 2 * PI / 2.5)
        CpmAir.noise(re, im, 9.0, 2.5, 1, rnd)
        reader.read(re, im, 7500, 5.0, 2.5, 0.0, 2990, soft, trust = 1)
        assertTrue("fit ${reader.fit}, noise ${reader.noise}, ended at ${reader.endAt}", reader.fit < 0.5f && reader.noise > 0 && abs(reader.endAt) < 1000 && soft.all { abs(it) < 1000 })
        assertEquals(0, reader.mend(0, 2990, 0, 1e9f) { checks++; true })
        assertEquals(0, checks)
    }

    /** No frame is tried twice, whatever the closest calls change besides the symbols that count, and where none is good all is left as it was read. */
    @Test fun mendsWithoutTryingAFrameTwice() {
        val reader = CpmReader(gmsk)
        val soft = FloatArray(60)
        val rnd = Random(15)
        var tried = 0
        repeat(200) {
            val d = ByteArray(64) { rnd.nextInt(2).toByte() }
            val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(d, 4.0, 10.0, 264, phase = rnd.nextDouble() * 6.28)
            CpmAir.noise(re, im, 3.0, 4.0, 1, rnd)
            assertEquals(60, reader.read(re, im, 264, 14.0, 4.0, 0.0, 60, soft))
            fun frame() = reader.symbols.asList().subList(20, 50).toList()
            val whole = reader.symbols.copyOf(60)
            val seen = hashSetOf(frame())
            assertEquals(0, reader.mend(20, 50, 100, 30f) { tried++; assertTrue("tried again", seen.add(frame())); false })
            assertTrue("not as it was read", whole.contentEquals(reader.symbols.copyOf(60)))
        }
        assertTrue("$tried", tried > 10_000)
    }

    private val row = ByteArray(32) { intArrayOf(0, 0, 1, 1)[it % 4].toByte() }.also { for (k in 25 until 31) it[k] = 0; it[24] = 1; it[31] = 1 }

    /**
     * Packets of 184 bits behind a 32-bit row at 5 dB a bit, up to 2.5 % of a turn a symbol off tune: nearly all are found where they are, and
     * mending from the closest other readings brings back three times as many as were read whole. The checks are counted: a CRC of 16 bits is fooled
     * that many times in 65 536.
     */
    @Test fun findsPacketsAndMendsThem() {
        val sps = 5.0
        val find = CpmSync(gmsk, row, sps, 0.05)
        val reader = CpmReader(gmsk)
        val rnd = Random(9)
        val soft = FloatArray(216)
        var found = 0; var whole = 0; var mended = 0; var most = 0
        repeat(100) {
            val d = ByteArray(224) { if (it in 4 until 36) row[it - 4] else rnd.nextInt(2).toByte() }
            val at = 100 + rnd.nextDouble() * sps
            val turn = (rnd.nextDouble() - 0.5) * 0.05 * 2 * PI / sps
            val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(d, sps, at, 1300, turn, rnd.nextDouble() * 6.28)
            CpmAir.noise(re, im, 5.0, sps, 1, rnd)
            if (!find.find(re, im, 1300, 0, 1300, 0.1f) || abs(find.at - at - 4 * sps) > sps / 2) return@repeat
            found++
            assertEquals(216, reader.read(re, im, 1300, find.at, sps, find.turn, 216, soft, known = row))
            fun good() = (32 until 216).all { reader.symbols[it] == d[4 + it] }
            if (good()) { whole++; return@repeat }
            var tries = 0
            if (reader.mend(32, 216) { tries++; good() } > 0) mended++
            most = maxOf(most, tries)
        }
        assertTrue("found $found, whole $whole, mended $mended", found >= 97 && whole >= 15 && whole + mended >= 58)
        assertEquals(40, most)
    }

    /** A row that starts with the first sample or ends with the last one is found where it is. */
    @Test fun findsARowAtEitherEndOfTheSamples() {
        for (offTune in listOf(0.05, 0.4)) for (sps in listOf(2.5, 5.0)) for (last in listOf(false, true)) {
            val find = CpmSync(gmsk, row, sps, offTune)
            val rnd = Random(10)
            val size = find.size + 100
            val at = (sps - 1) / 2 + if (last) 100 else 0
            var found = 0
            repeat(40) {
                val d = ByteArray(132) { if (it in 50 until 82) row[it - 50] else rnd.nextInt(2).toByte() }
                val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(d, sps, at - 50 * sps, size, phase = rnd.nextDouble() * 6.28)
                CpmAir.noise(re, im, 8.0, sps, 1, rnd)
                if (find.find(re, im, size, 0, size, 0.35f) && abs(find.at - at) < 0.3 * sps) found++
            }
            assertTrue("off tune up to $offTune, $sps samples a symbol, last $last: $found", found >= 39)
        }
    }

    /** Tones two symbol rates apart turn the phase fast: a strong row of them is found wherever its symbols fall between two looks at it. */
    @Test fun findsARowOfFarTones() {
        val air = CpmAir.gaussian(2.0)
        for (offTune in listOf(0.05, 0.4)) {
            val find = CpmSync(CpmShape.gaussian(2.0), row, 10.0, offTune)
            val rnd = Random(14)
            var found = 0
            repeat(60) {
                val at = 60 + rnd.nextDouble() * 10
                val (re, im) = air.draw(row, 10.0, at, 450, phase = rnd.nextDouble() * 6.28)
                CpmAir.noise(re, im, 20.0, 10.0, 1, rnd)
                if (find.find(re, im, 450, 0, 450, 0.8f) && abs(find.at - at) < 1) found++
            }
            assertEquals("off tune up to $offTune", 60, found)
        }
    }

    /** A row of one to three symbols is weighed like any other. */
    @Test fun findsARowOfAFewSymbols() {
        for (n in 1..3) {
            val few = ByteArray(n) { (1 - it % 2).toByte() }
            val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(ByteArray(20) { if (it in 8 until 8 + n) few[it - 8] else 0 }, 5.0, 2.0, 100)
            CpmSync(gmsk, few, 5.0, 0.4).find(re, im, 100, 0, 100, 0.1f)
            val find = CpmSync(gmsk, few, 5.0, 0.05)
            assertTrue(find.find(re, im, 100, 0, 100, 0.9f))
            assertEquals("$n symbols", 42.0, find.at, 2.0)
        }
    }

    /** A Manchester code comes back where it was whatever its deviation: none is made up, however loose the sender may be. */
    @Test fun saysNothingOfADeviationThatLeavesNoTrace() {
        val find = CpmSync(CpmShape.manchester(2.0, 0.5), row, 5.0, 0.05, loose = 0.1)
        val rnd = Random(11)
        val halves = ByteArray(80) { val b = if (it in 8 until 72) row[it / 2 - 4].toInt() else 0; (if (it % 2 == 0) b else 1 - b).toByte() }
        val (re, im) = CpmAir.gaussian(1.0, 0.5).draw(halves, 2.5, 20.0, 300)
        CpmAir.noise(re, im, 8.0, 5.0, 1, rnd)
        assertTrue(find.find(re, im, 300, 0, 300, 0.3f))
        assertEquals(20 + 8 * 2.5 + 1.25, find.at, 1.0)
        assertEquals(0f, find.wider, 0f)
    }

    /** In noise the best place of a 32-bit row among 20 000 explains little of the power. */
    @Test fun noiseLooksLikeNoRow() {
        val rnd = Random(2)
        val re = FloatArray(20_000) { rnd.nextGaussian().toFloat() }; val im = FloatArray(20_000) { rnd.nextGaussian().toFloat() }
        val find = CpmSync(gmsk, row, 5.0, 0.05)
        find.find(re, im, re.size, 0, re.size, 0f)
        assertTrue("${find.fit}", find.fit < 0.14f)
    }

    /**
     * A channel at 2.5 samples a symbol with a packet every 264 symbols, its tones swapped every other time, at 4 dB a bit: each is handed over
     * once, where it is, with all its samples, and noise alone hands over none. The same with a radio so far off that its carrier turns a third
     * of a turn a symbol, and for a frame that only its first half tells the length of.
     */
    @Test fun watchesAChannel() = watches(0.05, 0.0, 216)
    @Test fun watchesAChannelFarOffTune() = watches(0.4, 0.33, 216)
    @Test fun waitsForALongerFrame() = watches(0.05, 0.0, 108)

    private fun watches(offTune: Double, off: Double, first: Int) {
        val sps = 2.5
        val air = CpmAir.gaussian(0.5, 0.4)
        val rnd = Random(12)
        val n = 60_000
        val re = FloatArray(n); val im = FloatArray(n)
        val starts = ArrayList<Pair<Double, Boolean>>()
        var t = 50.0
        while (t + 250 * sps < n) {
            val swap = starts.size % 2 == 1
            val d = ByteArray(220) { val b = if (it in 2 until 34) row[it - 2].toInt() else rnd.nextInt(2); (if (swap) 1 - b else b).toByte() }
            val s = t + rnd.nextDouble() * sps
            val (r, q) = air.draw(d, sps, s - t.toInt() + 2, 560, (off + (rnd.nextDouble() - 0.5) * 0.1) * 2 * PI / sps, rnd.nextDouble() * 6.28, keyed = true)
            for (i in r.indices) { re[t.toInt() - 2 + i] = r[i]; im[t.toInt() - 2 + i] = q[i] }
            starts += (s + 2 * sps) to swap
            t += 264 * sps
        }
        fun watch(noiseOnly: Boolean): Pair<Int, Int> {
            val a = if (noiseOnly) FloatArray(n) else re.copyOf(); val b = if (noiseOnly) FloatArray(n) else im.copyOf()
            CpmAir.noise(a, b, 4.0, sps, 1, Random(3))
            val seen = HashSet<Double>()
            var other = 0
            val w = CpmWatch(gmsk, listOf(row), sps, offTune, 0.0, 0.33f, before = 2, after = first, twin = true, longest = 216) { w ->
                val hit = starts.firstOrNull { abs(it.first - w.time) < 0.3 * sps && it.second == w.swapped }
                if (noiseOnly || hit == null) { other++; return@CpmWatch 0 }
                // From two symbols before the row to the last one waited for, and at the same place in the watch's own samples.
                assertTrue(w.at - 2.5 * sps >= w.from && w.at + (w.symbols + 0.5) * sps <= w.to)
                assertEquals(a[w.time.toInt()], w.re[w.at.toInt()])
                if (w.symbols < 216) return@CpmWatch 216
                assertTrue("twice", seen.add(hit.first))
                0
            }
            for (i in 0 until n) w.put(a[i], b[i])
            return seen.size to other
        }
        val (seen, other) = watch(false)
        assertTrue("$seen of ${starts.size}, $other elsewhere", seen >= starts.size - 1 && other <= 3)
        assertEquals(0 to 0, watch(true))
    }

    /** Short rows of three kinds one right after the other: each is handed over once, as what it is, in the order they came. */
    @Test fun handsOverEachOfSeveralRowsOnce() {
        val sps = 2.5
        val rnd = Random(13)
        val rows = listOf(0xB8E, 0xE25, 0x8D3).map { v -> ByteArray(12) { (v shr (11 - it) and 1).toByte() } }
        val kinds = IntArray(900) { rnd.nextInt(3) }
        val d = ByteArray(15 * kinds.size + 20) { val k = it / 15; if (k < kinds.size && it % 15 < 12) rows[kinds[k]][it % 15] else rnd.nextInt(2).toByte() }
        val n = (d.size * sps).toInt()
        val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(d, sps, sps, n)
        CpmAir.noise(re, im, 12.0, sps, 1, rnd)
        val times = IntArray(kinds.size)
        var before = 0.0
        val w = CpmWatch(gmsk, rows, sps, 0.02, 0.0, 0.7f, before = 1, after = 12) { w ->
            assertTrue("${w.time} after $before", w.time > before)
            before = w.time
            val k = ((w.time / sps - 1) / 15 + 0.5).toInt()
            if (abs(w.time - (15 * k + 1) * sps) < 1) { times[k]++; assertEquals(kinds[k], w.row) }
            0
        }
        for (i in 0 until n) w.put(re[i], im[i])
        assertEquals(0, times.count { it > 1 })
    }

    /** A row sent again and again with nothing between is handed over as often. */
    @Test fun handsOverRowsWithNothingBetween() {
        val sps = 5.0
        val d = ByteArray(32 * 105) { if (it in 32 until 32 * 101) row[it % 32] else 0 }
        val (re, im) = CpmAir.gaussian(0.5, 0.4).draw(d, sps, 2.0, 32 * 525, turn = 0.001)
        CpmAir.noise(re, im, 8.0, sps, 1, Random(16))
        val seen = IntArray(105)
        val w = CpmWatch(gmsk, listOf(row), sps, 0.05, 0.0, 0.4f, before = 0, after = 32) { w -> seen[((w.time - 2) / 160 + 0.5).toInt()]++; 0 }
        for (i in re.indices) w.put(re[i], im[i])
        assertEquals(List(100) { 1 }, seen.slice(1..100))
    }

    @Test fun tapeKeepsTheLastSamplesInOnePiece() {
        val t = IqTape(10)
        for (i in 0 until 27) t.put(i.toFloat(), -i.toFloat())
        assertEquals(-1, t.place(16)); assertEquals(-1, t.place(27))
        val p = t.place(17)
        for (k in 0 until 10) { assertEquals(17f + k, t.re[p + k]); assertEquals(-17f - k, t.im[p + k]) }
    }
}
