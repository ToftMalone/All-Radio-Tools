package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A LoRa frame whose header checksum passed; [crcOk] says whether the payload survived too. */
class LoraFrame(
    val payload: ByteArray,
    val crcOk: Boolean,
    val hasCrc: Boolean,
    val cr: Int,
    /** LoRa-style SNR: signal over the noise in the channel, median over the frame's symbols. */
    val snrDb: Double,
    /** Frequency offset of the transmitter from the tuned frequency. */
    val cfoHz: Double,
    /** Network id read from the two sync symbols (0x2B for Meshtastic, 0x34 for LoRaWAN, 0x12 for private LoRa). */
    val syncWord: Int,
)

/**
 * Software LoRa receiver for complex baseband at [OS] samples per chip, following the frame synchronisation of
 * gr-lora_sdr (Tapparel et al., EPFL), which interoperates with Semtech chips:
 *
 * 1. Preamble: windows one symbol apart whose dechirped spectrum peaks on the same bin. The upchirps repeat, so this
 *    holds whatever the window's alignment; the bin is the timing offset plus the frequency offset. A carrier half way
 *    between two bins is looked for as well: its peak would be split between them.
 * 2. Fractional frequency offset from the phase turn of that peak from one window to the next, and fractional timing
 *    from the sub-sample start that concentrates the most energy.
 * 3. The windows are shifted so the preamble reads bin 0. A downchirp then reads twice the integer frequency offset,
 *    which separates it from the timing offset and places the true symbol boundary. Each bin is read where the clock
 *    error that goes with its own offset (carrier and chip clock come from the same crystal) puts the downchirp.
 * 4. Header and payload symbols are read with the full frequency offset and the timing drift removed, through a low-pass
 *    of half the bandwidth centred on the sender, then decoded by [LoraPhy].
 *
 * The sync word is reported, not required: the header checksum and the CRC decide whether a frame is good.
 */
class LoraReceiver(
    private val sf: Int,
    bandwidthHz: Double,
    private val centerHz: Double,
    private val ldro: Boolean = LoraPhy.lowDataRate(sf, bandwidthHz),
    private val onFrame: (LoraFrame) -> Unit,
) {
    private val n = 1 shl sf
    private val bw = bandwidthHz
    private val symLen = OS * n
    private val fft = Fft(n)

    // The base upchirp e^{j(πm²/N − πm)}, one sample per chip.
    private val upRe = FloatArray(n)
    private val upIm = FloatArray(n)

    init {
        for (m in 0 until n) {
            val ph = (PI * m.toDouble() * m / n - PI * m) % (2 * PI)
            upRe[m] = cos(ph).toFloat(); upIm[m] = sin(ph).toFloat()
        }
    }

    // 8-tap windowed-sinc fractional delay filters, INTERP phases between two samples.
    private val taps = Array(INTERP + 1) { p ->
        val mu = p.toDouble() / INTERP
        val t = DoubleArray(8) { k ->
            val x = (k - 3) - mu
            val sinc = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
            sinc * (0.42 + 0.5 * cos(PI * x / 4.5) + 0.08 * cos(2 * PI * x / 4.5))
        }
        val s = t.sum()
        FloatArray(8) { (t[it] / s).toFloat() }
    }

    // The same with the low-pass of half the bandwidth in one (Kaiser windowed), for a signal brought to the centre.
    private val sharpTaps = Array(INTERP + 1) { p ->
        val mu = p.toDouble() / INTERP
        val t = DoubleArray(SHARP) { k ->
            val x = (k - (SHARP / 2 - 1)) - mu
            val sinc = if (abs(x) < 1e-12) 1.0 else sin(PI * x / OS) / (PI * x / OS)
            val u = x / (SHARP / 2 + 0.5)
            sinc * bessel(3.4 * sqrt(maxOf(0.0, 1 - u * u)))
        }
        val s = t.sum()
        FloatArray(SHARP) { (t[it] / s).toFloat() }
    }
    private val sRe = FloatArray(OS * n + SHARP)
    private val sIm = FloatArray(OS * n + SHARP)

    // Ring buffer of the most recent samples, addressed by absolute sample index.
    // 32 symbols: the preamble windows looked back on and the header retried a slot early, with room to spare.
    // Many receivers run at once (every spreading factor of every channel), so no more.
    private val cap = maxOf(1 shl 14, symLen * 32)
    private val mask = cap - 1
    private val bufRe = FloatArray(cap)
    private val bufIm = FloatArray(cap)
    private var total = 0L

    private val wRe = FloatArray(n)
    private val wIm = FloatArray(n)

    // Result of the last [dechirp].
    private var pkBin = 0
    private var pkPow = 0.0
    private var pkMean = 1.0
    private var pkRe = 0.0
    private var pkIm = 0.0

    /** Counters for the reception diagnosis; written by the DSP thread, read by the UI. */
    @Volatile var preambles = 0; private set
    @Volatile var sfdLost = 0; private set
    @Volatile var headerErrors = 0; private set
    @Volatile var framesOk = 0; private set
    @Volatile var framesBad = 0; private set
    @Volatile var lastSyncWord = -1; private set

    private enum class Stage { Detect, Seek, Payload }

    private var stage = Stage.Detect

    // Detection.
    private var next = 0L
    private class Win(val pos: Long, val bins: IntArray, val pows: DoubleArray)
    private val run = ArrayList<Win>()
    // The last ACC_WINDOWS windows' power spectra, per way of reading them (see [WAYS]), and their running sum.
    private val accRing = Array(WAYS) { Array(ACC_WINDOWS) { FloatArray(n) } }
    private val accSum = Array(WAYS) { DoubleArray(n) }
    private val accWins = arrayOfNulls<Win>(ACC_WINDOWS)
    private var accHead = 0
    private var accCount = 0
    private val accThreshold = accumulatedThreshold(n)
    private val accCap = ACC_CAP * accThreshold
    // A preamble found on the sum, while its windows are still followed.
    private var accBestWins: List<Win>? = null
    private var accBest = 0.0
    private var accBestBin = 0
    private var accWay = 0
    private var accRef = 0
    private var accExtra = 0

    // Synchronisation.
    private var frac = 0.0          // fractional frequency offset, bins
    private var grid = 0.0          // slot 0 of the preamble-aligned grid
    private var slot = 0
    private var firstDown = -1
    private var firstDownBin = 0
    private var firstDownRatio = 0.0
    private var firstDownPow = 0.0
    private var firstDownUp = 0.0
    private val earlyRe = FloatArray(n)
    private val earlyIm = FloatArray(n)
    private val lateRe = FloatArray(n)
    private val lateIm = FloatArray(n)
    // The previous slot's downchirp spectrum (power per bin), to add to the next one.
    private val prevDown = FloatArray(n)
    private var prevDownValid = false
    /** Combined peak of two noise spectra (one bin of drift allowed) over their mean, reached once in 10³ slots. */
    private val sfdPairRatio = sfdPairThreshold(n)
    /** The same once in 10⁵ slots: under it, a frame without a payload CRC is not believed. */
    private val sfdSureRatio = sfdPairThreshold(n, 1e-5)
    private var sfdSure = false
    private var pairRatio = 0.0

    // Frame.
    private var cfo = 0.0           // total frequency offset, bins
    private var rho = 1.0           // receiver samples per transmitted sample
    private var start = 0.0         // first header symbol
    private var syncWord = -1
    private var header: LoraPhy.Header? = null
    // The header block's nibbles after the header's 5, as accepted (by hard or soft decisions).
    private var headerRest: List<Int> = emptyList()
    private var needed = 8
    private val symbols = ArrayList<Int>()
    private val snrs = ArrayList<Double>()
    // Per symbol: the runner-up bin and how much stronger the peak was (ln of the power ratio), to mend a bad CRC.
    private val alts = ArrayList<Int>()
    private val margins = ArrayList<Float>()
    private var altBin = 0
    private var altMargin = 0f

    /** Frames whose payload CRC passed only once mended. */
    @Volatile var framesMended = 0; private set
    /** Frames whose payload CRC passed only with soft decisions. */
    @Volatile var framesSoft = 0; private set

    // Soft decisions, one entry per symbol of the frame (see [LoraPhy.softSymbol]).
    private val softs = ArrayList<FloatArray>()
    private var lastSoft = FloatArray(0)
    private val power = FloatArray(n)
    private val labelsFull = LoraPhy.labels(sf, reduced = false)
    private val labelsReduced = LoraPhy.labels(sf, reduced = true)

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        // In pieces well under the ring, so nothing waiting is overwritten before it is read.
        var off = 0
        while (off < count) {
            val m = minOf(cap / 8, count - off)
            for (i in 0 until m) {
                val k = (total + i).toInt() and mask
                bufRe[k] = re[off + i]; bufIm[k] = im[off + i]
            }
            total += m
            off += m
            while (step()) { }
        }
    }

    private fun step(): Boolean = when (stage) {
        Stage.Detect -> detect()
        Stage.Seek -> seek()
        Stage.Payload -> payload()
    }

    private fun available(at: Double): Boolean = total >= floor(at).toLong() + symLen + MARGIN

    private fun tooOld(at: Double): Boolean = floor(at).toLong() - MARGIN < total - cap

    /**
     * Dechirps the symbol starting at sample [at] (fractional positions are interpolated) after removing [shift] bins
     * of frequency offset, and leaves the strongest bin in [pkBin]/[pkPow]/[pkRe]/[pkIm]. [down] matches downchirps.
     */
    private fun dechirp(at: Double, shift: Double, down: Boolean) {
        var base = floor(at).toLong()
        var ph = ((at - base) * INTERP).roundToInt()
        if (ph == INTERP) { ph = 0; base++ }
        val t = taps[ph]
        val step = -2 * PI * shift / n
        val cr = cos(step)
        val ci = sin(step)
        var rr = 1.0
        var ri = 0.0
        for (m in 0 until n) {
            val at0 = base + OS.toLong() * m
            var xr: Float
            var xi: Float
            if (ph == 0) {
                val k = at0.toInt() and mask
                xr = bufRe[k]; xi = bufIm[k]
            } else {
                xr = 0f; xi = 0f
                for (j in 0 until 8) {
                    val k = (at0 + j - 3).toInt() and mask
                    xr += t[j] * bufRe[k]
                    xi += t[j] * bufIm[k]
                }
            }
            if (shift != 0.0) {
                val a = (xr * rr - xi * ri).toFloat()
                xi = (xr * ri + xi * rr).toFloat()
                xr = a
                val nr = rr * cr - ri * ci
                ri = rr * ci + ri * cr
                rr = nr
            }
            val ur = upRe[m]
            val ui = if (down) upIm[m] else -upIm[m]
            wRe[m] = xr * ur - xi * ui
            wIm[m] = xr * ui + xi * ur
        }
        fft.forward(wRe, wIm)
        peak()
    }

    /**
     * [dechirp] for a signal whose whole offset is known, [shift]: centred first, then read from every sample through a
     * low-pass of half the bandwidth. The channel's own filter leaves room for 20 ppm of offset either side; what
     * comes through there folds onto the signal when only one sample a chip is taken.
     */
    private fun dechirpCentred(at: Double, shift: Double) {
        var base = floor(at).toLong()
        var ph = ((at - base) * INTERP).roundToInt()
        if (ph == INTERP) { ph = 0; base++ }
        val before = SHARP / 2 - 1
        val step = -2 * PI * shift / symLen
        val cr = cos(step)
        val ci = sin(step)
        // The turn counts from the first chip, as in [dechirp].
        val first = step * (-before - ph.toDouble() / INTERP)
        var rr = cos(first)
        var ri = sin(first)
        for (i in sRe.indices) {
            val k = (base + i - before).toInt() and mask
            sRe[i] = (bufRe[k] * rr - bufIm[k] * ri).toFloat()
            sIm[i] = (bufRe[k] * ri + bufIm[k] * rr).toFloat()
            val nr = rr * cr - ri * ci
            ri = rr * ci + ri * cr
            rr = nr
        }
        val t = sharpTaps[ph]
        for (m in 0 until n) {
            var xr = 0f
            var xi = 0f
            for (j in 0 until SHARP) { xr += t[j] * sRe[OS * m + j]; xi += t[j] * sIm[OS * m + j] }
            wRe[m] = xr * upRe[m] + xi * upIm[m]
            wIm[m] = xi * upRe[m] - xr * upIm[m]
        }
        fft.forward(wRe, wIm)
        peak()
    }

    /** The strongest bin of the spectrum in [wRe]/[wIm], left in [pkBin]/[pkPow]/[pkMean]/[pkRe]/[pkIm]. */
    private fun peak() {
        var best = 0
        var bestP = -1.0
        var sum = 0.0
        for (k in 0 until n) {
            val p = wRe[k].toDouble() * wRe[k] + wIm[k].toDouble() * wIm[k]
            sum += p
            if (p > bestP) { bestP = p; best = k }
        }
        pkBin = best
        pkPow = bestP
        pkMean = ((sum - bestP) / (n - 1)).coerceAtLeast(1e-20)
        pkRe = wRe[best].toDouble()
        pkIm = wIm[best].toDouble()
    }

    private fun ratio() = pkPow / pkMean

    private fun signed(bin: Int): Int = if (bin > n / 2) bin - n else bin

    private fun circ(a: Int, b: Int): Int = abs(signed(Math.floorMod(a - b, n)))

    // ---- 1. preamble ------------------------------------------------------------------------------------

    private fun detect(): Boolean {
        if (next < total - cap + 4L * symLen) { next = total - symLen; run.clear(); accCount = 0; accBestWins = null }
        if (!available(next.toDouble() + OS)) return false
        val bins = IntArray(WAYS)
        val pows = DoubleArray(WAYS)
        var bestP = -1.0
        var bestBin = 0
        var bestRatio = 0.0
        val slot = accHead
        for (w in 0 until WAYS) {
            if (w and 1 == 0) dechirp((next + w / 2).toDouble(), 0.0, down = false) else between()
            bins[w] = pkBin; pows[w] = pkPow
            if (pkPow > bestP) { bestP = pkPow; bestBin = pkBin; bestRatio = ratio() }
            accumulate(w, slot)
        }
        val w = Win(next, bins, pows)
        accWins[slot] = w
        accHead = (slot + 1) % ACC_WINDOWS
        if (accCount < ACC_WINDOWS) accCount++
        next += symLen
        if (bestRatio >= DETECT_RATIO) {
            if (run.isNotEmpty() && circ(bestBin, run.last().bins[run.last().pows.indices.maxBy { run.last().pows[it] }]) > BIN_TOLERANCE) run.clear()
            run += w
            if (run.size >= PREAMBLE_MIN) { lock(run.takeLast(PREAMBLE_MIN), -1, -1); return true }
        } else run.clear()
        if (accCount == ACC_WINDOWS) accumulated()
        return true
    }

    /**
     * Turns the spectrum just dechirped into the one half a bin higher: a tone half way between two bins is in both,
     * turned half round, so their difference holds nearly all of it (0.9 dB less than a spectrum made there, for no FFT).
     * At 20 ppm a preamble between two bins needed 2.5 dB more to be seen than one on a bin.
     */
    private fun between() {
        val r0 = wRe[0]
        val i0 = wIm[0]
        for (k in 0 until n) {
            wRe[k] = (wRe[k] - if (k + 1 < n) wRe[k + 1] else r0) * HALF
            wIm[k] = (wIm[k] - if (k + 1 < n) wIm[k + 1] else i0) * HALF
        }
        peak()
    }

    /**
     * Adds the spectrum just dechirped (way [p]) to the running sum of the last [ACC_WINDOWS] windows, each
     * over its own mean and capped at [accCap]: no single window, a strong data symbol say, can carry the sum alone.
     */
    private fun accumulate(p: Int, slot: Int) {
        val ring = accRing[p][slot]
        val sum = accSum[p]
        val full = accCount == ACC_WINDOWS
        if (accCount == 0) java.util.Arrays.fill(sum, 0.0)
        val g = (1 / pkMean).toFloat()
        val cap = accCap.toFloat()
        for (k in 0 until n) {
            val pw = (wRe[k] * wRe[k] + wIm[k] * wIm[k]) * g
            sum[k] += if (full) (minOf(pw, cap) - minOf(ring[k], cap)).toDouble() else minOf(pw, cap).toDouble()
            ring[k] = pw
        }
    }

    /**
     * A preamble too faint for each window to peak on its own: the last [ACC_WINDOWS] windows' spectra added up (the
     * preamble's upchirps all land on the same bin) peak far enough out that noise does so once in 10⁶ windows.
     */
    private fun accumulated() {
        var bestRatio = 0.0
        var bestBin = 0
        var bestWay = 0
        for (p in 0 until WAYS) {
            val sum = accSum[p]
            var pk = 0
            var tot = 0.0
            for (k in 0 until n) { tot += sum[k]; if (sum[k] > sum[pk]) pk = k }
            val r = sum[pk] / ((tot - sum[pk]) / (n - 1)).coerceAtLeast(1e-30)
            if (r > bestRatio && agreed(p, pk)) { bestRatio = r; bestBin = pk; bestWay = p }
        }
        // Found, the windows are followed while the sum still grows on the same bin (fewer of them reach before the
        // preamble), so the estimates of the lock come from windows wholly inside it.
        val pending = accBestWins != null
        if (pending && bestRatio > accBest && circ(bestBin, accBestBin) <= 1 && accExtra < ACC_WINDOWS) {
            accBest = bestRatio; accBestBin = bestBin; clearest(bestWay, bestBin); accExtra++
            accBestWins = List(ACC_WINDOWS) { accWins[(accHead + it) % ACC_WINDOWS]!! }
            return
        }
        if (pending) {
            lock(accBestWins!!, accWay, accRef)
            return
        }
        if (bestRatio <= accThreshold) return
        accBest = bestRatio; accBestBin = bestBin; clearest(bestWay, bestBin); accExtra = 0
        accBestWins = List(ACC_WINDOWS) { accWins[(accHead + it) % ACC_WINDOWS]!! }
    }

    /**
     * The way and bin to lock on, near those of the sum's peak: with the windows' powers as they are. A strong preamble
     * reaches the cap on several bins and in several ways, and the noise would choose among them.
     */
    private fun clearest(way: Int, bin: Int) {
        accWay = way; accRef = bin
        var best = -1f
        for (p in 0 until WAYS) for (d in -3..3) {
            val k = (bin + d) and (n - 1)
            var s = 0f
            for (w in accRing[p]) s += w[k]
            if (s > best) { best = s; accWay = p; accRef = k }
        }
    }

    /**
     * Whether the windows summed in way [p] agree on bin [k]: none of them peaks clearly on its own elsewhere.
     * A faint preamble's windows peak hardly above the noise, or on its bin; a stretch of strong data symbols, each
     * window on its own bin, could otherwise carry the sum over its threshold with a single window.
     */
    private fun agreed(p: Int, k: Int): Boolean {
        for (w in accRing[p]) {
            var pk = 0
            var tot = 0.0
            for (b in 0 until n) { tot += w[b]; if (w[b] > w[pk]) pk = b }
            val r = w[pk] / ((tot - w[pk]) / (n - 1)).coerceAtLeast(1e-30)
            if (r > ACC_LONE * accThreshold && circ(pk, k) > 1) return false
        }
        return true
    }

    /** The way the preamble was read and its bin there, when already known, else -1: they are read from [wins]. */
    private fun lock(wins: List<Win>, knownWay: Int, knownRef: Int) {
        preambles++
        run.clear()
        accCount = 0
        accBestWins = null
        // The way with the most preamble energy, then the fractional frequency offset: the peak turns by 2π·frac from one
        // symbol to the next (also when half a bin is taken out to read it: that starts over with each window).
        val way = if (knownWay >= 0) knownWay else (0 until WAYS).maxBy { p -> wins.sumOf { it.pows[p] } }
        val phase = way / 2
        val ref = if (knownRef >= 0) knownRef else wins.map { it.bins[way] }.groupingBy { it }.eachCount().maxBy { it.value }.key
        var accRe = 0.0
        var accIm = 0.0
        var prevRe = 0.0
        var prevIm = 0.0
        wins.forEachIndexed { i, w ->
            dechirpAt(w.pos + phase.toDouble(), ref, if (way and 1 == 1) 0.5 else 0.0)
            if (i > 0) {
                accRe += pkRe * prevRe + pkIm * prevIm
                accIm += pkIm * prevRe - pkRe * prevIm
            }
            prevRe = pkRe; prevIm = pkIm
        }
        frac = atan2(accIm, accRe) / (2 * PI)
        // Fine timing: the sub-sample start where the last windows concentrate the most energy on the preamble's bin
        // (with the fractional offset removed it is ref or a neighbour; a faint window's strongest bin may be noise).
        var bestOff = 0.0
        var bestE = -1.0
        var off = -0.5
        while (off <= 0.5 + 1e-9) {
            var e = 0.0
            for (w in wins.takeLast(3)) { dechirp(w.pos + phase + off, frac, down = false); e += powerNear(ref) }
            if (e > bestE) { bestE = e; bestOff = off }
            off += 0.125
        }
        val last = wins.last().pos + phase + bestOff
        dechirp(last, frac, down = false)
        powerNear(ref)
        grid = last - signed(nearBin) * OS
        slot = 1
        firstDown = -1
        prevDownValid = false
        stage = Stage.Seek
    }

    private var nearBin = 0

    /** The strongest of [bin] and its two neighbours in the spectrum just dechirped: its power, its bin in [nearBin]. */
    private fun powerNear(bin: Int): Double {
        var best = -1.0
        for (d in -1..1) {
            val k = (bin + d) and (n - 1)
            val p = wRe[k].toDouble() * wRe[k] + wIm[k].toDouble() * wIm[k]
            if (p > best) { best = p; nearBin = k }
        }
        return best
    }

    /** Dechirps at [at], [shift] bins removed, and reads the complex value of bin [bin] instead of the strongest one. */
    private fun dechirpAt(at: Double, bin: Int, shift: Double) {
        dechirp(at, shift, down = false)
        pkRe = wRe[bin].toDouble(); pkIm = wIm[bin].toDouble()
    }

    // ---- 2. start of frame ------------------------------------------------------------------------------

    private fun seek(): Boolean {
        val at = grid + slot.toDouble() * symLen
        if (!available(at)) return false
        if (tooOld(at)) { restart(total - symLen); return true }
        dechirp(at, frac, down = false)
        val up = pkPow
        downchirp()
        // A weak signal's downchirp may miss the detection threshold on its own, and one of the two slots may straddle
        // the sync word. Two ways to find the pair:
        // - each slot peaks on its own, on the same bin (twice the frequency offset), which noise does not; together
        //   they are clearly stronger dechirped down than up and stand as far out as one detection;
        // - or, when neither peak clears the noise alone, the two spectra added (the earlier one allowed a bin of
        //   drift) peak far enough out that noise does so about once in 10³ slots ([sfdPairRatio]).
        val r = ratio()
        val pairBin = if (prevDownValid) pairPeak() else -1
        if (firstDown >= 0 && slot == firstDown + 1 && r > SFD_SLOT_RATIO && circ(pkBin, firstDownBin) <= 1 &&
            pkPow + firstDownPow > SFD_DOWN_OVER_UP * (up + firstDownUp) && r + firstDownRatio > 2 * DETECT_RATIO
        ) {
            firstDown = slot - 1
            sfdSure = true
            synchronise(pkBin)
            return true
        }
        if (pairBin >= 0) {
            firstDown = slot - 1
            sfdSure = pairRatio > sfdSureRatio
            synchronise(pairBin)
            return true
        }
        firstDown = if (r > SFD_SLOT_RATIO) slot else -1
        firstDownBin = pkBin
        firstDownRatio = r
        firstDownPow = pkPow
        firstDownUp = up
        for (k in 0 until n) prevDown[k] = wRe[k] * wRe[k] + wIm[k] * wIm[k]
        prevDownValid = true
        if (++slot > SEEK_SLOTS) { sfdLost++; restart(at.toLong()) }
        return true
    }

    /**
     * The downchirp spectrum of [slot], each bin read where its own offset (half the bin) puts the slot: the sender's
     * clock runs as far off as its carrier, by up to a chip by now. Three places, for a clock [DRIFT] slow, exact and as
     * much fast, serve all the bins.
     */
    private fun downchirp() {
        val length = slot.toDouble() * symLen
        dechirp(grid + length * (1 + DRIFT), frac, down = true)
        System.arraycopy(wRe, 0, lateRe, 0, n); System.arraycopy(wIm, 0, lateIm, 0, n)
        dechirp(grid + length * (1 - DRIFT), frac, down = true)
        System.arraycopy(wRe, 0, earlyRe, 0, n); System.arraycopy(wIm, 0, earlyIm, 0, n)
        dechirp(grid + length, frac, down = true)
        // Half way between two places, in bins of twice the offset.
        val edge = DRIFT * centerHz / (bw / n)
        for (k in 0 until n) {
            val b = signed(k)
            if (b > edge) { wRe[k] = earlyRe[k]; wIm[k] = earlyIm[k] } else if (b < -edge) { wRe[k] = lateRe[k]; wIm[k] = lateIm[k] }
        }
        peak()
    }

    /**
     * The current downchirp spectrum (in [wRe]/[wIm]) added to the previous slot's: the bin where the sum peaks when it
     * stands [sfdPairRatio] above the sum's mean, else -1.
     */
    private fun pairPeak(): Int {
        var best = -1
        var bestS = -1.0
        var bestPrev = 0.0
        var sum = 0.0
        for (k in 0 until n) {
            val prev = maxOf(prevDown[k], prevDown[(k + 1) and (n - 1)], prevDown[(k - 1) and (n - 1)]).toDouble()
            val sk = wRe[k].toDouble() * wRe[k] + wIm[k].toDouble() * wIm[k] + prev
            sum += sk
            if (sk > bestS) { bestS = sk; best = k; bestPrev = prev }
        }
        val mean = ((sum - bestS) / (n - 1)).coerceAtLeast(1e-20)
        pairRatio = bestS / mean
        // Both slots must hold a good part of a downchirp: a strong first downchirp alone, after the sync word, would
        // otherwise pass a slot early.
        return if (pairRatio > sfdPairRatio && bestPrev > SFD_PAIR_BALANCE * (bestS - bestPrev)) best else -1
    }

    private fun restart(from: Long) {
        stage = Stage.Detect
        next = from
        run.clear()
        accCount = 0
        accBestWins = null
    }

    /** [downBin] is the second downchirp read on the preamble-aligned grid: twice the integer frequency offset. */
    private fun synchronise(downBin: Int) {
        // The chip clock has drifted since the preamble windows, by up to a chip at 20 ppm: read the downchirp again
        // where the first estimate of the offset puts it.
        var cInt = (signed(downBin) / 2.0).roundToInt()
        rho = 1 - ((cInt + frac) * bw / n) / centerHz
        dechirp(grid + (firstDown + 1).toDouble() * symLen * rho, frac, down = true)
        // Near the bin already found: a faint downchirp read again may otherwise peak on noise elsewhere.
        var b = downBin
        var bp = -1.0
        for (d in -2..2) {
            val k = (downBin + d) and (n - 1)
            val p = wRe[k].toDouble() * wRe[k] + wIm[k].toDouble() * wIm[k]
            if (p > bp) { bp = p; b = k }
        }
        cInt = (signed(b) / 2.0).roundToInt()
        cfo = cInt + frac
        rho = 1 - (cfo * bw / n) / centerHz
        val d1 = grid + firstDown.toDouble() * symLen * rho + cInt * OS
        readSyncWord(d1)
        start = d1 + 2.25 * symLen * rho
        header = null
        needed = 8
        symbols.clear(); snrs.clear()
        stage = Stage.Payload
    }

    /** The two sync symbols just before the first downchirp at [d1] carry the network id, 8 bins per nibble. */
    private fun readSyncWord(d1: Double) {
        dechirpCentred(d1 - 2 * symLen * rho, cfo)
        val s1 = syncNibble()
        dechirpCentred(d1 - symLen * rho, cfo)
        val s2 = syncNibble()
        syncWord = (s1 shl 4) or s2
        lastSyncWord = syncWord
    }

    /**
     * The nibble a sync symbol carries, from the spectrum just dechirped: it sits on bin 8·nibble, so only those 16
     * places (a bin either side for residual timing) compete, not every bin; noise elsewhere cannot win.
     */
    private fun syncNibble(): Int {
        var best = 0
        var bestP = -1.0
        for (v in 0 until 16) {
            for (d in -1..1) {
                val k = (8 * v + d) and (n - 1)
                val p = wRe[k].toDouble() * wRe[k] + wIm[k].toDouble() * wIm[k]
                if (p > bestP) { bestP = p; best = v }
            }
        }
        return best
    }

    // ---- 3. header and payload --------------------------------------------------------------------------

    private fun symbolAt(i: Int): Double = start + i.toDouble() * symLen * rho

    /** Reads the symbol at [at]; its soft information (labels [reduced] or not) is left in [lastSoft]. */
    private fun readSymbol(at: Double, reduced: Boolean): Int {
        dechirpCentred(at, cfo)
        snrs += 10 * log10(ratio() / n)
        // The runner-up, away from the peak's own skirt (its neighbours only leak from it).
        var b2 = -1
        var p2 = -1.0
        for (k in 0 until n) {
            val p = wRe[k].toDouble() * wRe[k] + wIm[k].toDouble() * wIm[k]
            power[k] = p.toFloat()
            if (circ(k, pkBin) <= 1) continue
            if (p > p2) { p2 = p; b2 = k }
        }
        altBin = b2
        altMargin = kotlin.math.ln(pkPow / maxOf(p2, 1e-20)).toFloat()
        lastSoft = if (reduced) LoraPhy.softSymbol(power, labelsReduced, sf - 2, pkMean) else LoraPhy.softSymbol(power, labelsFull, sf, pkMean)
        return pkBin
    }

    private fun payload(): Boolean {
        if (header == null) {
            // The header must decode at the expected place; a slot early or late is tried before giving up.
            val last = symbolAt(8) + symLen
            if (!available(last)) return false
            if (tooOld(symbolAt(0) - symLen)) { restart(total - symLen); return true }
            // Shift 0 first: the slots a step off are read only when its hard decisions fail.
            val tries = intArrayOf(0, 1, -1)
            class Read(val bins: List<Int>, val soft: List<FloatArray>, val snrs: List<Double>)
            val read = arrayOfNulls<Read>(tries.size)
            fun readAt(t: Int): Read = read[t] ?: run {
                snrs.clear()
                val soft = ArrayList<FloatArray>(8)
                val bins = List(8) { readSymbol(symbolAt(it) + tries[t].toDouble() * symLen * rho, reduced = true).also { soft += lastSoft } }
                Read(bins, soft, ArrayList(snrs)).also { read[t] = it }
            }
            // Hard decisions first at each place, then soft ones (the header checksum decides either way). A header found
            // only by soft decisions, or after downchirps that noise may have made, must announce a payload CRC: a frame
            // without one would have nothing else to check it. One without, found by hard decisions, must be what the soft
            // ones read too: one misread header in 32 passes its checksum.
            for (pass in 0 until 2) for (t in tries.indices) {
                if (header != null) break
                val r = readAt(t)
                val found = (if (pass == 0) LoraPhy.readHeader(r.bins, sf) else if (softDecisions) LoraPhy.readHeaderSoft(r.soft, sf) else null)
                    ?.takeIf { it.first.hasCrc || (pass == 0 && sfdSure && (!softDecisions || LoraPhy.readHeaderSoft(r.soft, sf)?.first == it.first)) } ?: continue
                val h = found.first
                val shift = tries[t]
                start += shift.toDouble() * symLen * rho
                // The frame starts a slot off from where the downchirps put it: so do the sync symbols.
                if (shift != 0) readSyncWord(start - 2.25 * symLen * rho)
                header = h
                headerRest = found.second
                softs.clear(); softs.addAll(r.soft)
                symbols.clear(); symbols.addAll(r.bins)
                // The SNR from the accepted place only.
                snrs.clear(); snrs.addAll(r.snrs)
                // The header passed its own checksum: it is never mended.
                alts.clear(); margins.clear()
                repeat(r.bins.size) { k -> alts += r.bins[k]; margins += Float.MAX_VALUE }
                needed = 8 + LoraPhy.payloadSymbols(sf, h.payloadLen, h.cr, h.hasCrc, ldro)
            }
            if (header == null) {
                headerErrors++
                restart(symbolAt(2).toLong())
            }
            return true
        }
        if (symbols.size >= needed) {
            finish()
            restart(symbolAt(needed).toLong())
            return true
        }
        val at = symbolAt(symbols.size)
        if (!available(at)) return false
        if (tooOld(at)) { restart(total - symLen); return true }
        symbols += readSymbol(at, reduced = ldro)
        softs += lastSoft
        alts += altBin
        margins += altMargin
        return true
    }

    private fun finish() {
        val h = header ?: return
        // Hard decisions as a chip makes them; then soft ones, every codeword chosen by maximum likelihood from the bit
        // reliabilities; then the hard decisions mended. The payload CRC-16 decides each time.
        val hard = LoraPhy.decode(symbols, sf, ldro, h, headerRest)
        val soft = if (softDecisions && (hard == null || (!hard.crcOk && h.hasCrc))) LoraPhy.decodeSoft(h, softs, sf, ldro) else null
        var d = when {
            soft != null && soft.crcOk -> soft.also { framesSoft++ }
            else -> hard ?: soft ?: return
        }
        if (!d.crcOk && d.header.hasCrc && symbols.size > 8) mend()?.let { d = it; framesMended++ }
        if (d.crcOk) { framesOk++; SdrHealth.good() } else { framesBad++; SdrHealth.bad() }
        val snr = snrs.sorted()[snrs.size / 2]
        onFrame(LoraFrame(d.payload, d.crcOk, d.header.hasCrc, d.header.cr, snr, cfo * bw / n, syncWord))
    }

    /**
     * A payload CRC that fails: the least clear symbols (peak hardly above the runner-up) are tried with their
     * runner-up bin, one then two at a time (see [SoftMend]); the payload CRC-16 decides. The preamble, sync word and
     * header checksum already showed the frame is real.
     */
    private fun mend(): LoraPhy.Decoded? {
        val h = header ?: return null
        val count = symbols.size
        val choice = ByteArray(count)
        val margin = FloatArray(count) { margins.getOrElse(it) { Float.MAX_VALUE } }
        val trial = ArrayList<Int>(symbols)
        var got: LoraPhy.Decoded? = null
        SoftMend.mend(choice, margin, 8, count, SoftMend.Gate.Synced) {
            for (i in 8 until count) trial[i] = if (choice[i].toInt() == 0) symbols[i] else alts[i]
            // The header as accepted: one found only by soft decisions would not read again from the hard bins.
            got = LoraPhy.decode(trial, sf, ldro, h, headerRest)?.takeIf { it.crcOk }
            got != null
        }
        return got
    }

    companion object {
        /** Off only to measure what soft decisions win, in tests. */
        @Volatile internal var softDecisions = true

        /**
         * Threshold on (P₁[k] + max(P₀[k−1..k+1])) over its mean, for two spectra of [n] bins of pure noise (each bin's
         * power exponential), so that the largest of the n sums passes [rate] of the time: its tail is solved numerically.
         */
        internal fun sfdPairThreshold(n: Int, rate: Double = SFD_PAIR_FALSE): Double {
            // P(E + M > x) with E ~ Exp(1) and M the largest of 3 Exp(1); the sum's mean is 1 + 11/6.
            fun tail(x: Double): Double {
                val steps = 2000
                val dm = x / steps
                var acc = 0.0
                for (i in 0 until steps) {
                    val m = (i + 0.5) * dm
                    val e = kotlin.math.exp(-m)
                    acc += 3 * (1 - e) * (1 - e) * e * kotlin.math.exp(-(x - m)) * dm
                }
                val c = 1 - kotlin.math.exp(-x)
                return acc + 1 - c * c * c
            }
            var lo = 1.0
            var hi = 80.0
            repeat(50) { val mid = (lo + hi) / 2; if (n * tail(mid) > rate) lo = mid else hi = mid }
            return hi / (1 + 11.0 / 6)
        }
        /**
         * Threshold on the peak of [ACC_WINDOWS] noise spectra of [n] bins added up, over their mean, passed by the
         * [WAYS] together once in 10⁶ windows: each bin's sum is Gamma(ACC_WINDOWS), its tail solved numerically.
         */
        internal fun accumulatedThreshold(n: Int): Double {
            fun tail(x: Double): Double {
                var term = 1.0
                var acc = 1.0
                for (i in 1 until ACC_WINDOWS) { term *= x / i; acc += term }
                return kotlin.math.exp(-x) * acc
            }
            var lo = 1.0
            var hi = 200.0
            repeat(60) { val mid = (lo + hi) / 2; if (WAYS * n * tail(mid) > ACC_FALSE) lo = mid else hi = mid }
            return hi / ACC_WINDOWS
        }
        private const val ACC_WINDOWS = 4
        private const val ACC_FALSE = 1e-6
        /** A window peaking this far over the summed threshold stands on its own: it must agree with the sum's bin. */
        private const val ACC_LONE = 1.5
        /**
         * Cap of one window's bin (over its mean) in the sum, against the summed threshold: two windows holding the same
         * strong symbol (it straddles them) then stay below it with the other two windows' noise.
         */
        private const val ACC_CAP = 1.25
        /**
         * What passes is a few symbols of deafness now and then, and the header's checksum and the CRC still stand behind:
         * at 1e-4, one faint frame in eight was lost here.
         */
        private const val SFD_PAIR_FALSE = 1e-3
        private const val SFD_PAIR_BALANCE = 0.25

        /** Samples per chip expected on input. */
        const val OS = 2
        private const val INTERP = 64
        /** Ways to read a window in the preamble search: on each sample phase, the carrier on a bin, then half way to the next. */
        private const val WAYS = 2 * OS
        private const val HALF = 0.70710678f
        private const val SHARP = 32
        private const val MARGIN = SHARP / 2 + 2
        /** The clock error tried on either side of an exact clock: the three places serve senders up to 24 ppm off. */
        private const val DRIFT = 16e-6

        /** I₀, the modified Bessel function, of the Kaiser window. */
        private fun bessel(x: Double): Double {
            var term = 1.0
            var sum = 1.0
            var k = 1
            while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
            return sum
        }
        private const val PREAMBLE_MIN = 5
        /** Peak over the mean of the other bins; noise alone rarely reaches it on several windows on the same bin. */
        private const val DETECT_RATIO = 6.0
        private const val BIN_TOLERANCE = 2
        /** A slot that may be one of the two downchirps: this much stronger dechirped down than up, and this far out. */
        private const val SFD_DOWN_OVER_UP = 1.5
        private const val SFD_SLOT_RATIO = 3.5
        /** Preamble (up to 16 symbols after the first 5 seen), sync word and a margin. */
        private const val SEEK_SLOTS = 32
    }
}
