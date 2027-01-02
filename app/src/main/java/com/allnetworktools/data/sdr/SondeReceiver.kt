package com.allnetworktools.data.sdr

/**
 * All the radiosonde decoders at once on one capture of 2 MS/s tuned 500 kHz below the sonde: 50 kS/s for the RS41 and the DFM, 100 kS/s
 * for the M10 and the M20, 500 kS/s for the Horus balloons. The channels are open to a sonde some 10 kHz off (20 ppm of the radio's error
 * is 8): each decoder finds its carrier by itself, and a filter that cut into the sonde would cost more than the noise let in.
 */
class SondeReceiver(private val onFrame: (SondeFrame) -> Unit) {
    private val first = Decimator(4, 0.07, taps = 48)
    private val narrow = FloatDecimator(10, 16_000.0 / 500_000.0, 320)
    private val wide = FloatDecimator(5, 0.05)
    private val aRe = FloatArray(32768)
    private val aIm = FloatArray(32768)
    private val bRe = FloatArray(8192)
    private val bIm = FloatArray(8192)

    private val calibrations = Rs41Reader()
    private val rs41 = Rs41Demodulator(RATE / 40.0) { f -> calibrations.parse(f)?.let(onFrame) }
    private val dfmDecoder = DfmDecoder(onFrame)
    private val dfm = DfmDemodulator(RATE / 40.0) { dfmDecoder.frame(it) }
    private val meteomodem = MeteomodemDemodulator(RATE / 20.0) { f -> Meteomodem.parse(f)?.let { if (agrees(it)) onFrame(it) } }
    /** The last frame of each M10 or M20. */
    private val heard = HashMap<String, SondeFrame>()
    private val horus = HorusReceiver(onFrame)

    /** A mended frame is only believed from a sonde already heard, near where it was: else the next one has to say the same. */
    private fun agrees(f: SondeFrame): Boolean {
        val serial = f.serial ?: return false
        val before = heard.put(serial, f)
        if (heard.size > 64) heard.keys.retainAll(setOf(serial))
        if (!meteomodem.mended) return true
        if (before == null) return false
        return f.lat == null || f.lon == null || f.altitudeM == null || before.lat == null || before.lon == null || before.altitudeM == null ||
            !Sonde.far(before.lat, before.lon, before.altitudeM, f.lat, f.lon, f.altitudeM)
    }

    /** Takes the radio's bytes ([len] of them, 131 072 at the most): [buf] is free once it returns how many samples to [read]. */
    fun take(buf: ByteArray, len: Int): Int = first.process(buf, len, aRe, aIm, 0)

    fun read(count: Int) {
        val n = narrow.process(aRe, aIm, count, bRe, bIm)
        rs41.feed(bRe, bIm, n)
        dfm.feed(bRe, bIm, n)
        meteomodem.feed(bRe, bIm, wide.process(aRe, aIm, count, bRe, bIm))
        horus.feed(aRe, aIm, count)
    }

    companion object { const val RATE = 2_000_000 }
}
