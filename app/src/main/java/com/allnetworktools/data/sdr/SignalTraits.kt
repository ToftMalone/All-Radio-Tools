package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Contiguous signed 8-bit I/Q of the analyser: [len] bytes at [rate] samples per second, the radio tuned to [centreHz]. */
class IqCapture(val iq: ByteArray, val len: Int, val rate: Double, val centreHz: Double) {
    val samples get() = len / 2
    val seconds get() = samples / rate

    /** The mean of the samples: the radio's own DC residue. */
    private val dc: Pair<Float, Float> by lazy {
        var r = 0L; var i = 0L
        for (k in 0 until samples) { r += iq[2 * k]; i += iq[2 * k + 1] }
        val n = max(1, samples)
        (r.toFloat() / n) to (i.toFloat() / n)
    }

    /** Its first [seconds], or all of it. */
    fun first(seconds: Double) = if (seconds >= this.seconds) this else IqCapture(iq, 2 * (seconds * rate).toInt(), rate, centreHz)

    /** True when [halfHz] either side of [hz] was received. */
    fun covers(hz: Double, halfHz: Double) = abs(hz - centreHz) + halfHz <= rate / 2

    /**
     * The band around [hz] brought to 0 Hz, cut to ±[cutHz] and sampled at [outRate] (any ratio to [rate]): each output
     * sample is a windowed-sinc sum around its instant, with the mixer folded into the filter's taps.
     */
    fun band(hz: Double, outRate: Double, cutHz: Double): Iq {
        val out = floor(samples * outRate / rate).toInt() - 1
        if (out < 1) return Iq(FloatArray(0), FloatArray(0), outRate)
        if (hz == centreHz && outRate == rate && cutHz >= 0.45 * rate) return Iq(FloatArray(out) { iq[2 * it].toFloat() }, FloatArray(out) { iq[2 * it + 1].toFloat() }, rate)
        val cut = min(cutHz, 0.47 * min(outRate, rate))
        val trans = max(0.06 * min(outRate, rate), min(outRate, rate) - 2 * cut)
        val half = min(1500, ceil(2.8 * rate / trans).toInt()) + 1
        val taps = 2 * half
        val w = -2 * PI * (hz - centreHz) / rate
        val phases = if (abs(rate / outRate - (rate / outRate).roundToInt()) < 1e-9) 1 else PHASES
        val fc = (cut + trans / 4) / rate
        val hr = Array(phases) { FloatArray(taps) }
        val hi = Array(phases) { FloatArray(taps) }
        for (p in 0 until phases) {
            val mu = p.toDouble() / phases
            var sum = 0.0
            val h = DoubleArray(taps) { j ->
                val x = j - (half - 1) - mu
                val sinc = if (abs(x) < 1e-9) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
                val u = x / half
                val v = if (abs(u) >= 1) 0.0 else sinc * (0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2 * PI * u))
                sum += v
                v
            }
            for (j in 0 until taps) {
                val a = w * (j - (half - 1))
                hr[p][j] = (h[j] / sum * cos(a)).toFloat(); hi[p][j] = (h[j] / sum * sin(a)).toFloat()
            }
        }
        // The residue at the radio's own frequency, unless the signal looked at sits right there.
        val (dr, di) = if (abs(hz - centreHz) > 2_000) dc else 0f to 0f
        val re = FloatArray(out); val im = FloatArray(out)
        val step = rate / outRate
        for (m in 0 until out) {
            val t = m * step
            var k0 = floor(t).toInt()
            var p = ((t - k0) * phases).roundToInt()
            if (p == phases) { p = 0; k0++ }
            val a = hr[p]; val b = hi[p]
            val from = k0 - (half - 1)
            val j0 = max(0, -from)
            val j1 = min(taps, samples - from)
            var sr = 0f; var si = 0f
            var at = 2 * (from + j0)
            for (j in j0 until j1) {
                val xr = iq[at] - dr; val xi = iq[at + 1] - di
                sr += xr * a[j] - xi * b[j]; si += xr * b[j] + xi * a[j]
                at += 2
            }
            val ph = (w * k0) % (2 * PI)
            val c = cos(ph).toFloat(); val s = sin(ph).toFloat()
            re[m] = sr * c - si * s; im[m] = sr * s + si * c
        }
        return Iq(re, im, outRate)
    }

    /** [band] as the bytes a radio tuned to [tunedHz] would have given, turned up to fill the scale: what the receivers take. */
    fun bytes(tunedHz: Double, outRate: Double, cutHz: Double): ByteArray {
        val b = band(tunedHz, outRate, cutHz)
        var top = 1e-6f
        for (i in b.re.indices) top = max(top, max(abs(b.re[i]), abs(b.im[i])))
        val g = 110f / top
        return ByteArray(2 * b.re.size) { ((if (it and 1 == 0) b.re[it / 2] else b.im[it / 2]) * g).roundToInt().coerceIn(-127, 127).toByte() }
    }

    private companion object { const val PHASES = 64 }
}

/** Complex samples at [rate] per second. */
class Iq(val re: FloatArray, val im: FloatArray, val rate: Double) {
    val size get() = re.size

    /** What lies within ±[cutHz], with steep edges. */
    fun narrowed(cutHz: Double): Iq {
        if (cutHz > 0.42 * rate) return this
        val taps = ceil(5.6 * rate / (0.5 * cutHz)).toInt().coerceIn(15, 401) or 1
        val h = kaiserLowPass(taps, (cutHz * 1.12) / rate)
        val a = FloatArray(size); val b = FloatArray(size)
        val mid = taps / 2
        for (i in 0 until size) {
            var r = 0f; var q = 0f
            for (k in max(0, mid - i) until min(taps, size - i + mid)) { r += h[k] * re[i + k - mid]; q += h[k] * im[i + k - mid] }
            a[i] = r; b[i] = q
        }
        return Iq(a, b, rate)
    }
}

/** How a signal is made, as far as its samples tell. */
enum class SignalMod(val label: String?) {
    /** A steady carrier that says nothing. */
    Carrier("CW"),
    /** A carrier switched on and off (Morse, remote controls). */
    Keyed("OOK"),
    Am("AM"), Fm("FM"), Fsk("FSK"), Psk("PSK / QAM"), Ofdm("OFDM"), Chirp("LoRa (CSS)"),
    /** Short pulses: radar, transponders. */
    Pulses(null),
    Unknown(null),
}

/** What the samples of one signal show. */
data class SignalTraits(
    val present: Boolean,
    val centreHz: Double,
    val widthHz: Double,
    val snrDb: Double,
    val mod: SignalMod = SignalMod.Unknown,
    /** Symbols per second; null when no symbol clock stands out. */
    val baud: Double? = null,
    /** FSK tones: 2 or 4, 0 when not told. */
    val levels: Int = 0,
    /** FSK or FM: from the carrier to the outer tones, Hz. */
    val deviationHz: Double? = null,
    /** The OFDM system whose guard interval matches ([SignalScope.OfdmSystems]). */
    val ofdm: String? = null,
    /** LoRa: spreading factor and bandwidth. */
    val sf: Int = 0,
    val loraBwHz: Double = 0.0,
    /** Sent in bursts of about this long, else null. */
    val burstMs: Double? = null,
    /** From one burst to the next when they come regularly. */
    val everyMs: Double? = null,
    /** Tell-tale tones: "pilot" (FM stereo), "video" (TV lines), "vor", "ils", "apt". */
    val marks: Set<String> = emptySet(),
) {
    /** The measurements in one line, in terms used everywhere: "4-FSK · 4800 Bd · ±1.9 kHz". */
    fun label(): String = listOfNotNull(
        when {
            mod == SignalMod.Fsk && levels > 0 -> "$levels-FSK"
            mod == SignalMod.Chirp -> "LoRa SF$sf · ${SignalId.widthLabel(loraBwHz)}"
            mod == SignalMod.Ofdm && ofdm != null -> "OFDM ($ofdm)"
            else -> mod.label
        },
        baud?.let { if (it >= 1e5) "%.3f MBd".format(java.util.Locale.ROOT, it / 1e6) else "%.0f Bd".format(java.util.Locale.ROOT, it) },
        deviationHz?.let { "±" + SignalId.widthLabel(it) },
        if ("pilot" in marks) "19 kHz" else null,
        if ("video" in marks) "PAL / NTSC" else null,
        if ("vor" in marks) "30 Hz + 9960 Hz" else null,
        if ("ils" in marks) "90 Hz + 150 Hz" else null,
        if ("apt" in marks) "2400 Hz" else null,
    ).joinToString(" · ")
}

/**
 * Looks into the samples of one signal: when it is sent, whether its envelope or its frequency carries the message, its
 * symbol clock, its guard interval, its chirps. Every test compares a figure with what noise or another kind of signal
 * gives, so what is not sure is left out.
 */
object SignalScope {
    /** The figures behind a verdict, for the tests. */
    internal var trace: ((String) -> Unit)? = null

    /** An OFDM system: the useful symbol and the guard intervals it uses, in seconds. */
    class Ofdm(val name: String, val usefulS: Double, val minHz: Double, val maxHz: Double, val mhz: ClosedFloatingPointRange<Double>)

    val OfdmSystems = listOf(
        Ofdm("DAB", 1e-3, 1.0e6, 2.0e6, 170.0..241.0),
        Ofdm("DVB-T", 896e-6, 6.0e6, 9e6, 170.0..862.0),
        Ofdm("DVB-T 2K", 224e-6, 6.0e6, 9e6, 170.0..862.0),
        Ofdm("DVB-T2", 3584e-6, 6.0e6, 9e6, 170.0..862.0),
        Ofdm("DVB-T2 16K", 1792e-6, 6.0e6, 9e6, 170.0..862.0),
        Ofdm("ISDB-T", 1008e-6, 4.8e6, 6.5e6, 170.0..862.0),
        Ofdm("LTE", 1 / 15e3, 0.12e6, 21e6, 450.0..6000.0),
        Ofdm("5G NR", 1 / 30e3, 3.0e6, 101e6, 600.0..6000.0),
        Ofdm("Wi-Fi", 3.2e-6, 12e6, 170e6, 2390.0..6500.0),
        Ofdm("Wi-Fi 6", 12.8e-6, 12e6, 170e6, 2390.0..6500.0),
        Ofdm("802.11p", 6.4e-6, 6e6, 12e6, 5840.0..5940.0),
        Ofdm("Wi-Fi HaLow", 32e-6, 0.7e6, 17e6, 750.0..930.0),
        Ofdm("DRM B", 21.333e-3, 3e3, 21e3, 1.0..240.0),
        Ofdm("DRM A", 24e-3, 3e3, 21e3, 1.0..240.0),
    )

    /** Symbol clocks in use, so that one found is given its exact value. */
    val Bauds = doubleArrayOf(
        300.0, 400.0, 512.0, 600.0, 1200.0, 1600.0, 2400.0, 3200.0, 4096.0, 4800.0, 5000.0, 6000.0, 6400.0, 8000.0, 9600.0, 10500.0,
        16384.0, 18000.0, 19200.0, 20000.0, 25000.0, 32768.0, 36000.0, 38400.0, 40000.0, 50000.0, 72000.0, 80000.0, 100000.0,
        125000.0, 128000.0, 150000.0, 200000.0, 250000.0, 270833.333, 665400.0, 1e6, 1.152e6, 2e6, 3.84e6, 10.762238e6,
    )

    /**
     * The signal nearest [hz], about [widthHz] wide on the spectrum (null: too narrow to tell, under [blurHz]).
     */
    fun examine(cap: IqCapture, hz: Double, widthHz: Double?, blurHz: Double = 6_000.0): SignalTraits {
        val nothing = SignalTraits(false, hz, widthHz ?: 0.0, 0.0)
        if (cap.samples < 4096 || !cap.covers(hz, 0.0)) return nothing
        // Nothing seen on the spectrum: in the narrow look that follows, a weak wide signal has no edge and its ripples would pass for it.
        if (widthHz == null) hump(cap, hz)?.takeIf { it.widthHz > 2 * blurHz }?.let { return examine(cap, it.hz, it.widthHz, blurHz) }
        // A first look, wide enough for the edges: when it is sent, and its spectrum while it is. Wider if it fills it.
        val brief = shortPulses(cap, hz)
        // Pulses carrying bits are silent half of the time: they rise less over the noise.
        val step = if (brief > 0) 3.5 else 8.0
        var w0 = max(widthHz ?: blurHz, brief).coerceIn(3_000.0, cap.rate * 0.9)
        var r1: Double
        var at: Double
        var top10: Double
        var all: Double
        var floorPerHz: Double
        var snr: Double
        var lastLook: FloatArray
        while (true) {
            r1 = min(cap.rate, max(4 * w0, 24_000.0))
            // Wide, a few hundred milliseconds are plenty, and all a phone can take in one go.
            val some = if (r1 > 1.5e6) cap.first(MOST_SAMPLES / cap.rate) else cap
            val wide = some.band(hz, r1, 0.47 * r1)
            val first = bursts(wide.narrowed(0.8 * w0), w0, step)
            val db = activeSpectrum(wide, first.on, first.block)
            lastLook = db
            // The top near where it was seen on the spectrum, whose points may be far apart.
            val mid = db.size / 2
            val reach = max(3, (w0 / 2 / r1 * db.size).roundToInt())
            var top = mid
            for (i in mid - reach..mid + reach) if (db[i] > db[top]) top = i
            val m = SignalId.measure(db, top.toFloat() / (db.size - 1), hz, r1)
            snr = m.snrDb.toDouble()
            if (!m.present) return hump(cap, hz)?.let { weak(cap, it) } ?: nothing.copy(snrDb = snr)
            at = m.hz.toDouble()
            // Ten decibels under its top the width of a carrier with sidebands is the carrier's: then what holds the power.
            top10 = m.bwHz ?: (2 * m.resolutionHz)
            // Sent in bursts, the noise is what is heard between them: a signal wider than the look has no floor of its own.
            val quiet = if (first.lengthMs == null) null else activeSpectrum(wide, BooleanArray(first.on.size) { !first.on[it] }, first.block).also { it.sort() }.let { it[it.size / 2].toDouble() }
            occupied(db, at - hz, r1, quiet).let { all = it.first; floorPerHz = it.second }
            if (all < 0.6 * r1 || r1 >= cap.rate) break
            w0 = min(w0 * 4, cap.rate * 0.9)
        }
        val width = max(if (all > 2.5 * top10) all else top10, brief)
        // A wide signal says all it has to say in less time.
        val some = if (width > 300e3) cap.first(min(0.3, MOST_SAMPLES / cap.rate)) else cap
        val t = inside(some, at, width, all, floorPerHz, snr, step)
        // Two tones far apart look like two signals: one is silent while the other is sent.
        if (t.mod in listOf(SignalMod.Unknown, SignalMod.Keyed, SignalMod.Psk) && width < 6_000) twin(lastLook, at - hz, r1, width)?.let { other ->
            val apart = abs(other - (at - hz))
            val u = inside(cap, hz + (other + at - hz) / 2, apart + width, apart + width, floorPerHz, snr, step)
            if (u.mod == SignalMod.Fsk && u.levels > 0) return u
        }
        return t
    }

    /** What the samples of so weak a signal tell: a chirp or a guard interval when they show one; the noise spoils the other signs. */
    private fun weak(cap: IqCapture, h: Hump): SignalTraits {
        val some = if (h.widthHz > 300e3) cap.first(min(0.3, MOST_SAMPLES / cap.rate)) else cap
        val t = inside(some, h.hz, h.widthHz, h.widthHz, h.floorPerHz, h.snrDb, 8.0)
        return if (t.mod == SignalMod.Chirp || t.mod == SignalMod.Ofdm) t else SignalTraits(true, h.hz, h.widthHz, h.snrDb)
    }

    private class Hump(val hz: Double, val widthHz: Double, val snrDb: Double, val floorPerHz: Double)

    /**
     * The signal [hz] sits in when it is too weak for [SignalId.MIN_SNR_DB]: LoRa, DAB and pagers are read there. The mean of
     * hundreds of FFTs over all the capture tells [LEAST_DB] over the noise surely, but so little may also be the slope of the
     * radio's filter or the skirt of a strong neighbour: it must be a hump, with both of its sides back to the noise within a
     * quarter of its width.
     */
    private fun hump(cap: IqCapture, hz: Double): Hump? {
        val n = 4096
        val count = min(300, cap.samples / n)
        if (count < 16) return null
        val fft = PowerFft(n)
        val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
        val re = FloatArray(n); val im = FloatArray(n)
        val sum = FloatArray(n)
        val step = (cap.samples - n) / (count - 1)
        for (k in 0 until count) {
            val from = 2 * k * step
            for (i in 0 until n) { re[i] = cap.iq[from + 2 * i] * win[i]; im[i] = cap.iq[from + 2 * i + 1] * win[i] }
            fft.add(re, im, sum)
        }
        // A Hann window's mean square is 3/8: in power per hertz.
        val p = DoubleArray(n)
        for (k in 0 until n) p[(fft.bin[k] + n / 2) % n] = sum[k] / (count * n * 0.375 * cap.rate)
        // The radio's own spike in the middle.
        val mid = n / 2
        p.fill((p[mid - 4] + p[mid + 4]) / 2, mid - 3, mid + 4)
        val sm = DoubleArray(n) { i -> val a = max(0, i - 2); val b = min(n - 1, i + 2); var v = 0.0; for (j in a..b) v += p[j]; v / (b - a + 1) }
        val noise = p.sortedArray()[n / 10]
        val at = (((hz - cap.centreHz) / cap.rate + 0.5) * n).toInt().coerceIn(0, n - 1)
        // Two tones are two humps, and the marker may be between them.
        val gap = max(3, ceil(TONES_APART_HZ / cap.rate * n).toInt())
        // First all that passes half of the least height, around the marker; then down to half of its own mean height.
        var least = noise * (1 + Math.pow(10.0, LEAST_DB / 10)) / 2
        var top = 0.0
        var l = at; var r = at
        repeat(2) {
            val near = (0..gap / 2).firstNotNullOfOrNull { d -> listOf(at - d, at + d).firstOrNull { it in 0 until n && sm[it] > least } } ?: return null
            l = near; r = near
            var i = near
            while (i >= 0 && l - i <= gap) { if (sm[i] > least) l = i; i-- }
            i = near
            while (i < n && i - r <= gap) { if (sm[i] > least) r = i; i++ }
            top = p.copyOfRange(l, r + 1).average()
            least = (top + noise) / 2
        }
        if (top < noise * Math.pow(10.0, LEAST_DB / 10)) return null
        val side = max(4, (r - l + 1) / 4)
        // Clear of the edges of what the radio received, where there is less noise too.
        if (l - 2 * side < n * 3 / 100 || r + 2 * side > n * 97 / 100) return null
        val most = noise + 0.3 * (top - noise)
        if (p.copyOfRange(l - 2 * side, l - side + 1).average() > most || p.copyOfRange(r + side, r + 2 * side + 1).average() > most) return null
        return Hump(cap.centreHz + ((l + r + 1) / 2.0 / n - 0.5) * cap.rate, (r - l + 1) * cap.rate / n, 10 * log10(top / noise), noise)
    }

    /**
     * The width of very short bursts (aircraft transponders, radars) around [hz], 0 when there are none: averaged over
     * the time between them they hardly show on the spectrum, so its width there tells nothing.
     */
    private fun shortPulses(cap: IqCapture, hz: Double): Double {
        if (cap.rate < 1.6e6) return 0.0
        val x = cap.first(MOST_SAMPLES / cap.rate).let { it.band(it.centreHz, it.rate, it.rate * 0.47) }
        val b = bursts(x, cap.rate / 4, step = 3.5)
        trace?.invoke("pulses ${b.lengthMs} ${b.on.count { it }}/${b.on.size}")
        if (b.lengthMs == null || b.lengthMs > 0.6) return 0.0
        val n = 64
        val fft = Fft(n)
        val re = FloatArray(n); val im = FloatArray(n)
        val on = DoubleArray(n); val off = DoubleArray(n)
        var a = 0; var c = 0
        var at = 0
        while (at + n <= x.size) {
            val lit = b.on[min(b.on.size - 1, (at + n / 2) / b.block)]
            if (lit || c < 2_000) {
                for (i in 0 until n) { val w = (0.5 - 0.5 * cos(2 * PI * i / n)).toFloat(); re[i] = x.re[at + i] * w; im[i] = x.im[at + i] * w }
                fft.forward(re, im)
                val acc = if (lit) on else off
                for (i in 0 until n) { val j = (i + n / 2) % n; acc[i] += (re[j] * re[j] + im[j] * im[j]).toDouble() }
                if (lit) a++ else c++
            }
            at += n / 2
        }
        if (a < 4 || c < 4) return 0.0
        val here = ((hz - cap.centreHz) / cap.rate * n + n / 2).toInt().coerceIn(0, n - 1)
        fun up(i: Int) = on[i] / a > 2 * off[i] / c
        if ((here - 2..here + 2).none { it in 0 until n && up(it) }) return 0.0
        var l = here; var r = here
        while (l > 0 && (1..3).any { l - it >= 0 && up(l - it) }) l--
        while (r < n - 1 && (1..3).any { r + it < n && up(r + it) }) r++
        return (r - l + 1) * cap.rate / n
    }

    /** Another hump like the one at [offHz] in [db], within 3 to 25 kHz of it. */
    private fun twin(db: FloatArray, offHz: Double, rate: Double, width: Double): Double? {
        val n = db.size
        val bin = rate / n
        val h = max(1, (width / bin / 2).toInt())
        fun level(i: Int): Double { var s = 0.0; for (k in i - h..i + h) if (k in 0 until n) s += Math.pow(10.0, db[k] / 10.0); return 10 * log10(s + 1e-9) }
        val at = ((offHz / rate + 0.5) * n).toInt()
        val mine = level(at)
        var best: Int? = null; var bl = mine - 5
        for (i in h until n - h) if (abs(i - at) * bin in 1.5 * width..25_000.0) { val v = level(i); if (v > bl) { bl = v; best = i } }
        return best?.let { (it + 0.5 - n / 2) * bin }
    }

    /** Everything measured on the signal alone, brought to 0 Hz. */
    private fun inside(cap: IqCapture, centre: Double, width: Double, all: Double, floorPerHz: Double, snr: Double, step: Double): SignalTraits {
        val r2 = min(cap.rate, max(8 * width, 20_000.0)).let { if (it > cap.rate / 1.5) cap.rate else it }
        val cut = min(maxOf(0.75 * width, 0.7 * min(all, 1.6 * width), 1_500.0), 0.47 * r2)
        val x = cap.band(centre, r2, cut).narrowed(cut)
        val b = bursts(x, if (step < 8) min(width, x.rate / 4) else width, step)
        val on = b.on
        val inside = mask(x.size, b)
        var t = SignalTraits(true, centre, width, snr, burstMs = b.lengthMs, everyMs = b.everyMs)

        chirp(x, inside, width)?.let { (sf, bw) -> return t.copy(mod = SignalMod.Chirp, sf = sf, loraBwHz = bw, widthHz = max(width, bw)) }
        ofdm(x, inside, width, centre)?.let { return t.copy(mod = SignalMod.Ofdm, ofdm = it) }

        // Pulses a few times the length of one swing of the band: radar and transponders.
        if (b.lengthMs != null && width > 200e3 && b.lengthMs * 1e-3 < 40 / width) return t.copy(mod = SignalMod.Pulses)

        // The envelope, less what the noise adds to it.
        var e1 = 0.0; var e2 = 0.0; var cnt = 0
        for (i in 0 until x.size) if (inside[i]) { val a = hypot(x.re[i], x.im[i]).toDouble(); e1 += a; e2 += a * a; cnt++ }
        if (cnt < 256) return t
        e1 /= cnt; e2 /= cnt
        val noise = min(0.9 * e2, floorPerHz * 2.2 * cut)
        val ripple = sqrt(max(0.0, e2 / (e1 * e1) - 1 - noise / (2 * (e2 - noise))))
        // The same, their pulses carrying bits (Mode S): half of the time silent inside the burst itself.
        if (b.lengthMs != null && b.lengthMs < 0.4 && width > 500e3 && ripple > 0.45) return t.copy(mod = SignalMod.Pulses)
        val line = lineShare(x, inside)
        trace?.invoke("ripple=%.3f line=%.3f noise=%.3f sway=%.0f".format(ripple, line, noise / e2, sway(x, inside)))

        val sway = sway(x, inside)
        if ((line > 0.25 && ripple > 0.1 || line > 0.8) && sway < 300) {
            val marks = envelopeTones(cap, centre)
            t = when {
                marks.isNotEmpty() -> t.copy(mod = SignalMod.Am, marks = marks)
                b.lengthMs != null && line > 0.5 -> t.copy(mod = SignalMod.Keyed)
                line > 0.93 && ripple < 0.12 -> t.copy(mod = SignalMod.Carrier)
                line < 0.97 && ripple > 0.1 && b.lengthMs == null -> t.copy(mod = SignalMod.Am)
                else -> t
            }
            if (t.mod != SignalMod.Unknown) return t
        }
        if (ripple < 0.27) {
            // The message is in the frequency.
            val f = frequency(x)
            val marks = frequencyTones(f, inside, x.rate, width)
            if ("pilot" in marks || "video" in marks) return t.copy(mod = SignalMod.Fm, marks = marks)
            val clock = baud(x, f, inside, width, amplitude = false)
            val (levels, dev) = if (clock != null) levels(f, inside, x.rate, clock) else 0 to null
            // A slower clock means tones far apart, whose own lines also stand at regular distances.
            msk(x, inside, width)?.let { if (levels == 0 || clock!! > 0.7 * it) return t.copy(mod = SignalMod.Fsk, baud = it, levels = 2, deviationHz = it / 4) }
            // Filtered phase keying swings in frequency too, at the clock its envelope shows.
            val beat = if (ripple > 0.12) baud(x, null, inside, width, amplitude = true) else null
            if (levels > 0 && clock != beat) {
                return t.copy(mod = SignalMod.Fsk, baud = clock, levels = levels, deviationHz = dev)
            }
            if (beat != null) return t.copy(mod = SignalMod.Psk, baud = beat)
            if (ripple < 0.2) return t.copy(mod = if (width > 5_000 && b.lengthMs == null) SignalMod.Fm else SignalMod.Unknown, marks = marks)
        }
        val clock = baud(x, null, inside, width, amplitude = true)
        if (clock != null) return t.copy(mod = SignalMod.Psk, baud = clock)
        return t
    }

    private class Bursts(val on: BooleanArray, val block: Int, val lengthMs: Double?, val everyMs: Double?, val snr: Double)

    /** The power in short blocks, and which of them hold the signal; a signal always there is not sent in bursts. */
    private fun bursts(x: Iq, width: Double, step: Double = 8.0): Bursts {
        val block = max(4, (x.rate * 4 / width).roundToInt())
        val nb = x.size / block
        if (nb < 8) return Bursts(BooleanArray(max(1, nb)) { true }, block, null, null, 100.0)
        val p = FloatArray(nb) { b -> var s = 0f; for (i in b * block until (b + 1) * block) s += x.re[i] * x.re[i] + x.im[i] * x.im[i]; s / block }
        val sorted = p.sortedArray()
        val low = sorted[nb / 10].coerceAtLeast(1e-9f)
        val top = sorted[min(nb - 1, (nb * 0.998).toInt())]
        // A clear step between quiet and loud: noise alone, or a fading voice, does not give 9 dB between them.
        val thr = sqrt(low.toDouble() * top)
        val loud = p.filter { it > thr }
        val quiet = p.filter { it <= thr }
        val lp = if (loud.isEmpty()) 0.0 else loud.average()
        val qp = if (quiet.isEmpty()) 1e-9 else quiet.average()
        val middle = p.count { it > thr / 1.3 && it < thr * 1.3 }.toDouble() / nb
        if (loud.isEmpty() || lp < step * qp || middle > max(if (step < 8) 0.06 else 0.03, 0.25 * min(1.0, 4.0 * loud.size / nb))) return Bursts(BooleanArray(nb) { true }, block, null, null, 100.0)
        val on = BooleanArray(nb) { p[it] > thr }
        // One block missing inside a burst is a dip, not its end.
        for (i in 1 until nb - 1) if (!on[i] && on[i - 1] && on[i + 1]) on[i] = true
        val starts = ArrayList<Int>(); val lens = ArrayList<Int>()
        var s = -1
        for (i in 0..nb) {
            val v = i < nb && on[i]
            if (v && s < 0) s = i
            if (!v && s >= 0) { if (s > 0 && i < nb) lens += i - s; starts += s; s = -1 }
        }
        val ms = block / x.rate * 1000
        val length = if (lens.isEmpty()) loud.size * ms else lens.sorted()[lens.size / 2] * ms
        var every: Double? = null
        if (starts.size >= 4) {
            val gaps = starts.zipWithNext { a, b -> b - a }.sorted()
            val mid = gaps[gaps.size / 2]
            if (mid > 3 && gaps.count { abs(it - mid) <= max(1.0, mid * 0.03) } >= 0.7 * gaps.size) every = gaps.filter { abs(it - mid) <= max(1.0, mid * 0.03) }.average() * ms
        }
        return Bursts(on, block, length, every, max(1.0, lp / qp - 1))
    }

    /** The samples well inside the bursts: their edges, where the power climbs and falls, tell nothing. */
    private fun mask(n: Int, b: Bursts): BooleanArray {
        val on = b.on
        val steady = b.lengthMs == null
        return BooleanArray(n) { i -> val k = i / b.block; k < on.size && on[k] && (steady || (k > 0 && on[k - 1] && k < on.size - 1 && on[k + 1])) }
    }

    /** The mean spectrum, dB, over the blocks where the signal is sent. */
    private fun activeSpectrum(x: Iq, on: BooleanArray, block: Int): FloatArray {
        val n = 512
        val fft = Fft(n)
        val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
        val re = FloatArray(n); val im = FloatArray(n)
        val acc = DoubleArray(n)
        val step = max(n / 2, (x.size - n) / 1500)
        var used = 0
        for (pass in 0..1) {
            var at = 0
            while (at + n <= x.size) {
                val k = (at + n / 2) / block
                if (pass == 1 || (k < on.size && on[k])) {
                    for (i in 0 until n) { re[i] = x.re[at + i] * win[i]; im[i] = x.im[at + i] * win[i] }
                    fft.forward(re, im)
                    for (i in 0 until n) { val j = (i + n / 2) % n; acc[i] += (re[j] * re[j] + im[j] * im[j]).toDouble() }
                    used++
                }
                at += step
            }
            if (used > 0) break
        }
        return FloatArray(n) { (10 * log10(acc[it] / max(1, used) + 1e-9)).toFloat() }
    }

    /**
     * The width that stands over the noise around [offHz], cut to 99 % of its power, and the noise in one hertz (in the
     * units of the samples' power).
     */
    private fun occupied(db: FloatArray, offHz: Double, rate: Double, quiet: Double?): Pair<Double, Double> {
        val n = db.size
        val sm = FloatArray(n) { i -> var s = 0f; var c = 0; for (j in max(0, i - 2)..min(n - 1, i + 2)) { s += db[j]; c++ }; s / c }
        val floor = min(quiet ?: 1e9, db.sortedArray()[n / 8].toDouble())
        val at = ((offHz / rate + 0.5) * n).toInt().coerceIn(0, n - 1)
        fun edge(dir: Int): Int {
            var last = at; var i = at
            while (i in 0 until n && abs(i - last) <= 6) { if (sm[i] > floor + 4) last = i; i += dir }
            return last
        }
        val l = edge(-1); val r = edge(1)
        val f = Math.pow(10.0, floor / 10.0)
        val p = DoubleArray(r - l + 1) { max(0.0, Math.pow(10.0, db[l + it] / 10.0) - f) }
        val total = p.sum()
        var a = 0; var b = p.size - 1
        var cut = 0.0
        while (a < b && cut + p[a] < 0.005 * total) cut += p[a++]
        cut = 0.0
        while (b > a && cut + p[b] < 0.005 * total) cut += p[b--]
        // A Hann window's mean square is 3/8: from a bin's power to the samples' power in one hertz.
        return (b - a + 1) * rate / n to f / (n * 0.375 * rate)
    }

    /** The share of the power in the strongest single line of the spectrum: near 1 for a bare carrier. */
    private fun lineShare(x: Iq, inside: BooleanArray): Double {
        val n = 2048
        if (x.size < n) return 0.0
        val fft = Fft(n)
        val re = FloatArray(n); val im = FloatArray(n)
        val win = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
        val acc = DoubleArray(n)
        val step = max(n, (x.size - n) / 200)
        var at = 0
        while (at + n <= x.size) {
            for (i in 0 until n) { val v = if (inside[at + i]) win[i] else 0f; re[i] = x.re[at + i] * v; im[i] = x.im[at + i] * v }
            fft.forward(re, im)
            for (i in 0 until n) acc[i] += (re[i] * re[i] + im[i] * im[i]).toDouble()
            at += step
        }
        val total = acc.sum()
        if (total <= 0) return 0.0
        var best = 0
        for (i in 0 until n) if (acc[i] > acc[best]) best = i
        var line = 0.0
        for (d in -3..3) line += acc[(best + d + n) % n]
        return line / total
    }

    /** How far the frequency strays from its middle, Hz, over a time that averages the noise. */
    private fun sway(x: Iq, inside: BooleanArray): Double {
        val lag = max(1, (x.rate / 3_000).roundToInt())
        var n = 0; var s1 = 0.0; var s2 = 0.0
        var i = 0
        while (i + 2 * lag <= x.size) {
            if (inside[i] && inside[i + 2 * lag - 1]) {
                var ar = 0f; var ai = 0f; var br = 0f; var bi = 0f
                for (k in i until i + lag) { ar += x.re[k]; ai += x.im[k]; br += x.re[k + lag]; bi += x.im[k + lag] }
                val f = atan2(bi * ar - br * ai, ar * br + ai * bi) * x.rate / lag / (2 * PI)
                s1 += f; s2 += f * f; n++
            }
            i += lag
        }
        return if (n < 8) 0.0 else sqrt(max(0.0, s2 / n - (s1 / n) * (s1 / n)))
    }

    /** The instantaneous frequency, Hz. */
    private fun frequency(x: Iq): FloatArray {
        val k = (x.rate / (2 * PI)).toFloat()
        val out = FloatArray(x.size)
        for (i in 1 until x.size) {
            val r = x.re[i] * x.re[i - 1] + x.im[i] * x.im[i - 1]
            val q = x.im[i] * x.re[i - 1] - x.re[i] * x.im[i - 1]
            out[i] = atan2(q, r) * k
        }
        return out
    }

    /** The power spectrum of a real sequence, its mean over [inside] taken off and zero elsewhere; padded to a power of two. */
    private class Lines(v: FloatArray, inside: BooleanArray?, val rate: Double) {
        val n: Int
        val p: FloatArray
        val used: Int
        init {
            var size = 1024
            while (size < v.size && size < 1 shl 18) size *= 2
            n = size
            val m = min(size, v.size)
            var s = 0.0; var c = 0
            for (i in 0 until m) if (inside == null || inside[i]) { s += v[i]; c++ }
            val mean = (s / max(1, c)).toFloat()
            val re = FloatArray(size); val im = FloatArray(size)
            for (i in 0 until m) if (inside == null || inside[i]) re[i] = v[i] - mean
            Fft(size).forward(re, im)
            p = FloatArray(size / 2) { re[it] * re[it] + im[it] * im[it] }
            used = m
        }
        /** Bins one line covers, the sequence being shorter than the transform. */
        val spread = max(1, ceil(n.toDouble() / used).toInt())

        /** How far the line at [hz] stands over the median around it, and where its top is; null outside the spectrum. */
        fun ratio(hz: Double, tolerance: Double = 1.5e-4): Pair<Double, Double>? {
            val at = hz / rate * n
            val reach = ceil(at * tolerance).toInt() + spread
            val a = (at - reach).toInt(); val b = (at + reach).toInt() + 1
            val side = max(24, (at * 0.04).toInt())
            if (a < 2 || b >= p.size - 2) return null
            var top = a
            for (i in a..b) if (p[i] > p[top]) top = i
            val lo = max(1, a - side); val hi = min(p.size - 1, b + side)
            val near = FloatArray(hi - lo + 1) { p[lo + it] }.also { it.sort() }
            val med = near[near.size / 2].coerceAtLeast(1e-12f)
            return (p[top] / med).toDouble() to top.toDouble() / n * rate
        }

        /** The strongest line between [from] and [to] Hz over the median of its surroundings. */
        fun strongest(from: Double, to: Double): Pair<Double, Double>? {
            val a = max(4, (from / rate * n).toInt()); val b = min(p.size - 4, (to / rate * n).toInt())
            if (b - a < 32) return null
            val size = max(32, (b - a) / 48)
            var best = 0.0; var where = 0
            var s = a
            while (s < b) {
                val e = min(b, s + size)
                val part = p.copyOfRange(s, e).also { it.sort() }
                val med = part[part.size / 2].coerceAtLeast(1e-12f)
                for (i in s until e) if (p[i] / med > best) { best = (p[i] / med).toDouble(); where = i }
                s = e
            }
            return best to where.toDouble() / n * rate
        }
    }

    /**
     * The symbol clock: in the envelope of phase-shift keying, or in how the frequency jumps, a line stands at the symbol
     * rate. The known rates are tried first, then any line strong enough.
     */
    private fun baud(x: Iq, f: FloatArray?, inside: BooleanArray, width: Double, amplitude: Boolean): Double? {
        val seqs = ArrayList<FloatArray>()
        if (amplitude) seqs += FloatArray(x.size) { x.re[it] * x.re[it] + x.im[it] * x.im[it] }
        if (f != null) {
            var s = 0.0; var c = 0
            for (i in f.indices) if (inside[i]) { s += f[i]; c++ }
            val mean = (s / max(1, c)).toFloat()
            val lim = width.toFloat()
            // A click of noise is held to the band, or a few of them would hide everything.
            val g = FloatArray(f.size) { (f[it] - mean).coerceIn(-lim, lim) }
            // Over a fraction of a symbol: the jump, and the distance from the middle.
            val lag = max(1, (x.rate / width / 4).roundToInt())
            seqs += FloatArray(g.size) { if (it >= lag) { val d = g[it] - g[it - lag]; d * d } else 0f }
            seqs += FloatArray(g.size) { g[it] * g[it] }
        }
        var best: Double? = null
        var bestRatio = 0.0
        for (v in seqs) {
            val l = Lines(v, inside, x.rate)
            // The lowest known clock whose line is comparable with the strongest: the others are its multiples.
            val hits = Bauds.filter { it > (if (amplitude) 0.5 else 0.035) * width && it < 1.7 * width }.mapNotNull { b -> l.ratio(b)?.let { b to it.first } }.filter { it.second > KNOWN_RATIO }
            val top = hits.maxOfOrNull { it.second } ?: 0.0
            val pick = hits.firstOrNull { it.second > top * 0.3 }
            if (pick != null && top > bestRatio) { best = pick.first; bestRatio = top }
            val any = l.strongest(max(200.0, (if (amplitude) 0.5 else 0.2) * width), 1.4 * width)
            if (any != null && any.first > ANY_RATIO && any.first > 1.5 * bestRatio && any.first > top * 1.5) {
                bestRatio = any.first
                best = Bauds.firstOrNull { abs(it - any.second) < it * 4e-4 } ?: any.second
            }
        }
        trace?.invoke("clock=$best ratio=%.0f".format(bestRatio))
        return best
    }

    /**
     * Minimum-shift keying (AIS, GSM, DECT, Bluetooth, Zigbee): squared, the signal shows two lines one symbol rate apart.
     */
    private fun msk(x: Iq, inside: BooleanArray, width: Double): Double? {
        val rates = Bauds.filter { it > 0.6 * width && it < 1.35 * width && it < 0.45 * x.rate }
        if (rates.isEmpty()) return null
        var n = 1024
        while (n < x.size && n < 1 shl 18) n *= 2
        val re = FloatArray(n); val im = FloatArray(n)
        for (i in 0 until min(n, x.size)) if (inside[i]) { val a = x.re[i]; val b = x.im[i]; val m = a * a + b * b + 1e-9f; re[i] = (a * a - b * b) / m; im[i] = 2 * a * b / m }
        Fft(n).forward(re, im)
        val p = FloatArray(n) { val j = (it + n / 2) % n; re[j] * re[j] + im[j] * im[j] }
        val bin = x.rate / n
        val reach = (0.25 * width / bin).toInt()
        val med = p.copyOfRange(max(0, n / 2 - (width / bin).toInt()), min(n, n / 2 + (width / bin).toInt())).also { it.sort() }.let { it[it.size / 2] }.coerceAtLeast(1e-12f)
        var best = 0.0; var rate = 0.0
        for (r in rates) {
            val d = r / bin
            for (c in -reach..reach) {
                val lo = (n / 2 + c - d / 2).roundToInt(); val hi = (n / 2 + c + d / 2).roundToInt()
                if (lo < 1 || hi > n - 2) continue
                val v = min(max(p[lo], p[lo - 1]), max(p[hi], p[hi + 1])) / med
                if (v > best) { best = v.toDouble(); rate = r }
            }
        }
        trace?.invoke("msk=%.0f ratio=%.0f".format(rate, best))
        return rate.takeIf { best > 28 }
    }

    /** How many tones an FSK signal uses, 2 or 4 (0: neither), and how far the outer ones are from its middle. */
    private fun levels(f: FloatArray, inside: BooleanArray, rate: Double, baud: Double): Pair<Int, Double?> {
        val sps = rate / baud
        if (sps < 2) return 0 to null
        // The mean over the middle of each symbol, less noisy than one sample.
        val box = max(1, (sps * 0.6).roundToInt())
        val sm = FloatArray(f.size)
        var acc = 0f
        for (i in f.indices) { acc += f[i]; if (i >= box) acc -= f[i - box]; sm[i] = acc / box }
        var bestErr = Double.MAX_VALUE; var lv = 0; var dev = 0.0
        val count = min(4000, (f.size / sps).toInt() - 1)
        for (p in 0 until 10) {
            val v = ArrayList<Float>(count)
            for (k in 0 until count) { val i = ((k + p / 10.0) * sps).toInt(); if (i < f.size && inside[i]) v += sm[i] }
            if (v.size < 60) return 0 to null
            v.sort()
            val hi = v[(v.size * 0.93).toInt()]; val lo = v[(v.size * 0.07).toInt()]
            val mid = (hi + lo) / 2; val d = (hi - lo) / 2
            if (d <= 0) continue
            var e2 = 0.0; var e4 = 0.0; var inner = 0
            for (a in v) {
                val u = ((a - mid) / d).toDouble()
                val q = abs(u)
                e2 += min(1.0, (q - 1) * (q - 1))
                val o = min(abs(q - 1), abs(q - 1.0 / 3))
                e4 += min(1.0, o * o)
                if (q < 2.0 / 3) inner++
            }
            e2 = sqrt(e2 / v.size); e4 = sqrt(e4 / v.size)
            val share = inner.toDouble() / v.size
            trace?.invoke("p$p e2=%.2f e4=%.2f in=%.2f d=%.0f".format(e2, e4, share, d))
            if (e4 < 0.17 && share in 0.25..0.75 && e4 < bestErr) { bestErr = e4; lv = 4; dev = d.toDouble() }
            if (e2 < 0.33 && share < 0.25 && e2 * 0.5 < bestErr) { bestErr = e2 * 0.5; lv = 2; dev = d.toDouble() }
        }
        return lv to (dev.takeIf { lv > 0 })
    }

    /** The stereo pilot of broadcast FM, the lines of analogue video, the subcarrier of weather pictures. */
    private fun frequencyTones(f: FloatArray, inside: BooleanArray, rate: Double, width: Double): Set<String> {
        val out = HashSet<String>()
        val l = Lines(f, inside, rate)
        fun has(hz: Double, over: Double) = rate > 2.2 * hz && (l.ratio(hz)?.first ?: 0.0) > over
        if (width in 60e3..350e3 && has(19_000.0, 60.0)) out += "pilot"
        if (width > 3e6 && listOf(15_625.0, 15_734.264).any { b -> (1..4).count { has(it * b, 40.0) } >= 3 }) out += "video"
        if (width in 15e3..60e3 && has(2_400.0, 200.0)) out += "apt"
        return out
    }

    /** The tones that amplitude-modulate a carrier at [hz]: beacons and landing aids are known by theirs. */
    private fun envelopeTones(cap: IqCapture, hz: Double): Set<String> {
        if (!cap.covers(hz, 11_000.0) || cap.seconds < 0.25) return emptySet()
        val x = cap.band(hz, 50_000.0, 11_500.0)
        val e = FloatArray(x.size) { hypot(x.re[it], x.im[it]) }
        val mean = e.average()
        if (mean <= 0) return emptySet()
        val l = Lines(e, null, x.rate)
        // The depth of a tone: twice its line's amplitude over the carrier's.
        fun depth(tone: Double): Double {
            val at = (tone / x.rate * l.n).roundToInt()
            var p = 0f
            for (i in max(1, at - 2 * l.spread)..min(l.p.size - 1, at + 2 * l.spread)) p = max(p, l.p[i])
            return 2 * sqrt(p.toDouble()) / l.used / mean
        }
        fun clear(tone: Double, others: DoubleArray) = depth(tone).let { d -> d > 0.05 && others.all { d > 3 * depth(it) } }
        val out = HashSet<String>()
        if (clear(90.0, doubleArrayOf(75.0, 110.0)) && clear(150.0, doubleArrayOf(130.0, 170.0))) out += "ils"
        if (clear(30.0, doubleArrayOf(18.0, 45.0))) {
            fun power(a: Double, b: Double): Double { var s = 0.0; for (i in (a / x.rate * l.n).toInt()..(b / x.rate * l.n).toInt()) s += l.p[i]; return s / (b - a) }
            if (power(9_400.0, 10_500.0) > 6 * (power(8_000.0, 9_200.0) + 1e-9)) out += "vor"
        }
        return out
    }

    /**
     * OFDM repeats the end of each symbol before it: the signal is then like itself one useful symbol later, and only
     * there. The likeness must stand out from the one at the delays around.
     */
    private fun ofdm(x: Iq, inside: BooleanArray, width: Double, hz: Double): String? {
        val n = min(x.size, 3_000_000)
        fun like(lag: Int): Double {
            var r = 0.0; var i = 0.0; var p = 0.0
            var k = 0
            while (k + lag < n) {
                if (inside[k] && inside[k + lag]) {
                    val ar = x.re[k]; val ai = x.im[k]; val br = x.re[k + lag]; val bi = x.im[k + lag]
                    r += ar * br + ai * bi; i += ar * bi - ai * br; p += ar * ar + ai * ai
                }
                k++
            }
            return if (p <= 0) 0.0 else hypot(r, i) / p
        }
        var best: String? = null
        var bestScore = 1.0
        val apart = max(3, (3 * x.rate / width).roundToInt())
        for (s in OfdmSystems) {
            if (hz / 1e6 !in s.mhz || width < s.minHz * 0.85 || width > s.maxHz * 1.1) continue
            val lag = s.usefulS * x.rate
            if (lag < 7 * apart || lag * 4 > n) continue
            val at = lag.roundToInt()
            val top = maxOf(like(at - 1), like(at), like(at + 1))
            var beside = 0.0
            for (k in 1..5) beside = maxOf(beside, like(at - k * apart), like(at + k * apart))
            // Noise alone gives about 1/√samples.
            val score = min(top / 0.025, top / (2.2 * beside + 4 / sqrt(n * width / x.rate)))
            if (score > bestScore) { bestScore = score; best = s.name }
        }
        return best
    }

    /**
     * LoRa: a chirp against itself a moment earlier is a steady tone, whose frequency gives how fast it climbs. The
     * spreading factor and the bandwidth, or null.
     */
    private fun chirp(x: Iq, inside: BooleanArray, width: Double): Pair<Int, Double>? {
        val bw = LORA_BW.minByOrNull { abs(ln(it / width)) } ?: return null
        if (width < 0.6 * bw || width > 1.35 * bw) return null
        var best = 0; var bestV = 0.0; var second = 0.0
        for (sf in 5..12) {
            val sym = (1 shl sf) / bw * x.rate
            val lag = max(1, (sym / 16).roundToInt())
            // The tone: the slope, bw per symbol, times the delay.
            val w = 2 * PI * bw / sym * lag / x.rate
            val piece = (sym / 2).toInt()
            if (piece < 8) continue
            for (dir in intArrayOf(1, -1)) {
                var sum = 0.0; var cnt = 0
                var at = lag
                val cw = cos(w); val sw = -dir * sin(w)
                while (at + piece <= x.size) {
                    if (inside[at] && inside[at + piece - 1]) {
                        var r = 0.0; var i = 0.0; var p = 0.0
                        var c = 1.0; var s = 0.0
                        for (k in at until at + piece) {
                            val dr = (x.re[k] * x.re[k - lag] + x.im[k] * x.im[k - lag]).toDouble()
                            val di = (x.im[k] * x.re[k - lag] - x.re[k] * x.im[k - lag]).toDouble()
                            r += dr * c - di * s; i += dr * s + di * c
                            p += x.re[k] * x.re[k] + x.im[k] * x.im[k]
                            val t = c * cw - s * sw; s = c * sw + s * cw; c = t
                        }
                        if (p > 0) { sum += hypot(r, i) / p; cnt++ }
                    }
                    at += piece
                    if (cnt >= 400) break
                }
                if (cnt >= 6) {
                    val v = sum / cnt
                    if (v > bestV) { if (best != sf) second = bestV; bestV = v; best = sf } else if (sf != best) second = max(second, v)
                }
            }
        }
        trace?.invoke("chirp sf=$best v=%.2f next=%.2f".format(bestV, second))
        return if (bestV > 0.3 && bestV > 1.8 * second) best to bw else null
    }

    private val LORA_BW = doubleArrayOf(31_250.0, 41_670.0, 62_500.0, 125_000.0, 250_000.0, 500_000.0, 812_500.0)
    private const val MOST_SAMPLES = 2_400_000.0
    /** How far over the noise a weak signal stands at the least, as wide as it is: as much power as the noise's own. */
    private const val LEAST_DB = 3.0
    /** Between the two tones of a pager, 4.5 kHz off on each side. */
    private const val TONES_APART_HZ = 8_000.0
    private const val KNOWN_RATIO = 40.0
    private const val ANY_RATIO = 80.0
}
