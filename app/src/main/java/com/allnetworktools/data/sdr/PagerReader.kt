package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One paging channel read at [RATE], POCSAG at its three bit rates and FLEX together, from the energies of the tones
 * over whole symbols: no FM discriminator, no clock to lock, no carrier to centre first.
 *
 * Nothing but a spectrum is computed while the channel is quiet ([shape]). Once two humps as far apart as a pager's
 * tones stand out, each [Line] (a bit rate) goes through the samples, from a little before, for its preamble and sync
 * word at every frequency within [reachHz]: a radio 20 ppm off (9.3 kHz at 466 MHz) is heard as well as one on tune.
 * Time and tones are then refined on the symbols known, and the codewords read with the sureness of their bits.
 */
internal class PagerReader(private val freqMhz: Double, private val reachHz: Double = REACH_HZ, private val onMessage: (PocsagMessage) -> Unit) {
    private val re = FloatArray(RING)
    private val im = FloatArray(RING)
    /** Samples in so far; the last [RING] are kept: a FLEX frame is read once it is whole. */
    private var count = 0L

    // At 512 bit/s a tone 450 Hz from its place (a sender 10 % off) is almost out of its bin: two more lines for those.
    private val lines = listOf(PocsagLine(512, 256), PocsagLine(512, 256, 4_050.0), PocsagLine(512, 256, 4_950.0), PocsagLine(1200, 128), PocsagLine(2400, 64), FlexLine())

    /** The transmitters' offset from the channel, the radio's own error for the most part: NaN until one proved itself. */
    var offsetHz = Double.NaN
        private set
    private var offsetAt = 0L

    fun feed(xr: FloatArray, xi: FloatArray, n: Int) {
        for (i in 0 until n) {
            val p = (count and MASK).toInt()
            re[p] = xr[i]; im[p] = xi[i]
            count++
            if (count % BLOCK == 0L) block()
        }
    }

    /** The offset is good for a while only: a radio warming up drifts. */
    private fun learnt(hz: Double) { offsetHz = hz; offsetAt = count }

    // ---- the gate

    private val gateFft = Fft(GATE_FFT)
    private val gateRe = FloatArray(GATE_FFT)
    private val gateIm = FloatArray(GATE_FFT)
    private val gateWindow = FloatArray(GATE_FFT) { (0.5 - 0.5 * cos(2 * PI * (it + 0.5) / GATE_FFT)).toFloat() }
    private val gateSide = (16_000 / GATE_BIN).toInt()
    private val gateHump = (4_600 / GATE_BIN).roundToInt()
    private val gateRows = Array(30) { FloatArray(2 * gateSide + 1) }
    private val gateSum = DoubleArray(2 * gateSide + 1)
    private val gatePrefix = DoubleArray(2 * gateSide + 2)
    private val gateSorted = DoubleArray(2 * gateSide + 1)
    private var blocks = 0L
    private var open = false
    private var quiet = 0
    private var searched = 0L
    /** How far from the carrier the tones are looked for, Hz, and since when. */
    private var usedDeviation = Pocsag.DEVIATION_HZ
    private var usedSince = 0L
    /** Where the last transmission read ended: never searched again. */
    private var readTo = 0L

    private fun block() {
        addSpectrum()
        blocks++
        if (blocks < 32) return
        if (!offsetHz.isNaN() && count - offsetAt > OFFSET_KEPT) offsetHz = Double.NaN
        if (blocks % 2 == 0L) {
            val shape = shape()
            val deviation = if (gateSorted.last() > STRONG * gateSorted[gateSorted.size / 4]) deviation() else Pocsag.DEVIATION_HZ
            if (shape > GATE || deviation != Pocsag.DEVIATION_HZ) {
                quiet = 0
                // The mean is late on the signal: the preamble, a quarter of a second at 2400 bit/s, is already going.
                if (!open) { open = true; searchFrom(max(searched, count - LOOK_BACK), Pocsag.DEVIATION_HZ) }
                // Half a second and nothing read: once more with the deviation seen, if it is another.
                else if (abs(deviation - usedDeviation) > 350 && count - max(usedSince, readTo) > HALF_SECOND && lines.none { it.sure }) searchFrom(max(readTo, usedSince - LOOK_BACK), deviation)
            } else if (++quiet > 15 && lines.none { it.locked }) open = false
        }
        if (!open) return
        // While one line reads something that proved itself, the others rest.
        val sure = lines.firstOrNull { it.sure }
        for (l in lines) if (sure == null || l === sure) l.push(count) else l.rest(count)
        searched = count
    }

    private fun searchFrom(from: Long, deviation: Double) {
        usedDeviation = deviation; usedSince = count
        for (l in lines) l.free(max(from, count - RATE.toLong()))
    }

    /** The last 512 samples' power spectrum into the running mean of 30 (0.3 s). */
    private fun addSpectrum() {
        for (i in 0 until GATE_FFT) {
            val p = ((count - GATE_FFT + i) and MASK).toInt()
            gateRe[i] = re[p] * gateWindow[i]; gateIm[i] = im[p] * gateWindow[i]
        }
        gateFft.forward(gateRe, gateIm)
        val row = gateRows[(blocks % gateRows.size).toInt()]
        for (k in -gateSide..gateSide) {
            val b = k and (GATE_FFT - 1)
            val v = gateRe[b] * gateRe[b] + gateIm[b] * gateIm[b]
            gateSum[k + gateSide] += (v - row[k + gateSide]).toDouble()
            row[k + gateSide] = v
        }
    }

    /**
     * How far two humps 9.2 kHz apart, the weaker of them, stand over the quiet quarter of the channel: about 1.2 for
     * noise. A shape, not a power against what the channel was before: a network that never stops would raise such a
     * floor to itself and be lost after 20 s, and a gain that moves would pass for a transmission.
     */
    private fun shape(): Double {
        for (k in gateSum.indices) { gatePrefix[k + 1] = gatePrefix[k] + gateSum[k]; gateSorted[k] = gateSum[k] }
        gateSorted.sort()
        val floor = gateSorted[gateSorted.size / 4] + 1e-12
        var best = 0.0
        val reach = (reachHz / GATE_BIN).toInt()
        val at = if (offsetHz.isNaN()) 0 else (offsetHz / GATE_BIN).roundToInt()
        val around = if (offsetHz.isNaN()) reach else (NEAR_HZ / GATE_BIN).toInt() + 2
        for (k in max(-reach, at - around)..min(reach, at + around)) best = max(best, min(hump(k + gateHump), hump(k - gateHump)))
        return best / floor
    }

    /** Mean over the 11 bins (1.3 kHz) around bin [k]. */
    private fun hump(k: Int): Double {
        val from = max(0, k + gateSide - 5)
        val to = min(2 * gateSide + 1, k + gateSide + 6)
        return if (to <= from) 0.0 else (gatePrefix[to] - gatePrefix[from]) / (to - from)
    }

    /**
     * The deviation, for those who do not keep to 4.5 kHz (2.5 kHz in narrow channels): half the distance between the
     * two highest humps alike. Only a signal strong enough shows it: a weaker one is taken to be as it should.
     */
    private fun deviation(): Double {
        val floor = gateSorted[gateSorted.size / 4] + 1e-12
        val reach = (reachHz / GATE_BIN).toInt()
        var best = STRONG * floor
        var seen = Pocsag.DEVIATION_HZ
        for (d in (2_300 / GATE_BIN).toInt()..(MOST_DEVIATION / GATE_BIN).toInt()) for (k in -reach..reach) {
            val v = min(hump(k + d), hump(k - d))
            if (v > best) { best = v; seen = d * GATE_BIN }
        }
        return seen
    }

    // ---- reading

    /** Energy of the tone [f] over [len] samples from [from]. */
    private fun tone(from: Double, f: Double, len: Double): Double {
        val a = from.roundToLong()
        val b = (from + len).roundToLong()
        val w = -2 * PI * f / RATE
        val cw = cos(w); val sw = sin(w)
        var c = 1.0; var s = 0.0
        var sumRe = 0.0; var sumIm = 0.0
        for (i in a until b) {
            val p = (i and MASK).toInt()
            val x = re[p]; val y = im[p]
            sumRe += x * c - y * s; sumIm += x * s + y * c
            val t = c * cw - s * sw
            s = c * sw + s * cw
            c = t
        }
        return sumRe * sumRe + sumIm * sumIm
    }

    private fun level(from: Double, f: Double, len: Double): Float = sqrt(tone(from, f, len)).toFloat()

    /** The bits of the codeword at hand, the first sent first: their sign says which, their size how sure. */
    private val soft = FloatArray(32)
    private val word = SoftWord()

    /**
     * Two-tone symbols at [baud], [deviation] either side of the carrier, opened by [PREAMBLE_BITS] alternating ones and zeros,
     * [gap] symbols that vary and the 32 of [sync]: searched every half symbol by a transform of [nfft] points.
     */
    private abstract inner class Line(protected val baud: Int, nfft: Int, private val deviation: Double, private val sync: Int, private val gap: Int) {
        protected val spb = RATE / baud
        private val size = spb.roundToInt()
        private val binHz = RATE / nfft
        private val reach = (reachHz / binHz).toInt()
        private val side = reach + (MOST_DEVIATION / binHz).roundToInt()
        /** What the tones are looked for at: as they should be, or as the spectrum shows a strong signal's. */
        private var away = deviation
        private var tones = (deviation / binHz).roundToInt()
        private val fft = Fft(nfft)
        private val fr = FloatArray(nfft)
        private val fi = FloatArray(nfft)
        /** Energies by half symbol and bin, for as long as the preamble and the sync word last. */
        private val rows = Array(2 * (32 + gap + PREAMBLE_BITS) + 4) { FloatArray(2 * side + 1) }
        /** The preamble's alternation added up at every bin, and the energy it is out of: even and odd half symbols. */
        private val alternation = Array(2) { DoubleArray(2 * reach + 1) }
        private val energy = Array(2) { DoubleArray(2 * reach + 1) }
        private val preamble = Array(2 * (32 + gap) + 2) { FloatArray(2 * reach + 1) }
        private var step = 0L
        private var since = 0L
        private var next = 0.0
        private var low = -reach
        private var high = reach
        private var resting = false

        private var best = 0.0
        private var bestStep = -1L
        private var bestBin = 0
        private var bestInverted = false
        private var bestPreamble = false

        var locked = false
            protected set
        /** Where the sync word ended, in samples, and its two tones; [inverted]: a one is the lower of them. */
        protected var end = 0.0
        protected var upper = 0.0
        protected var lower = 0.0
        protected var inverted = false
        private var lockedOn = 0.0

        /** Still looking for a better sync word. */
        protected abstract val searching: Boolean
        /** Reading something that has proved itself. */
        abstract val sure: Boolean
        protected abstract fun synced()
        /** A better sync word takes the place of the one locked. */
        protected abstract fun dropped()
        /** Reads on, as far as [upTo]. */
        protected abstract fun read(upTo: Long)

        /** Lets go of what was locked and searches afresh from sample [at]: the running sums stood still meanwhile. */
        fun free(at: Long) { locked = false; restart(at.toDouble()) }

        private fun restart(at: Double) {
            next = at; since = step; resting = false
            best = 0.0; bestStep = -1
            for (x in alternation) x.fill(0.0)
            for (x in energy) x.fill(0.0)
            for (x in preamble) x.fill(0f)
            for (x in rows) x.fill(0f)
            val centre = if (offsetHz.isNaN()) 0 else (offsetHz / binHz).roundToInt()
            val around = if (offsetHz.isNaN()) reach else (NEAR_HZ / binHz).toInt() + 1
            low = max(-reach, centre - around); high = min(reach, centre + around)
            // [refine] makes up for the rest.
            away = if (usedDeviation != Pocsag.DEVIATION_HZ && abs(usedDeviation - deviation) > 0.25 * baud + 150) usedDeviation else deviation
            tones = (away / binHz).roundToInt()
        }

        /** Done with a transmission that ended at [at]. */
        protected fun done(at: Double) { readTo = at.toLong(); free(readTo) }

        fun rest(upTo: Long) { locked = false; resting = true; next = upTo.toDouble() }

        fun push(upTo: Long) {
            if (resting) restart(next)
            while (upTo >= next + size) {
                if (!locked || searching) { transform(next.roundToLong()); search() }
                step++
                next += spb / 2
                // The sync word is the best of those found over its own length and its preamble's.
                if (bestStep >= 0 && (!locked || searching && best > 1.25 * lockedOn) && step > bestStep + 2 * 56) lock()
                if (locked) read(next.toLong())
            }
        }

        private fun lock() {
            if (locked) dropped()
            lockedOn = best
            inverted = bestInverted
            refine(next - (step - bestStep) * spb / 2 + spb, bestBin * binHz, if (bestPreamble) 32 + gap + PREAMBLE_BITS else 32, 0.5)
            best = 0.0; bestStep = -1
            locked = true
            synced()
        }

        private fun row(s: Long) = rows[((s + rows.size) % rows.size).toInt()]

        private fun transform(from: Long) {
            fr.fill(0f); fi.fill(0f)
            for (i in 0 until size) { val p = ((from + i) and MASK).toInt(); fr[i] = re[p]; fi[i] = im[p] }
            fft.forward(fr, fi)
            val r = row(step)
            for (k in -side..side) { val b = k and (fr.size - 1); r[k + side] = fr[b] * fr[b] + fi[b] * fi[b] }
        }

        private fun search() {
            val turned = alternation[(step and 1).toInt()]
            val total = energy[(step and 1).toInt()]
            val now = row(step)
            val old = row(step - 2 * PREAMBLE_BITS)
            val share = preamble[(step % preamble.size).toInt()]
            var top = 0.0
            for (k in low..high) {
                val u = now[k + tones + side]; val d = now[k - tones + side]
                val u0 = old[k + tones + side]; val d0 = old[k - tones + side]
                // The newest bit less the sum so far (which ended on the opposite bit), less the one that leaves.
                val x = (u - d).toDouble() - turned[k + reach] - (u0 - d0)
                turned[k + reach] = x
                total[k + reach] += (u + d - u0 - d0).toDouble()
                share[k + reach] = (x / (total[k + reach] + 1e-9)).toFloat()
                top = max(top, total[k + reach])
            }
            if (step - since < 2 * 32) return
            val whole = step - since >= 2 * (32 + gap + PREAMBLE_BITS)
            val before = preamble[((step - 2 * (32 + gap) + preamble.size) % preamble.size).toInt()]
            var found = 0f
            var at = 0
            var after = false
            for (k in low..high) {
                val p = if (whole) before[k + reach] else 0f
                val armed = abs(p) > PREAMBLE
                // Without its preamble (a transmission joined late) a sync word is looked for only where both tones
                // carry most of what any pair does: half the work on a busy channel, and fewer chances to be wrong.
                if (!armed && total[k + reach] < ALONE_TOP * top) continue
                val c = correlate(k, armed, p)
                if (abs(c) * (if (armed) 1.5f else 1f) > abs(found)) { found = c * (if (armed) 1.5f else 1f); at = k; after = armed }
            }
            if (bestStep >= 0 && step > bestStep + 4 * 56) { best = 0.0; bestStep = -1 }
            if (abs(found) > best) { best = abs(found).toDouble(); bestStep = step; bestBin = at; bestInverted = found < 0; bestPreamble = after }
        }

        /** The sync word's 32 symbols against the energies at bin [k], negative upside down; 0 when it is not there. */
        private fun correlate(k: Int, armed: Boolean, p: Float): Float {
            var up = 0f; var upTotal = 0f; var down = 0f; var downTotal = 0f
            for (j in 0 until 32) {
                val r = row(step - 2 * j)
                val u = r[k + tones + side]; val d = r[k - tones + side]
                if ((sync ushr j) and 1 == 1) { up += u; down -= d } else { up -= u; down += d }
                upTotal += u; downTotal += d
                if (j == 11 && abs(up + down) < 0.3f * (upTotal + downTotal)) return 0f
            }
            val c = up + down
            val rho = c / (upTotal + downTotal)
            // FLEX's marker is half an alternation itself: it must stand about as high as the preamble does.
            if (armed && abs(rho) < 0.8f * abs(p)) return 0f
            // Each tone must follow the word by itself: a voice's or a carrier's one tone does not.
            if ((if (c > 0) min(up / upTotal, down / downTotal) else min(-up / upTotal, -down / downTotal)) < EACH_TONE) return 0f
            // And both bear it alike: one tone found with the other's place empty is the right word a few bins aside.
            if (min(abs(up), abs(down)) < ALIKE * max(abs(up), abs(down))) return 0f
            val withPreamble = armed && (p < 0) == (c > 0) && (32 * abs(rho) + PREAMBLE_BITS * abs(p)) / (32 + PREAMBLE_BITS) > WITH_PREAMBLE
            return if (withPreamble || abs(rho) > ALONE) c else 0f
        }

        /** Symbol [j] back from the sync word's end, as sent: 1, 0, or -1 where it varies. */
        private fun known(j: Int): Int = if (j < 32) (sync ushr j) and 1 else if (j < 32 + gap) -1 else (j - gap) and 1

        /** How well the last [n] known symbols fit when they end at [t], their tones at [u] and [d]. */
        private fun fit(t: Double, u: Double, d: Double, n: Int): Double {
            var s = 0.0
            for (j in 0 until n) {
                val k = known(j)
                if (k < 0) continue
                val x = tone(t - (j + 1) * spb, u, spb) - tone(t - (j + 1) * spb, d, spb)
                s += if ((k == 1) != inverted) x else -x
            }
            return s
        }

        private val fits = DoubleArray(5)

        /** Time (within [span] of a symbol of [t]) and each tone by itself from [n] known symbols: a deviation a kilohertz from the usual is followed. */
        protected fun refine(t: Double, f: Double, n: Int, span: Double) {
            end = t; upper = f + away; lower = f - away
            for (pass in 0..1) {
                val st = span * spb / (1 + 2 * pass) / 2
                var b = 0
                for (k in 0..4) { fits[k] = fit(end + (k - 2) * st, upper, lower, n); if (fits[k] > fits[b]) b = k }
                end += (b - 2 + if (b in 1..3) peak(fits[b - 1], fits[b], fits[b + 1], 0.5) else 0.0) * st
                upper = tune(upper, if (inverted) 0 else 1, n)
                lower = tune(lower, if (inverted) 1 else 0, n)
            }
        }

        /** The tone near [f] that [symbol] is sent on. */
        private fun tune(f: Double, symbol: Int, n: Int): Double {
            val df = 0.3 * baud
            var a = 0.0; var b = 0.0; var c = 0.0
            for (j in 0 until n) if (known(j) == symbol) {
                val t = end - (j + 1) * spb
                a += tone(t, f - df, spb); b += tone(t, f, spb); c += tone(t, f + df, spb)
            }
            // On the flank of the tone's hump, where three points bend the other way: a whole step up it.
            return f + (if (a + c >= 2 * b) (if (a > c) -1.0 else 1.0) else peak(a, b, c, 1.0)) * df
        }

        /** Where the parabola through three points a step apart peaks, in steps from the middle one; 0 without a peak. */
        protected fun peak(a: Double, b: Double, c: Double, most: Double): Double {
            val q = a - 2 * b + c
            return if (q < 0) (0.5 * (a - c) / q).coerceIn(-most, most) else 0.0
        }

        /** The symbol at [from], positive for a one. */
        protected fun bit(from: Double): Float { val v = level(from, upper, spb) - level(from, lower, spb); return if (inverted) -v else v }
    }

    /** POCSAG: batches of a sync word and 16 codewords until no sync word follows. */
    private inner class PocsagLine(baud: Int, nfft: Int, deviation: Double = Pocsag.DEVIATION_HZ) : Line(baud, nfft, deviation, Pocsag.SYNC, gap = 0) {
        // Voice or data makes a codeword now and then, but never twice as many as it breaks: a page of theirs stays here.
        private val framer = PocsagFramer(baud, freqMhz) { m -> if (taken >= 3 && taken >= 2 * lost) { learnt((upper + lower) / 2); onMessage(m) } }
        private var taken = 0
        private var lost = 0
        private var at = 0
        private var refused = 0
        private var batches = 0
        private var height = 0f
        /** What the sender's clock gains on ours in a codeword, in samples. */
        private var drift = 0.0

        override val searching get() = batches == 0
        override val sure get() = locked && (batches > 0 || at >= 8 && refused <= at / 3)

        override fun synced() {
            at = 0; refused = 0; batches = 0; taken = 0; lost = 0; drift = 0.0
            bits(end - 32 * spb)
            height = syncHeight()
            framer.open()
        }

        override fun dropped() = framer.drop()

        private fun bits(from: Double) { for (j in 0 until 32) soft[j] = bit(from + j * spb) }

        private fun syncHeight(): Float { var s = 0f; for (j in 0 until 32) s += if ((Pocsag.SYNC ushr (31 - j)) and 1 == 1) soft[j] else -soft[j]; return s }

        override fun read(upTo: Long) {
            while (locked && upTo >= end + (at + 1) * 32 * spb + 2 * spb) {
                bits(end + at * 32 * spb)
                if (at < 16) codeword() else nextBatch()
            }
        }

        private fun codeword() {
            if (word.pocsag(soft)) {
                taken++
                framer.word(word.value, word.corrected)
                follow(word.value)
            } else {
                refused++; lost++
                framer.lost()
            }
            at++
            end += drift
            // The first words all refused: that was no sync word.
            if (batches == 0 && at == 6 && refused == 6) { framer.drop(); locked = false }
        }

        private fun nextBatch() {
            val s = syncHeight()
            var total = 0f
            for (x in soft) total += abs(x)
            // The noise after a transmission passes for a sync word once in some 300 times, by its shape alone: it
            // must also stand half as high as the last one, or be as clean as noise never is: a signal fades within a page.
            if (s > 0.6f * total && s > 0.5f * height || s > CLEAN * total) {
                refine(end + 17 * 32 * spb, (upper + lower) / 2, 32, 0.12)
                learnt((upper + lower) / 2)
                at = 0; refused = 0; batches++
                // A good batch does not vouch for long for what comes after it.
                taken = min(taken, 4); lost = min(lost, 2)
                height += (s - height) / 2
                framer.next()
            } else {
                framer.close()
                // A lone batch with a broken word gave nothing: what the search found meanwhile may do better.
                if (batches > 0 || lost == 0) done(end + 16 * 32 * spb) else locked = false
            }
        }

        /** The sender's clock followed on the codeword [w] just read: a batch of 544 bits moves by half a bit at 0.1 %. */
        private fun follow(w: Int) {
            val from = end + at * 32 * spb
            var early = 0.0; var mid = 0.0; var late = 0.0
            val st = spb / 4
            for (j in 0 until 32) {
                val one = (w ushr (31 - j)) and 1 == 1
                val right = if (one != inverted) upper else lower
                val wrong = if (one != inverted) lower else upper
                val t = from + j * spb
                early += tone(t - st, right, spb) - tone(t - st, wrong, spb)
                mid += tone(t, right, spb) - tone(t, wrong, spb)
                late += tone(t + st, right, spb) - tone(t + st, wrong, spb)
            }
            val off = peak(early, mid, late, 1.0) * st
            drift += FOLLOW_DRIFT * off
            end += FOLLOW * off
        }
    }

    /**
     * FLEX: 1600 symbols a second at ±4800 Hz, alternation, the sync code (16), the marker (32), the complements of
     * both, the frame information word; then the data at its own speed, on two or four tones. What the tones are is
     * measured on the header and held to the frame's end: the mean of four-level data wanders by a kilohertz.
     */
    private inner class FlexLine : Line(1600, 128, 4_800.0, Flex.MARKER, gap = 16) {
        private var headed = false
        private var mode = Flex.MODES[0]
        private var start = 0.0
        private val phases = Array(4) { FloatArray(Flex.PHASE_BITS) }
        private val words = IntArray(Flex.PHASE_WORDS)
        private val fixed = IntArray(Flex.PHASE_WORDS)
        private val code = FloatArray(16)
        private val sums = DoubleArray(3)

        override val searching get() = !headed
        override val sure get() = locked && headed
        override fun synced() { headed = false }
        override fun dropped() {}

        private val symbols get() = if (mode.baud == 1600) Flex.PHASE_BITS else 2 * Flex.PHASE_BITS
        private val frameEnd get() = start + symbols * RATE / mode.baud

        override fun read(upTo: Long) {
            if (!headed) {
                if (upTo < end + 64 * spb + 2) return
                headed = header()
                if (!headed) { locked = false; return }
            }
            if (upTo < frameEnd + LATE) return
            done(frame() - 2 * spb)
        }

        /** The speed from the code before the marker less its complement after it, and the frame information word. */
        private fun header(): Boolean {
            var total = 0f
            for (i in 0 until 16) {
                val before = bit(end - (48 - i) * spb)
                val after = bit(end + i * spb)
                code[i] = before - after
                total += abs(before) + abs(after)
            }
            var best = 0f
            for (m in Flex.MODES) {
                var s = 0f
                for (i in 0 until 16) s += if ((m.code shr (15 - i)) and 1 == 1) code[i] else -code[i]
                if (s > best) { best = s; mode = m }
            }
            if (best < 0.45f * total) return false
            for (j in 0 until 32) soft[j] = -bit(end + (32 + j) * spb)
            if (!word.flex(soft) || !Flex.checkOk(Flex.rev21(word.value ushr 11))) return false
            start = end + 64 * spb + 0.025 * RATE
            return true
        }

        /** Reads the frame and says where it ended. */
        private fun frame(): Double {
            val m = mode
            val sps = RATE / m.baud
            val f = (upper + lower) / 2
            // The header's ones are sent on the outer tone that the data's lowest level is.
            val outer = if (inverted) (upper - lower) / 2 else (lower - upper) / 2
            // The sender's clock, followed block by block: 100 ppm are over half a symbol at the end of a 3200 baud frame.
            val block = symbols / 11
            var late = 0.0
            var drift = 0.0
            for (i in 0 until symbols) {
                if (i % block == 0) {
                    late += drift
                    val off = lateness(start + late + i * sps, sps, block, f, outer, m.levels)
                    drift += FRAME_DRIFT * off
                    late += FRAME_FOLLOW * off
                }
                val t = start + late + i * sps
                val high = level(t, f + outer, sps)
                val low = level(t, f - outer, sps)
                if (m.levels == 2) {
                    if (m.baud == 1600) phases[0][i] = high - low else phases[i and 1][i shr 1] = high - low
                    continue
                }
                val innerHigh = level(t, f + outer / 3, sps)
                val innerLow = level(t, f - outer / 3, sps)
                val a = max(high, innerHigh) - max(low, innerLow)
                val b = max(innerHigh, innerLow) - max(high, low)
                if (m.baud == 1600) { phases[0][i] = a; phases[1][i] = b }
                else { val o = (i and 1) * 2; phases[o][i shr 1] = a; phases[o + 1][i shr 1] = b }
            }
            for (p in 0 until m.phases) {
                for (w in words.indices) {
                    for (j in 0 until 32) soft[j] = phases[p][(w / 8) * 256 + j * 8 + w % 8]
                    val ok = word.flex(soft)
                    // The first word tells where the addresses end.
                    val address = w > 0 && w < ((Flex.rev21(words[0] ushr 11) shr 10) and 0x3F)
                    words[w] = if (ok) word.value else 0
                    fixed[w] = if (ok && (!address || word.sure)) word.corrected else -1
                }
                for (page in Flex.decodeWords(words, fixed)) {
                    learnt(f)
                    onMessage(PocsagMessage(page.capcode.toInt(), 0, page.kind, page.text, m.bitRate, freqMhz, page.corrected, flex = true))
                }
            }
            return frameEnd + late
        }

        /** How late the [n] symbols of [sps] samples expected from [from] come, by the strongest tone of each. */
        private fun lateness(from: Double, sps: Double, n: Int, f: Double, outer: Double, levels: Int): Double {
            // Whole samples, so that the three times add up as many of them.
            val st = (sps / 4).roundToInt()
            sums.fill(0.0)
            // All of them: of one in a few, more may change on one side than on the other, and that passes for a delay.
            for (i in 0 until n) for (k in 0..2) {
                val t = from + i * sps + (k - 1) * st
                var e = max(tone(t, f + outer, sps), tone(t, f - outer, sps))
                if (levels == 4) e = max(e, max(tone(t, f + outer / 3, sps), tone(t, f - outer / 3, sps)))
                sums[k] += e
            }
            // Symbols that hardly change (empty words) say little of the time: a small bend does not count for more.
            val bend = max(2 * sums[1] - sums[0] - sums[2], 0.2 * sums[1])
            return if (bend > 0) (0.5 * (sums[2] - sums[0]) / bend).coerceIn(-1.0, 1.0) * st else 0.0
        }
    }

    companion object {
        /** Samples a second wanted here, the channel flat to ±17 kHz. */
        const val RATE = 62_500.0
        private const val RING = 1 shl 17
        private const val MASK = (RING - 1).toLong()
        /** How far from its channel a transmitter is looked for: 20 ppm at 466 MHz and 2.7 kHz more. */
        const val REACH_HZ = 12_000.0
        /** Once the offset is known, how far from it, and for how long (30 s without a page). */
        private const val NEAR_HZ = 700.0
        private const val OFFSET_KEPT = 30 * 62_500L

        /** A spectrum every 10 ms; the search goes back 0.4 s when the gate opens. */
        private const val BLOCK = 625
        private const val LOOK_BACK = 40L * BLOCK
        private const val HALF_SECOND = 50L * BLOCK
        private const val GATE_FFT = 512
        private const val GATE_BIN = RATE / GATE_FFT
        /** Opens on noise alone once in minutes, and on every page that can be read (1200 bit/s down to 6.5 dB a bit). */
        private const val GATE = 1.45

        /** How high over the quiet quarter of the channel two humps tell the deviation, and the widest looked for. */
        private const val STRONG = 3.0
        private const val MOST_DEVIATION = 6_500.0

        /** Preamble bits added up: one alternation more would not help, the tones drift apart from their bin. */
        private const val PREAMBLE_BITS = 24
        /** Share of the energy that must alternate for a preamble to stand out. */
        private const val PREAMBLE = 0.35f
        /** What the sync word and its preamble, or the sync word alone, must be of their energy; each tone by itself. */
        private const val WITH_PREAMBLE = 0.45f
        private const val ALONE = 0.66f
        private const val EACH_TONE = 0.35f
        /** The least the weaker tone must bring of what the stronger one does. */
        private const val ALIKE = 0.2f
        private const val ALONE_TOP = 0.75
        /** Share of its sureness a sync word between batches has for itself when its height no longer matters. */
        private const val CLEAN = 0.85f
        /** Share of the way each codeword pulls the clock, and its pace. */
        private const val FOLLOW = 0.3
        private const val FOLLOW_DRIFT = 0.05
        /** The same for each of the 11 blocks of a FLEX frame, and the samples waited for lest it ends late. */
        private const val FRAME_FOLLOW = 0.5
        private const val FRAME_DRIFT = 0.15
        private const val LATE = 40
    }
}

/**
 * A 32-bit codeword from bits with their sureness (Chase): the least sure of them flipped every way, each way mended by
 * the BCH code, and the nearest codeword kept if it is clearly nearer than any other. 20 000 words at 7 dB a bit:
 * 92.9 % right and 0.04 % wrong, where the hard bits gave 85.6 % and 1.42 %.
 */
internal class SoftWord {
    /** The codeword found, and how many bits of it came otherwise. */
    var value = 0
        private set
    var corrected = 0
        private set
    /** Sure enough to say who a page is for. */
    var sure = false
        private set
    private val weakest = IntArray(FLIPS)

    /** A POCSAG codeword; false when none is clearly right. Idle is tried too, as most codewords are. */
    fun pocsag(soft: FloatArray): Boolean = find(soft, pocsag = true)

    fun flex(soft: FloatArray): Boolean = find(soft, pocsag = false)

    private fun find(soft: FloatArray, pocsag: Boolean): Boolean {
        var hard = 0
        var sum = 0f
        for (j in 0 until 32) { if (soft[j] > 0) hard = hard or (1 shl (31 - j)); sum += abs(soft[j]) }
        sortWeakest(soft)
        var best = Float.MAX_VALUE
        var second = Float.MAX_VALUE
        value = 0
        for (m in 0..(1 shl FLIPS)) {
            var w = hard
            if (m == 1 shl FLIPS) {
                if (!pocsag) break
                w = Pocsag.IDLE
            } else {
                for (i in 0 until FLIPS) if ((m shr i) and 1 == 1) w = w xor (1 shl (31 - weakest[i]))
                val s = Pocsag.syndrome(w)
                val fix = Pocsag.fix(s)
                if (s != 0 && fix == 0) continue
                w = w xor fix
                if (Integer.bitCount(w) and 1 != 0) w = w xor 1
            }
            if (w == value && best < Float.MAX_VALUE) continue
            val c = cost(soft, w xor hard)
            if (c < best) { second = best; best = c; value = w } else if (c < second) second = c
        }
        corrected = Integer.bitCount(value xor hard)
        if (best > MOST * sum) return false
        // All zeros and all ones are codewords too, and what a carrier alone gives; idle FLEX words are such.
        if (pocsag && (value == 0 || value == -1)) return false
        sure = second - best >= ADDRESS_MARGIN * sum
        return if (pocsag && value >= 0 && value != Pocsag.IDLE) sure else second - best >= MARGIN * sum
    }

    private fun cost(soft: FloatArray, flipped: Int): Float {
        var c = 0f
        var d = flipped
        while (d != 0) { val b = Integer.numberOfLeadingZeros(d); c += abs(soft[b]); d = d xor (Int.MIN_VALUE ushr b) }
        return c
    }

    private fun sortWeakest(soft: FloatArray) {
        var n = 0
        for (j in 0 until 32) {
            val v = abs(soft[j])
            if (n == FLIPS && v >= abs(soft[weakest[n - 1]])) continue
            var x = if (n < FLIPS) n++ else n - 1
            while (x > 0 && abs(soft[weakest[x - 1]]) > v) { weakest[x] = weakest[x - 1]; x-- }
            weakest[x] = j
        }
    }

    private companion object {
        const val FLIPS = 6
        /** Most of a word's sureness that may be against it, and how much nearer than the second it must be. */
        const val MOST = 0.2f
        const val MARGIN = 0.03f
        /** A word that says who a page is for must be surer than one of its text: no page to no one of 200 at 6 to 8 dB a bit. */
        const val ADDRESS_MARGIN = 0.06f
    }
}
