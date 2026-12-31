package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** In-place iterative radix-2 complex FFT of a fixed power-of-two size. */
class Fft(val n: Int) {
    private val levels = Integer.numberOfTrailingZeros(n)
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32 - levels) }

    init {
        require(n >= 2 && n and (n - 1) == 0) { "FFT size must be a power of two" }
    }

    fun forward(re: FloatArray, im: FloatArray) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val l = j + half
                    // e^{-j2πk/n}
                    val wr = cosT[k]
                    val wi = -sinT[k]
                    val tr = re[l] * wr - im[l] * wi
                    val ti = re[l] * wi + im[l] * wr
                    re[l] = re[j] - tr; im[l] = im[j] - ti
                    re[j] += tr; im[j] += ti
                    k += step
                }
                start += size
            }
            size *= 2
        }
    }
}

/**
 * HackRF front end: interleaved signed 8-bit I/Q at [inRate], with the wanted channel [offsetQuarter] (+fs/4)
 * away from the tuned frequency. Shifts it down to 0 Hz, low-pass filters and decimates by [decim].
 * Tuning fs/4 away keeps the HackRF's DC spike out of the channel and makes the mixer a sign swap.
 */
/** [kaiserDb]: a Kaiser window that far down in the stop band instead of the Blackman one, for a flatter, sharper filter. */
class Decimator(private val decim: Int, cutoff: Double, taps: Int = 64, kaiserDb: Double? = null) {
    private val h: FloatArray
    private val histRe = FloatArray(taps * 2)
    private val histIm = FloatArray(taps * 2)
    private val nTaps = taps
    private var pos = 0
    private var phase = 0
    private var mix = 0

    init {
        h = if (kaiserDb != null) kaiserLowPass(taps, cutoff, kaiserDb) else {
            // Blackman-windowed sinc, unity gain at DC.
            val raw = DoubleArray(taps) { i ->
                val m = i - (taps - 1) / 2.0
                val sinc = if (m == 0.0) 2 * cutoff else sin(2 * PI * cutoff * m) / (PI * m)
                val w = 0.42 - 0.5 * cos(2 * PI * i / (taps - 1)) + 0.08 * cos(4 * PI * i / (taps - 1))
                sinc * w
            }
            val sum = raw.sum()
            FloatArray(taps) { (raw[it] / sum).toFloat() }
        }
    }

    /**
     * Consumes [len] bytes of I/Q from [buf] and appends decimated samples to [outRe]/[outIm] from [outOff].
     * Returns how many output samples were written.
     */
    fun process(buf: ByteArray, len: Int, outRe: FloatArray, outIm: FloatArray, outOff: Int): Int {
        var o = outOff
        var i = 0
        while (i + 1 < len) {
            val re = buf[i].toFloat()
            val im = buf[i + 1].toFloat()
            i += 2
            // Multiply by e^{-jπn/2}: 1, -j, -1, +j.
            val mr: Float
            val mi: Float
            when (mix) {
                0 -> { mr = re; mi = im }
                1 -> { mr = im; mi = -re }
                2 -> { mr = -re; mi = -im }
                else -> { mr = -im; mi = re }
            }
            mix = (mix + 1) and 3
            // Doubled history so a filter window is always contiguous.
            histRe[pos] = mr; histRe[pos + nTaps] = mr
            histIm[pos] = mi; histIm[pos + nTaps] = mi
            pos++
            if (pos == nTaps) pos = 0
            phase++
            if (phase == decim) {
                phase = 0
                var ar = 0f
                var ai = 0f
                // Oldest sample first: hist[pos .. pos + nTaps).
                for (k in 0 until nTaps) {
                    val c = h[k]
                    ar += c * histRe[pos + k]
                    ai += c * histIm[pos + k]
                }
                outRe[o] = ar / 128f
                outIm[o] = ai / 128f
                o++
            }
        }
        return o - outOff
    }
}

/**
 * A channel brought back onto its carrier and narrowed to the signal, for FM signals heard through a radio whose own
 * frequency is off by a few ppm (kilohertz at VHF and UHF): the offset is learned from how far the phase turns over two
 * samples and the channel mixed by it, then low-passed to ±[cutHz] at [rate]. A narrow channel lets less noise into an
 * FM discriminator or a tone detector; centred, it cuts nothing of the signal. The turn is averaged as each sample
 * times the conjugate of the one two before, whose angle is taken only then: averaging angles, as noise's are anywhere,
 * pulls a weak signal's offset towards zero. That estimate, from the wide channel, finds the signal wherever it is, but
 * noise still pulls it some way towards zero (noise a few samples apart is not quite uncorrelated): what is left is
 * then trimmed from the narrow channel, whose phase must turn as much one way as the other once it is centred.
 * For [bursty] signals the offset is only learned while one stands 6 dB over the noise floor, and kept between them; a
 * continuous one (a radiosonde) is followed all the time, drift included.
 */
class CarrierCentre(
    private val rate: Double,
    cutHz: Double,
    taps: Int = 41,
    private val learn: Double = 2e-4,
    private val bursty: Boolean = true,
    /** Samples over which the phase turn is taken: 2, or 1 where the signal swings past a quarter of [rate] in two. */
    private val lag: Int = 2,
) {
    private val h = kaiserLowPass(taps, cutHz / rate)
    private val n = taps
    private val hRe = FloatArray(2 * taps)
    private val hIm = FloatArray(2 * taps)
    private var pos = 0
    private val lagRe = FloatArray(lag)
    private val lagIm = FloatArray(lag)
    private var lagPos = 0
    private var accR = 0.0
    private var accI = 0.0
    private var power = 0f
    private var floor = 0f
    private var offset = 0.0
    private var trim = 0.0
    private var lastRe = 0f
    private var lastIm = 0f
    private var phase = 0.0

    /** The carrier offset learned, Hz. */
    val offsetHz: Double get() = (offset + trim) * rate / (2 * PI)

    /** [re]/[im] centred and narrowed into [outRe]/[outIm] (one out per sample in). */
    fun process(re: FloatArray, im: FloatArray, count: Int, outRe: FloatArray, outIm: FloatArray) {
        for (i in 0 until count) {
            val xr = re[i]
            val xi = im[i]
            val pr = lagRe[lagPos]
            val pi = lagIm[lagPos]
            lagRe[lagPos] = xr; lagIm[lagPos] = xi
            if (++lagPos == lag) lagPos = 0
            val a = xr * pr + xi * pi
            val b = xi * pr - xr * pi
            val p2 = xr * xr + xi * xi
            power += (p2 - power) * 0.05f
            floor = if (floor == 0f || power < floor) power else floor + (power - floor) * 2e-5f
            val learning = !bursty || power > 4 * floor
            if (learning) {
                accR += (a - accR) * learn
                accI += (b - accI) * learn
                offset = atan2(accI, accR) / lag
            }
            val c = cos(phase).toFloat()
            val s = sin(phase).toFloat()
            phase -= offset + trim
            if (phase < -PI) phase += 2 * PI else if (phase > PI) phase -= 2 * PI
            val mr = xr * c - xi * s
            val mi = xr * s + xi * c
            hRe[pos] = mr; hRe[pos + n] = mr
            hIm[pos] = mi; hIm[pos + n] = mi
            if (++pos == n) pos = 0
            var yr = 0f
            var yi = 0f
            for (k in 0 until n) { val c2 = h[k]; yr += c2 * hRe[pos + k]; yi += c2 * hIm[pos + k] }
            outRe[i] = yr
            outIm[i] = yi
            if (learning) {
                // The narrow channel's phase turn, as a share of its power: zero on average once centred.
                val q = yi * lastRe - yr * lastIm
                val e = yr * yr + yi * yi + lastRe * lastRe + lastIm * lastIm
                if (e > 0f) trim += TRIM * q / e
            }
            lastRe = yr
            lastIm = yi
        }
    }

    private companion object {
        /** How fast the narrow channel trims the offset left. */
        const val TRIM = 5e-4
    }
}

/**
 * Noise blanker (after OnAir's): a sample whose magnitude stands [threshold] times over the running mean is a click
 * (ignition, an electric fence, a switching supply), and it and the [widthSec] after it are set to zero before the
 * filters spread them. The mean (about 10 ms) learns only outside the blanks; a blank that never ends (a level that
 * stepped up: the gain raised, a strong station tuned) starts the mean again from the present level after 20 ms.
 */
class NoiseBlanker(rate: Double, private val threshold: Float = 8f, widthSec: Double = 20e-6) {
    private val width = maxOf(1, Math.round(widthSec * rate).toInt())
    private val alpha = 1.0 / maxOf(64.0, rate * 0.01)
    private val maxRun = maxOf(4L * width, (2 * rate * 0.01).toLong())
    private val thr2 = threshold * threshold
    private var avg = 0.0
    private var left = 0
    private var run = 0L
    /** Samples blanked, and clicks met. */
    var blanked = 0L; private set
    var events = 0L; private set
    /** Restarts of the mean after a step of the level. */
    var levelSteps = 0L; private set
    val mean: Double get() = avg

    fun reset() { avg = 0.0; left = 0; run = 0 }

    /** False when the sample is to be zeroed. */
    fun keep(re: Float, im: Float): Boolean {
        val p = (re * re + im * im).toDouble()
        val m = kotlin.math.sqrt(p)
        if (avg <= 0) { avg = m; return true }
        if (p > thr2 * avg * avg) { if (left == 0) events++; left = width }
        if (left > 0 && run >= maxRun) { avg = m; left = 0; run = 0; levelSteps++; return true }
        if (left > 0) { left--; blanked++; run++; return false }
        run = 0
        avg += (m - avg) * alpha
        return true
    }
}

/** The constant offset a radio adds to its 8-bit samples: the mean of all of them since [reset], then of the last ones. */
class DcMean {
    var re = 0f
        private set
    var im = 0f
        private set
    private var seen = 0

    fun reset() { seen = 0 }

    /** [n] IQ pairs of [buf], the first at byte [from]. */
    fun feed(buf: ByteArray, from: Int, n: Int) {
        var sr = 0L
        var si = 0L
        for (i in 0 until n) { sr += buf[from + 2 * i]; si += buf[from + 2 * i + 1] }
        seen = minOf(seen + n, MEMORY)
        val a = minOf(1f, n.toFloat() / seen)
        re += a * (sr.toFloat() / n - re); im += a * (si.toFloat() / n - im)
    }

    /** Pairs it goes by, about: five buffers of 128 KB. */
    private companion object { const val MEMORY = 327_680 }
}
