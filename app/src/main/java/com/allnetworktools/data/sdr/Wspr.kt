package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** One WSPR spot: callsign, locator, power, and where in the 200 Hz window it was. */
data class WsprSpot(val call: String, val grid: String, val dbm: Int, val freqHz: Float, val dtS: Float, val snrDb: Int) {
    val text: String get() = "$call $grid $dbm"
    /** The power in watts ("37 dBm" is 5 W). */
    val watts: Double get() = Math.pow(10.0, (dbm - 30) / 10.0)
}

/**
 * WSPR (K1JT): 50 bits (callsign, 4-character locator, power) through a rate 1/2, K = 32 convolutional code,
 * interleaved by bit reversal, on 162 symbols of 4-FSK 1.4648 Hz apart, 0.683 s each (110.6 s), the low bit of each
 * symbol a known sync vector. Two-minute slots from the even minute. Received at 375 S/s complex, the 200 Hz window
 * at 0; decoded with Fano's sequential decoder, as wsprd does.
 */
object Wspr {
    const val RATE = 375
    const val SYMBOL_SAMPLES = 256
    const val TONE_HZ = RATE.toFloat() / SYMBOL_SAMPLES
    const val SYMBOLS = 162
    private const val POLY1 = 0xF2D05351.toInt()
    private const val POLY2 = 0xE4613C47.toInt()
    private const val NBITS = 81
    private const val FULL_SEARCH = 125_000 * NBITS
    private const val SLOT_CYCLES = 4 * FULL_SEARCH

    val SYNC = intArrayOf(
        1, 1, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1,
        0, 0, 0, 0, 0, 0, 1, 0, 1, 1, 0, 0, 1, 1, 0, 1, 0, 0, 0, 1, 1, 0, 1, 0, 0, 0, 0, 1, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 0, 1,
        0, 0, 1, 0, 1, 1, 0, 0, 0, 1, 1, 0, 1, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 1, 0, 0, 1, 1, 1, 0, 1, 1, 0, 0, 1, 1,
        0, 1, 0, 0, 0, 1, 1, 1, 0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 1, 1, 0, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1, 0, 1, 1, 0, 0, 0, 1, 1, 0,
        0, 0,
    )

    /** Where each of the 162 coded bits goes: 8-bit indices bit-reversed, those beyond 161 skipped. */
    val INTERLEAVE: IntArray = IntArray(SYMBOLS).also { map ->
        var p = 0
        var i = 0
        while (p < SYMBOLS) {
            val j = Integer.reverse(i) ushr 24
            if (j < SYMBOLS) map[p++] = j
            i++
        }
    }

    private const val CALL_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ "

    // ---- message ----

    /** The 28-bit callsign number, or null when it is not a plain callsign of up to six characters. */
    fun packCall(call: String): Long? {
        val c = call.uppercase()
        if (c.length !in 3..6) return null
        val c6 = CharArray(6) { ' ' }
        when {
            c.length >= 3 && c[2].isDigit() -> c.forEachIndexed { i, ch -> c6[i] = ch }
            c[1].isDigit() && c.length <= 5 -> c.forEachIndexed { i, ch -> c6[i + 1] = ch }
            else -> return null
        }
        fun code(ch: Char) = CALL_CHARS.indexOf(ch)
        if (c6.any { code(it) < 0 } || code(c6[1]) == 36 || code(c6[2]) >= 10 || (3..5).any { c6[it] != ' ' && !c6[it].isLetter() }) return null
        var n = code(c6[0]).toLong()
        n = n * 36 + code(c6[1])
        n = n * 10 + code(c6[2])
        for (k in 3..5) n = n * 27 + (code(c6[k]) - 10).let { if (c6[k] == ' ') 26 else it }
        return n
    }

    fun unpackCall(n0: Long): String? {
        var n = n0
        if (n >= 262_177_560L) return null
        val c = CharArray(6)
        for (k in 5 downTo 3) { c[k] = CALL_CHARS[(n % 27 + 10).toInt()]; n /= 27 }
        c[2] = CALL_CHARS[(n % 10).toInt()]; n /= 10
        c[1] = CALL_CHARS[(n % 36).toInt()]; n /= 36
        if (n > 36) return null
        c[0] = CALL_CHARS[n.toInt()]
        return String(c).trim().takeIf { it.length >= 3 && !it.contains(' ') }
    }

    /** "F4ABC JN18 37" in 50 bits (7 bytes, MSB first); null when it is not a type 1 message. */
    fun pack(call: String, grid: String, dbm: Int): ByteArray? {
        val n = packCall(call) ?: return null
        val g = grid.uppercase()
        if (g.length != 4 || g[0] !in 'A'..'R' || g[1] !in 'A'..'R' || !g[2].isDigit() || !g[3].isDigit() || dbm !in 0..60) return null
        val m = ((179 - 10 * (g[0] - 'A') - (g[2] - '0')) * 180 + 10 * (g[1] - 'A') + (g[3] - '0')).toLong() * 128 + dbm + 64
        val d = ByteArray(11)
        d[0] = (n shr 20).toByte(); d[1] = (n shr 12).toByte(); d[2] = (n shr 4).toByte()
        d[3] = (((n and 0x0F) shl 4) or ((m shr 18) and 0x0F)).toByte()
        d[4] = (m shr 10).toByte(); d[5] = (m shr 2).toByte(); d[6] = ((m and 0x03) shl 6).toByte()
        return d
    }

    fun unpack(d: ByteArray, freqHz: Float = 0f, dtS: Float = 0f, snrDb: Int = 0): WsprSpot? {
        fun u(i: Int) = d[i].toLong() and 0xFF
        val n = (u(0) shl 20) or (u(1) shl 12) or (u(2) shl 4) or (u(3) shr 4)
        val m = ((u(3) and 0x0F) shl 18) or (u(4) shl 10) or (u(5) shl 2) or (u(6) shr 6)
        val power = (m and 0x7F).toInt() - 64
        val ng = (m shr 7).toInt()
        // Only type 1 (plain call, 4-character locator); powers end in 0, 3 or 7.
        if (power !in 0..60 || power % 10 !in intArrayOf(0, 3, 7) || ng >= 32400) return null
        val call = unpackCall(n) ?: return null
        val q = ng / 180
        val r = ng % 180
        val g0 = (179 - q) / 10
        val g2 = (179 - q) % 10
        if (g0 !in 0..17 || r / 10 !in 0..17) return null
        val grid = "${'A' + g0}${'A' + r / 10}${'0' + g2}${'0' + r % 10}"
        return WsprSpot(call, grid, power, freqHz, dtS, snrDb)
    }

    private fun parity(x: Int) = Integer.bitCount(x) and 1

    /** The 162 channel symbols (0…3) of a packed message. */
    fun symbols(data: ByteArray): IntArray {
        val coded = IntArray(176)
        var state = 0
        for (i in 0 until 88) {
            val b = (data[i shr 3].toInt() shr (7 - (i and 7))) and 1
            state = (state shl 1) or b
            coded[2 * i] = parity(state and POLY1)
            coded[2 * i + 1] = parity(state and POLY2)
        }
        val inter = IntArray(SYMBOLS)
        for (p in 0 until SYMBOLS) inter[INTERLEAVE[p]] = coded[p]
        return IntArray(SYMBOLS) { 2 * inter[it] + SYNC[it] }
    }

    // ---- decoding ----

    /**
     * Fano sequential decoding (Phil Karn's algorithm, as wsprd runs it) of the 81 bits (50 and the 31-bit zero tail)
     * from [llr], the 162 deinterleaved soft symbols (positive: a 1). Fano's metric per coded bit, log2(2 p(bit | soft))
     * minus the code rate, against a threshold moved in steps of [delta]; no memory beyond one node a bit, so it can
     * search long ([maxCycles], 125 000 a bit: twelve times wsprd's usual; a search that gives up takes about 0.1 s on a
     * desktop). The cycles run are added to [spent][0] when given. Null when the search gives up.
     */
    fun sequentialDecode(llr: FloatArray, maxCycles: Int = FULL_SEARCH, delta: Float = 6f, spent: IntArray? = null): ByteArray? {
        fun bm(bit: Int, l: Float): Float {
            val x = if (bit == 1) l else -l
            val p = 1.0 / (1.0 + exp(-x.toDouble()))
            return ((ln(2 * p + 1e-12) / ln(2.0)) - 0.5).toFloat()
        }
        // The four branch metrics of each depth, by the two coded bits (first in bit 1).
        val metrics = Array(NBITS) { d -> FloatArray(4) { c -> bm(c shr 1, llr[2 * d]) + bm(c and 1, llr[2 * d + 1]) } }
        val state = IntArray(NBITS + 1)
        val gamma = FloatArray(NBITS + 1)
        val tm = Array(NBITS) { FloatArray(2) }
        val branch = IntArray(NBITS)
        val tail = NBITS - 31
        // The coded bits for a 0 at depth d from [st] (the register with the new bit in its lowest place).
        fun lsym(st: Int) = (parity(st and POLY1) shl 1) or parity(st and POLY2)
        fun sortBranches(d: Int) {
            val s0 = state[d]
            val l = lsym(s0)
            val m0 = metrics[d][l]
            if (d >= tail) { tm[d][0] = m0; tm[d][1] = Float.NEGATIVE_INFINITY; return }
            // A 1 flips both coded bits (both polynomials take the newest bit).
            val m1 = metrics[d][3 xor l]
            if (m0 >= m1) { tm[d][0] = m0; tm[d][1] = m1 } else { tm[d][0] = m1; tm[d][1] = m0; state[d] = s0 or 1 }
        }
        var d = 0
        state[0] = 0; gamma[0] = 0f
        sortBranches(0); branch[0] = 0
        var t = 0f
        var cycles = 0
        while (true) {
            if (++cycles > maxCycles) { if (spent != null) spent[0] += cycles - 1; return null }
            val ng = gamma[d] + tm[d][branch[d]]
            if (ng >= t) {
                // Forward; on a first visit the threshold is tightened as far as it goes.
                if (gamma[d] < t + delta) while (ng >= t + delta) t += delta
                gamma[d + 1] = ng
                state[d + 1] = state[d] shl 1
                if (++d == NBITS) break
                sortBranches(d)
                branch[d] = 0
                continue
            }
            // Cannot go forward: back up to try the other branch, or loosen the threshold.
            while (true) {
                if (d == 0 || gamma[d - 1] < t) {
                    t -= delta
                    if (branch[d] != 0) { branch[d] = 0; state[d] = state[d] xor 1 }
                    break
                }
                d--
                if (d < tail && branch[d] != 1) { branch[d] = 1; state[d] = state[d] xor 1; break }
            }
        }
        if (spent != null) spent[0] += cycles
        val out = ByteArray(11)
        for (i in 0 until 50) if (state[i] and 1 == 1) out[i shr 3] = (out[i shr 3].toInt() or (0x80 shr (i and 7))).toByte()
        return out
    }

    /** Powers of the 4 tones of symbol [k] at [f0] (Hz, tone 0), the signal starting at sample [start]. */
    private fun tonePowers(re: FloatArray, im: FloatArray, start: Int, k: Int, f0: Double, out: DoubleArray) {
        val s0 = start + k * SYMBOL_SAMPLES
        for (t in 0 until 4) {
            val w = 2 * PI * (f0 + t * TONE_HZ) / RATE
            var ar = 0.0
            var ai = 0.0
            // A rotating phasor instead of a sine per sample.
            var cr = cos(w * s0)
            var ci = -sin(w * s0)
            val dr = cos(w)
            val di = -sin(w)
            for (j in 0 until SYMBOL_SAMPLES) {
                val i = s0 + j
                if (i >= 0 && i < re.size) { ar += re[i] * cr - im[i] * ci; ai += re[i] * ci + im[i] * cr }
                val nr = cr * dr - ci * di
                ci = cr * di + ci * dr
                cr = nr
            }
            out[t] = ar * ar + ai * ai
        }
    }

    // Frequencies below are of tone 0; a spot is reported at the middle of its four tones, as WSJT-X does.
    private fun syncMetric(re: FloatArray, im: FloatArray, start: Int, f0: Double): Double {
        val p = DoubleArray(4)
        var s = 0.0
        for (k in 0 until SYMBOLS) {
            tonePowers(re, im, start, k, f0, p)
            val v = (p[1] + p[3]) - (p[0] + p[2])
            val tot = p.sum() + 1e-30
            s += (if (SYNC[k] == 1) v else -v) / tot
        }
        return s / SYMBOLS
    }

    /**
     * Decodes a two-minute slot: [re]/[im] complex at 375 S/s from the start of the even minute, the 1500 Hz audio
     * frequency at 0 Hz (so the WSPR window is −100…+100 Hz). [audioCenterHz] is added back to the frequencies given.
     */
    fun decode(re: FloatArray, im: FloatArray, audioCenterHz: Float = 1500f, maxCandidates: Int = 12): List<WsprSpot> {
        val n = re.size
        if (n < (SYMBOLS + 4) * SYMBOL_SAMPLES) return emptyList()
        // Average spectrum (512-point, half-symbol steps): where the signals are.
        val nfft = 512
        val fft = Fft(nfft)
        val avg = DoubleArray(nfft)
        val fr = FloatArray(nfft)
        val fi = FloatArray(nfft)
        val win = FloatArray(nfft) { sin(PI * (it + 0.5) / nfft).toFloat() }
        var frames = 0
        var off = 0
        while (off + nfft <= n) {
            for (k in 0 until nfft) { fr[k] = re[off + k] * win[k]; fi[k] = im[off + k] * win[k] }
            fft.forward(fr, fi)
            for (k in 0 until nfft) avg[k] += (fr[k] * fr[k] + fi[k] * fi[k]).toDouble()
            frames++
            off += SYMBOL_SAMPLES / 2
        }
        // Bins as −256…255, 0.732 Hz each (half a tone).
        fun hz(bin: Int) = (if (bin >= nfft / 2) bin - nfft else bin) * RATE.toDouble() / nfft
        val window = (0 until nfft).filter { kotlin.math.abs(hz(it)) <= 110 }
        val sorted = window.map { avg[it] }.sorted()
        val noise = sorted[(sorted.size * 0.3).toInt()].coerceAtLeast(1e-30)
        // A signal is four tones, 1.5 Hz apart: smooth over them, and keep the peaks above the noise. Averaged over some
        // 330 spectra and seven bins, the noise stays within a few hundredths of its level: 1.3 times is far above it,
        // and a −30 dB signal reaches about 1.5.
        val smooth = window.associateWith { b -> (0..6).sumOf { avg[(b + it) and (nfft - 1)] } / 7 }
        val peaks = window.filter { b ->
            val v = smooth.getValue(b)
            v > 1.3 * noise && (b - 2..b + 2).all { o -> smooth[o and (nfft - 1)]?.let { it <= v } ?: true }
        }.sortedByDescending { smooth.getValue(it) }.take(maxCandidates)

        val out = LinkedHashMap<String, WsprSpot>()
        val p = DoubleArray(4)
        // The cycles of Fano's searches over the whole slot: on a busy band most candidates can be weak spots that each
        // search to the end, so all of them together get four full searches (the strongest peaks come first).
        val spent = IntArray(1)
        for (pk in peaks) {
            val fGuess = hz(pk)
            // Coarse: time (−1…+3 s around the nominal 1 s start, quarter symbols) and frequency (±1.5 Hz, quarter tones).
            var best = Double.NEGATIVE_INFINITY
            var bestStart = 0
            var bestF = fGuess
            var start = 0
            while (start <= 4 * RATE) {
                var df = -1.5
                while (df <= 1.5) {
                    val m = syncMetric(re, im, start, fGuess + df)
                    if (m > best) { best = m; bestStart = start; bestF = fGuess + df }
                    df += TONE_HZ / 4
                }
                start += SYMBOL_SAMPLES / 4
            }
            // Fine: a sixteenth of a symbol, a sixteenth of a tone.
            for (ds in -SYMBOL_SAMPLES / 4..SYMBOL_SAMPLES / 4 step SYMBOL_SAMPLES / 16) for (k in -4..4) {
                val f = bestF + k * TONE_HZ / 16
                val m = syncMetric(re, im, bestStart + ds, f)
                if (m > best) { best = m; bestStart += ds; bestF = f }
            }
            if (best < 0.12) continue
            // Soft bits: the data bit picks between the two tones its sync bit allows.
            val soft = FloatArray(SYMBOLS)
            var sig = 0.0
            var nse = 0.0
            for (k in 0 until SYMBOLS) {
                tonePowers(re, im, bestStart, k, bestF, p)
                val one = sqrt(p[2 + SYNC[k]])
                val zero = sqrt(p[SYNC[k]])
                soft[k] = (one - zero).toFloat()
                sig += maxOf(p[2 + SYNC[k]], p[SYNC[k]])
                // The other pair of tones holds only noise.
                nse += (p[1 - SYNC[k]] + p[3 - SYNC[k]]) / 2
            }
            val rms = sqrt(soft.sumOf { (it * it).toDouble() } / SYMBOLS).toFloat()
            if (rms <= 0f) continue
            val llr = FloatArray(176)
            for (q in 0 until SYMBOLS) llr[q] = soft[INTERLEAVE[q]] / rms * 3.5f
            val left = SLOT_CYCLES - spent[0]
            if (left <= 0) break
            val data = sequentialDecode(llr, minOf(FULL_SEARCH, left), spent = spent) ?: continue
            // The tail must be zero and the message must make sense.
            val spot = unpack(data) ?: continue
            if (spot.text in out) continue
            // SNR in 2.5 kHz, as WSPR reports it: the tone's power over the noise in one tone's width, scaled.
            val snr = 10 * log10(((sig - nse) / nse).coerceAtLeast(1e-6)) + 10 * log10(TONE_HZ / 2500.0)
            out[spot.text] = spot.copy(freqHz = (audioCenterHz + bestF + 1.5 * TONE_HZ).toFloat(), dtS = bestStart.toFloat() / RATE - 1f, snrDb = Math.round(snr).toInt().coerceIn(-40, 30))
        }
        return out.values.toList()
    }
}
