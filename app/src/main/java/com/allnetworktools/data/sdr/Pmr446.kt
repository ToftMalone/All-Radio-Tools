package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * PMR446, the licence-free walkie-talkies: 16 analogue FM channels 12.5 kHz apart from 446.00625 MHz, and in the upper
 * half the digital ones, DMR446 (on the same centres) and dPMR446 (6.25 kHz, from 446.103125 MHz). The whole band is
 * 200 kHz wide, so one tuning hears every channel at once.
 */
object Pmr446 {
    const val CENTRE_HZ = 446_100_000L
    fun analogueHz(ch: Int) = 446_006_250L + 12_500L * (ch - 1)
    fun dpmrHz(ch: Int) = 446_103_125L + 6_250L * (ch - 1)

    /** The 38 CTCSS tones of the usual walkie-talkie codes 1 to 38. */
    val ctcss = doubleArrayOf(
        67.0, 71.9, 74.4, 77.0, 79.7, 82.5, 85.4, 88.5, 91.5, 94.8, 97.4, 100.0, 103.5, 107.2, 110.9, 114.8, 118.8, 123.0, 127.3,
        131.8, 136.5, 141.3, 146.2, 151.4, 156.7, 162.2, 167.9, 173.8, 179.9, 186.2, 192.8, 203.5, 210.7, 218.1, 225.7, 233.6, 241.8, 250.3,
    )
}

/**
 * 4FSK from the FM discriminator (Hz) at [rate]: every sample, the last [syncs] lengths of symbols are correlated with
 * each sync pattern, mean and scale removed, so a frequency error and the deviation need no setting. At a peak the
 * levels are fitted on the sync, and the frame's symbols from [before] symbols ahead of it to [after] past it are read,
 * normalised to ±1/±3.
 */
class FourFskSync(
    private val rate: Double,
    symRate: Double,
    private val syncs: List<IntArray>,
    private val before: Int,
    private val after: IntArray,
    private val threshold: Float = 0.86f,
    /**
     * Length of the moving average over the discriminator, in symbols. Close to a whole symbol, it takes in most of
     * the symbol's energy against the noise: 0.9 decodes DMR about 4 dB weaker than half a symbol did (issue #26).
     */
    private val boxSymbols: Double = 0.9,
    private val onFrame: (FourFskSync.Frame) -> Unit,
) {
    /** A frame read: its sync (or the tag of a scheduled read), symbols normalised to ±1/±3, where symbol 0 lies, levels. */
    class Frame(val sync: Int, val symbols: FloatArray, val first: Double, val a: Double, val b: Double)

    private class Read(val tag: Int, var first: Double, val n: Int, var a: Double, var b: Double, val refine: IntArray?)
    private val reads = ArrayList<Read>()
    /** Called with each scheduled read once its samples are in. */
    var onRead: ((Frame) -> Unit)? = null

    /**
     * Reads [n] symbols from sample [first] with the levels [a], [b] once they have arrived. With [refine], the symbols
     * the read opens with are known: the timing is moved by up to a symbol and a half to fit them best, and the levels
     * fitted on them, so long calls do not drift off the symbol clock.
     */
    fun schedule(tag: Int, first: Double, n: Int, a: Double, b: Double, refine: IntArray? = null) { reads += Read(tag, first, n, a, b, refine) }

    fun cancelReads() = reads.clear()

    val samplesPerSymbol get() = sps

    private val sps = rate / symRate
    private val len = syncs.first().size.also { l -> require(syncs.all { it.size == l }) }
    private val xs = DoubleArray(len)
    private val ring = FloatArray(RING)
    private var n = 0L
    private val tm = syncs.map { t -> t.average() }
    private val tn = syncs.mapIndexed { i, t -> sqrt(t.sumOf { (it - tm[i]) * (it - tm[i]) }) }
    private var peakOn = false
    private var peakRho = 0f
    private var peakAt = 0L
    private var peakSync = 0
    private val pending = ArrayDeque<Triple<Int, Long, Pair<Double, Double>>>()
    private val box = FloatArray(maxOf(1, (sps * boxSymbols).roundToInt()))
    private var boxPos = 0
    private var boxSum = 0f

    fun push(hz: Float) {
        boxSum += hz - box[boxPos]; box[boxPos] = hz; boxPos = (boxPos + 1) % box.size
        ring[(n and MASK).toInt()] = boxSum / box.size
        n++
        if (n < 2048) return
        // The samples one symbol apart that end here, gathered once: every pattern has the same length.
        for (k in 0 until len) xs[k] = at(n - 1 - (len - 1 - k) * sps).toDouble()
        var sx = 0.0
        var sxx = 0.0
        for (k in 0 until len) { sx += xs[k]; sxx += xs[k] * xs[k] }
        val den = sxx - sx * sx / len
        var best = 0f
        var bs = 0
        if (den > 0) for (s in syncs.indices) {
            val tt = syncs[s]
            var sxt = 0.0
            for (k in 0 until len) sxt += xs[k] * tt[k]
            val rho = ((sxt - sx * tm[s]) / (sqrt(den) * tn[s])).toFloat()
            if (rho > best) { best = rho; bs = s }
        }
        if (best >= threshold && (!peakOn || best > peakRho)) { peakRho = best; peakAt = n - 1; peakSync = bs; peakOn = true }
        if (peakOn && n - 1 > peakAt + sps / 2) {
            peakOn = false
            // Levels: least squares of the samples on the sync's symbol values.
            val t = syncs[peakSync]
            val l = t.size
            var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
            for (k in 0 until l) { val y = at(peakAt - ((l - 1 - k) * sps)); val x = t[k].toDouble(); sx += x; sy += y; sxx += x * x; sxy += x * y }
            val a = (l * sxy - sx * sy) / (l * sxx - sx * sx)
            val b = (sy - a * sx) / l
            if (a > 0) pending.addLast(Triple(peakSync, peakAt, a to b))
        }
        while (pending.isNotEmpty()) {
            val (s, at0, ab) = pending.first()
            if (n - 1 < at0 + (after[s] + 1) * sps) break
            pending.removeFirst()
            val l = syncs[s].size
            val total = before + l + after[s]
            val first = at0 - (l - 1 + before) * sps
            if (first < n - RING + 4) continue
            onFrame(Frame(s, FloatArray(total) { k -> ((at(first + k * sps) - ab.second) / ab.first).toFloat() }, first, ab.first, ab.second))
        }
        if (reads.isNotEmpty()) runReads()
    }

    private fun runReads() {
        if (reads.none { n - 1 >= it.first + (it.n + 3) * sps }) return
        val due = reads.filter { n - 1 >= it.first + (it.n + 3) * sps }
        reads.removeAll(due)
        for (r in due) {
            if (r.first < n - RING + 4 * sps) continue
            val tpl = r.refine
            if (tpl != null) {
                var best = Double.NEGATIVE_INFINITY
                var bestOff = 0.0
                var off = -1.5 * sps
                while (off <= 1.5 * sps) {
                    var c = 0.0
                    for (k in tpl.indices) c += (at(r.first + off + k * sps) - r.b) * tpl[k]
                    if (c > best) { best = c; bestOff = off }
                    off += 1.0
                }
                r.first += bestOff
                var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
                val l = tpl.size
                for (k in 0 until l) { val y = at(r.first + k * sps).toDouble(); val x = tpl[k].toDouble(); sx += x; sy += y; sxx += x * x; sxy += x * y }
                val a = (l * sxy - sx * sy) / (l * sxx - sx * sx)
                if (a > 0.5 * r.a && a < 2 * r.a) { r.a = a; r.b = (sy - a * sx) / l }
            }
            onRead?.invoke(Frame(r.tag, FloatArray(r.n) { k -> ((at(r.first + k * sps) - r.b) / r.a).toFloat() }, r.first, r.a, r.b))
        }
    }

    private fun at(pos: Double): Float {
        val i = kotlin.math.floor(pos).toLong()
        val f = (pos - i).toFloat()
        return ring[(i and MASK).toInt()] * (1 - f) + ring[((i + 1) and MASK).toInt()] * f
    }
    private fun at(pos: Long) = ring[(pos and MASK).toInt()]

    companion object {
        private const val RING = 1 shl 14
        private const val MASK = (RING - 1).toLong()
        fun hard(v: Float) = when { v >= 2f -> 3; v >= 0f -> 1; v >= -2f -> -1; else -> -3 }
    }
}

/** What was heard on a channel. */
sealed class PmrEvent(val hz: Long) {
    class Dmr(hz: Long, val burst: com.allnetworktools.data.sdr.Dmr.Burst, val slot: Int) : PmrEvent(hz)
    class DmrVoice(hz: Long, val slot: Int) : PmrEvent(hz)
    class DpmrHeader(hz: Long, val cc: Int, val header: Dpmr.Header) : PmrEvent(hz)
    class DpmrEnd(hz: Long, val end: Dpmr.End) : PmrEvent(hz)
    /** A Kenwood FleetSync identity burst: who keyed up. */
    class FleetSyncId(hz: Long, val msg: FleetSync.Message) : PmrEvent(hz)
    /** A Motorola MDC-1200 burst: the radio's unit ID and what it signals. */
    class MdcId(hz: Long, val msg: Mdc1200.Message) : PmrEvent(hz)
    /** A 5-tone selective call ([standard] ZVEI1, CCIR or EEA) or a DTMF string ([standard] "DTMF"). */
    class Tones(hz: Long, val standard: String, val digits: String) : PmrEvent(hz)
    /**
     * A call of another digital voice system: NXDN, YSF, D-STAR or M17 ([system]); [src] and [dst] are radio ids or
     * callsigns, [text] a message sent with it.
     */
    class DigitalCall(hz: Long, val system: String, val src: String, val dst: String?, val group: Boolean, val encrypted: Boolean, val end: Boolean, val text: String? = null) : PmrEvent(hz)
    /** Digital voice decoded: 160 samples at 8 kHz per 20 ms; [slot] 0 for dPMR. */
    class Voice(hz: Long, val slot: Int, val pcm: FloatArray) : PmrEvent(hz)
}

/**
 * One carrier: mixed to 0 Hz from the 500 kS/s band, filtered to the channel at 50 kS/s, FM-demodulated; the DMR and
 * dPMR sync searches run on it, the CTCSS tone is measured over two seconds, and the audio can be handed out.
 */
class PmrChannel(val hz: Long, offHz: Double, narrow: Boolean, private val allDigital: Boolean = false, private val onEvent: (PmrEvent) -> Unit) {
    private val d1 = FloatDecimator(10, 20_000.0 / 500_000.0, 48)
    private val d2 = FloatDecimator(1, (if (narrow) 3_600.0 else 6_500.0) / 50_000.0, 63)
    private var pr = 1.0
    private var pim = 0.0
    private var stepR = cos(-2 * PI * offHz / 500_000.0)
    private var stepI = sin(-2 * PI * offHz / 500_000.0)
    /** Where in the 500 kS/s band this channel is mixed from, Hz from its centre. */
    var tunedHz = offHz
        private set
    private var hzSum = 0.0
    private var hzN = 0

    /** Mixes from [offHz] from now on: the radio's own frequency error, once learnt, is taken out. */
    fun retune(offHz: Double) {
        tunedHz = offHz
        stepR = cos(-2 * PI * offHz / 500_000.0)
        stepI = sin(-2 * PI * offHz / 500_000.0)
    }

    /**
     * The mean of the discriminator since the last call, Hz: voice, tones and 4FSK symbols average out, so it is how far
     * the carrier stands from where this channel is tuned. Null when there was too little to tell.
     */
    fun takeMeanHz(): Double? { val v = if (hzN > 400) hzSum / hzN else null; hzSum = 0.0; hzN = 0; return v }
    private val mr = FloatArray(16384)
    private val mi = FloatArray(16384)
    private val ar = FloatArray(2048)
    private val ai = FloatArray(2048)
    private val br = FloatArray(2048)
    private val bi = FloatArray(2048)
    private var lr = 1f
    private var li = 0f
    private val dmr = FourFskSync(50_000.0, 4800.0, Dmr.SYNC.indices.map { Dmr.syncSymbols(it) }, 54, IntArray(9) { 54 }) { dmrFrame(it) }.also { s -> s.onRead = { dmrVoiceBurst(it) } }
    private val dpmr = FourFskSync(50_000.0, 2400.0, listOf(Dpmr.FS1, Dpmr.FS4), 0, intArrayOf(132, 132)) { dpmrFrame(it) }.also { s -> s.onRead = { dpmrPayload(it) } }
    // FS3, the end frame's sync, is half as long as FS1 and FS4: its own search.
    private val dpmrEnd = FourFskSync(50_000.0, 2400.0, listOf(Dpmr.FS3), 0, intArrayOf(36)) { dpmrEndFrame(it) }
    // Kenwood FleetSync: the FFSK identity burst at the start of an analogue call.
    private val fleetFramer = FleetSyncFramer { m -> onEvent(PmrEvent.FleetSyncId(hz, m)) }
    // Motorola MDC-1200: the same tones, XOR-precoded, on the same tone decisions.
    private val mdcFramer = Mdc1200Framer { m -> onEvent(PmrEvent.MdcId(hz, m)) }
    private val ffsk = FfskDemodulator(50_000.0) { fleetFramer.bit(it); mdcFramer.tone(it) }
    // 5-tone selective calls and DTMF.
    private val toneSig = ToneSignalling({ s, d -> onEvent(PmrEvent.Tones(hz, s, d)) }, { d -> onEvent(PmrEvent.Tones(hz, "DTMF", d)) })
    // AMBE+2 decoders: one per DMR time slot (0 when the slot is not known), one for dPMR.
    private val ambe = Array(3) { AmbeDecoder() }
    // The other digital voice systems, for the Listen tool only (not used on PMR446): NXDN, YSF and P25 with their
    // voice, D-STAR and M17 named.
    // NXDN's syncs feed the receiver's AFC as DMR's do (issue #40): without them the carrier was never learnt and the
    // channel filter stayed wide through an NXDN call.
    private val nxdn = if (!allDigital) null else NxdnReader(onCarrierOffset = { hz -> onCarrierOffset?.invoke(hz) }) { e ->
        digitalUntil = nOut + 50_000
        when (e) {
            is NxdnEvent.Voice -> onEvent(PmrEvent.Voice(hz, 0, e.pcm))
            is NxdnEvent.Message -> nxdnMessage(e.msg)
        }
    }
    private val ysf = if (!allDigital) null else YsfReader { e ->
        digitalUntil = nOut + 50_000
        when (e) {
            is YsfEvent.Voice -> onEvent(PmrEvent.Voice(hz, 0, e.pcm))
            is YsfEvent.Header -> onEvent(PmrEvent.DigitalCall(hz, "YSF", e.src, e.dst.ifBlank { null }, e.dst.isBlank() || e.dst == "ALL", false, e.end))
        }
    }
    private val dstar = if (!allDigital) null else DStarReader { e ->
        digitalUntil = nOut + 50_000
        when (e) {
            is DStarEvent.Call -> onEvent(PmrEvent.DigitalCall(hz, "D-STAR", listOf(e.header.my, e.header.sfx).filter { it.isNotBlank() }.joinToString("/"), e.header.ur, e.header.ur == "CQCQCQ", false, false))
            is DStarEvent.Message -> onEvent(PmrEvent.DigitalCall(hz, "D-STAR", "", null, true, false, false, e.text))
        }
    }
    private val m17 = if (!allDigital) null else M17Reader { e ->
        digitalUntil = nOut + 50_000
        when (e) {
            is M17Event.Call -> onEvent(PmrEvent.DigitalCall(hz, "M17", e.lsf.src, e.lsf.dst, e.lsf.dst == "@ALL", e.lsf.encrypted, false))
            is M17Event.Text -> onEvent(PmrEvent.DigitalCall(hz, "M17", e.src, null, true, false, false, e.text))
        }
    }

    // P25 phase 1 voice is IMBE, played like NXDN's (issue #40), and its NIDs feed the AFC as NXDN's syncs do.
    private val p25 = if (!allDigital) null else P25Reader(onCarrierOffset = { hz -> onCarrierOffset?.invoke(hz) }) { e ->
        digitalUntil = nOut + 50_000
        when (e) {
            is P25Event.Call -> onEvent(PmrEvent.DigitalCall(hz, "P25", e.lc.src.toString(), e.lc.dst.toString(), e.lc.group, e.encrypted, false))
            is P25Event.End -> onEvent(PmrEvent.DigitalCall(hz, "P25", "", null, true, false, true))
            is P25Event.Voice -> onEvent(PmrEvent.Voice(hz, 0, e.pcm))
        }
    }

    private fun nxdnMessage(m: Nxdn.Msg) {
        when (m.type) {
            Nxdn.VCALL, Nxdn.TX_REL, Nxdn.STAT_REQ, Nxdn.SD_HEADER ->
                onEvent(PmrEvent.DigitalCall(hz, "NXDN", m.src.toString(), m.dst.toString(), m.group, m.cipher != 0, m.type == Nxdn.TX_REL))
            Nxdn.SD_DATA -> if (m.text.isNotBlank()) onEvent(PmrEvent.DigitalCall(hz, "NXDN", "", null, true, false, false, m.text))
        }
    }
    private var ambeDpmr = AmbeDecoder()
    /**
     * Whether each slot's call is encrypted (DMR privacy bit): its voice is then not played. Known from the header, or, when
     * the start of the call was missed, from the link control repeated in every superframe: until one has been read the
     * voice is held back (240 ms as a rule), then played whole or thrown away.
     */
    private enum class Secrecy {
        Unknown,
        /** Nothing readable for [HOLD_BURSTS]: played, until something says it is private. */
        Assumed,
        Clear, Private,
    }
    private val secrecy = Array(3) { Secrecy.Unknown }
    private val held = Array(3) { ArrayList<IntArray>() }
    /** The link control being gathered from bursts B to E, how many pieces of it have come, and the last one read. */
    private val embBits = Array(3) { IntArray(128) }
    private val embHave = IntArray(3)
    private val embLast = arrayOfNulls<Dmr.Lc>(3)
    /** A terminator has come: a voice sync more than a superframe later is another call. */
    private val ended = BooleanArray(3)
    /** Where (samples) each slot's last voice burst began. */
    private val voiceFirst = DoubleArray(3)

    /**
     * A repeater's sync does not tell its time slot, but its two slots alternate: whether the burst beginning at [first] falls
     * between those of the call being followed, and so belongs to the other one.
     */
    private fun otherSlot(slot: Int, first: Double): Boolean {
        if (slot != 0 || ended[slot] || nOut - voiceAt[slot] > SUPERFRAME) return false
        val symbols = (first - voiceFirst[slot]) / dmr.samplesPerSymbol
        return symbols - 288 * kotlin.math.floor(symbols / 288) in 72.0..216.0
    }
    private var dpmrCc = 0
    private var dpmrBad = 0
    /** Sample count up to which this channel carries digital signalling: its FM audio is then noise, not voice. */
    private var digitalUntil = 0L
    private var nOut = 0L
    // What the DMR decoder did, for the debug log (issue #26: voice stopping during a call): counted, written every
    // two seconds while there is something to say, so a call can be followed without filling the journal.
    private val dmrStats = IntArray(7) // voice syncs, bursts read, voice frames out, muted (privacy), headers, terminators, other data
    private var lastVoiceSyncN = -1L
    /** DMR voice frames decoded without a bit error left, since the start (weak-signal tests, issue #26). */
    var cleanFrames = 0L
        private set
    private var cleanAtLog = 0L
    private var statsFromN = 0L

    private fun logDmr() {
        if (nOut - statsFromN < 100_000) return
        statsFromN = nOut
        if (dmrStats.all { it == 0 }) return
        val (syncs, bursts, frames, muted, headers, terms, data) = dmrStats.toList()
        val clean = cleanFrames - cleanAtLog
        cleanAtLog = cleanFrames
        com.allnetworktools.util.DebugLog.i(
            "DMR",
            "${if (hz == 0L) "Listen" else "%.5f MHz".format(java.util.Locale.US, hz / 1e6)} · 2 s: voice syncs $syncs, B-F bursts read $bursts, " +
                "voice frames $frames ($clean clean), muted as private $muted, headers $headers, terminators $terms, other data $data · privacy ${secrecy.toList()}",
        )
        dmrStats.fill(0)
    }

    private operator fun <T> List<T>.component6() = this[5]
    private operator fun <T> List<T>.component7() = this[6]
    // CTCSS: the discriminator averaged to 1 kS/s, kept for two seconds.
    private val low = FloatArray(2000)
    private var lowN = 0
    private var lowAcc = 0f
    private var lowCnt = 0
    var power = 0.0
        private set
    private var powerN = 0
    /** Audio at 25 kS/s (Hz of deviation), for the one channel being listened to. */
    var audio: ((FloatArray, Int) -> Unit)? = null
    private val aud = FloatArray(1024)

    // The voice's own path, for listening: centred on the walkie-talkie and narrower (±4.5 kHz) than the channel the
    // digital decoders need (±6.5 kHz), with its own discriminator. Less noise in, so a weaker voice still reads: 12 dB
    // SINAD at about 6 dB over the noise of the 12.5 kHz channel, where the wide one needed 7 and 1.22.1 some 14.5.
    private val hAud = kaiserLowPass(AUD_TAPS, AUDIO_CUT_HZ / 50_000.0)
    private val audRe = FloatArray(2 * AUD_TAPS)
    private val audIm = FloatArray(2 * AUD_TAPS)
    private var audPos = 0
    private var alr = 1f
    private var ali = 0f
    private var half = false
    private var halfHz = 0f
    // The voice path's own fine tuning: the walkie-talkie's carrier, followed from the mean of the discriminator.
    private var afcHz = 0.0
    private var afcPh = 0.0

    /**
     * One sample of the voice path, Hz of deviation from the walkie-talkie's carrier. The carrier is followed from the
     * mean of the discriminator and the signal brought onto it before the narrow filter, so a talkie a few kilohertz off
     * (or this radio, before its error is learnt from a strong carrier) is not cut on one side.
     */
    private fun listenHz(xr0: Float, xi0: Float): Float {
        afcPh -= 2 * PI * afcHz / 50_000.0
        if (afcPh < -PI) afcPh += 2 * PI else if (afcPh > PI) afcPh -= 2 * PI
        val c = cos(afcPh).toFloat()
        val sn = sin(afcPh).toFloat()
        val xr = xr0 * c - xi0 * sn
        val xi = xr0 * sn + xi0 * c
        audRe[audPos] = xr; audRe[audPos + AUD_TAPS] = xr
        audIm[audPos] = xi; audIm[audPos + AUD_TAPS] = xi
        if (++audPos == AUD_TAPS) audPos = 0
        var yr = 0f
        var yi = 0f
        for (k in 0 until AUD_TAPS) { val c = hAud[k]; yr += c * audRe[audPos + k]; yi += c * audIm[audPos + k] }
        val zr = yr * alr + yi * ali
        val zi = yi * alr - yr * ali
        alr = yr; ali = yi
        val hz = (kotlin.math.atan2(zi, zr) * 50_000.0 / (2 * PI)).toFloat()
        afcHz = (afcHz + hz * AFC_GAIN).coerceIn(-AFC_MAX_HZ, AFC_MAX_HZ)
        return hz
    }

    fun feed(re: FloatArray, im: FloatArray, k: Int) {
        var off = 0
        while (off < k) {
            val m = minOf(16384, k - off)
            var p = pr; var q = pim
            for (i in 0 until m) {
                val cr = p.toFloat(); val ci = q.toFloat()
                mr[i] = re[off + i] * cr - im[off + i] * ci
                mi[i] = re[off + i] * ci + im[off + i] * cr
                val nr = p * stepR - q * stepI; q = p * stepI + q * stepR; p = nr
            }
            val g = 1 / hypot(p, q); pr = p * g; pim = q * g
            val n1 = d1.process(mr, mi, m, ar, ai)
            val n2 = d2.process(ar, ai, n1, br, bi)
            var na = 0
            for (i in 0 until n2) {
                val yr = br[i]; val yi = bi[i]
                power += yr * yr + yi * yi; powerN++
                val zr = yr * lr + yi * li
                val zi = yi * lr - yr * li
                lr = yr; li = yi
                val hz = (kotlin.math.atan2(zi, zr) * 50_000.0 / (2 * PI)).toFloat()
                hzSum += hz; hzN++
                pushFm(hz)
                lowAcc += hz; lowCnt++
                if (lowCnt == 50) { low[lowN % low.size] = lowAcc / 50; lowN++; lowAcc = 0f; lowCnt = 0 }
                if (audio != null) {
                    val a = listenHz(yr, yi)
                    // To 25 kS/s: each pair averaged, so the noise above 12.5 kHz does not fold into the voice.
                    if (half) { half = false; if (nOut > digitalUntil) { aud[na++] = (halfHz + a) * 0.5f; if (na == aud.size) { audio?.invoke(aud, na); na = 0 } } }
                    else { half = true; halfHz = a }
                }
            }
            if (na > 0) audio?.invoke(aud, na)
            off += m
        }
    }

    /**
     * One FM discriminator sample (Hz of deviation, 50 kS/s) into the DMR and dPMR searches: what [feed] does after
     * its own channel filter, open to a receiver that demodulates by itself (the Listen tool).
     */
    fun pushFm(hz: Float) {
        nOut++
        if (nOut and 0xFFF == 0L) logDmr()
        ffsk.push(hz)
        toneSig.push(hz)
        dmr.push(hz)
        dpmr.push(hz)
        dpmrEnd.push(hz)
        nxdn?.push(hz)
        ysf?.push(hz)
        dstar?.push(hz)
        m17?.push(hz)
        p25?.push(hz)
    }

    /** Mean power since the last call, in dB (full scale = 0). */
    fun takePowerDb(): Double { val v = if (powerN > 0) 10 * log10(power / powerN + 1e-15) else -150.0; power = 0.0; powerN = 0; return v }

    /** The CTCSS tone, when one stands out of the last two seconds. */
    fun ctcss(): Double? {
        if (lowN < low.size) return null
        val x = FloatArray(low.size) { low[(lowN + it) % low.size] }
        val mean = x.average().toFloat()
        var total = 0.0
        for (i in x.indices) { x[i] -= mean; total += x[i] * x[i] }
        if (total <= 0) return null
        var best = 0.0
        var bf = 0.0
        for (f in Pmr446.ctcss) {
            val w = 2 * PI * f / 1000.0
            val c = 2 * cos(w)
            var s1 = 0.0; var s2 = 0.0
            for (v in x) { val s0 = v + c * s1 - s2; s2 = s1; s1 = s0 }
            val p = (s1 * s1 + s2 * s2 - c * s1 * s2) * 2 / x.size
            if (p > best) { best = p; bf = f }
        }
        // A tone holds most of what lies below 300 Hz once the voice is filtered by the averaging.
        return if (best > 0.25 * total) bf else null
    }

    private fun dibits(sym: FloatArray, from: Int, nSym: Int, out: IntArray = IntArray(2 * nSym), at: Int = 0): IntArray {
        for (k in 0 until nSym) { val d = Dmr.symbolToDibit(FourFskSync.hard(sym[from + k])); out[at + 2 * k] = d shr 1; out[at + 2 * k + 1] = d and 1 }
        return out
    }

    /** The carrier's offset (Hz) measured on each DMR, NXDN or P25 sync: the middle of its four levels. For a receiver's AFC. */
    var onCarrierOffset: ((Double) -> Unit)? = null

    private fun dmrFrame(f: FourFskSync.Frame) {
        val s = f.sync
        onCarrierOffset?.invoke(f.b)
        val bits = dibits(f.symbols, 0, 132)
        digitalUntil = nOut + 50_000
        val slot = Dmr.syncSlot(s)
        if (Dmr.syncIsVoice(s)) {
            // Out of a call, a voice sync opens one only when its burst's three frames read as AMBE+2: one in a
            // minute or so turns up by chance in the noise (or in other 4FSK), and played its superframe of noise,
            // 360 ms, as voice (issue #40, sounds with no voice on the air). In a call, or after its header, as before.
            val inCall = nOut - voiceAt[slot] < IN_CALL || nOut - headerAt[slot] < IN_CALL
            if (!inCall) {
                val vs = bits.copyOfRange(0, 108) + bits.copyOfRange(156, 264)
                if ((0 until 3).count { ambe[slot].looksLikeVoice(vs, 72 * it) } < 2) return
            }
            // The repeater's other conversation: one at a time, unless the one followed cannot be played.
            if (otherSlot(slot, f.first)) {
                if (secrecy[slot] != Secrecy.Private) return
                forget(slot)
            }
            // A call whose header was missed: not known yet whether it is encrypted.
            if (!inCall || (ended[slot] && nOut - voiceAt[slot] > SUPERFRAME && nOut - headerAt[slot] >= IN_CALL)) forget(slot)
            ended[slot] = false
            embHave[slot] = 0
            voiceAt[slot] = nOut
            voiceFirst[slot] = f.first
            dmrStats[0]++
            // A gap in the voice syncs of a call (one every 360 ms): the time it lasted, to see where voice stops.
            if (lastVoiceSyncN >= 0 && nOut - lastVoiceSyncN > 50_000L * 3 / 4 && nOut - lastVoiceSyncN < 50_000L * 10)
                com.allnetworktools.util.DebugLog.i("DMR", "No voice sync for ${(nOut - lastVoiceSyncN) / 50} ms (slot $slot)")
            lastVoiceSyncN = nOut
            onEvent(PmrEvent.DmrVoice(hz, slot))
            // Burst A of a superframe: B to F follow on the same slot every 60 ms (288 symbols), with embedded
            // signalling where the sync was; they are read with A's timing and levels.
            dmr.cancelReads()
            scheduleSuperframe(slot, s, f.first, f.a, f.b)
            flywheel = 0
            dmrVoice(slot, bits)
            return
        }
        Dmr.readData(bits)?.let { b ->
            // What the repeater's other slot says is shown, and changes nothing to the call followed.
            if (otherSlot(slot, f.first)) { dmrStats[6]++; onEvent(PmrEvent.Dmr(hz, b, slot)); return }
            when (b) {
                is Dmr.Burst.Header -> {
                    dmrStats[4]++
                    headerAt[slot] = nOut
                    if (b.lc.privacy != (secrecy[slot] == Secrecy.Private)) com.allnetworktools.util.DebugLog.i("DMR", "Header slot $slot: ${b.lc.src} -> ${b.lc.dst}, FLCO ${b.lc.flco}, private ${b.lc.privacy}")
                    forget(slot)
                    ended[slot] = false
                    settle(slot, b.lc.privacy)
                }
                is Dmr.Burst.Terminator -> {
                    dmrStats[5]++
                    // Logged with how long after the last voice sync: a terminator in the middle of voice is likely the
                    // other time slot of a repeater (its syncs do not tell the slot), which would cut this call short.
                    com.allnetworktools.util.DebugLog.i("DMR", "Terminator slot $slot, ${if (lastVoiceSyncN < 0) "no voice yet" else "${(nOut - lastVoiceSyncN) / 50} ms after the last voice sync"}")
                    // It says of the call that ends whether it was encrypted: what little was held of it is played or not.
                    if (held[slot].isNotEmpty()) settle(slot, b.lc.privacy)
                    if (secrecy[slot] == Secrecy.Private) secrecy[slot] = Secrecy.Unknown
                    ended[slot] = true
                    dmr.cancelReads()
                }
                is Dmr.Burst.Privacy -> { dmrStats[6]++; headerAt[slot] = nOut; ended[slot] = false; settle(slot, true) }
                else -> dmrStats[6]++
            }
            onEvent(PmrEvent.Dmr(hz, b, slot))
        }
    }

    /**
     * B to F of a superframe, every 60 ms after A, and the next superframe's A: a voice sync missed in the noise does
     * not lose 360 ms of voice, its burst is read at the time it is due and taken when its sync field still looks
     * like the voice sync (weak-signal reception, issue #26).
     */
    private fun scheduleSuperframe(slot: Int, sync: Int, first: Double, a: Double, b: Double) {
        for (k in 1..5) dmr.schedule(slot, first + 288 * k * dmr.samplesPerSymbol, 132, a, b)
        dmr.schedule(FLYWHEEL + 10 * sync + slot, first + 288 * 6 * dmr.samplesPerSymbol, 132, a, b)
    }

    /** When (samples) each slot last had a voice burst taken, and a voice header: a call is going on. */
    private val voiceAt = LongArray(3) { -IN_CALL }
    private val headerAt = LongArray(3) { -IN_CALL }

    /** Superframes in a row taken on the flywheel, without their sync seen by the search. */
    private var flywheel = 0

    private fun dmrVoiceBurst(f: FourFskSync.Frame) {
        if (f.sync >= FLYWHEEL) {
            val sync = (f.sync - FLYWHEEL) / 10
            val slot = (f.sync - FLYWHEEL) % 10
            // The sync field (symbols 54 to 77) against the voice sync, mean and scale removed.
            val t = Dmr.syncSymbols(sync)
            val tm = t.average()
            var sm = 0.0
            for (k in 0 until 24) sm += f.symbols[54 + k]
            sm /= 24
            var sxt = 0.0; var sxx = 0.0; var stt = 0.0
            for (k in 0 until 24) { val x = f.symbols[54 + k] - sm; val y = t[k] - tm; sxt += x * y; sxx += x * x; stt += y * y }
            val rho = if (sxx > 0) sxt / sqrt(sxx * stt) else 0.0
            if (rho < FLYWHEEL_RHO || ++flywheel > FLYWHEEL_MAX) {
                // The signal is gone with its voice still held, nothing read of it: played, rather than lost.
                if (held[slot].isNotEmpty()) settle(slot, false, Secrecy.Assumed)
                return
            }
            voiceAt[slot] = nOut
            voiceFirst[slot] = f.first
            embHave[slot] = 0
            dmrStats[0]++
            digitalUntil = nOut + 50_000
            scheduleSuperframe(slot, sync, f.first, f.a, f.b)
            dmrVoice(slot, dibits(f.symbols, 0, 132))
            return
        }
        dmrStats[1]++
        digitalUntil = nOut + 50_000
        voiceAt[f.sync] = nOut
        voiceFirst[f.sync] = f.first
        val bits = dibits(f.symbols, 0, 132)
        embedded(f.sync, bits)
        dmrVoice(f.sync, bits)
    }

    /** What is held of slot [slot]'s call, and what is known of it, dropped: another one starts. */
    private fun forget(slot: Int) {
        secrecy[slot] = Secrecy.Unknown
        held[slot].clear()
        embLast[slot] = null
        embHave[slot] = 0
    }

    /** The call is now known to be [private] or not: the voice held is dropped or played. */
    private fun settle(slot: Int, private: Boolean, how: Secrecy = Secrecy.Clear) {
        secrecy[slot] = if (private) Secrecy.Private else how
        val waiting = ArrayList(held[slot])
        held[slot].clear()
        if (private) dmrStats[3] += waiting.size else waiting.forEach { play(slot, it) }
    }

    /** The embedded signalling of a voice burst: bursts B to E carry the call's link control, as its header did. */
    private fun embedded(slot: Int, burst: IntArray) {
        val (cc, lcss) = Dmr.embField(burst) ?: run { embHave[slot] = 0; return }
        val at = when {
            lcss == 1 -> 0
            lcss == 3 && embHave[slot] in 1..2 -> embHave[slot]
            lcss == 2 && embHave[slot] == 3 -> 3
            else -> { embHave[slot] = 0; return }
        }
        burst.copyInto(embBits[slot], 32 * at, 116, 148)
        embHave[slot] = at + 1
        if (at < 3) return
        embHave[slot] = 0
        val lc = Dmr.embLcDecode(embBits[slot]) ?: return
        // A group or a private call; the other messages sent there (talker alias, position) say nothing of the encryption.
        if (lc.flco != 0 && lc.flco != 3) return
        val again = embLast[slot] == lc
        embLast[slot] = lc
        val known = secrecy[slot] == Secrecy.Clear || secrecy[slot] == Secrecy.Private
        // Its checksum has only five bits: against what is already known, two alike in a row are asked for.
        if (known && (lc.privacy == (secrecy[slot] == Secrecy.Private) || !again)) return
        com.allnetworktools.util.DebugLog.i("DMR", "Embedded LC slot $slot: ${lc.src} -> ${lc.dst}, private ${lc.privacy}")
        // Shown as the header that was missed would have been.
        onEvent(PmrEvent.Dmr(hz, Dmr.Burst.Header(cc, lc), slot))
        settle(slot, lc.privacy)
    }

    /** The three AMBE+2 frames of a voice burst: its 216 voice bits around the centre field. */
    private fun dmrVoice(slot: Int, burst: IntArray) {
        when (secrecy[slot]) {
            Secrecy.Private -> { dmrStats[3]++; return }
            Secrecy.Unknown -> {
                held[slot] += burst
                // Nothing said in two superframes (a weak signal, or a radio that does not): played, as a call in the clear.
                if (held[slot].size >= HOLD_BURSTS) settle(slot, false, Secrecy.Assumed)
                return
            }
            else -> play(slot, burst)
        }
    }

    private fun play(slot: Int, burst: IntArray) {
        dmrStats[2] += 3
        val vs = IntArray(216)
        burst.copyInto(vs, 0, 0, 108)
        burst.copyInto(vs, 108, 156, 264)
        for (k in 0 until 3) {
            val pcm = FloatArray(160)
            // A frame the decoder cannot take is silence and a fresh decoder, never the rest of the buffer lost
            // (issue #26: one fault on every voice frame stopped the whole receiver).
            try { ambe[slot].decode(vs, 72 * k, pcm); if (ambe[slot].lastErrors == 0) cleanFrames++ } catch (e: Exception) { pcm.fill(0f); ambe[slot] = AmbeDecoder(); com.allnetworktools.ui.pages.sdr.DspFaults.report(e) }
            onEvent(PmrEvent.Voice(hz, slot, pcm))
        }
    }

    private fun dpmrFrame(f: FourFskSync.Frame) {
        val sym = f.symbols
        digitalUntil = nOut + 50_000
        when (f.sync) {
            0, 1 -> {
                // HI0 then the colour code then HI1, the same header twice: either copy may do.
                val h = Dpmr.blockDecode(dibits(sym, 24, 60), 10)?.let(Dpmr::headerParse) ?: Dpmr.blockDecode(dibits(sym, 96, 60), 10)?.let(Dpmr::headerParse) ?: return
                dpmrCc = Dpmr.ccDecode(sym, 84)
                onEvent(PmrEvent.DpmrHeader(hz, dpmrCc, h))
                // Payload frames follow back to back, 192 symbols each, from the end of the header.
                if (h.commMode <= 1 || h.commMode == 5) {
                    dpmrBad = 0
                    dpmr.cancelReads()
                    dpmr.schedule(0, f.first + 156 * dpmr.samplesPerSymbol, 192, f.a, f.b, Dpmr.FS2)
                }
            }
        }
    }

    private fun dpmrEndFrame(f: FourFskSync.Frame) {
        val e = Dpmr.endDecode(dibits(f.symbols, 12, 36)) ?: return
        digitalUntil = nOut + 50_000
        dpmr.cancelReads()
        onEvent(PmrEvent.DpmrEnd(hz, e))
    }

    private companion object {
        /** Tags of the flywheel's reads: FLYWHEEL + 10 × sync pattern + slot. */
        /** Taps of the voice path's own filter (50 kS/s): some 3 kHz from pass to stop. */
        const val AUD_TAPS = 61
        /** The voice path's filter, ±4.5 kHz: the voice at full deviation keeps 38 dB SINAD through it. */
        const val AUDIO_CUT_HZ = 4_500.0
        /** How fast the voice path follows the carrier (per sample, of the discriminator), and how far. */
        const val AFC_GAIN = 2e-5
        const val AFC_MAX_HZ = 4_000.0
        const val FLYWHEEL = 1000
        /** Samples (50 kS/s) after a voice burst or header in which a voice sync is taken as the call's: 750 ms. */
        const val IN_CALL = 37_500L
        /** A superframe (360 ms) and a little more, in the same samples. */
        const val SUPERFRAME = 20_000L
        /** Voice bursts (60 ms) held at most while a call is not known to be clear: two superframes. */
        const val HOLD_BURSTS = 12
        /** How alike the sync field must still be, at the time it is due (the search asks 0.86 anywhere). */
        const val FLYWHEEL_RHO = 0.55
        /** Superframes (360 ms each) taken in a row without a sync found by the search. */
        const val FLYWHEEL_MAX = 3
    }

    /** One payload frame ([f].sync is its number in the superframe): control channel, then four voice frames. */
    private fun dpmrPayload(f: FourFskSync.Frame) {
        val sym = f.symbols
        val cchOk = Dpmr.blockDecode(dibits(sym, 12, 36), 6)?.let { Dpmr.cchCrcOk(it) } == true
        dpmrBad = if (cchOk) 0 else dpmrBad + 1
        if (dpmrBad >= 3) return // the call has ended (or is lost): no more frames
        digitalUntil = nOut + 50_000
        // Four AMBE+2 frames, not scrambled (table 5.1a scrambles the control channel only; DSD-FME reads them as they are).
        val tch = dibits(sym, 48, 144)
        for (k in 0 until 4) {
            val pcm = FloatArray(160)
            try { ambeDpmr.decode(tch, 72 * k, pcm) } catch (e: Exception) { pcm.fill(0f); ambeDpmr = AmbeDecoder(); com.allnetworktools.ui.pages.sdr.DspFaults.report(e) }
            onEvent(PmrEvent.Voice(hz, 0, pcm))
        }
        val next = (f.sync + 1) % 4
        dpmr.schedule(next, f.first + 192 * dpmr.samplesPerSymbol, 192, f.a, f.b, if (next % 2 == 0) Dpmr.FS2 else Dpmr.ccSymbols(dpmrCc))
    }
}

/**
 * The band at 500 kS/s centred on 446.1 MHz: its power per 6.25 kHz slot from an FFT every 32 ms, and channels that
 * carry something are demodulated (at most [maxChains] at once, the strongest first). A slot is busy [ACTIVE_DB] over the
 * floor, and stays so down to [HOLD_DB]. The radio's own frequency error (several kilohertz at 446 MHz) is learnt from
 * the strong carriers, whose mean frequency is where they really are: the slots and the channels follow it, so a
 * walkie-talkie lands on its own channel and is demodulated centred.
 */
class Pmr446Receiver(private val onEvent: (PmrEvent) -> Unit) {
    private val d1 = Decimator(4, 0.075, taps = 48)
    private val re = FloatArray(32768)
    private val im = FloatArray(32768)
    private val fft = Fft(FFT)
    private val fr = FloatArray(FFT)
    private val fi = FloatArray(FFT)
    private val win = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / (FFT - 1))).toFloat() }
    private var fill = 0
    /** Power per 6.25 kHz slot, 446.0 to 446.2 MHz, smoothed; and its noise floor. */
    val slotDb = DoubleArray(32) { -150.0 }
    private var floorDb = -150.0
    private var frames = 0
    val chains = LinkedHashMap<Long, PmrChannel>()
    private val quietSince = HashMap<Long, Long>()
    private var t = 0L
    var maxChains = 6
    private val slotOn = BooleanArray(32)
    /** The radio's frequency error, Hz, learnt from the carriers heard (what to add to a nominal frequency). */
    var offsetHz = 0.0
        private set

    fun feed(buf: ByteArray, len: Int) {
        val k = d1.process(buf, len, re, im, 0)
        feedFloat(re, im, k)
    }

    fun feedFloat(re: FloatArray, im: FloatArray, k: Int) {
        for (i in 0 until k) {
            fr[fill] = re[i] * win[fill]; fi[fill] = im[i] * win[fill]
            if (++fill == FFT) { fill = 0; spectrum() }
        }
        t += k
        // A channel found active is first given the last quarter second, so the call's opening (DMR header, dPMR
        // header) that made it active is not lost.
        for (c in fresh) {
            val n = minOf(hist, H)
            var at = ((histPos - n) % H + H) % H
            var left = n
            while (left > 0) {
                val m = minOf(left, H - at, 16384)
                c.feed(hr.copyOfRange(at, at + m), hi.copyOfRange(at, at + m), m)
                at = (at + m) % H; left -= m
            }
        }
        fresh.clear()
        for (c in chains.values) c.feed(re, im, k)
        for (i in 0 until k) { hr[histPos] = re[i]; hi[histPos] = im[i]; histPos = (histPos + 1) % H }
        hist = minOf(hist + k, H)
    }

    private val hr = FloatArray(H)
    private val hi = FloatArray(H)
    private var histPos = 0
    private var hist = 0
    private val fresh = ArrayList<PmrChannel>()

    /** Where a 6.25 kHz slot's centre lies: slot 0 is 446.003125 MHz. */
    private fun slotHz(s: Int) = 446_003_125L + 6_250L * s

    private fun spectrum() {
        fft.forward(fr, fi)
        val binHz = 500_000.0 / FFT
        val p = DoubleArray(32)
        for (s in 0 until 32) {
            val off = slotHz(s) - Pmr446.CENTRE_HZ + offsetHz
            val c = (off / binHz).roundToInt()
            val half = (2_800.0 / binHz).roundToInt()
            var acc = 0.0
            for (b in c - half..c + half) { val j = (b + FFT) % FFT; acc += fr[j] * fr[j] + fi[j] * fi[j] }
            p[s] = 10 * log10(acc + 1e-15)
        }
        frames++
        for (s in 0 until 32) slotDb[s] = if (frames == 1) p[s] else slotDb[s] * 0.6 + p[s] * 0.4
        val sorted = slotDb.sorted()
        floorDb = sorted[8]
        for (s in 0 until 32) {
            // The skirt of a strong neighbour is not a carrier of its own.
            var near = -150.0
            for (j in maxOf(0, s - 2)..minOf(31, s + 2)) if (j != s && slotDb[j] > near) near = slotDb[j]
            slotOn[s] = slotDb[s] > near - SKIRT_DB && slotDb[s] > floorDb + (if (slotOn[s]) HOLD_DB else ACTIVE_DB)
        }
        learnOffset()
        manageChains()
    }

    /**
     * The radio's error from the strong carriers being demodulated: each one's mean frequency is how far it stands from
     * where its channel is tuned now. Followed slowly, and kept within half a dPMR channel.
     */
    private fun learnOffset() {
        for ((hz, c) in chains) {
            val mean = c.takeMeanHz() ?: continue
            val s = ((hz - 446_003_125L) / 6_250L).toInt().coerceIn(0, 31)
            // A dPMR channel is one slot; an analogue or DMR one, two. Only a carrier standing well clear of its
            // neighbours is centred on this channel: a strong signal's skirt in the next one would pull the error off.
            val dpmr = (hz - 446_103_125L) % 6_250L == 0L
            val own = if (dpmr) slotDb[s] else maxOf(slotDb[s], slotDb[minOf(s + 1, 31)])
            val beside = if (dpmr) maxOf(slotDb[maxOf(s - 1, 0)], slotDb[minOf(s + 1, 31)]) else maxOf(slotDb[maxOf(s - 1, 0)], slotDb[minOf(s + 2, 31)])
            val strong = own > floorDb + STRONG_DB && own > beside + CLEAR_DB
            // Where the carrier really is, from its nominal frequency: where its channel is tuned, plus its mean.
            val at = c.tunedHz - (hz - Pmr446.CENTRE_HZ) + mean
            if (!strong || kotlin.math.abs(at) > MAX_OFFSET_HZ) continue
            offsetHz = (offsetHz + 0.15 * (at - offsetHz)).coerceIn(-MAX_OFFSET_HZ, MAX_OFFSET_HZ)
        }
        // A channel already demodulated is only moved when the error learnt is well off from where it was tuned: within a
        // few hundred hertz its filter loses nothing, and a jump mid-call would cost the digital decoders a few symbols.
        for ((hz, c) in chains) {
            val want = (hz - Pmr446.CENTRE_HZ).toDouble() + offsetHz
            if (kotlin.math.abs(want - c.tunedHz) > RETUNE_HZ) c.retune(want)
        }
    }

    /**
     * Busy slots, as carriers: an analogue or DMR channel covers two slots, a dPMR one. A slot is busy [ACTIVE_DB] over
     * the floor, and stays busy until it falls under [HOLD_DB].
     */
    fun activeCarriers(): List<Pair<Long, Boolean>> {
        val on = slotOn
        val out = ArrayList<Pair<Long, Boolean>>()
        var s = 0
        while (s < 32) {
            if (on[s] && s + 1 < 32 && on[s + 1] && s % 2 == 0) { out += Pmr446.analogueHz(s / 2 + 1) to false; s += 2; continue }
            if (on[s] && s >= 16) out += Pmr446.dpmrHz(s - 16 + 1) to true
            else if (on[s]) out += Pmr446.analogueHz(s / 2 + 1) to false
            s++
        }
        return out.distinctBy { it.first }
    }

    private fun manageChains() {
        val now = t
        val want = activeCarriers()
        for ((hz, narrow) in want) {
            quietSince.remove(hz)
            if (hz !in chains && chains.size < maxChains) chains[hz] = PmrChannel(hz, (hz - Pmr446.CENTRE_HZ).toDouble() + offsetHz, narrow, onEvent = onEvent).also { fresh += it }
        }
        val wanted = want.map { it.first }.toSet()
        for (hz in chains.keys.toList()) {
            if (hz in wanted) continue
            val since = quietSince.getOrPut(hz) { now }
            // Kept a little after the carrier drops, for the terminator and the end frame.
            if (now - since > 500_000 * 3 && chains[hz]?.audio == null) { chains.remove(hz); quietSince.remove(hz) }
        }
    }

    /** Keeps a chain on [hz] (for listening) even when quiet. */
    fun ensure(hz: Long, narrow: Boolean): PmrChannel = chains.getOrPut(hz) { PmrChannel(hz, (hz - Pmr446.CENTRE_HZ).toDouble() + offsetHz, narrow, onEvent = onEvent) }

    /** How far each analogue channel (1 to 16) stands over the floor now, dB. */
    fun channelOverDb(ch: Int): Double = maxOf(slotDb[2 * ch - 2], slotDb[2 * ch - 1]) - floorDb

    /** Whether analogue channel [ch] (1 to 16) is busy, with the same hold as the slots. */
    fun channelBusy(ch: Int): Boolean = slotOn[2 * ch - 2] || slotOn[2 * ch - 1]

    companion object {
        /** A slot this far over the floor is busy (some 6 dB over the noise in 5.6 kHz), and stays so down to [HOLD_DB]. */
        const val ACTIVE_DB = 6.0
        const val HOLD_DB = 3.0
        /** Carriers this strong teach the radio's frequency error. */
        private const val STRONG_DB = 15.0
        private const val MAX_OFFSET_HZ = 6_000.0
        private const val RETUNE_HZ = 800.0
        /** A slot this far under a neighbour within two slots is that neighbour's skirt. */
        private const val SKIRT_DB = 25.0
        /** How far a carrier must stand over the slots beside its channel to teach the radio's error. */
        private const val CLEAR_DB = 8.0
        const val SAMPLE_RATE = 2_000_000
        private const val FFT = 16384
        private const val H = 1 shl 17
    }
}

/**
 * Analogue walkie-talkie voice from the FM discriminator (Hz of deviation) at [rate], as a receiver's audio stage makes
 * it: a squelch that opens on the quieting of the noise above the voice (no carrier, that band is full of noise), the
 * CTCSS tone (67 to 250 Hz) taken out by a 6th-order high-pass at 330 Hz, the transmitter's pre-emphasis undone
 * (750 µs), the voice band kept below 3 kHz (4th order), and the level evened out between radios. With [squelch] false
 * the audio is never cut (to measure it on noise).
 */
class NfmVoice(private val rate: Double, private val squelch: Boolean = true) {
    private val hp = Biquad.butterworth(rate, 330.0, 6, true)
    private val lp = Biquad.butterworth(rate, 3_000.0, 4, false)
    private val noiseHp = Biquad.butterworth(rate, 4_500.0, 4, true)
    private val deA = kotlin.math.exp(-1 / (rate * 750e-6)).toFloat()
    private val noiseA = (1 - kotlin.math.exp(-1 / (rate * 0.008))).toFloat()
    private val attack = (1 - kotlin.math.exp(-1 / (rate * 0.005))).toFloat()
    private val release = (1 - kotlin.math.exp(-1 / (rate * 0.4))).toFloat()
    private val fadeA = (1 - kotlin.math.exp(-1 / (rate * 0.004))).toFloat()
    private val hangN = (rate * HANG_S).toInt()
    private var de = 0f
    // Starts as noise: the squelch opens only once a carrier quiets it.
    private var noise = 4_000f * 4_000f
    private var env = 0f
    private var fade = 0f
    private var hang = 0

    /** Whether the squelch is open (a carrier is there). */
    var open = false
        private set

    fun process(x: FloatArray, n: Int, out: FloatArray) {
        for (i in 0 until n) {
            val hz = x[i]
            var h = hz
            for (f in noiseHp) h = f.filter(h)
            noise += (h * h - noise) * noiseA
            val rms = sqrt(noise)
            if (!squelch) open = true
            else if (open) {
                if (rms > CLOSE_HZ) { if (--hang <= 0) open = false } else hang = hangN
            } else if (rms < OPEN_HZ) { open = true; hang = hangN }
            var v = hz
            for (f in hp) v = f.filter(v)
            de = deA * de + (1 - deA) * v
            v = de
            for (f in lp) v = f.filter(v)
            // Levelled to about a third of full scale while the squelch is open; the gain never climbs on silence.
            if (open) { val a = kotlin.math.abs(v); env += (a - env) * (if (a > env) attack else release) }
            fade += ((if (open) 1f else 0f) - fade) * fadeA
            out[i] = (v * TARGET / maxOf(env, MIN_ENV_HZ) * fade).coerceIn(-1f, 1f)
        }
    }

    companion object {
        /**
         * The squelch opens under this noise (rms Hz above 4.5 kHz), and closes over [CLOSE_HZ] after [HANG_S]. Through
         * the voice path, noise alone gives some 2150 Hz; a carrier 0 dB over the noise of its 12.5 kHz about 1330, 2 dB
         * about 1010, 3 dB about 850, 10 dB about 260: the squelch opens about 3 dB over the noise, on a voice clear
         * enough to follow, and closes under about 2 dB.
         */
        const val OPEN_HZ = 850f
        const val CLOSE_HZ = 1_050f
        private const val HANG_S = 0.15
        private const val TARGET = 0.3f
        /** Quieter than this (Hz of de-emphasised deviation) is not raised further. */
        private const val MIN_ENV_HZ = 60f
    }
}
