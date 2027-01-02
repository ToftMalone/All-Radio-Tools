package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The bits of a TETRAPOL carrier from its samples at 64 kS/s, 8 a bit, down to an Eb/N0 of -1 dB, where a discriminator
 * needs some 9 dB. GMSK is read as what it nearly is, a row of overlapping pulses, each a quarter of a turn on from the one before
 * (P. A. Laurent, 1986): the carrier is found from the squared signal, which has a line half the bit rate above and below twice
 * the carrier, its phase is followed through each stretch of bits, and a bit is the side of that phase its pulse lies on.
 *
 * [onBits] gets them as they come, as the logarithm of the odds of a 0 against a 1, the differential already undone. Their sign holds over
 * a stretch but nothing tells it, and every other one is turned over when the carrier is not inverted, as a downlink is.
 * [short] is for a capture of less than the half second one look for the carrier takes: an eighth of a second then does, for a stronger signal.
 */
internal class TetrapolDemod(short: Boolean, private val onBits: (FloatArray, Int) -> Unit) {
    private val look = if (short) 8192 else 32768
    private val fft = Fft(look)
    private val fr = FloatArray(look); private val fi = FloatArray(look)
    private val power = FloatArray(look); private var looks = 0
    private val sums = DoubleArray(look + 1); private val over = FloatArray(look)

    private val pulse = laurent()
    private val tr = FloatArray(pulse.size); private val ti = FloatArray(pulse.size)
    private val track = PhaseTrack(BLOCK, AHEAD, 24, four = false, move = 4f)
    private val ur = FloatArray(BLOCK + AHEAD); private val ui = FloatArray(BLOCK + AHEAD)
    private val er = FloatArray(BLOCK); private val ei = FloatArray(BLOCK)
    private val out = FloatArray(BLOCK)

    private var zr = FloatArray(1 shl 16); private var zi = FloatArray(1 shl 16); private var zn = 0
    /** The next look for the carrier, and the next bit, in the samples kept. */
    private var lookAt = 0
    private var at = MARGIN
    private var quarter = 0
    /** The carrier: radians a sample, and where it stands at the first sample kept. */
    private var w = 0.0
    private var phase0 = 0.0
    /**
     * What the last block's bits said of the gain. On the move the carrier turns too fast for 40 bits to lie on one line, and a strong one is then taken for a
     * weak one whose phase need not be followed closely.
     */
    private var clear = 0f
    /**
     * A sender whose deviation is off turns the carrier by more or less than a quarter of a turn a bit: by how much (radians, as one bit turns it), what that
     * makes up to the block, and the last sample before it as it came. Left alone, the phase would wander with what is sent, faster than it can be followed.
     */
    private var bent = 0f
    private var lean = 0.0
    private var lr = 0f; private var li = 0f
    private var powerSum = 0.0; private var powerN = 0

    /** A carrier was found and is being read. */
    private var tuned = false

    /** Mean power of the channel since the last call, in dB of a carrier at full scale. */
    fun takePowerDb(): Double { val v = if (powerN > 0) 10 * log10(powerSum / powerN / GAIN + 1e-15) else -150.0; powerSum = 0.0; powerN = 0; return v }

    /** Nothing can be made of these bits: the carrier is looked for again, from the last block on, or from [back] bits before its end when that is earlier ([HELD] at the most). */
    fun retune(back: Int = 0) { tuned = false; looks = 0; power.fill(0f); lookAt = maxOf(MARGIN, minOf(at, at + (BLOCK - minOf(back, HELD)) * SPS)) }

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        if (zn + n > zr.size) { val size = maxOf(2 * zr.size, zn + n); zr = zr.copyOf(size); zi = zi.copyOf(size) }
        System.arraycopy(re, 0, zr, zn, n); System.arraycopy(im, 0, zi, zn, n); zn += n
        while (true) {
            if (!tuned) { if (lookAt + look > zn) break; search() }
            else { if (at + (BLOCK + AHEAD + 1) * SPS + pulse.size > zn) break; block() }
        }
        val drop = (if (tuned) at - HELD * SPS else min(at, lookAt)) - MARGIN
        if (drop > 8192) {
            System.arraycopy(zr, drop, zr, 0, zn - drop); System.arraycopy(zi, drop, zi, 0, zn - drop)
            zn -= drop; at -= drop; lookAt -= drop
            phase0 = Math.IEEEremainder(phase0 + w * drop, 2 * PI)
        }
    }

    /** One more look: the squared signal's spectrum added to those before (four at most), and the carrier taken where both lines stand out enough. */
    private fun search() {
        for (i in 0 until look) { val a = zr[lookAt + i]; val b = zi[lookAt + i]; fr[i] = a * a - b * b; fi[i] = 2 * a * b }
        fft.forward(fr, fi)
        var total = 0.0
        for (i in 0 until look) { val v = fr[i] * fr[i] + fi[i] * fi[i]; fr[i] = v; total += v }
        val g = (look / (total + 1e-30)).toFloat()
        for (i in 0 until look) power[i] += fr[i] * g
        looks++
        // Each bin over what surrounds it: the square of a neighbour and its products with the wanted carrier are spread, but far from evenly.
        for (i in 0 until look) sums[i + 1] = sums[i] + power[i]
        val wide = bins(600.0); val close = bins(40.0)
        for (i in 0 until look) over[i] = (power[i] * 2 * (wide - close) / (around(i, wide) - around(i, close) + 1e-30)).toFloat()

        // The strongest pairs first, each one's lines then put out of the way: a neighbour beyond the crystal's reach is thus known for what it is.
        val half = bins(TetrapolReceiver.BAUD / 2.0); val reach = bins(2 * REACH_HZ); val far = bins(2 * FAR_HZ); val blank = bins(250.0)
        val least = LEAST[looks - 1]
        var best = 0f; var bin = 0
        for (turn in 0 until 5) {
            var v = 0f; var vi = 0
            for (i in -far..far) { val x = pair(over[(i + half) and (look - 1)], over[(i - half) and (look - 1)]); if (x > v) { v = x; vi = i } }
            if (v <= least) break
            // The strongest within reach, unless one a channel (10 or 12.5 kHz) away is nearer to where the radio was told to listen.
            val apart = abs(vi - bin) * RATE / look / 2
            if (abs(vi) <= reach && (best == 0f || abs(vi) < abs(bin) && (abs(apart - 10_000) < 150 || abs(apart - 12_500) < 150))) { bin = vi; best = v }
            for (k in -blank..blank) { over[(vi + half + k) and (look - 1)] = 0f; over[(vi - half + k) and (look - 1)] = 0f }
        }
        lookAt += look
        if (best > 0f) {
            tuned = true
            w = PI * bin / look // the line is twice the carrier
            phase0 = 0.0; quarter = 0
            track.reset(); clear = 0f; bent = 0f; lean = 0.0; lr = 0f; li = 0f
            // Nothing is lost: what was looked at is read from its start.
            at = maxOf(MARGIN, lookAt - look * looks)
            turn()
            var most = -1.0; var late = 0
            for (d in 0 until SPS) { sample(at + d, BLOCK, er, ei); val e = onePhase(er, ei); if (e > most) { most = e; late = d } }
            at += late
            bent = guess()
        } else {
            turn(0.0)
            sample(lookAt - look, BLOCK, er, ei)
            val mean = power(er, ei)
            level(mean, mean)
            if (looks < LEAST.size) return
            at = maxOf(at, lookAt)
        }
        looks = 0; power.fill(0f)
    }

    private fun bins(hz: Double) = (hz / RATE * look).roundToInt()

    /** The spectrum added up over the [r] bins on each side of [c] and itself, round the end. */
    private fun around(c: Int, r: Int): Double {
        val a = c - r; val b = c + r + 1
        return if (a < 0) sums[look] - sums[a + look] + sums[b] else if (b > look) sums[look] - sums[a] + sums[b - look] else sums[b] - sums[a]
    }

    /** Both lines together, as long as they are of a size: a neighbour's single line is no carrier. */
    private fun pair(a: Float, b: Float) = if (a > 4 * b) 5 * b else if (b > 4 * a) 5 * a else a + b

    /** The matched filter turned to the carrier. */
    private fun turn(w: Double = this.w) { for (i in pulse.indices) { tr[i] = (pulse[i] * cos(w * i)).toFloat(); ti[i] = (-pulse[i] * sin(w * i)).toFloat() } }

    /** What the matched filter gives for [or]'s bits, or the first [count] of them, from the one at sample [from] on: the carrier taken off, and the quarter of a turn of each bit too. */
    private fun sample(from: Int, count: Int, or: FloatArray, oi: FloatArray) {
        var c = cos(phase0 + w * from); var s = -sin(phase0 + w * from)
        val dc = cos(w * SPS); val ds = -sin(w * SPS)
        for (k in 0 until count) {
            var x = 0f; var y = 0f
            val q = from + k * SPS
            for (i in pulse.indices) { val a = zr[q + i]; val b = zi[q + i]; x += a * tr[i] - b * ti[i]; y += a * ti[i] + b * tr[i] }
            val u = x * c.toFloat() - y * s.toFloat(); val v = x * s.toFloat() + y * c.toFloat()
            when ((quarter + k) and 3) {
                0 -> { or[k] = u; oi[k] = v }
                1 -> { or[k] = -v; oi[k] = u }
                2 -> { or[k] = -u; oi[k] = -v }
                else -> { or[k] = v; oi[k] = -u }
            }
            val t = c * dc - s * ds; s = c * ds + s * dc; c = t
        }
    }

    /** How well a block's samples lie on one line through the middle, over stretches of 40 bits: best where the bits are. */
    private fun onePhase(r: FloatArray, q: FloatArray): Double {
        var e = 0.0
        for (k in 0 until BLOCK step 40) { var a = 0f; var b = 0f; for (i in k until k + 40) { a += r[i] * r[i] - q[i] * q[i]; b += 2 * r[i] * q[i] }; e += hypot(a, b) }
        return e
    }

    private fun power(r: FloatArray, q: FloatArray): Double { var p = 0.0; for (k in 0 until BLOCK) p += r[k] * r[k] + q[k] * q[k]; return p / BLOCK }

    /** One more block for [takePowerDb]: a matched filter lets less noise through than the channel holds, which is put back. */
    private fun level(mean: Double, noise: Double) { powerSum += mean + MORE_NOISE * noise; powerN++ }

    /** How clear the bits just read are, by how much they differ from their neighbours, ten by ten: enough for [bend], or for the gain they bear out to be told. */
    private fun clearness() {
        var a = 0f; var v = 0f
        for (k in 0 until BLOCK step 10) { var s = 0f; var q = 0f; for (i in k until k + 10) { s += abs(out[i]); q += out[i] * out[i] }; a += s; v += q - s * s / 10 }
        a /= BLOCK; v /= 0.9f * BLOCK
        clear = if (a * a > 10 * v) a / (v + 1e-9f) else 0f
        if (a * a > 4 * v) bend()
    }

    /** Takes what the deviation is off by out of the samples; which way each bit turned is told from the sample before. */
    private fun straighten(): Boolean {
        val r = ur[BLOCK - 1]; val i = ui[BLOCK - 1]
        // What was taken out so far stays out when nothing more is off: the phase would jump.
        val off = bent != 0f || lean != 0.0
        if (off) {
            var a = lean; var x = lr; var y = li
            for (k in 0 until BLOCK + AHEAD) {
                val u = ur[k]; val v = ui[k]
                a += if (u * x + v * y >= 0) bent else -bent
                if (k == BLOCK - 1) lean = Math.IEEEremainder(a, 2 * PI)
                val c = cos(a).toFloat(); val s = sin(a).toFloat()
                ur[k] = u * c + v * s; ui[k] = v * c - u * s
                x = u; y = v
            }
        }
        lr = r; li = i
        return off
    }

    /** The deviation's error to begin with, from what was looked at: none, unless some 7 % more or less make one line of the bits much better. */
    private fun guess(): Float {
        val e = DoubleArray(3)
        for (i in e.indices) {
            bent = (i - 1) * 0.11f; lean = 0.0; lr = 0f; li = 0f
            var from = at
            while (from + (BLOCK + AHEAD) * SPS + pulse.size <= lookAt) { sample(from, BLOCK + AHEAD, ur, ui); straighten(); e[i] += onePhase(ur, ui); from += BLOCK * SPS }
        }
        lean = 0.0; lr = 0f; li = 0f
        return if (e[0] > 1.25 * e[1] && e[0] > e[2]) -0.11f else if (e[2] > 1.25 * e[1]) 0.11f else 0f
    }

    /**
     * How far the phase still goes with the bits' turns, over stretches of [STRETCH] bits and beside its slope, corrects [bent], a little at a time: on the move
     * the phase has turns of its own, which over many stretches have nothing to do with the bits'.
     */
    private fun bend() {
        var n = 0; var t = 0.0; var p = 0.0; var tt = 0.0; var tp = 0.0
        var k = 0
        while (k + STRETCH < BLOCK) {
            var turns = 0
            for (i in k until k + STRETCH) turns += if ((out[i + 1] >= 0) == (out[i] >= 0)) 1 else -1
            val b = track.phase[k + STRETCH] - track.phase[k]
            n++; t += turns; p += b; tt += turns * turns; tp += turns * b
            k += STRETCH
        }
        val own = tt - t * t / n
        if (own > BLOCK / 4) bent = (bent + 0.1 * (tp - t * p / n) / own).toFloat().coerceIn(-0.25f, 0.25f)
    }

    private fun block() {
        turn()
        sample(at, BLOCK + AHEAD, ur, ui)
        val now = onePhase(ur, ui)
        val straight = if (straighten()) onePhase(ur, ui) else now
        sample(at - 1, BLOCK, er, ei); val early = onePhase(er, ei)
        sample(at + 1, BLOCK, er, ei); val late = onePhase(er, ei)
        // A bit's neighbours leak across its phase: the squares add up to 0.39 of the carrier's power. The rest of the mean power is noise.
        val mean = power(ur, ui) + 1e-12
        val signal = (straight / BLOCK / 0.39).coerceIn(mean * 0.05, mean / 1.3)
        val noise = (mean - 1.64 * signal).coerceAtLeast(0.05 * signal)
        level(mean, noise)
        val gain = maxOf((2 * sqrt(signal) / noise).toFloat(), clear)
        val slope = track.follow(ur, ui, gain)
        for (k in 0 until BLOCK) { val t = track.phase[k]; out[k] = (ur[k] * cos(t) + ui[k] * sin(t)).toFloat() }
        clearness()
        for (k in 0 until BLOCK) out[k] *= 2 * gain
        onBits(out, BLOCK)
        // Half the phase's slope goes into the carrier, its phase held at the next block; the bits move by one sample at the most.
        val next = at + BLOCK * SPS
        phase0 = Math.IEEEremainder(phase0 - 0.5 * slope / SPS * next, 2 * PI)
        w += 0.5 * slope / SPS
        at = next + if (early > now * 1.002 && early >= late) -1 else if (late > now * 1.002) 1 else 0
        quarter = (quarter + BLOCK) and 3
    }

    private companion object {
        const val SPS = TetrapolReceiver.SPS
        const val RATE = TetrapolReceiver.WORK_RATE
        /** Bits read at a time (50 ms), and those after them that help to tell the phase. */
        const val BLOCK = 400
        const val AHEAD = 64
        const val STRETCH = 20
        const val MARGIN = 4
        /** The bits whose samples are kept, for another carrier may have come in their time: a little over sixty frames. */
        const val HELD = 10_400
        /** A crystal 20 ppm off at 470 MHz, and how far a carrier is looked for only to be put aside. */
        const val REACH_HZ = 9_500.0
        const val FAR_HZ = 13_500.0
        /** How far over their surroundings both lines together must stand after one, two, three and four looks: noise does not get there. */
        val LEAST = floatArrayOf(20f, 13f, 10.4f, 9f)
        /** What a carrier of power 1 is behind the matched filter. */
        const val GAIN = 15.0
        /** What a channel of 12 kHz holds of the noise beyond what the matched filter lets through. */
        const val MORE_NOISE = 1.24

        /** The main pulse of GMSK with a Gaussian filter of BT 0.25, over five bits, its energy 1. */
        fun laurent(): FloatArray {
            val bits = 4; val fine = 64
            // The frequency's pulse: a bit through the Gaussian, added up twice to give the phase.
            val sigma = sqrt(ln(2.0)) / (2 * PI * 0.25)
            val step = 1.0 / (SPS * fine)
            val bell = DoubleArray((bits + 2) * SPS * fine + 1)
            for (i in 1 until bell.size) { val t = (i - 0.5) * step - bits / 2.0 - 1; bell[i] = bell[i - 1] + exp(-t * t / (2 * sigma * sigma)) }
            val q = DoubleArray(bits * SPS + 1)
            var sum = 0.0
            for (i in 1 until q.size) { for (k in 0 until fine) { val j = ((i - 1) * fine + k) + SPS * fine / 2; sum += bell[j + SPS * fine] - bell[j] }; q[i] = sum }
            fun psi(t: Int) = when { t <= 0 || t >= 2 * bits * SPS -> 0.0; t <= bits * SPS -> PI / 2 * q[t] / sum; else -> PI / 2 * (1 - q[t - bits * SPS] / sum) }
            val p = DoubleArray((bits + 1) * SPS + 1) { t -> var v = 1.0; for (i in 0 until bits) v *= sin(psi(t + i * SPS)); v }
            val e = sqrt(p.sumOf { it * it })
            return FloatArray(p.size) { (p[it] / e).toFloat() }
        }
    }
}

/**
 * TETRAPOL frames from their 152 bits as soft values (positive for a 0). In UHF each bit is sent added to the one or two before: a code of
 * its own, of four states, and the frame's cyclic one is another. They are read in turns, each told what the other makes of every bit (serially
 * concatenated codes; S. Benedetto, D. Divsalar, G. Montorsi and F. Pollara, 1998): four turns are worth 1.5 dB over one.
 */
internal class TetrapolDecoder {
    private val x = FloatArray(BITS)
    /** The coded bits in the order sent: what the bits say of them, and what the cyclic code said beyond that. */
    private val heard = FloatArray(BITS); private val prior = FloatArray(BITS)
    /** The same in the code's order. */
    private val coded = FloatArray(BITS); private val made = FloatArray(BITS)
    private val word = FloatArray(PART1 + PART2); private val u = ByteArray(PART1 + PART2)
    private val ahead = FloatArray(4 * (BITS + 1)); private val behind = FloatArray(4 * (BITS + 1))
    private val best = FloatArray(6)
    private var straight = 0f; private var turned = 0f; private var slip = 0f; private var errors = 0

    /** The frame in [soft] under one band coding and scrambling constant: good when its check agrees and its bits explain what came. */
    fun decode(soft: FloatArray, band: Int, scr: Int): Tetrapol.Frame {
        for (j in 0 until BITS) x[j] = if (Tetrapol.scrambleBit(j, scr) != 0) -soft[j] else soft[j]
        prior.fill(0f)
        var type = Tetrapol.DATA
        var passed = false
        for (turn in 1..(if (band == Tetrapol.UHF) TURNS else 1)) {
            if (band == Tetrapol.UHF) unprecode() else x.copyInto(heard)
            for (j in 0 until CODED) coded[j] = heard[Tetrapol.interleaveIndex(j, band, Tetrapol.DATA)]
            cyclic(0, PART1)
            // The first bit says which kind of frame it is, and so where the other bits lie. Those of a voice frame are bare.
            if (turn == 1) type = if (word[0] > 0) Tetrapol.VOICE else Tetrapol.DATA
            for (j in CODED until BITS) coded[j] = heard[Tetrapol.interleaveIndex(j, band, type)]
            if (type == Tetrapol.DATA) cyclic(PART1, PART2) else made.fill(0f, CODED)
            for (i in u.indices) u[i] = if (word[i] < 0) 1 else 0
            passed = Tetrapol.intact(u, type)
            if (passed) break
            for (j in 0 until BITS) prior[Tetrapol.interleaveIndex(j, band, type)] = made[j]
        }
        straight = 0f; errors = 0
        if (type == Tetrapol.VOICE) {
            val v = Tetrapol.VoiceFrame(scramble = scr)
            for (i in 0 until 20) v.codec[i] = u[1 + i]
            for (i in 0 until Tetrapol.VOICE_BITS - 20) v.codec[20 + i] = if (coded[CODED + i] < 0) 1 else 0
            v.asb[0] = u[21]; v.asb[1] = u[22]
            for (j in 0 until CODED) coded[j] = unprecoded(x, Tetrapol.interleaveIndex(j, band, type), band)
            val all = total(coded, CODED)
            turned = -all; slip = all
            for (j in 0 until CODED) lay(coded[j], Tetrapol.codedBit(u, 0, PART1, j))
            return Tetrapol.Frame(type, passed && straight >= EXPLAINED * all, errors, voice = v)
        }
        val d = Tetrapol.DataFrame(scramble = scr)
        for (i in 0 until Tetrapol.PAYLOAD_BITS) d.payload[i] = u[1 + i]
        d.asb[0] = u[67]; d.asb[1] = u[68]
        val sent = Tetrapol.encodeData(d, band)
        val all = total(soft, BITS)
        // A deep fade can turn the phase by half a turn in the middle of a frame, which UHF's precoding does not mind.
        turned = 0f; slip = SLIP * all
        for (j in 0 until BITS) lay(soft[j], sent[Tetrapol.HDR_BITS + j].toInt())
        return Tetrapol.Frame(type, passed && maxOf(straight, turned) >= EXPLAINED * all, errors, data = d)
    }

    private fun total(x: FloatArray, n: Int): Float { var t = 0f; for (j in 0 until n) t += abs(x[j]); return t }

    /** How much of [all] the bits laid one after the other agree with, in the stretches' best signs. */
    private fun lay(v: Float, bit: Int) {
        val x = if (bit == 0) v else -v
        val s = straight; val t = turned
        straight = maxOf(s, t - slip) + x
        turned = maxOf(t, s - slip) - x
        if (x < 0) errors++
    }

    /**
     * Adds to [score], for the 128 scrambling constants in UHF, then in VHF, the share of the first 52 coded bits of [soft] (the same in every kind of
     * frame) that the code's best road explains. The right one stands out after a few frames, whatever they say.
     */
    fun weigh(soft: FloatArray, score: FloatArray) {
        for (b in 0..1) {
            val band = if (b == 0) Tetrapol.UHF else Tetrapol.VHF
            var total = 1e-9f
            for (j in 0 until CODED) { heard[j] = unprecoded(soft, Tetrapol.interleaveIndex(j, band, Tetrapol.DATA), band); total += abs(heard[j]) }
            for (s in 0 until 128) {
                val turned = FLIPS[b][s]
                for (j in 0 until CODED) coded[j] = if (turned[j]) -heard[j] else heard[j]
                score[128 * b + s] += road() / total
            }
        }
    }

    /** What the best road through the first part's code makes of [coded], the way round begun a little early: near enough to rank. */
    private fun road(): Float {
        var m0 = 0f; var m1 = 0f; var m2 = 0f; var m3 = 0f
        var start = 0f
        for (i in 0 until PART1 + 6) {
            if (i == 6) start = maxOf(maxOf(m0, m1), maxOf(m2, m3))
            val k = 2 * (i % PART1)
            val p = (coded[k] + coded[k + 1]) / 2; val q = (coded[k] - coded[k + 1]) / 2
            // State 2a + b: the last bit and the one before. What is sent: bit + a + b, then bit + b.
            val n0 = maxOf(m0 + p, m1 - p); val n1 = maxOf(m2 - q, m3 + q)
            val n2 = maxOf(m0 - p, m1 + p); val n3 = maxOf(m2 + q, m3 - q)
            m0 = n0; m1 = n1; m2 = n2; m3 = n3
        }
        return maxOf(maxOf(m0, m1), maxOf(m2, m3)) - start
    }

    /** Bit [k] before the precoding, from the sent bits alone. */
    private fun unprecoded(x: FloatArray, k: Int, band: Int): Float {
        if (band != Tetrapol.UHF || k == 0) return x[k]
        val a = x[k]; val b = x[k - Tetrapol.lag(k)]
        val v = min(abs(a), abs(b)) + soften(abs(a) + abs(b)) - soften(abs(abs(a) - abs(b)))
        return if ((a < 0) != (b < 0)) -v else v
    }

    private fun soften(x: Float) = if (x > 8) 0f else ln(1 + exp(-x))

    /** Every road through the precoding's four states (the last bit sent and the one before) weighed forward and backward: what the sent bits say of those before it, beyond [prior]. */
    private fun unprecode() {
        ahead.fill(-1e30f); ahead[0] = 0f
        behind.fill(-1e30f, 0, 4 * BITS); behind.fill(0f, 4 * BITS)
        for (j in 0 until BITS) for (s in 0 until 4) for (bit in 0..1) {
            val n = 4 * (j + 1) + 2 * bit + (s shr 1)
            val v = ahead[4 * j + s] + step(j, s, bit)
            if (v > ahead[n]) ahead[n] = v
        }
        for (j in BITS - 1 downTo 0) {
            best.fill(-1e30f)
            for (s in 0 until 4) for (bit in 0..1) {
                val v = behind[4 * (j + 1) + 2 * bit + (s shr 1)] + step(j, s, bit)
                if (v > behind[4 * j + s]) behind[4 * j + s] = v
                val c = before(j, s, bit)
                if (v + ahead[4 * j + s] > best[c]) best[c] = v + ahead[4 * j + s]
            }
            heard[j] = best[0] - best[1] - prior[j]
        }
    }

    private fun before(j: Int, s: Int, bit: Int) = bit xor (if (Tetrapol.lag(j) == 2) s and 1 else s shr 1)
    private fun step(j: Int, s: Int, bit: Int) = ((if (bit == 0) x[j] else -x[j]) + (if (before(j, s, bit) == 0) prior[j] else -prior[j])) / 2

    /** The cyclic code of [n] bits from [from] on, each weighed in [word] and each coded bit beyond what was known of it in [made]: gone round, with [WRAP] bits more on each side for it to settle. */
    private fun cyclic(from: Int, n: Int) {
        val t = n + 2 * WRAP
        ahead.fill(0f, 0, 4); ahead.fill(-1e30f, 4, 4 * (t + 1))
        behind.fill(-1e30f, 0, 4 * t); behind.fill(0f, 4 * t, 4 * (t + 1))
        for (i in 0 until t) {
            val k = 2 * (from + (i + n - WRAP) % n)
            val p = (coded[k] + coded[k + 1]) / 2; val q = (coded[k] - coded[k + 1]) / 2
            for (s in 0 until 4) for (bit in 0..1) {
                val o = 4 * (i + 1) + 2 * bit + (s shr 1)
                val v = ahead[4 * i + s] + branch(s, bit, p, q)
                if (v > ahead[o]) ahead[o] = v
            }
        }
        for (i in t - 1 downTo 0) {
            val k = 2 * (from + (i + n - WRAP) % n)
            val p = (coded[k] + coded[k + 1]) / 2; val q = (coded[k] - coded[k + 1]) / 2
            best.fill(-1e30f)
            for (s in 0 until 4) for (bit in 0..1) {
                val v = behind[4 * (i + 1) + 2 * bit + (s shr 1)] + branch(s, bit, p, q)
                if (v > behind[4 * i + s]) behind[4 * i + s] = v
                val w = v + ahead[4 * i + s]
                val c0 = bit xor (s shr 1) xor (s and 1); val c1 = bit xor (s and 1)
                if (w > best[bit]) best[bit] = w
                if (w > best[2 + c0]) best[2 + c0] = w
                if (w > best[4 + c1]) best[4 + c1] = w
            }
            if (i in WRAP until WRAP + n) {
                word[k / 2] = best[0] - best[1]
                made[k] = best[2] - best[3] - coded[k]; made[k + 1] = best[4] - best[5] - coded[k + 1]
            }
        }
    }

    /** Half the sum of both coded bits' values, signed by what this step sends: bit + a + b, then bit + b. */
    private fun branch(s: Int, bit: Int, p: Float, q: Float): Float {
        val v = if (s < 2) p else -q
        return if (bit xor (s and 1) == 0) v else -v
    }

    private companion object {
        const val BITS = Tetrapol.DATA_BITS
        const val PART1 = Tetrapol.PART1
        const val PART2 = Tetrapol.PART2
        /** The coded bits of the first part. */
        const val CODED = 2 * PART1
        const val TURNS = 4
        const val WRAP = 12
        /**
         * The check is five bits and three known ones, three bits for voice, and every turn is one more try: a frame of anything else passes one time in
         * fifteen. Sent again, such a word explains 0.78 of what came at the most in UHF and 0.85 in VHF, where under 1 % of the frames really
         * sent are below 0.89 at -0.5 dB. Voice has only 52 coded bits to go by, and one frame in a hundred still gets through: [TetrapolReceiver] wants several.
         */
        const val EXPLAINED = 0.85f
        /** What a change of sign within a frame costs: as much as eight bits. */
        const val SLIP = 8f / BITS

        /** Whether each of the first coded bits is turned over, by band and scrambling constant. */
        val FLIPS = Array(2) { b ->
            val band = if (b == 0) Tetrapol.UHF else Tetrapol.VHF
            Array(128) { s ->
                BooleanArray(CODED) { j ->
                    val k = Tetrapol.interleaveIndex(j, band, Tetrapol.DATA)
                    val other = if (band == Tetrapol.UHF && k > 0) Tetrapol.scrambleBit(k - Tetrapol.lag(k), s) else 0
                    Tetrapol.scrambleBit(k, s) != other
                }
            }
        }
    }
}
