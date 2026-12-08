package com.allnetworktools.data.sdr

/** What the DAB receiver reports, on its DSP thread. */
interface DabListener {
    /** The ensemble as known so far, each time it changes. */
    fun ensemble(e: DabEnsemble) {}
    /** An access unit of the programme being played. */
    fun au(data: ByteArray, off: Int, len: Int, format: DabAacFormat) {}
    fun label(text: String) {}
    fun slide(slide: DabSlide) {}
}

/** Reception figures for the screen. */
data class DabStats(
    val locked: Boolean,
    /** 0 (noise) to 1: how cleanly the carriers sit on the constellation. */
    val quality: Float,
    val offsetHz: Double,
    val clockPpm: Double,
    /** Share of FIBs with a right CRC over the last second, 0 to 1. */
    val ficOk: Float,
    val superframes: Int,
    val rsFixed: Int,
    val rsLost: Int,
    val ausOk: Int,
    val ausBad: Int,
    val format: DabAacFormat?,
)

/**
 * A DAB / DAB+ receiver at [Dab.SAMPLE_RATE]: the FIC always (the ensemble and its programmes), and the
 * sub-channel of the programme chosen with [play] as access units, text and pictures.
 */
class DabReceiver(private val listener: DabListener) {
    private val fic = DabFic()
    private val ofdm = DabOfdm(::frame).also { it.wantMsc = false }
    private var seen = -1
    private var known = DabEnsemble(null, null, null, emptyList(), emptyMap())
    @Volatile private var wanted: Int? = null
    private var playing: DabSubchannelDecoder? = null
    private var playingSid: Int? = null
    private val pad = DabPad({ listener.label(it) }, { listener.slide(it) })
    private var lastGood = 0
    private var lastBad = 0
    @Volatile var ficShare = 0f
        private set
    @Volatile private var resetAsked = false

    /** Synchronised on a DAB signal. */
    val locked: Boolean get() = ofdm.locked

    /** Plays the programme [sid] (null: none, the FIC alone is decoded). */
    fun play(sid: Int?) { wanted = sid }

    /** Starts over on a new frequency. */
    fun reset() { resetAsked = true }

    fun feed(buf: ByteArray, len: Int) {
        if (resetAsked) { resetAsked = false; ofdm.reset(); fic.reset(); seen = -1; known = DabEnsemble(null, null, null, emptyList(), emptyMap()); playing = null; playingSid = null; pad.reset(); lastGood = 0; lastBad = 0 }
        ofdm.feed(buf, len)
    }

    /** Complex samples (tests). */
    fun feed(re: FloatArray, im: FloatArray, n: Int) = ofdm.feed(re, im, n)

    fun stats(): DabStats {
        val p = playing
        return DabStats(ofdm.locked, if (ofdm.locked) ofdm.quality else 0f, ofdm.offsetHz, ofdm.clockPpm, ficShare,
            p?.superframes ?: 0, p?.rsFixed ?: 0, p?.rsLost ?: 0, p?.ausOk ?: 0, p?.ausBad ?: 0, p?.format)
    }

    /** Call about once a second: the FIC success over that time. */
    fun tick() {
        val g = fic.good - lastGood
        val b = fic.bad - lastBad
        lastGood = fic.good; lastBad = fic.bad
        ficShare = if (g + b > 0) g.toFloat() / (g + b) else 0f
    }

    private val sink = object : DabAudioSink {
        override fun au(data: ByteArray, off: Int, len: Int, format: DabAacFormat) = listener.au(data, off, len, format)
        override fun pad(xpad: ByteArray, off: Int, len: Int, fpad0: Int, fpad1: Int) = pad.process(xpad, off, len, fpad0, fpad1)
    }

    private fun frame(f: DabFrame) {
        fic.frame(f.fic)
        if (fic.version != seen) {
            seen = fic.version
            known = fic.ensemble()
            listener.ensemble(known)
        }
        choose()
        val dec = playing ?: return
        val msc = f.msc ?: return
        val off = dec.sub.startCu * Dab.CU_BITS
        for (c in 0 until Dab.CIFS_PER_FRAME) dec.cif(msc, c * Dab.CIF_BITS + off)
    }

    /** Opens the sub-channel of the programme asked for, once the FIC says where it is. */
    private fun choose() {
        val sid = wanted
        if (sid == null) {
            if (playing != null || playingSid != null) { playing = null; playingSid = null; pad.reset() }
            ofdm.wantMsc = false
            return
        }
        val e = known
        val svc = e.services.firstOrNull { it.sid == sid }
        val sub = svc?.subchannel?.let { e.subchannels[it] }
        if (sub == null || !svc.dabPlus || !sub.eep || sub.startCu + sub.sizeCu > Dab.CIF_CUS) {
            ofdm.wantMsc = false
            return
        }
        if (playingSid == sid && playing?.sub == sub) { ofdm.wantMsc = true; return }
        playing = runCatching { DabSubchannelDecoder(sub, sink) }.getOrNull()
        playingSid = sid
        pad.reset()
        pad.motApp = svc.slideshowApp ?: 12
        ofdm.wantMsc = playing != null
    }
}
