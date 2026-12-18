package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A NOAA satellite sending APT. */
enum class AptSatellite(val label: String, val hz: Long) { Noaa15("NOAA 15", 137_620_000), Noaa18("NOAA 18", 137_912_500), Noaa19("NOAA 19", 137_100_000) }

/** An APT image as it comes in: [lines] of [WIDTH] amplitudes (0 to 32767), and how many of them were found by their sync. */
class AptImage(val id: Long, val startMs: Long, val lines: Int, val samples: ShortArray, val synced: Int) {
    companion object { const val WIDTH = 2080 }

    /** Grey levels: the amplitudes stretched between their 1st and 99th percentiles. */
    fun grey(): ByteArray {
        val n = lines * WIDTH
        if (n == 0) return ByteArray(0)
        val step = maxOf(1, n / 20_000)
        val sample = IntArray((n + step - 1) / step) { samples[it * step].toInt() }.also { it.sort() }
        val lo = sample[sample.size / 100]
        val hi = maxOf(lo + 1, sample[sample.size * 99 / 100])
        return ByteArray(n) { (((samples[it] - lo) * 255) / (hi - lo)).coerceIn(0, 255).toByte() }
    }
}

/**
 * APT, the analogue pictures of the NOAA weather satellites (137 MHz): FM about ±17 kHz, the audio a 2400 Hz tone
 * whose amplitude is the picture, 4160 words a second, two lines a second of 2080 words (sync A, channel A, sync B,
 * channel B, with their telemetry). The FM discriminator, the tone's envelope, words taken at 4160 a second, and each
 * line found by its sync A (seven 1040 Hz cycles). After the Mayhem firmware's noaaapt_rx.
 */
class AptDecoder(private val clock: () -> Long = System::currentTimeMillis, private val onImage: (AptImage) -> Unit) {
    private val lp = kaiserLowPass(LP_TAPS, 2_000.0 / IN_RATE)
    private val hi = FloatArray(2 * LP_TAPS); private val hq = FloatArray(2 * LP_TAPS)
    private var pos = 0
    private var pr = 0f; private var pi = 0f
    private var ph = 0.0
    private val step = 2 * PI * TONE_HZ / IN_RATE
    private var frac = 0.0
    private var lastAmp = 0f
    private var dc = 0f

    /** Words not yet cut into lines. */
    private var words = FloatArray(8 * AptImage.WIDTH)
    private var nWords = 0
    private var next = -1

    private var samples = ShortArray(0)
    private var lines = 0
    private var synced = 0
    private var id = 0L
    private var startMs = 0L
    private var changed = false

    fun newImage() {
        id++
        startMs = clock()
        samples = ShortArray(AptImage.WIDTH * 64)
        lines = 0
        synced = 0
        next = -1
        nWords = 0
    }

    init { newImage() }

    /** Complex samples at 48 kHz, the satellite in the middle. */
    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (k in 0 until n) {
            // FM: the phase turn, ±17 kHz to about ±1.
            val f = atan2((im[k] * pr - re[k] * pi).toDouble(), (re[k] * pr + im[k] * pi).toDouble()).toFloat() / DEV_RAD
            pr = re[k]; pi = im[k]
            // The Doppler shift (kilohertz over a pass) is a level under the tone: taken out before the envelope.
            dc += (f - dc) * 0.002f
            val d = f - dc
            // The 2400 Hz tone's envelope.
            val c = cos(ph).toFloat(); val s = sin(ph).toFloat()
            ph += step
            if (ph > PI) ph -= 2 * PI
            hi[pos] = d * c; hi[pos + LP_TAPS] = d * c
            hq[pos] = d * s; hq[pos + LP_TAPS] = d * s
            if (++pos == LP_TAPS) pos = 0
            var i = 0f; var q = 0f
            for (t in 0 until LP_TAPS) { i += lp[t] * hi[pos + t]; q += lp[t] * hq[pos + t] }
            val amp = 2 * sqrt(i * i + q * q)
            // Words at 4160 a second, by linear interpolation.
            frac += WORD_RATE / IN_RATE
            if (frac >= 1.0) {
                frac -= 1.0
                val t = (1.0 - frac / (WORD_RATE / IN_RATE)).toFloat()
                word(lastAmp + (amp - lastAmp) * t.coerceIn(0f, 1f))
            }
            lastAmp = amp
        }
    }

    private fun word(v: Float) {
        if (nWords == words.size) words = words.copyOf(words.size * 2)
        words[nWords++] = v
        // A line can be cut once its next sync is in.
        while (true) {
            if (next < 0) {
                // A line is locked to once its syncs are seen, and seen again one line later.
                if (nWords < 3 * AptImage.WIDTH) return
                val (at, r) = bestSync(0, AptImage.WIDTH)
                if (r < LOCK || bestSync(at + AptImage.WIDTH - SEARCH, at + AptImage.WIDTH + SEARCH).second < TRACK) { drop(AptImage.WIDTH); continue }
                next = at
            }
            if (nWords < next + AptImage.WIDTH + SEARCH + SYNC_A.size) return
            val (at, r) = bestSync(maxOf(0, next - SEARCH), next + SEARCH)
            val start = if (r >= TRACK) at else next
            line(start, r >= TRACK)
            next = start + AptImage.WIDTH
            // Keep the words from a little before the next line.
            val keep = maxOf(0, next - SEARCH)
            drop(keep)
            next -= keep
        }
    }

    private fun drop(n: Int) { System.arraycopy(words, n, words, 0, nWords - n); nWords -= n }

    /**
     * The best match of the line's two syncs, A starting in [from, to) and B half a line later: where, and how well
     * (correlation 0 to 1). Both syncs together are twice the evidence of A alone: noise matches them less (the spread of
     * its correlation 1/√78 instead of 1/√39), so a weaker line is still found, and less often a wrong one.
     */
    private fun bestSync(from: Int, to: Int): Pair<Int, Double> {
        var best = -2.0; var at = from
        val m = SYNC_A.size
        for (s in from until minOf(to, nWords - SYNC_B_AT - m)) {
            var dot = 0.0; var e = 0.0
            for ((off, pat) in SYNCS) {
                var mean = 0.0
                for (k in 0 until m) mean += words[s + off + k]
                mean /= m
                for (k in 0 until m) { val x = words[s + off + k] - mean; dot += x * pat[k]; e += x * x }
            }
            val r = if (e > 0) dot / sqrt(e * 2 * m) else 0.0
            if (r > best) { best = r; at = s }
        }
        return at to best
    }

    private fun line(start: Int, sync: Boolean) {
        if (lines >= MAX_LINES) return
        if ((lines + 1) * AptImage.WIDTH > samples.size) samples = samples.copyOf(minOf(MAX_LINES * AptImage.WIDTH, samples.size * 2))
        for (x in 0 until AptImage.WIDTH) samples[lines * AptImage.WIDTH + x] = (words[start + x] * 16_000).toInt().coerceIn(0, 32_767).toShort()
        lines++
        if (sync) synced++
        changed = true
    }

    /** The image so far, when it changed since the last call. */
    fun take(): AptImage? {
        if (!changed) return null
        changed = false
        return AptImage(id, startMs, lines, samples.copyOf(lines * AptImage.WIDTH), synced)
    }

    companion object {
        const val IN_RATE = 48_000.0
        const val WORD_RATE = 4_160.0
        const val TONE_HZ = 2_400.0
        /** ±17 kHz as a phase turn per sample at 48 kHz. */
        val DEV_RAD = (2 * PI * 17_000 / IN_RATE).toFloat()
        const val LP_TAPS = 95
        const val SEARCH = 12
        const val LOCK = 0.45
        const val TRACK = 0.35
        const val MAX_LINES = 2_400
        /** Sync A: four black words, seven cycles of 2 white and 2 black, seven black: as ±1. */
        val SYNC_A: DoubleArray = DoubleArray(39) { k -> if (k in 4 until 32 && (k - 4) % 4 < 2) 1.0 else -1.0 }
        /** Sync B, half a line after A: four black words, seven cycles of 3 white and 2 black: as ±1. */
        val SYNC_B: DoubleArray = DoubleArray(39) { k -> if (k in 4 until 39 && (k - 4) % 5 < 3) 1.0 else -1.0 }
        private const val SYNC_B_AT = AptImage.WIDTH / 2
        private val SYNCS = listOf(0 to SYNC_A, SYNC_B_AT to SYNC_B)

        /** One APT line from picture levels (0 to 1) of channels A and B (for the tests). */
        fun line(a: (Int) -> Float, b: (Int) -> Float): FloatArray {
            val out = FloatArray(AptImage.WIDTH)
            for (k in 0 until 39) out[k] = if (SYNC_A[k] > 0) 1f else 0f
            for (k in 0 until 47) out[39 + k] = 0f
            for (x in 0 until 909) out[86 + x] = a(x)
            for (k in 0 until 45) out[995 + k] = 0.5f
            // Sync B: four black, seven cycles of 3 white and 2 black.
            for (k in 0 until 39) out[1040 + k] = if (SYNC_B[k] > 0) 1f else 0f
            for (k in 0 until 47) out[1079 + k] = 1f
            for (x in 0 until 909) out[1126 + x] = b(x)
            for (k in 0 until 45) out[2035 + k] = 0.5f
            return out
        }

        /** Complex 48 kHz of APT from its words (for the tests): the tone's amplitude, then FM. */
        fun modulate(words: FloatArray, dopplerHz: Double = 0.0): Pair<FloatArray, FloatArray> {
            val n = (words.size / WORD_RATE * IN_RATE).toInt()
            val re = FloatArray(n); val im = FloatArray(n)
            var phase = 0.0
            for (k in 0 until n) {
                val w = words[minOf(words.size - 1, (k * WORD_RATE / IN_RATE).toInt())]
                val audio = (0.1 + 0.85 * w) * sin(2 * PI * TONE_HZ * k / IN_RATE)
                phase += 2 * PI * (audio * 17_000 + dopplerHz) / IN_RATE
                re[k] = cos(phase).toFloat(); im[k] = sin(phase).toFloat()
            }
            return re to im
        }
    }
}

/** The radio's bytes at 2.4 MS/s, tuned a quarter below the satellite, down to the 48 kHz FM channel. */
class AptReceiver(private val decoder: AptDecoder) {
    private val d1 = Decimator(10, 24_000.0 / SAMPLE_RATE, 64)
    private val d2 = FloatDecimator(5, 22_000.0 / 240_000, 64)
    private val ar = FloatArray(140_000); private val ai = FloatArray(ar.size)
    private val br = FloatArray(ar.size / 5 + 8); private val bi = FloatArray(br.size)

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val m = minOf(len - off, 2 * 10 * (ar.size - 8))
            val a = d1.process(if (off == 0 && m == len) buf else buf.copyOfRange(off, off + m), m, ar, ai, 0)
            val b = d2.process(ar, ai, a, br, bi)
            decoder.feed(br, bi, b)
            off += m
        }
    }

    companion object { const val SAMPLE_RATE = 2_400_000 }
}
