package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The strongest steady line of the HF audio (12 kS/s complex, upper sideband) between [loHz] and [hiHz]: where a CW
 * or PSK signal sits. Averaged spectra, one estimate a second; null when nothing stands [minDb] over the median.
 * [rate] is the audio's sample rate (the Listen tool's CW mode feeds 10 kS/s). [average] spectra of 4096 points go into
 * each estimate.
 */
class TonePicker(
    private val loHz: Double = 300.0, private val hiHz: Double = 2_700.0, private val minDb: Double = 8.0, private val smoothHz: Double = 0.0,
    private val rate: Int = HfAudioFront.RATE, private val average: Int = 3,
) {
    private val n = 4096
    private val fft = Fft(n)
    private val r = FloatArray(n); private val i = FloatArray(n)
    private val acc = DoubleArray(n)
    private var fill = 0
    private var blocks = 0
    private val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
    var hz: Double? = null; private set
    var snrDb = 0.0; private set

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        for (k in 0 until count) {
            r[fill] = re[k] * win[fill]; i[fill] = im[k] * win[fill]
            if (++fill == n) {
                fill = 0
                fft.forward(r, i)
                for (j in 0 until n) acc[j] += (r[j] * r[j] + i[j] * i[j]).toDouble()
                if (++blocks == average) { blocks = 0; pick() }
            }
        }
    }

    private fun pick() {
        val bin = rate.toDouble() / n
        val lo = (loHz / bin).toInt(); val hi = (hiHz / bin).toInt()
        val half = (smoothHz / bin).toInt()
        val sm = DoubleArray(hi - lo + 1) { k -> var s = 0.0; for (d in -half..half) s += acc[(lo + k + d).coerceIn(0, n / 2)]; s }
        val med = sm.sorted()[sm.size / 2]
        var best = 0; for (k in sm.indices) if (sm[k] > sm[best]) best = k
        snrDb = 10 * kotlin.math.log10(sm[best] / maxOf(med, 1e-20))
        hz = if (snrDb >= minDb) (lo + best) * bin else null
        acc.fill(0.0)
    }
}

/** International Morse code. */
object Morse {
    val CODES = mapOf(
        ".-" to 'A', "-..." to 'B', "-.-." to 'C', "-.." to 'D', "." to 'E', "..-." to 'F', "--." to 'G', "...." to 'H', ".." to 'I', ".---" to 'J',
        "-.-" to 'K', ".-.." to 'L', "--" to 'M', "-." to 'N', "---" to 'O', ".--." to 'P', "--.-" to 'Q', ".-." to 'R', "..." to 'S', "-" to 'T',
        "..-" to 'U', "...-" to 'V', ".--" to 'W', "-..-" to 'X', "-.--" to 'Y', "--.." to 'Z',
        "-----" to '0', ".----" to '1', "..---" to '2', "...--" to '3', "....-" to '4', "....." to '5', "-...." to '6', "--..." to '7', "---.." to '8', "----." to '9',
        ".-.-.-" to '.', "--..--" to ',', "..--.." to '?', "-..-." to '/', "-...-" to '=', ".-.-." to '+', "-....-" to '-', ".--.-." to '@', "---..." to ':',
    )
    private val REV = CODES.entries.associate { (k, v) -> v to k }

    /** Key-down / key-up durations of [text] at [wpm] (PARIS: a dot is 1200 / wpm ms), marks first (for the tests). */
    fun timing(text: String, wpm: Double): List<Pair<Boolean, Double>> {
        val dot = 1200.0 / wpm
        val out = ArrayList<Pair<Boolean, Double>>()
        text.uppercase().forEachIndexed { ci, c ->
            if (c == ' ') { if (out.isNotEmpty()) out[out.size - 1] = false to 7 * dot; return@forEachIndexed }
            val code = REV[c] ?: return@forEachIndexed
            code.forEachIndexed { k, e -> out += true to (if (e == '.') dot else 3 * dot); out += false to (if (k < code.length - 1) dot else 3 * dot) }
        }
        return out
    }
}

/**
 * CW (Morse) from the HF audio: the strongest tone found by itself, narrowed to ±60 Hz, its envelope against a threshold
 * half way between the quiet and the keyed level; marks and gaps measured, the dot length learnt from them (the
 * shortest marks), elements, letters and words cut by the gaps (2 and 5 dots). Also gives the speed in words a minute.
 * [rate] is the audio's sample rate, a multiple of 1 kHz: 12 kS/s from the HF text tool, 10 kS/s from Listen's CW mode.
 * The tone is looked for between [loHz] and [hiHz], and taken to be at [startHz] until one is found.
 */
class CwDecoder(
    private val rate: Int = HfAudioFront.RATE, loHz: Double = 300.0, hiHz: Double = 1_500.0, startHz: Double = 700.0,
    private val onChar: (Char) -> Unit,
) {
    private val picker = TonePicker(loHz, hiHz, 10.0, rate = rate)
    private var toneHz = startHz
    private var phase = 0.0
    // Down to 1 kS/s: the envelope is then read a millisecond at a time.
    private val decim = rate / 1_000
    private val dec1 = FloatDecimator(decim, 150.0 / rate, 96)
    private var mr = FloatArray(0); private var mi = FloatArray(0)
    private val br = FloatArray(4096); private val bi = FloatArray(4096)
    private var env = 0.0
    private var hi = 0.0
    private var lo = 1e-9
    private var on = false
    private var run = 0
    private var dotMs = 60.0
    private val code = StringBuilder()
    private var spaced = true
    // Milliseconds of envelope so far, and when the tone picker last found a tone standing out of the noise.
    private var nowMs = 0L
    private var heardMs = -HEARD_MS - 1
    /** The tone heard (Hz in the audio) and the speed (words a minute). */
    val tone: Double get() = toneHz
    /** The tone that stands out of the noise now (Hz in the audio), null when none does. */
    val heard: Double? get() = picker.hz
    val wpm: Double get() = 1200.0 / dotMs

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        picker.feed(re, im, n)
        // Kept within a few hertz: the half-dot sum below is coherent.
        picker.hz?.let { if (kotlin.math.abs(it - toneHz) > 4) toneHz = it; heardMs = nowMs }
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n) }
        val step = -2 * PI * toneHz / rate
        for (k in 0 until n) {
            val c = cos(phase).toFloat(); val s = sin(phase).toFloat()
            mr[k] = re[k] * c - im[k] * s; mi[k] = re[k] * s + im[k] * c
            phase += step; if (phase < -PI) phase += 2 * PI
        }
        var off = 0
        while (off < n) {
            val m = minOf(n - off, decim * (br.size - 1))
            val k = dec1.process(mr.copyOfRange(off, off + m), mi.copyOfRange(off, off + m), m, br, bi)
            for (j in 0 until k) sample(integrate(br[j], bi[j]))
            off += m
        }
    }

    // The tone summed over half a dot before its level is taken (a filter matched to the element, some 10 to 40 Hz
    // wide where the decimator leaves several hundred): the envelope of a weak keyed tone stands out of the noise.
    private val ringR = FloatArray(MAX_SUM); private val ringI = FloatArray(MAX_SUM)
    private var ringPos = 0
    private var sumLen = 0
    private var sumR = 0.0; private var sumI = 0.0

    private fun integrate(x: Float, y: Float): Double {
        val want = (dotMs / 2).toInt().coerceIn(MIN_SUM, MAX_SUM)
        ringR[ringPos] = x; ringI[ringPos] = y
        if (want != sumLen) {
            // A new length (the speed changed): summed afresh over the samples already held.
            sumLen = want
            sumR = 0.0; sumI = 0.0
            for (q in 0 until sumLen) { val p = (ringPos - q + MAX_SUM) % MAX_SUM; sumR += ringR[p]; sumI += ringI[p] }
        } else {
            val old = (ringPos - sumLen + MAX_SUM) % MAX_SUM
            sumR += x - ringR[old]; sumI += y - ringI[old]
        }
        if (++ringPos == MAX_SUM) ringPos = 0
        return hypot(sumR, sumI) / sumLen
    }

    /** A character out, while a tone has been heard lately: noise alone, keyed by nothing, prints nothing. */
    private fun emit(c: Char) { if (nowMs - heardMs <= HEARD_MS) onChar(c) }

    /** One envelope sample at 1 kHz (a millisecond). */
    fun sample(a: Double) {
        nowMs++
        env += (a - env) * 0.3
        // The keyed level follows the peaks, the quiet the troughs; the threshold between them.
        hi = if (env > hi) env else hi + (env - hi) * 0.0005
        lo = if (env < lo) env else lo + (env - lo) * 0.0005
        if (hi < lo * 4) { run++; if (!on && run > 7 * dotMs && !spaced) gap(run.toDouble()); return }
        val thr = lo + (hi - lo) * (if (on) 0.35 else 0.55)
        val now = env > thr
        if (now != on) {
            if (on) mark(run.toDouble()) else gap(run.toDouble())
            on = now; run = 0
        }
        run++
        if (!on && run.toDouble() == (5 * dotMs).toInt().toDouble()) gap(run.toDouble())
    }

    private fun mark(ms: Double) {
        if (ms < 8) return
        // The dot: a mark under twice the dot is one; the estimate follows the dots (and a third of the dashes).
        if (ms < 2 * dotMs) { code.append('.'); dotMs += (ms - dotMs) * 0.2 } else { code.append('-'); dotMs += (ms / 3 - dotMs) * 0.1 }
        dotMs = dotMs.coerceIn(20.0, 400.0)
        spaced = false
    }

    private fun gap(ms: Double) {
        if (ms >= 2 * dotMs && code.isNotEmpty()) { emit(Morse.CODES[code.toString()] ?: '*'); code.setLength(0) }
        if (ms >= 5 * dotMs && !spaced) { emit(' '); spaced = true }
    }

    companion object {
        private const val MIN_SUM = 4
        private const val MAX_SUM = 64
        /** How long after the last tone found the text still goes out: a fade, a pause between overs. */
        private const val HEARD_MS = 6_000L

        /** Complex 12 kS/s of keyed [text] at [wpm] on a [toneHz] tone (for the tests). */
        fun modulate(text: String, wpm: Double, toneHz: Double = 700.0): Pair<FloatArray, FloatArray> {
            val t = listOf(false to 500.0) + Morse.timing(text, wpm) + listOf(false to 800.0)
            val n = (t.sumOf { it.second } * 12).toInt()
            val re = FloatArray(n); val im = FloatArray(n)
            var k = 0
            var env = 0.0
            for ((key, ms) in t) {
                repeat((ms * 12).toInt()) {
                    env += ((if (key) 1.0 else 0.0) - env) * 0.02
                    val p = 2 * PI * toneHz * k / HfAudioFront.RATE
                    if (k < n) { re[k] = (env * cos(p)).toFloat(); im[k] = (env * sin(p)).toFloat() }
                    k++
                }
            }
            return re to im
        }
    }
}

/** PSK31 varicode (from OnAir, GPL-3.0-or-later, after fldigi). */
object Varicode {
    val CODES = arrayOf(
        "1010101011", "1011011011", "1011101101", "1101110111", "1011101011", "1101011111", "1011101111", "1011111101",
        "1011111111", "11101111", "11101", "1101101111", "1011011101", "11111", "1101110101", "1110101011",
        "1011110111", "1011110101", "1110101101", "1110101111", "1101011011", "1101101011", "1101101101", "1101010111",
        "1101111011", "1101111101", "1110110111", "1101010101", "1101011101", "1110111011", "1011111011", "1101111111",
        "1", "111111111", "101011111", "111110101", "111011011", "1011010101", "1010111011", "101111111",
        "11111011", "11110111", "101101111", "111011111", "1110101", "110101", "1010111", "110101111",
        "10110111", "10111101", "11101101", "11111111", "101110111", "101011011", "101101011", "110101101",
        "110101011", "110110111", "11110101", "110111101", "111101101", "1010101", "111010111", "1010101111",
        "1010111101", "1111101", "11101011", "10101101", "10110101", "1110111", "11011011", "11111101",
        "101010101", "1111111", "111111101", "101111101", "11010111", "10111011", "11011101", "10101011",
        "11010101", "111011101", "10101111", "1101111", "1101101", "101010111", "110110101", "101011101",
        "101110101", "101111011", "1010101101", "111110111", "111101111", "111111011", "1010111111", "101101101",
        "1011011111", "1011", "1011111", "101111", "101101", "11", "111101", "1011011",
        "101011", "1101", "111101011", "10111111", "11011", "111011", "1111", "111",
        "111111", "110111111", "10101", "10111", "101", "110111", "1111011", "1101011",
        "11011111", "1011101", "111010101", "1010110111", "110111011", "1010110101", "1011010111", "1110110101",
    )
    private val BY = CODES.withIndex().associate { (i, c) -> c to i }
    fun char(code: String): Char? = BY[code]?.toChar()
    /** Bits of [text], each character followed by 00 (for the tests). */
    fun bits(text: String): IntArray = text.flatMap { c -> (CODES[c.code and 0x7F] + "00").map { it - '0' } }.toIntArray()
}

/**
 * PSK31 (BPSK at 31.25 Bd, varicode) on the strongest signal of the audio: the signal brought to 0 Hz and down to
 * 500 S/s (16 samples a symbol), through the filter matched to the symbol's raised-cosine pulse (two symbols long,
 * as fldigi does), the symbol clock kept by a Gardner timing detector (carrier-phase blind, so it holds through the
 * drift), the phase change from one symbol to the next (none = 1, a reversal = 0) and the carrier's drift pulled out
 * of it.
 */
class Psk31Decoder(private val onChar: (Char) -> Unit) {
    // Six spectra (two seconds) a pick: a weak signal still stands out of the averaged noise.
    private val picker = TonePicker(300.0, 2_700.0, 7.0, 16.0, average = 6)
    private var carrier = 1_000.0
    private var phase = 0.0
    private val dec = FloatDecimator(24, 40.0 / HfAudioFront.RATE, 192)
    private var mr = FloatArray(0); private var mi = FloatArray(0)
    private val br = FloatArray(4096); private val bi = FloatArray(4096)
    // The matched filter: the PSK31 pulse, sin² over two symbols.
    private val mf = FloatArray(2 * SPS) { val s = sin(PI * (it + 0.5) / (2 * SPS)); (s * s).toFloat() }
    private val mfR = FloatArray(4 * SPS); private val mfI = FloatArray(4 * SPS)
    private var mfPos = 0
    // The last matched-filter outputs, for the sample half a symbol back.
    private val histR = FloatArray(SPS); private val histI = FloatArray(SPS)
    private var histPos = 0
    private var clk = 0.0
    private var pr = 0f; private var pi = 0f
    private val bits = StringBuilder()
    private var zeros = 0
    /** The carrier in the audio, Hz; whether text is coming. */
    val carrierHz: Double get() = carrier
    var dcd = false; private set
    private var quality = 0.0

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        picker.feed(re, im, n)
        picker.hz?.let { if (kotlin.math.abs(it - carrier) > 20) { carrier = it } }
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n) }
        for (j in 0 until n) {
            val c = cos(phase).toFloat(); val s = sin(phase).toFloat()
            mr[j] = re[j] * c - im[j] * s; mi[j] = re[j] * s + im[j] * c
            phase -= 2 * PI * carrier / HfAudioFront.RATE
            if (phase < -PI) phase += 2 * PI
        }
        var off = 0
        while (off < n) {
            val m = minOf(n - off, 24 * (br.size - 1))
            val c = dec.process(mr.copyOfRange(off, off + m), mi.copyOfRange(off, off + m), m, br, bi)
            for (j in 0 until c) sample(br[j], bi[j])
            off += m
        }
    }

    private fun sample(x0: Float, y0: Float) {
        // Matched filter (a ring written twice, so the taps run over one stretch).
        val L = mf.size
        mfR[mfPos] = x0; mfR[mfPos + L] = x0; mfI[mfPos] = y0; mfI[mfPos + L] = y0
        if (++mfPos == L) mfPos = 0
        var x = 0f; var y = 0f
        for (j in 0 until L) { x += mf[j] * mfR[mfPos + j]; y += mf[j] * mfI[mfPos + j] }
        histR[histPos] = x; histI[histPos] = y
        if (++histPos == SPS) histPos = 0
        clk += 1.0
        if (clk < SPS) return
        clk -= SPS
        // The sample half a symbol back is the one written SPS / 2 samples ago.
        val hm = (histPos + SPS / 2 - 1) % SPS
        val mR = histR[hm]; val mI = histI[hm]
        // Gardner: the middle between two symbols leans towards the later one when the clock is late.
        val e = (mR * (x - pr) + mI * (y - pi)).toDouble()
        val p = (x * x + y * y + pr * pr + pi * pi).toDouble() + 1e-20
        clk += (e / p).coerceIn(-1.0, 1.0) * 0.6
        val dr = x * pr + y * pi
        val di = y * pr - x * pi
        pr = x; pi = y
        val mag = hypot(dr, di)
        if (mag <= 0f) return
        // BPSK: the phase change is 0 or π; what is left over is the carrier's drift.
        val ang = atan2(di.toDouble(), dr.toDouble())
        val err = if (kotlin.math.abs(ang) < PI / 2) ang else (if (ang > 0) ang - PI else ang + PI)
        carrier += err / (2 * PI) * 31.25 * 0.05
        quality += ((1 - 4 * kotlin.math.abs(err) / PI) - quality) * 0.1
        dcd = quality > 0.4
        bit(if (dr > 0) 1 else 0)
    }

    private fun bit(b: Int) {
        if (b == 0) {
            zeros++
            if (zeros == 2) {
                // Two zeros end a character (the first was already taken into the code).
                val code = bits.toString().dropLast(1)
                if (code.isNotEmpty() && dcd) Varicode.char(code)?.let { onChar(it) }
                bits.setLength(0)
                return
            }
        } else zeros = 0
        if (zeros < 2) bits.append(b)
        if (bits.length > 12) bits.setLength(0)
    }

    companion object {
        const val SPS = 16

        /** Complex 12 kS/s of PSK31 for [text] on a [carrierHz] carrier, with idle reversals first (for the tests). */
        fun modulate(text: String, carrierHz: Double = 1_000.0): Pair<FloatArray, FloatArray> {
            val b = IntArray(64) + Varicode.bits(text) + IntArray(64)
            val spb = HfAudioFront.RATE / 31.25
            val n = (b.size * spb).toInt()
            val re = FloatArray(n); val im = FloatArray(n)
            var sign = 1.0
            var prevSign = 1.0
            for (s in b.indices) {
                prevSign = sign
                if (b[s] == 0) sign = -sign
                for (j in 0 until spb.toInt()) {
                    val idx = (s * spb).toInt() + j
                    if (idx >= n) break
                    // Raised cosine shaping between the old and new phase.
                    val t = j / spb
                    val amp = if (sign != prevSign) (prevSign * (1 + cos(PI * t)) / 2 + sign * (1 - cos(PI * t)) / 2) else sign
                    val p = 2 * PI * carrierHz * idx / HfAudioFront.RATE
                    re[idx] = (amp * cos(p)).toFloat(); im[idx] = (amp * sin(p)).toFloat()
                }
            }
            return re to im
        }

        fun rms(a: FloatArray) = sqrt(a.sumOf { (it * it).toDouble() } / a.size)
    }
}
