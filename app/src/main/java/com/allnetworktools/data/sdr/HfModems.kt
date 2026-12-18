package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HF from the radio for the tone modems (weather fax, RTTY): 2.4 MS/s I/Q tuned a quarter of the rate below the dial,
 * brought to 12 kS/s complex, the upper sideband at positive frequencies (the same chain as FT8 and WSPR).
 */
class HfAudioFront(private val out: (FloatArray, FloatArray, Int) -> Unit) {
    private val d1 = Decimator(2, 500_000.0 / SAMPLE_RATE, 32)
    private val d2 = FloatDecimator(25, 20_000.0 / 1_200_000, 128)
    private val d3 = FloatDecimator(4, 5_500.0 / 48_000, 96)
    private val ar = FloatArray(140_000); private val ai = FloatArray(ar.size)
    private val br = FloatArray(ar.size / 25 + 8); private val bi = FloatArray(br.size)
    private val cr = FloatArray(br.size / 4 + 8); private val ci = FloatArray(cr.size)
    @Volatile var levelDb = -120.0; private set

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val m = minOf(2 * ar.size, len - off)
            val a = d1.process(if (off == 0 && m == len) buf else buf.copyOfRange(off, off + m), m, ar, ai, 0)
            val b = d2.process(ar, ai, a, br, bi)
            val c = d3.process(br, bi, b, cr, ci)
            if (c > 0) {
                var p = 0.0
                for (j in 0 until c) p += cr[j] * cr[j] + ci[j] * ci[j]
                levelDb = 10 * log10(p / c + 1e-12)
                out(cr, ci, c)
            }
            off += m
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_400_000
        const val RATE = 12_000
    }
}

/**
 * An audio tone moved to 0 Hz, narrowed and FM-discriminated: the instantaneous frequency (Hz, from the tone) at a
 * quarter of 12 kS/s.
 */
internal class ToneDiscriminator(private var toneHz: Double, cutHz: Double) {
    private val dec = FloatDecimator(4, cutHz / HfAudioFront.RATE, 96)
    private var phase = 0.0
    private var mr = FloatArray(0); private var mi = FloatArray(0)
    private var ar = FloatArray(0); private var ai = FloatArray(0)
    private var pr = 0f; private var pi = 0f

    fun retune(hz: Double) { toneHz = hz }

    /** Writes the frequencies into [out] (room for n / 4 + 1); returns how many. */
    fun process(r: FloatArray, i: FloatArray, n: Int, out: FloatArray): Int {
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n); ar = FloatArray(n / 4 + 2); ai = FloatArray(n / 4 + 2) }
        val step = -2 * PI * toneHz / HfAudioFront.RATE
        for (k in 0 until n) {
            val c = cos(phase).toFloat(); val s = sin(phase).toFloat()
            mr[k] = r[k] * c - i[k] * s
            mi[k] = r[k] * s + i[k] * c
            phase += step
            if (phase < -PI) phase += 2 * PI else if (phase > PI) phase -= 2 * PI
        }
        val m = dec.process(mr, mi, n, ar, ai)
        val k = HfAudioFront.RATE / 4 / (2 * PI)
        for (j in 0 until m) {
            out[j] = (atan2((ai[j] * pr - ar[j] * pi).toDouble(), (ar[j] * pr + ai[j] * pi).toDouble()) * k).toFloat()
            pr = ar[j]; pi = ai[j]
        }
        return m
    }
}

/** A weather chart as it comes in: [width] pixels a line, grey levels, the line start [offset] pixels in. */
class WefaxPicture(val id: Long, val startMs: Long, val width: Int, val offset: Int, val pixels: ByteArray, val lines: Int, val done: Boolean)

/**
 * Radiofax (weather charts, ITU-T T.4 analogue): frequency modulation of a 1900 Hz tone, black 1500 Hz, white 2300 Hz,
 * 120 lines a minute. A start tone (the picture's black/white alternating at 300 Hz, or 675 Hz for IOC 288) begins a
 * chart, its phasing lines (a white pulse at each line's start) set where lines begin, a 450 Hz stop tone ends it.
 * One pixel per sample at 3 kS/s: 1500 a line. After the Mayhem firmware's wefax_rx.
 */
class WefaxDecoder(private val clock: () -> Long = System::currentTimeMillis, private val onPicture: (WefaxPicture) -> Unit) {
    private val disc = ToneDiscriminator(CENTRE_HZ, 1_000.0)
    private val freq = FloatArray(8192)
    private val block = FloatArray(BLOCK)
    private var blockN = 0
    private var startBlocks = 0
    private var stopBlocks = 0
    private var startTone = 0.0

    private var pixels = ByteArray(0)
    private var count = 0
    private var active = false
    private var id = 0L
    private var startMs = 0L
    private var offset = 0
    private var phasingLines = 0
    private val phasing = DoubleArray(WIDTH)
    private var changed = false

    val receiving: Boolean get() = active
    /** The start tone heard last, Hz (300 or 675), 0 before any. */
    val lastStartTone: Double get() = startTone

    fun feed(r: FloatArray, i: FloatArray, n: Int) {
        var off = 0
        while (off < n) {
            val m = minOf(n - off, 4 * (freq.size - 1))
            val k = disc.process(r.copyOfRange(off, off + m), i.copyOfRange(off, off + m), m, freq)
            for (j in 0 until k) sample(freq[j])
            off += m
        }
    }

    /** One frequency (Hz from 1900) at 3 kS/s. */
    fun sample(hz: Float) {
        val v = ((hz + DEV) / (2 * DEV)).coerceIn(0f, 1f)
        block[blockN++] = v
        if (blockN == BLOCK) { blockN = 0; tones() }
        if (!active) return
        if (count == pixels.size) {
            if (pixels.size >= MAX_LINES * WIDTH) { finish(); return }
            pixels = pixels.copyOf(minOf(MAX_LINES * WIDTH, maxOf(WIDTH * 64, pixels.size * 2)))
        }
        pixels[count++] = (v * 255).toInt().toByte()
        changed = true
        // The phasing lines: where the white pulse sits along the line.
        if (count % WIDTH == 0) {
            val line = count / WIDTH - 1
            if (line in PHASING_SKIP until PHASING_SKIP + PHASING_LINES) {
                for (x in 0 until WIDTH) phasing[x] += (pixels[line * WIDTH + x].toInt() and 0xFF).toDouble()
                phasingLines++
                if (phasingLines == PHASING_LINES) offset = pulseStart()
            }
        }
    }

    /** The column where the white pulse of the phasing lines starts (they are black with a white 5 % pulse). */
    private fun pulseStart(): Int {
        val w = WIDTH / 20
        var sum = 0.0
        for (x in 0 until w) sum += phasing[x]
        var best = sum; var at = 0
        for (x in 1 until WIDTH) {
            sum += phasing[(x + w - 1) % WIDTH] - phasing[x - 1]
            if (sum > best) { best = sum; at = x }
        }
        // Lines begin with the pulse's middle (ITU: the pulse straddles the line start).
        return (at + w / 2) % WIDTH
    }

    /** Half a second of grey levels: a start or stop tone is the level swinging at its rate. */
    private fun tones() {
        var mean = 0.0
        for (v in block) mean += v
        mean /= BLOCK
        var total = 0.0
        for (v in block) total += (v - mean) * (v - mean)
        fun share(f: Double): Double {
            if (total <= 1e-6) return 0.0
            var re = 0.0; var im = 0.0
            for (k in 0 until BLOCK) { val a = 2 * PI * f * k / RATE; re += (block[k] - mean) * cos(a); im += (block[k] - mean) * sin(a) }
            return 2 * (re * re + im * im) / BLOCK / total
        }
        val s300 = share(300.0); val s675 = share(675.0); val s450 = share(450.0)
        val strongSwing = total / BLOCK > 0.05
        if (strongSwing && (s300 > 0.5 || s675 > 0.5)) {
            startBlocks++
            if (startBlocks == 3) { startTone = if (s300 > s675) 300.0 else 675.0; begin() }
        } else startBlocks = 0
        if (strongSwing && s450 > 0.5) {
            stopBlocks++
            if (stopBlocks == 3 && active) finish()
        } else stopBlocks = 0
        if (active && changed) { changed = false; publish(false) }
    }

    /** A new chart: what was being drawn ends. Also by hand, for a chart joined after its start. */
    fun begin() {
        if (active) finish()
        active = true
        id++
        startMs = clock()
        pixels = ByteArray(WIDTH * 64)
        count = 0
        offset = 0
        phasingLines = 0
        phasing.fill(0.0)
    }

    fun finish() {
        if (!active) return
        active = false
        // Nothing worth keeping: the start tone itself and a few lines.
        if (count / WIDTH >= MIN_LINES) publish(true)
    }

    private fun publish(done: Boolean) {
        onPicture(WefaxPicture(id, startMs, WIDTH, offset, pixels.copyOf(count / WIDTH * WIDTH), count / WIDTH, done))
    }

    companion object {
        const val CENTRE_HZ = 1_900.0
        const val DEV = 400f
        const val RATE = 3_000
        /** 120 lines a minute: 0.5 s, 1500 samples. */
        const val WIDTH = 1_500
        const val BLOCK = 1_500
        const val MAX_LINES = 1_600
        const val MIN_LINES = 20
        /** The phasing lines looked at: past the start tone's tail, 40 of the 60. */
        const val PHASING_SKIP = 4
        const val PHASING_LINES = 40
    }
}

/** A weather-fax station. [hz] is its assigned frequency: the dial goes 1.9 kHz below. */
data class WefaxStation(val name: String, val hz: Long)

object WefaxStations {
    val ALL = listOf(
        WefaxStation("DWD Hamburg (DDH3)", 3_855_000), WefaxStation("DWD Hamburg (DDK3)", 7_880_000), WefaxStation("DWD Hamburg (DDK6)", 13_882_500),
        WefaxStation("Northwood (GYA)", 2_618_500), WefaxStation("Northwood (GYA)", 4_610_000), WefaxStation("Northwood (GYA)", 8_040_000), WefaxStation("Northwood (GYA)", 11_086_500),
        WefaxStation("Athens (SVJ4)", 4_481_000), WefaxStation("Athens (SVJ4)", 8_105_000),
        WefaxStation("Boston (NMF)", 4_235_000), WefaxStation("Boston (NMF)", 6_340_500), WefaxStation("Boston (NMF)", 9_110_000), WefaxStation("Boston (NMF)", 12_750_000),
        WefaxStation("Point Reyes (NMC)", 4_346_000), WefaxStation("Point Reyes (NMC)", 8_682_000), WefaxStation("Point Reyes (NMC)", 12_786_000),
        WefaxStation("Tokyo (JMH)", 3_622_500), WefaxStation("Tokyo (JMH)", 7_795_000), WefaxStation("Tokyo (JMH)", 13_988_500),
    )
}

/** ITA2 (Baudot) with letters and figures shifts, unshift on space. */
class Baudot {
    private var figures = false

    /** The character of a 5-bit code (first bit sent in bit 0), or null for a shift or nothing. */
    fun decode(code: Int): Char? {
        val c = code and 0x1F
        when (c) {
            FIGS -> { figures = true; return null }
            LTRS -> { figures = false; return null }
        }
        if (figures && c == SPACE) figures = false
        val ch = (if (figures) FIG else LET)[c]
        return if (ch == '\u0000') null else ch
    }

    companion object {
        const val FIGS = 0x1B
        const val LTRS = 0x1F
        const val SPACE = 0x04
        const val LET = "\u0000E\nA SIU\rDRJNFCKTZLWHYPQOBG\u0000MXV\u0000"
        const val FIG = "\u00003\n- '87\r$4\u0007,!:(5+)2#6019?&\u0000./=\u0000"

        /** The code of a character (for the tests), with whether it is in the figures. */
        fun encode(ch: Char): Pair<Int, Boolean>? {
            val u = ch.uppercaseChar()
            if (u == ' ') return SPACE to false
            LET.indexOf(u).takeIf { it > 0 }?.let { return it to false }
            FIG.indexOf(u).takeIf { it > 0 }?.let { return it to true }
            return null
        }
    }
}

/** An RTTY setting: speed and shift. */
enum class RttyMode(val label: String, val baud: Double, val shiftHz: Double) {
    Ham("45.45 Bd · 170 Hz", 45.45, 170.0),
    Weather("50 Bd · 450 Hz", 50.0, 450.0),
    Navy("75 Bd · 850 Hz", 75.0, 850.0),
}

/**
 * RTTY: two-tone FSK, start bit, five Baudot bits, 1.5 stop bits. The pair of tones is found by itself anywhere in the
 * passband (the two strongest lines [RttyMode.shiftHz] apart) and moved to 0 Hz; each tone then has its own filter
 * matched to one bit (a sum over the bit's length, as fldigi and 2Tone do rather than an FM discriminator, which
 * breaks up well above the noise), and the louder tone is the bit. Mark is the higher tone (the upper sideband),
 * unless [reverse].
 */
class RttyDecoder(val mode: RttyMode, var reverse: Boolean = false, private val onChar: (Char) -> Unit) {
    private var centre = 1_500.0
    private val front = FloatDecimator(4, (mode.shiftHz / 2 + mode.baud * 1.5) / HfAudioFront.RATE, 96)
    private var mixPhase = 0.0
    private var mr = FloatArray(0); private var mi = FloatArray(0)
    private val ar = FloatArray(8192); private val ai = FloatArray(8192)
    // The two tones' matched filters at 3 kS/s: each tone brought to 0 Hz and summed over one bit.
    private val bitLen = Math.round(DISC_RATE / mode.baud).toInt()
    private val markRing = FloatArray(2 * bitLen); private val spaceRing = FloatArray(2 * bitLen)
    private var ringPos = 0
    private var mR = 0.0; private var mI = 0.0; private var sR = 0.0; private var sI = 0.0
    private var tonePhase = 0.0
    private val toneStep = 2 * PI * (mode.shiftHz / 2) / DISC_RATE
    private var sinceExact = 0
    private val fftN = 2048
    private val fft = Fft(fftN)
    private val fr = FloatArray(fftN); private val fi = FloatArray(fftN)
    private val acc = DoubleArray(fftN)
    private var fftFill = 0
    private var fftBlocks = 0
    private val baudot = Baudot()
    private val spb = DISC_RATE / mode.baud
    private var state = 0
    private var pos = 0.0
    private var bits = 0
    private var bitN = 0
    private var last = true
    /** The tones' centre in the audio, Hz, and whether a pair stands out of the noise. */
    val centreHz: Double get() = centre
    var locked = false; private set

    fun feed(r: FloatArray, i: FloatArray, n: Int) {
        for (k in 0 until n) {
            fr[fftFill] = r[k]; fi[fftFill] = i[k]
            if (++fftFill == fftN) { fftFill = 0; spectrum() }
        }
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n) }
        val step = -2 * PI * centre / HfAudioFront.RATE
        for (k in 0 until n) {
            val c = cos(mixPhase).toFloat(); val s = sin(mixPhase).toFloat()
            mr[k] = r[k] * c - i[k] * s; mi[k] = r[k] * s + i[k] * c
            mixPhase += step
            if (mixPhase < -PI) mixPhase += 2 * PI else if (mixPhase > PI) mixPhase -= 2 * PI
        }
        var off = 0
        while (off < n) {
            val m = minOf(n - off, 4 * (ar.size - 1))
            val c = front.process(mr.copyOfRange(off, off + m), mi.copyOfRange(off, off + m), m, ar, ai)
            for (j in 0 until c) bit(tones(ar[j], ai[j]))
            off += m
        }
    }

    /** One baseband sample at 3 kS/s: how much louder the mark is than the space over the last bit. */
    private fun tones(x: Float, y: Float): Float {
        val c = cos(tonePhase); val s = sin(tonePhase)
        tonePhase += toneStep
        if (tonePhase > PI) tonePhase -= 2 * PI
        // Mark at +shift/2 (turned by −θ), space at −shift/2 (turned by +θ).
        val mx = x * c + y * s; val my = y * c - x * s
        val sx = x * c - y * s; val sy = y * c + x * s
        val p = 2 * ringPos
        mR += mx - markRing[p]; mI += my - markRing[p + 1]; markRing[p] = mx.toFloat(); markRing[p + 1] = my.toFloat()
        sR += sx - spaceRing[p]; sI += sy - spaceRing[p + 1]; spaceRing[p] = sx.toFloat(); spaceRing[p + 1] = sy.toFloat()
        if (++ringPos == bitLen) {
            ringPos = 0
            // The running sums drift by rounding: summed afresh now and then.
            if (++sinceExact >= 64) {
                sinceExact = 0
                mR = 0.0; mI = 0.0; sR = 0.0; sI = 0.0
                for (q in 0 until bitLen) { mR += markRing[2 * q]; mI += markRing[2 * q + 1]; sR += spaceRing[2 * q]; sI += spaceRing[2 * q + 1] }
            }
        }
        return (sqrt(mR * mR + mI * mI) - sqrt(sR * sR + sI * sI)).toFloat()
    }

    private fun spectrum() {
        for (k in 0 until fftN) { val w = (0.5 - 0.5 * cos(2 * PI * k / fftN)).toFloat(); fr[k] *= w; fi[k] *= w }
        fft.forward(fr, fi)
        for (k in 0 until fftN) acc[k] += (fr[k] * fr[k] + fi[k] * fi[k]).toDouble()
        if (++fftBlocks < 6) return
        fftBlocks = 0
        val bin = HfAudioFront.RATE.toDouble() / fftN
        val lo = (200 / bin).toInt(); val hi = (3_000 / bin).toInt()
        val gap = mode.shiftHz / bin
        val sorted = (lo..hi).map { acc[it] }.sorted()
        val floor = sorted[sorted.size / 2]
        var best = 0.0; var at = -1.0
        for (a in lo..hi) {
            val b = Math.round(a + gap).toInt()
            if (b > hi) break
            // Each tone may spread over a bin or two.
            val pa = maxOf(acc[a], acc[a + 1]); val pb = maxOf(acc[b], acc[b - 1], acc[minOf(b + 1, hi)])
            val v = minOf(pa, pb)
            if (v > best) { best = v; at = (a + gap / 2) * bin }
        }
        // Six spectra of noise averaged stay under four times their median (by far: about one bin pair in a million);
        // a pair already held needs only three.
        locked = at > 0 && best > (if (locked) 3 else 4) * floor
        if (locked && kotlin.math.abs(at - centre) > 8) centre = at
        acc.fill(0.0)
    }

    /** One decision at 3 kS/s (> 0: mark louder): the UART. */
    private fun bit(v: Float) {
        val mark = (v > 0) != reverse
        when (state) {
            0 -> if (last && !mark) { state = 1; pos = 0.0 } // a mark to space edge: perhaps a start bit
            1 -> {
                pos += 1
                if (pos >= spb / 2) {
                    if (mark) state = 0 else { state = 2; pos = 0.0; bits = 0; bitN = 0 }
                }
            }
            2 -> {
                pos += 1
                if (pos >= spb) {
                    pos -= spb
                    if (bitN < 5) { if (mark) bits = bits or (1 shl bitN); bitN++ }
                    else {
                        // The stop bit must be mark: else the frame was not one.
                        if (mark && locked) baudot.decode(bits)?.let(onChar)
                        state = 0
                    }
                }
            }
        }
        last = mark
    }

    companion object {
        const val DISC_RATE = 3_000.0

        /** RTTY presets: the frequency is where the tones' middle sits. */
        val PRESETS = listOf(
            Triple("DWD (DDK2)", 4_583_000L, RttyMode.Weather), Triple("DWD (DDH7)", 7_646_000L, RttyMode.Weather), Triple("DWD (DDK9)", 10_100_800L, RttyMode.Weather),
            Triple("20 m", 14_083_000L, RttyMode.Ham), Triple("40 m", 7_043_000L, RttyMode.Ham), Triple("80 m", 3_583_000L, RttyMode.Ham),
        )

        /** Complex 12 kS/s of RTTY sending [text] with the tones around [centreHz] (for the tests). */
        fun modulate(text: String, mode: RttyMode, centreHz: Double, idleBits: Int = 30): Pair<FloatArray, FloatArray> {
            val bitsOut = ArrayList<Boolean>()
            repeat(idleBits) { bitsOut += true }
            var fig = false
            fun char(code: Int) { bitsOut += false; for (b in 0 until 5) bitsOut += (code shr b) and 1 == 1; bitsOut += true; bitsOut += true }
            char(Baudot.LTRS)
            for (ch in text) {
                val (code, f) = Baudot.encode(ch) ?: continue
                if (ch != ' ' && f != fig) { char(if (f) Baudot.FIGS else Baudot.LTRS); fig = f }
                char(code)
                if (ch == ' ') fig = false
            }
            repeat(idleBits) { bitsOut += true }
            val spb = HfAudioFront.RATE / mode.baud
            val n = (bitsOut.size * spb).toInt()
            val re = FloatArray(n); val im = FloatArray(n)
            var ph = 0.0
            for (k in 0 until n) {
                val mark = bitsOut[minOf(bitsOut.size - 1, (k / spb).toInt())]
                ph += 2 * PI * (centreHz + (if (mark) 1 else -1) * mode.shiftHz / 2) / HfAudioFront.RATE
                re[k] = cos(ph).toFloat(); im[k] = sin(ph).toFloat()
            }
            return re to im
        }
    }
}

/** A grey-level signal at 3 kS/s, for the tests: frequency of the 1900 Hz tone for each level, as complex 12 kS/s. */
object WefaxSignal {
    fun complex(levels: FloatArray): Pair<FloatArray, FloatArray> {
        val n = levels.size * 4
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = 0.0
        for (k in 0 until n) {
            val v = levels[k / 4]
            ph += 2 * PI * (WefaxDecoder.CENTRE_HZ + (v * 2 - 1) * WefaxDecoder.DEV) / HfAudioFront.RATE
            re[k] = cos(ph).toFloat(); im[k] = sin(ph).toFloat()
        }
        return re to im
    }

    /** Level noise of [amount] on complex samples (for the tests). */
    fun noisy(re: FloatArray, im: FloatArray, amount: Float, seed: Long = 1) {
        val r = java.util.Random(seed)
        for (k in re.indices) { re[k] += amount * r.nextGaussian().toFloat(); im[k] += amount * r.nextGaussian().toFloat() }
    }

    fun rms(x: FloatArray) = sqrt(x.sumOf { (it * it).toDouble() } / x.size)
}
