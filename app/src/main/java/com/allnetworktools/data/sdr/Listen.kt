package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** How a signal is turned into sound. */
enum class ListenMode(val label: String, val stepHz: Long, val bandwidthHz: Int) {
    /** Broadcast FM: ±75 kHz of deviation, 200 kHz wide, in stereo with its RDS when the station sends them. */
    Wfm("WFM", 100_000, 200_000),
    /** Narrow FM (walkie-talkies, marine, radio amateurs): ±5 kHz of deviation. */
    Nfm("NFM", 12_500, 16_000),
    /** Amplitude modulation (aviation, shortwave broadcasts, CB). */
    Am("AM", 25_000, 10_000),
    /** Upper sideband (radio amateurs above 10 MHz). */
    Usb("USB", 500, 2_400),
    /** Lower sideband (radio amateurs below 10 MHz). */
    Lsb("LSB", 500, 2_400),
    /**
     * Morse (issue #42): a 500 Hz channel around the carrier, which a beat oscillator makes heard as a [CW_TONE_HZ]
     * tone, and the Morse decoder run on it.
     */
    Cw("CW", 100, 500),
    /**
     * Digital voice: DMR, dPMR, NXDN and YSF with their AMBE+2 voice decoded and played, P25 phase 1 and YSF Voice FR
     * mode ("VW") with their IMBE voice (issue #40), D-STAR and M17 calls named.
     * A call its header marks as encrypted stays silent; receive only.
     */
    Dv("DV", 6_250, 12_500);

    companion object {
        /** Amateur bands where voice is single sideband: lower below 10 MHz, upper above. */
        private val SsbBands = listOf(
            1_810_000L..2_000_000L, 3_500_000L..4_000_000L, 7_000_000L..7_300_000L, 10_100_000L..10_150_000L,
            14_000_000L..14_350_000L, 18_068_000L..18_168_000L, 21_000_000L..21_450_000L, 24_890_000L..24_990_000L,
            28_000_000L..29_700_000L, 50_000_000L..54_000_000L,
        )

        /** The mode a frequency is usually heard in. */
        fun guess(hz: Long): ListenMode = when {
            SsbBands.any { hz in it } -> if (hz < 10_000_000L) Lsb else Usb
            hz < 30_000_000L -> Am
            hz in 87_500_000L..108_000_000L -> Wfm
            hz in 108_000_000L..137_000_000L -> Am
            else -> Nfm
        }

        /** The pitch a CW carrier is heard at, Hz above the beat oscillator (the usual 700 Hz of a CW receiver). */
        const val CW_TONE_HZ = 700.0
    }
}

/**
 * Takes a window of 2 MHz of I/Q (signed 8-bit pairs), picks the channel [offsetHz] away from its centre, and turns it into
 * sound at [AUDIO_RATE]: a numerically controlled oscillator brings the channel to zero, two filter-and-decimate stages
 * narrow it, and the demodulator of [mode] makes the audio. Everything on one thread.
 */
class ListenReceiver(private val sampleRate: Int = 2_000_000, private val onAudio: (FloatArray, Int) -> Unit) {
    @Volatile var mode: ListenMode = ListenMode.Wfm
    @Volatile var offsetHz: Double = 0.0
    /** The channel power ([levelDb]) under which the sound is muted, in dB; null for no squelch. */
    @Volatile var squelchDb: Double? = null
    /**
     * Extra loudness after the demodulator, in dB (0 to 24), for a signal still too quiet at full volume; a look-ahead
     * limiter ([Loudness]) turns the gain down ahead of the peaks instead of bending the waveform (issue #39).
     */
    @Volatile var boostDb = 0f
    /** Clicks blanked before the filters (ignition, fences, switching supplies). */
    @Volatile var blankerOn = false
    val blanker = NoiseBlanker(sampleRate.toDouble())
    /**
     * Notches, as offsets from the middle of the I/Q stream (like [offsetHz]): each takes a narrow band (about 400 Hz)
     * out of the channel before it is demodulated, for a carrier or a whistle sitting on the wanted signal.
     */
    @Volatile var notchesHz: DoubleArray = DoubleArray(0)
    /** Power of the selected channel, in dB relative to full scale. */
    @Volatile var levelDb = -120.0
        private set

    // Numerically controlled oscillator: a phasor turned by one step per sample.
    private var phRe = 1.0
    private var phIm = 0.0
    private var lastStep = Double.NaN
    private var stRe = 1.0
    private var stIm = 0.0

    // Stage 1: 2 MS/s down to 250 kS/s, about ±100 kHz wide.
    // Rounded, not truncated: a rate a hair under a multiple of 250 kS/s (2 999 999) must not decimate by one less, which
    // would play the sound about 9 % too high (issue #38).
    private val d1 = ((sampleRate + 125_000) / 250_000).coerceAtLeast(1)
    // From 10 or 20 MS/s (the spectrum analyser's wide spans), 96 taps are far too few to cut 250 kS/s out in one go: strong
    // stations some hundreds of kHz away came through. A first stage brings the rate near 2 MS/s, and the filter after it
    // is as long as its own decimation asks for (12 taps for each, the 96 of 2 MS/s).
    private val d0 = firstStage(d1)
    private val rate1 = sampleRate.toDouble() / d0
    private val e1 = d1 / d0
    private val taps1 = maxOf(96, 12 * e1)
    // Its stop band only has to begin where the next stage's folds back onto the channel: 5 taps for each step, about 70 dB.
    private val h0 = kaiserLowPass(5 * d0, 0.5 / d0, 70.0)
    private val buf0Re = FloatArray(PRE_BLOCK + h0.size)
    private val buf0Im = FloatArray(PRE_BLOCK + h0.size)
    private var pos0 = h0.size - 1
    private var phase0 = 0
    private val h1Narrow = lowPass(taps1, 100_000.0 / rate1)
    // Broadcast FM: flat further out (the stereo subcarrier and RDS ride on the outer part of the deviation).
    private val h1Wide = kaiserLowPass(taps1, WFM_CUT_HZ / rate1)
    private var h1 = h1Narrow
    private val hist1Re = FloatArray(2 * h1.size)
    private val hist1Im = FloatArray(2 * h1.size)
    private var pos1 = 0
    private var phase1 = 0

    // Stage 2: 250 kS/s down to 50 kS/s, narrowed to the mode's channel.
    private var h2 = lowPass(64, 6_000.0 / 250_000)
    private var h2Mode: ListenMode? = null
    private val hist2Re = FloatArray(2 * 96)
    private val hist2Im = FloatArray(2 * 96)
    private var pos2 = 0
    private var phase2 = 0

    // Broadcast FM keeps the discriminator at 250 kS/s: its multiplex gives the stereo sound and RDS.
    /** Broadcast FM's stereo and RDS, for the screen. */
    val fm = FmMpx(250_000)
    /**
     * The sound as interleaved left and right frames (called with the number of frames), in every mode, in place of the mono
     * sound of the constructor: broadcast FM in stereo, the other modes the same on both sides.
     */
    @Volatile var stereoOut: ((FloatArray, Int) -> Unit)? = null
    /** The station listened to, Hz (0 when not known): when it changes, what was learnt of the one before is forgotten. */
    @Volatile var stationHz = 0L
    private var lastStationHz = 0L
    // What takes the sound over from the discriminator when the station is weak.
    internal val nfmWeak = NfmNarrow()
    internal val wfmWeak = WfmLoop { fm.sideNoiseDb }
    private var prevRe = 0f
    private var prevIm = 0f

    // Digital voice: a sharp channel filter at 50 kS/s (issue #26, weak signals).
    internal var dvCutHz = DV_CUT
        set(v) { field = v; hDv = lowPass(DV_TAPS, v / 50_000.0) }
    private var hDv = lowPass(DV_TAPS, DV_CUT / 50_000.0)
    private val hDvWide = lowPass(DV_TAPS, DV_CUT_WIDE / 50_000.0)
    private val histDRe = FloatArray(2 * DV_TAPS)
    private val histDIm = FloatArray(2 * DV_TAPS)
    private var posD = 0
    private var afcNorm = 0

    // NFM and AM: the channel cut at 50 kS/s (stage 2 alone, 64 taps at 250 kS/s, rolls off over some 20 kHz and lets the
    // stations beside the channel, in AM the next 8.33 kHz airband channel, into the demodulator).
    private val hNfm = kaiserLowPass(CH_TAPS, NFM_CUT_HZ / AUDIO_RATE, CH_STOP_DB)
    private val hAm = kaiserLowPass(CH_TAPS, AM_CUT_HZ / AUDIO_RATE, CH_STOP_DB)
    private val histCRe = FloatArray(2 * CH_TAPS)
    private val histCIm = FloatArray(2 * CH_TAPS)
    private var posC = 0
    // NFM's and AM's sound cut above the voice band, where there is nothing but hiss (most of the discriminator's, which grows with
    // its frequency; more than half of AM's).
    private var voiceAudio = Biquad.butterworth(AUDIO_RATE.toDouble(), VOICE_AUDIO_HZ, 4, false)

    // SSB: the 50 kS/s channel goes through a band-pass made from a low-pass shifted to the middle of the sideband.
    private val hSsb = lowPass(SSB_TAPS, 1_200.0 / 50_000)
    private var ssbMode: ListenMode? = null
    private var ssbRe = FloatArray(SSB_TAPS)
    private var ssbIm = FloatArray(SSB_TAPS)
    private val histSRe = FloatArray(2 * SSB_TAPS)
    private val histSIm = FloatArray(2 * SSB_TAPS)
    private var posS = 0

    // CW (issue #42): the 50 kS/s channel down to 10 kS/s, cut to ±CW_HALF_HZ around the carrier (a sharp filter is
    // cheap at that rate), then the beat oscillator lifts the carrier to CW_TONE_HZ: the tone played. The Morse decoder
    // reads the wider 10 kS/s channel instead, moved up by CW_DEC_SHIFT_HZ, and finds the carrier in it by itself up to
    // CW_REACH_HZ away: a marker set on the analyser's spectrum is rarely within the 500 Hz heard.
    private val hCwDec = lowPass(CW_DEC_TAPS, 2_600.0 / AUDIO_RATE)
    private val hCw = lowPass(CW_TAPS, CW_HALF_HZ / CW_RATE)
    private val histCdRe = FloatArray(2 * CW_DEC_TAPS)
    private val histCdIm = FloatArray(2 * CW_DEC_TAPS)
    private var posCd = 0
    private var phaseCw = 0
    private val histCwRe = FloatArray(2 * CW_TAPS)
    private val histCwIm = FloatArray(2 * CW_TAPS)
    private var posCw = 0
    private var bfoRe = 1.0
    private var bfoIm = 0.0
    private var bfoNorm = 0
    private val bfoStRe = cos(2 * PI * ListenMode.CW_TONE_HZ / CW_RATE)
    private val bfoStIm = sin(2 * PI * ListenMode.CW_TONE_HZ / CW_RATE)
    private var decRe = 1.0
    private var decIm = 0.0
    private val decStRe = cos(2 * PI * CW_DEC_SHIFT_HZ / CW_RATE)
    private val decStIm = sin(2 * PI * CW_DEC_SHIFT_HZ / CW_RATE)
    // The sound goes to the carrier the decoder has found when nothing stands out in what is heard (20 ppm are 280 Hz at 14 MHz,
    // where the 500 Hz channel takes 14 dB off, and 560 Hz at 28 MHz, where nothing is heard): the channel is turned by that much.
    private val cwNear = TonePicker(CW_DEC_SHIFT_HZ - CW_HALF_HZ, CW_DEC_SHIFT_HZ + CW_HALF_HZ, 10.0, rate = CW_RATE)
    /** How far from the marker the sound is taken, Hz. */
    private var cwAt = 0.0
    private var cwTurnRe = 1.0
    private var cwTurnIm = 0.0
    private var cwStRe = 1.0
    private var cwStIm = 0.0
    /** Blocks to wait before the sound may leave the marker: after tuning, and after something stood out there. */
    private var cwFresh = 0
    private var cwHold = 0
    // The tone at 10 kS/s played at 50 kS/s: drawn as a line from the last sample to the new one.
    private var cwLast = 0f
    private var cwNow = 0f
    private val cwRe = FloatArray(CW_BLOCK)
    private val cwIm = FloatArray(CW_BLOCK)
    private var cwN = 0
    private var cw: CwDecoder? = null
    private val cwSb = StringBuilder()
    /**
     * The Morse decoded in CW mode, its last [CW_KEEP] characters; empty in the other modes. Written on the receiver's
     * thread as a new string each time, so a screen may read it from any thread.
     */
    @Volatile var cwText = ""
        private set
    /** The CW speed, words a minute, once letters have come; null otherwise. */
    @Volatile var cwWpm: Double? = null
        private set

    // Notch state: one pole-zero pair per notch, at 250 kS/s, set again when a notch or the tuning moves.
    private var notchKey: DoubleArray? = null
    private var notchOff = Double.NaN
    private var nRe = DoubleArray(0)
    private var nIm = DoubleArray(0)
    private var nxRe = DoubleArray(0)
    private var nxIm = DoubleArray(0)
    private var nyRe = DoubleArray(0)
    private var nyIm = DoubleArray(0)

    private fun setNotches(list: DoubleArray, offset: Double) {
        notchKey = list
        notchOff = offset
        val inChannel = list.map { it - offset }.filter { kotlin.math.abs(it) < 120_000 }
        nRe = DoubleArray(inChannel.size) { cos(2 * PI * inChannel[it] / 250_000) }
        nIm = DoubleArray(inChannel.size) { sin(2 * PI * inChannel[it] / 250_000) }
        nxRe = DoubleArray(inChannel.size); nxIm = DoubleArray(inChannel.size)
        nyRe = DoubleArray(inChannel.size); nyIm = DoubleArray(inChannel.size)
    }

    /**
     * The notches on one 250 kS/s sample: y = x - e^jw x[-1] + r e^jw y[-1], a zero on the unit circle at the notch and
     * a pole just inside it, so only a few hundred hertz around it are taken away.
     */
    private fun notch(re: Float, im: Float, out: FloatArray) {
        var xr = re.toDouble()
        var xi = im.toDouble()
        for (k in nRe.indices) {
            val cr = nRe[k]
            val ci = nIm[k]
            val pr = nxRe[k] * cr - nxIm[k] * ci
            val pi = nxRe[k] * ci + nxIm[k] * cr
            val qr = nyRe[k] * cr - nyIm[k] * ci
            val qi = nyRe[k] * ci + nyIm[k] * cr
            val yr = xr - pr + NOTCH_R * qr
            val yi = xi - pi + NOTCH_R * qi
            nxRe[k] = xr; nxIm[k] = xi
            nyRe[k] = yr; nyIm[k] = yi
            xr = yr; xi = yi
        }
        out[0] = xr.toFloat(); out[1] = xi.toFloat()
    }
    private val notched = FloatArray(2)

    // Audio post-processing state.
    private var amAvg = 0f
    private var agc = 1f
    private var hpIn = 0f
    private var hpOut = 0f
    private var power = 0.0
    private var powerN = 0
    private val out = FloatArray(4096)
    private var outN = 0
    private val outS = FloatArray(4096)
    private var outSN = 0
    private val loudness = Loudness(AUDIO_RATE)

    // Digital voice: the DMR and dPMR decoders of the PMR446 tool, fed with this receiver's discriminator; their 8 kHz
    // voice is brought to the 50 kS/s audio and queued, then played in step with the samples coming in.
    private val digital = PmrChannel(0L, 0.0, false, allDigital = true) { e -> if (e is PmrEvent.Voice) queueVoice(e.pcm) else dvEvent?.invoke(e) }.also { c ->
        // AFC: each sync tells how far the carrier sits from where it is listened to; half of it is corrected at
        // once, so a radio a few kHz off (common at 446 MHz) still falls in the narrow channel filter.
        c.onCarrierOffset = { hz ->
            if (dvAfcOn) dvAfcHz = (dvAfcHz + 0.5 * hz).coerceIn(-DV_AFC_MAX, DV_AFC_MAX)
            // Locked once two syncs in a row find the carrier close: then the narrow filter.
            dvLockCount = if (kotlin.math.abs(hz) < 600) dvLockCount + 1 else 0
            dvLastSync = dvSamples
        }
    }
    /** Carrier offset followed in DMR/dPMR mode, Hz; back to 0 when the frequency or the mode changes. */
    @Volatile var dvAfcHz = 0.0
        private set
    internal var dvAfcOn = true
    private var dvLockCount = 0
    private var dvSamples = 0L
    private var dvLastSync = -1L
    /** On the carrier: the narrow channel filter is used; a second without a sync and it is wide again, to find it. */
    val dvLocked: Boolean get() = dvLockCount >= 2 && dvSamples - dvLastSync < 50_000
    private var afcRe = 1.0
    private var afcIm = 0.0
    /** DMR voice frames decoded without a bit error left, since the start. */
    val dvCleanFrames: Long get() = digital.cleanFrames
    /** What the digital decoders heard besides voice (calls, identities), for the screen. */
    @Volatile var dvEvent: ((PmrEvent) -> Unit)? = null
    private val dvBuf = FloatArray(AUDIO_RATE)
    private var dvWrite = 0
    private var dvRead = 0
    private var dvQueued = 0
    private val dvGain = 1.6f
    /**
     * Voice comes in bursts (a whole NXDN or dPMR frame, 40 to 80 ms, at once) and is played sample by sample: started
     * the instant the first burst lands, the queue runs dry just before each next one and the sound gaps. So after
     * each time it ran dry, playing waits [DV_PREBUF] samples for a cushion (issue #40).
     */
    private var dvPlaying = false
    private var dvWait = 0

    private var dvDropped = 0
    private var dvDropLogMs = 0L

    private fun queueVoice(pcm: FloatArray) {
        // 8 kHz to 50 kHz: linear interpolation, 6.25 output samples per input one.
        val n = pcm.size * AUDIO_RATE / 8_000
        for (j in 0 until n) {
            if (dvQueued >= dvBuf.size) {
                // Voice comes faster than it is played: said in the debug log (issue #26), at most every 2 s.
                dvDropped += n - j
                val now = System.currentTimeMillis()
                if (now - dvDropLogMs > 2_000) { dvDropLogMs = now; com.allnetworktools.util.DebugLog.w("DMR", "Listen: voice queue full, $dvDropped samples dropped"); dvDropped = 0 }
                break
            }
            val x = j * 8_000.0 / AUDIO_RATE
            val i = x.toInt()
            val f = (x - i).toFloat()
            val a = pcm[i]
            val b = pcm[minOf(i + 1, pcm.size - 1)]
            dvBuf[dvWrite] = a + (b - a) * f
            dvWrite = (dvWrite + 1) % dvBuf.size
            dvQueued++
        }
    }

    private fun lowPass(taps: Int, cutoff: Double): FloatArray {
        val raw = DoubleArray(taps) { i ->
            val m = i - (taps - 1) / 2.0
            val sinc = if (m == 0.0) 2 * cutoff else sin(2 * PI * cutoff * m) / (PI * m)
            sinc * (0.42 - 0.5 * cos(2 * PI * i / (taps - 1)) + 0.08 * cos(4 * PI * i / (taps - 1)))
        }
        val sum = raw.sum()
        return FloatArray(taps) { (raw[it] / sum).toFloat() }
    }

    fun feed(buf: ByteArray, len: Int) {
        val m = mode
        if (h2Mode != m) retuneStage2(m)
        val st = stationHz
        if (st != lastStationHz) { lastStationHz = st; fm.reset(); startOver() }
        val nl = notchesHz
        if (nl !== notchKey || offsetHz != notchOff) setNotches(nl, offsetHz)
        val step = -2 * PI * offsetHz / sampleRate
        if (step != lastStep) { lastStep = step; stRe = cos(step); stIm = sin(step); dvAfcHz = 0.0; dvLockCount = 0; startOver() }
        var i = 0
        var norm = 0
        val nb = blankerOn
        while (i + 1 < len) {
            var re = buf[i] / 128f
            var im = buf[i + 1] / 128f
            i += 2
            if (nb && !blanker.keep(re, im)) { re = 0f; im = 0f }
            // Mix the channel to zero.
            val mr = (re * phRe - im * phIm).toFloat()
            val mi = (re * phIm + im * phRe).toFloat()
            val nr = phRe * stRe - phIm * stIm
            phIm = phRe * stIm + phIm * stRe
            phRe = nr
            if (++norm == 1024) { norm = 0; val g = 1.0 / hypot(phRe, phIm); phRe *= g; phIm *= g }
            if (d0 == 1) { stage1(mr, mi, m); continue }
            // The first stage, over the last samples in a row; the filter reads the same both ways, so half the products.
            buf0Re[pos0] = mr; buf0Im[pos0] = mi
            if (++phase0 == d0) {
                phase0 = 0
                val n = h0.size
                val a = pos0 - n + 1
                var ar = 0f
                var ai = 0f
                for (k in 0 until n / 2) { val c = h0[k]; ar += c * (buf0Re[a + k] + buf0Re[pos0 - k]); ai += c * (buf0Im[a + k] + buf0Im[pos0 - k]) }
                if (n and 1 == 1) { val c = h0[n / 2]; ar += c * buf0Re[a + n / 2]; ai += c * buf0Im[a + n / 2] }
                stage1(ar, ai, m)
            }
            if (++pos0 == buf0Re.size) {
                val keep = h0.size - 1
                System.arraycopy(buf0Re, pos0 - keep, buf0Re, 0, keep); System.arraycopy(buf0Im, pos0 - keep, buf0Im, 0, keep)
                pos0 = keep
            }
        }
        if (outN > 0) { onAudio(out, outN); outN = 0 }
        if (outSN > 0) { stereoOut?.invoke(outS, outSN / 2); outSN = 0 }
    }

    /** One sample near 2 MS/s: every [e1]th makes one at 250 kS/s. */
    private fun stage1(mr: Float, mi: Float, m: ListenMode) {
        hist1Re[pos1] = mr; hist1Re[pos1 + h1.size] = mr
        hist1Im[pos1] = mi; hist1Im[pos1 + h1.size] = mi
        if (++pos1 == h1.size) pos1 = 0
        if (++phase1 < e1) return
        phase1 = 0
        var ar = 0f
        var ai = 0f
        for (k in h1.indices) { ar += h1[k] * hist1Re[pos1 + k]; ai += h1[k] * hist1Im[pos1 + k] }
        if (m == ListenMode.Wfm) measure(ar * ar + ai * ai, 2_500)
        if (nRe.isEmpty()) stage2(ar, ai, m) else { notch(ar, ai, notched); stage2(notched[0], notched[1], m) }
    }

    /**
     * The level shown and squelched on: the power of the channel as demodulated, [every] samples (10 ms) at a time. Broadcast
     * FM's channel is stage 1's; the narrow modes are measured after their own channel filter, so a weak narrow signal lifts
     * it above the noise instead of being lost in the 200 kHz around it.
     */
    private fun measure(p: Float, every: Int) {
        power += p
        if (++powerN >= every) {
            levelDb = 10 * log10((power / powerN).coerceAtLeast(1e-12))
            power = 0.0; powerN = 0
            squelchTick()
        }
    }

    /** One 50 kS/s sample through the NFM or AM channel filter [h], into [chOut]; its power measured. */
    private fun channel(re: Float, im: Float, h: FloatArray) {
        histCRe[posC] = re; histCRe[posC + CH_TAPS] = re
        histCIm[posC] = im; histCIm[posC + CH_TAPS] = im
        if (++posC == CH_TAPS) posC = 0
        var cr = 0f
        var ci = 0f
        for (k in 0 until CH_TAPS) { val c = h[k]; cr += c * histCRe[posC + k]; ci += c * histCIm[posC + k] }
        chOut[0] = cr; chOut[1] = ci
        measure(cr * cr + ci * ci, 500)
    }
    private val chOut = FloatArray(2)

    /** Another station, or another place in the band: what helps a weak one starts from nothing again. */
    private fun startOver() {
        nfmWeak.reset(); wfmWeak.reset()
        cwShift(0.0); cwFresh = CW_FRESH_BLOCKS; cwHold = 0
    }

    private fun retuneStage2(m: ListenMode) {
        h2Mode = m
        h1 = if (m == ListenMode.Wfm) h1Wide else h1Narrow
        h2 = lowPass(64, (if (m == ListenMode.Wfm) 100_000 else m.bandwidthHz.coerceAtLeast(3_200) / 2 + 1_500).toDouble() / 250_000)
        pos2 = 0; phase2 = 0
        hist2Re.fill(0f); hist2Im.fill(0f)
        fm.reset(); startOver()
        amAvg = 0f; agc = 1f
        power = 0.0; powerN = 0
        histCRe.fill(0f); histCIm.fill(0f); posC = 0
        voiceAudio = Biquad.butterworth(AUDIO_RATE.toDouble(), VOICE_AUDIO_HZ, 4, false)
        // Voice queued in DMR/dPMR mode is not for another mode (nor for a later return to it).
        dvQueued = 0; dvRead = 0; dvWrite = 0
        dvPlaying = false; dvWait = 0
        dvAfcHz = 0.0; dvLockCount = 0
        // A new decoder, its text started over, each time CW is chosen; none in the other modes.
        cw = if (m == ListenMode.Cw) {
            CwDecoder(CW_RATE, CW_DEC_SHIFT_HZ - CW_REACH_HZ, CW_DEC_SHIFT_HZ + CW_REACH_HZ, CW_DEC_SHIFT_HZ) { ch -> cwChar(ch) }
        } else null
        cwSb.setLength(0); cwText = ""; cwWpm = null; cwN = 0
        if (m == ListenMode.Usb || m == ListenMode.Lsb) {
            // A low-pass moved to the middle of the sideband (1.5 kHz above or below the carrier).
            val w = 2 * PI * 1_500.0 / 50_000 * (if (m == ListenMode.Usb) 1 else -1)
            ssbRe = FloatArray(SSB_TAPS) { (hSsb[it] * cos(w * it)).toFloat() }
            ssbIm = FloatArray(SSB_TAPS) { (hSsb[it] * sin(w * it)).toFloat() }
            histSRe.fill(0f); histSIm.fill(0f); posS = 0
            ssbMode = m
        }
    }

    private fun cwChar(ch: Char) {
        // No run of spaces: a pause between overs shows as one.
        if (ch == ' ' && (cwSb.isEmpty() || cwSb.last() == ' ')) return
        cwSb.append(ch)
        if (cwSb.length > 2 * CW_KEEP) cwSb.delete(0, cwSb.length - CW_KEEP)
        cwText = if (cwSb.length > CW_KEEP) cwSb.substring(cwSb.length - CW_KEEP) else cwSb.toString()
        cwWpm = cw?.wpm
    }

    /**
     * CW on one 50 kS/s sample of the channel: every fifth one makes a 10 kS/s sample, handed to the decoder, then
     * filtered and moved up by the beat oscillator for the sound, drawn between the 10 kS/s samples, one per 50 kS/s sample.
     */
    private fun cwSample(re: Float, im: Float) {
        histCdRe[posCd] = re; histCdRe[posCd + CW_DEC_TAPS] = re
        histCdIm[posCd] = im; histCdIm[posCd + CW_DEC_TAPS] = im
        if (++posCd == CW_DEC_TAPS) posCd = 0
        if (++phaseCw == AUDIO_RATE / CW_RATE) {
            phaseCw = 0
            var dr = 0f
            var di = 0f
            for (k in 0 until CW_DEC_TAPS) { dr += hCwDec[k] * histCdRe[posCd + k]; di += hCwDec[k] * histCdIm[posCd + k] }
            val hr = (dr * cwTurnRe - di * cwTurnIm).toFloat()
            val hi = (dr * cwTurnIm + di * cwTurnRe).toFloat()
            val hn = cwTurnRe * cwStRe - cwTurnIm * cwStIm
            cwTurnIm = cwTurnRe * cwStIm + cwTurnIm * cwStRe; cwTurnRe = hn
            histCwRe[posCw] = hr; histCwRe[posCw + CW_TAPS] = hr
            histCwIm[posCw] = hi; histCwIm[posCw + CW_TAPS] = hi
            if (++posCw == CW_TAPS) posCw = 0
            // The decoder's copy: the carrier, at 0 Hz here, comes out at CW_DEC_SHIFT_HZ.
            cwRe[cwN] = (dr * decRe - di * decIm).toFloat(); cwIm[cwN] = (dr * decIm + di * decRe).toFloat()
            val dn = decRe * decStRe - decIm * decStIm
            decIm = decRe * decStIm + decIm * decStRe; decRe = dn
            if (++cwN == CW_BLOCK) { cw?.let { it.feed(cwRe, cwIm, cwN); cwNear.feed(cwRe, cwIm, cwN); cwFollow(it.heard) }; cwN = 0 }
            var cr = 0f
            var ci = 0f
            for (k in 0 until CW_TAPS) { cr += hCw[k] * histCwRe[posCw + k]; ci += hCw[k] * histCwIm[posCw + k] }
            measure(cr * cr + ci * ci, 100)
            // The beat oscillator: the carrier, at 0 Hz here, comes out at CW_TONE_HZ.
            val tr = (cr * bfoRe - ci * bfoIm).toFloat()
            val nr = bfoRe * bfoStRe - bfoIm * bfoStIm
            bfoIm = bfoRe * bfoStIm + bfoIm * bfoStRe; bfoRe = nr
            if (++bfoNorm == 4096) {
                bfoNorm = 0
                val g = 1.0 / hypot(bfoRe, bfoIm); bfoRe *= g; bfoIm *= g
                val gd = 1.0 / hypot(decRe, decIm); decRe *= gd; decIm *= gd
                val gs = 1.0 / hypot(cwTurnRe, cwTurnIm); cwTurnRe *= gs; cwTurnIm *= gs
            }
            cwLast = cwNow; cwNow = tr
        }
        val y = cwLast + (cwNow - cwLast) * phaseCw / (AUDIO_RATE / CW_RATE).toFloat()
        // As in SSB: fast attack, slow release.
        if (kotlin.math.abs(y * agc) > 0.6f) agc *= 0.9f else agc *= 1.00003f
        agc = agc.coerceIn(1f, 50_000f)
        emit((y * agc).coerceIn(-1f, 1f))
    }

    /**
     * Where CW's sound is taken: at the marker as long as something is heard there, and for ten seconds after (a station between
     * two overs is never left for another, however strong); then at the carrier the decoder reads ([found], in its copy).
     */
    private fun cwFollow(found: Double?) {
        if (cwFresh > 0) { cwFresh--; return }
        if (cwNear.hz != null) { cwHold = CW_HOLD_BLOCKS; cwShift(0.0); return }
        if (cwHold > 0) { cwHold--; return }
        if (found == null) return
        val at = found - CW_DEC_SHIFT_HZ
        // Nearer than that it is in the 500 Hz heard already; a few hertz more or less are not worth a change of pitch.
        if (kotlin.math.abs(at) >= 200 && kotlin.math.abs(at - cwAt) > 4) cwShift(at)
    }

    private fun cwShift(hz: Double) {
        if (hz == cwAt) return
        cwAt = hz
        cwStRe = cos(2 * PI * hz / CW_RATE); cwStIm = -sin(2 * PI * hz / CW_RATE)
    }

    private var sqOpen = false
    /** Level readings (10 ms) since the signal was last over the threshold. */
    private var sqBelow = 0
    private var sqOver = 0
    private var sqGain = 0f

    /**
     * The squelch, at each reading of the level: open as soon as the threshold is passed; then a signal hovering around it no
     * longer chops the sound. Just under the threshold ([SQ_HYST_DB]) it stays open for a while, further down it shuts
     * after a short hold: shorter in FM, whose noise is loud once the carrier has gone, longer in SSB and CW, silent between
     * the words, and in digital voice, played a little late.
     */
    private fun squelchTick() {
        val sq = squelchDb ?: return
        if (levelDb >= sq) {
            // CW's 500 Hz let the noise jump in one reading: two in a row are asked for there.
            if (++sqOver >= (if (mode == ListenMode.Cw) 2 else 1)) { sqOpen = true; sqBelow = 0 }
            return
        }
        sqOver = 0
        if (!sqOpen) return
        val fm = mode == ListenMode.Nfm || mode == ListenMode.Wfm
        val hold = when {
            mode == ListenMode.Dv -> SQ_DV_TICKS
            levelDb >= sq - SQ_HYST_DB -> if (fm) SQ_NEAR_FM_TICKS else SQ_NEAR_TICKS
            mode == ListenMode.Usb || mode == ListenMode.Lsb || mode == ListenMode.Cw -> SQ_SLOW_TICKS
            fm -> SQ_FM_TICKS
            else -> SQ_FAST_TICKS
        }
        if (++sqBelow > hold) sqOpen = false
    }

    /** The squelch's gain for the next sample: 0 shut, 1 open, over 5 ms from one to the other so that it does not click. */
    private fun squelchGain(): Float {
        if (squelchDb == null) { sqGain = 1f; sqOpen = true; sqBelow = 0; return 1f }
        sqGain = if (sqOpen) minOf(1f, sqGain + SQ_RAMP) else maxOf(0f, sqGain - SQ_RAMP)
        return sqGain
    }

    /**
     * Every mode's sound goes out here (mono, stereo, digital voice): the squelch, then the boost, which works on whole
     * frames so both sides of a stereo frame get the same gain.
     */
    private fun emit(x: Float) {
        val v = x * squelchGain()
        loudness.process(v, v, boostDb)
        val so = stereoOut
        if (so != null) {
            outS[outSN++] = loudness.left; outS[outSN++] = loudness.right
            if (outSN == outS.size) { so(outS, outSN / 2); outSN = 0 }
            return
        }
        out[outN++] = loudness.left
        if (outN == out.size) { onAudio(out, outN); outN = 0 }
    }

    private fun emitStereo(l: Float, r: Float) {
        val so = stereoOut ?: return emit((l + r) * 0.5f)
        val g = squelchGain()
        loudness.process(g * l, g * r, boostDb)
        outS[outSN++] = loudness.left; outS[outSN++] = loudness.right
        if (outSN == outS.size) { so(outS, outSN / 2); outSN = 0 }
    }

    private fun stage2(re: Float, im: Float, m: ListenMode) {
        if (m == ListenMode.Wfm) {
            // Discriminator at 250 kS/s: the phase step is the instantaneous frequency.
            val dr = re * prevRe + im * prevIm
            val di = im * prevRe - re * prevIm
            prevRe = re; prevIm = im
            // ±75 kHz of deviation to ±1: the multiplex, made into stereo sound and RDS.
            val f = atan2(di, dr) * (250_000f / (2 * PI.toFloat() * 75_000f))
            val y = wfmWeak.push(re, im, f)
            if (fm.push(wfmWeak.late, y)) emitStereo(fm.left, fm.right)
            return
        }
        hist2Re[pos2] = re; hist2Re[pos2 + h2.size] = re
        hist2Im[pos2] = im; hist2Im[pos2 + h2.size] = im
        if (++pos2 == h2.size) pos2 = 0
        if (++phase2 < 5) return
        phase2 = 0
        var ar = 0f
        var ai = 0f
        for (k in h2.indices) { ar += h2[k] * hist2Re[pos2 + k]; ai += h2[k] * hist2Im[pos2 + k] }
        when (m) {
            ListenMode.Nfm -> {
                channel(ar, ai, hNfm)
                val cr = chOut[0]
                val ci = chOut[1]
                val dr = cr * prevRe + ci * prevIm
                val di = ci * prevRe - cr * prevIm
                prevRe = cr; prevIm = ci
                // ±5 kHz of deviation to full scale; a 300 Hz high-pass takes the sub-audible tones out, the low-pass the hiss.
                var f = nfmWeak.push(ar, ai, cr, ci, atan2(di, dr) * (50_000f / (2 * PI.toFloat()))) / 5_000f
                for (b in voiceAudio) f = b.filter(f)
                hpOut = 0.96f * (hpOut + f - hpIn); hpIn = f
                emit((hpOut * 0.8f).coerceIn(-1f, 1f))
            }
            ListenMode.Dv -> {
                // Back onto the carrier (AFC), then the 4FSK channel cut to ±DV_CUT Hz at 50 kS/s: stage 2 alone
                // lets noise in well beyond it.
                val w = -2 * PI * dvAfcHz / 50_000
                val nr = afcRe * cos(w) - afcIm * sin(w)
                afcIm = afcRe * sin(w) + afcIm * cos(w); afcRe = nr
                if (++afcNorm == 4096) { afcNorm = 0; val g = 1.0 / hypot(afcRe, afcIm); afcRe *= g; afcIm *= g }
                val xr = (ar * afcRe - ai * afcIm).toFloat()
                val xi = (ar * afcIm + ai * afcRe).toFloat()
                histDRe[posD] = xr; histDRe[posD + DV_TAPS] = xr
                histDIm[posD] = xi; histDIm[posD + DV_TAPS] = xi
                if (++posD == DV_TAPS) posD = 0
                dvSamples++
                val h = if (dvLocked) hDv else hDvWide
                var cr = 0f
                var ci = 0f
                for (k in h.indices) { cr += h[k] * histDRe[posD + k]; ci += h[k] * histDIm[posD + k] }
                measure(cr * cr + ci * ci, 500)
                val dr = cr * prevRe + ci * prevIm
                val di = ci * prevRe - cr * prevIm
                prevRe = cr; prevIm = ci
                // The discriminator in Hz goes to the DMR and dPMR decoders, which hand back voice (see [voice]).
                digital.pushFm(atan2(di, dr) * (50_000f / (2 * PI.toFloat())))
                // Between voice frames, silence: digital signalling played as FM is only a buzz.
                if (!dvPlaying && dvQueued > 0 && ++dvWait >= DV_PREBUF) dvPlaying = true
                if (!dvPlaying || dvQueued <= 0) {
                    if (dvQueued <= 0) { dvPlaying = false; dvWait = 0 }
                    emit(0f)
                } else { emit(dvBuf[dvRead] * dvGain); dvRead = (dvRead + 1) % dvBuf.size; dvQueued-- }
            }
            ListenMode.Cw -> cwSample(ar, ai)
            ListenMode.Am -> {
                channel(ar, ai, hAm)
                val env = sqrt(chOut[0] * chOut[0] + chOut[1] * chOut[1])
                amAvg += 0.002f * (env - amAvg)
                // The carrier level sets the gain: a constant loudness whatever the signal strength.
                var y = (env - amAvg) / amAvg.coerceAtLeast(1e-4f) * 0.7f
                // Airband and the like send nothing above the voice; a shortwave or medium wave broadcast keeps its treble.
                if (lastStationHz >= AM_VOICE_FROM_HZ) for (b in voiceAudio) y = b.filter(y)
                emit(y.coerceIn(-1f, 1f))
            }
            else -> {
                histSRe[posS] = ar; histSRe[posS + SSB_TAPS] = ar
                histSIm[posS] = ai; histSIm[posS + SSB_TAPS] = ai
                if (++posS == SSB_TAPS) posS = 0
                // Real part of the filtered analytic signal: the sideband, not shifted.
                var y = 0f
                for (k in 0 until SSB_TAPS) y += ssbRe[k] * histSRe[posS + SSB_TAPS - 1 - k] - ssbIm[k] * histSIm[posS + SSB_TAPS - 1 - k]
                // The real part holds half the power of the sideband.
                measure(2 * y * y, 500)
                // Fast attack, slow release: the loudest voices do not clip and the quiet ones come up.
                if (kotlin.math.abs(y * agc) > 0.6f) agc *= 0.9f else agc *= 1.00003f
                agc = agc.coerceIn(1f, 50_000f)
                emit((y * agc).coerceIn(-1f, 1f))
            }
        }
    }

    companion object {
        /** Pole radius of the notches: about 400 Hz wide at 250 kS/s. */
        private const val NOTCH_R = 0.99
        private const val DV_TAPS = 63
        private const val DV_CUT = 4_500.0
        private const val DV_CUT_WIDE = 6_500.0
        private const val DV_AFC_MAX = 5_000.0
        /** Digital voice held back before it is played, samples at 50 kS/s: 60 ms (issue #40). */
        internal const val DV_PREBUF = 3_000

        /** The most samples the first stage filters before it moves its tail back to the start of its buffer. */
        private const val PRE_BLOCK = 4096

        /** By how much the first stage divides the rate, for [d] in all: what leaves 8 to 12 for the next, 1 when it is not needed. */
        internal fun firstStage(d: Int): Int = if (d <= 12) 1 else (d downTo 2).firstOrNull { d % it == 0 && d / it in 8..12 } ?: 1

        /** How far under the threshold a signal keeps the squelch open for a while (1.5 s, 0.3 s in FM), in dB. */
        private const val SQ_HYST_DB = 2.0
        private const val SQ_NEAR_TICKS = 150
        private const val SQ_NEAR_FM_TICKS = 30
        /** Further down, how long it stays open, in readings of 10 ms: 0.1 s, 0.03 s in FM, 0.7 s in SSB and CW, 1 s in digital voice. */
        private const val SQ_FAST_TICKS = 10
        private const val SQ_SLOW_TICKS = 70
        private const val SQ_FM_TICKS = 3
        private const val SQ_DV_TICKS = 100
        private const val SQ_RAMP = 1f / 250

        fun dbGain(db: Float): Float = Math.pow(10.0, db / 20.0).toFloat()

        const val SAMPLE_RATE = 2_000_000
        /** Broadcast FM's channel filter: ±110 kHz keeps the stereo separation near 34 dB; wider, the 250 kS/s fold it back. */
        private const val WFM_CUT_HZ = 110_000.0
        const val AUDIO_RATE = 50_000
        private const val SSB_TAPS = 255
        /**
         * NFM and AM channel filters at 50 kS/s: their length, stop band (dB) and half widths (-6 dB), and NFM's sound low-pass.
         * Wide enough for a radio a few kHz off tune, without AFC (a dongle or HackRF 20-40 ppm off is 3-5 kHz at 156 or
         * 446 MHz): ±12 kHz keeps 5 kHz of deviation clean 6 kHz off; ±7 kHz keeps AM clean 5 kHz off and still shuts out the
         * carrier of the next 8.33 kHz airband channel.
         */
        private const val CH_TAPS = 63
        private const val CH_STOP_DB = 50.0
        private const val NFM_CUT_HZ = 12_000.0
        private const val AM_CUT_HZ = 7_000.0
        private const val VOICE_AUDIO_HZ = 3_400.0
        /** AM from here up is voice only. */
        private const val AM_VOICE_FROM_HZ = 30_000_000L
        /** CW: the rate it is filtered and decoded at, its half width, and the filters' lengths. */
        private const val CW_RATE = 10_000
        private const val CW_HALF_HZ = 250.0
        private const val CW_DEC_TAPS = 128
        /** Where the decoder's copy puts the carrier, and how far from it the decoder looks for one (Hz). */
        private const val CW_DEC_SHIFT_HZ = 2_500.0
        private const val CW_REACH_HZ = 2_000.0
        private const val CW_TAPS = 255
        /** 10 kS/s samples handed to the decoder at a time (about 50 ms). */
        private const val CW_BLOCK = 512
        /**
         * How many of them pass after tuning before the carriers found are those of the new place (2.5 s, two rounds of the tone
         * pickers), and how long the sound stays at the marker after a carrier there (10 s).
         */
        private const val CW_FRESH_BLOCKS = 49
        private const val CW_HOLD_BLOCKS = 196
        /** Characters of decoded Morse kept for the screens. */
        const val CW_KEEP = 200
    }
}
