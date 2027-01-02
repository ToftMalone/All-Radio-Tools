package com.allnetworktools.data.sdr

import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

enum class HfMode(val label: String, val slotS: Int) { Ft8("FT8", 15), Js8("JS8", 15), Wspr("WSPR", 120) }

/** A dial frequency where FT8 or WSPR is heard (USB). */
data class HfBand(val name: String, val mode: HfMode, val dialHz: Long)

object HfBands {
    val FT8 = listOf(
        HfBand("160 m", HfMode.Ft8, 1_840_000), HfBand("80 m", HfMode.Ft8, 3_573_000), HfBand("60 m", HfMode.Ft8, 5_357_000),
        HfBand("40 m", HfMode.Ft8, 7_074_000), HfBand("30 m", HfMode.Ft8, 10_136_000), HfBand("20 m", HfMode.Ft8, 14_074_000),
        HfBand("17 m", HfMode.Ft8, 18_100_000), HfBand("15 m", HfMode.Ft8, 21_074_000), HfBand("12 m", HfMode.Ft8, 24_915_000),
        HfBand("10 m", HfMode.Ft8, 28_074_000), HfBand("6 m", HfMode.Ft8, 50_313_000), HfBand("2 m", HfMode.Ft8, 144_174_000),
    )
    val WSPR = listOf(
        HfBand("160 m", HfMode.Wspr, 1_836_600), HfBand("80 m", HfMode.Wspr, 3_568_600), HfBand("40 m", HfMode.Wspr, 7_038_600),
        HfBand("30 m", HfMode.Wspr, 10_138_700), HfBand("20 m", HfMode.Wspr, 14_095_600), HfBand("17 m", HfMode.Wspr, 18_104_600),
        HfBand("15 m", HfMode.Wspr, 21_094_600), HfBand("12 m", HfMode.Wspr, 24_924_600), HfBand("10 m", HfMode.Wspr, 28_124_600),
        HfBand("6 m", HfMode.Wspr, 50_293_000), HfBand("2 m", HfMode.Wspr, 144_489_000),
    )
    /** JS8Call's dial frequencies (normal speed). */
    val JS8 = listOf(
        HfBand("160 m", HfMode.Js8, 1_842_000), HfBand("80 m", HfMode.Js8, 3_578_000), HfBand("40 m", HfMode.Js8, 7_078_000),
        HfBand("30 m", HfMode.Js8, 10_130_000), HfBand("20 m", HfMode.Js8, 14_078_000), HfBand("17 m", HfMode.Js8, 18_104_000),
        HfBand("15 m", HfMode.Js8, 21_078_000), HfBand("12 m", HfMode.Js8, 24_922_000), HfBand("10 m", HfMode.Js8, 28_078_000),
        HfBand("6 m", HfMode.Js8, 50_318_000), HfBand("2 m", HfMode.Js8, 144_178_000),
    )
    fun of(mode: HfMode) = when (mode) { HfMode.Ft8 -> FT8; HfMode.Js8 -> JS8; HfMode.Wspr -> WSPR }
}

/** The last [seconds] of complex samples at [rate], with the wall-clock time of the newest one. */
class SlotBuffer(val rate: Int, seconds: Int) {
    private val size = rate * seconds
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private var write = 0
    private var total = 0L
    @Volatile var newestMs = 0L; private set

    @Synchronized fun append(r: FloatArray, i: FloatArray, n: Int, nowMs: Long) {
        for (k in 0 until n) { re[write] = r[k]; im[write] = i[k]; if (++write == size) write = 0 }
        total += n
        newestMs = nowMs
    }

    /** [seconds] of samples from [fromMs]; null when they are not (or no longer) all held. */
    @Synchronized fun extract(fromMs: Long, seconds: Float): Pair<FloatArray, FloatArray>? {
        val n = (seconds * rate).toInt()
        val held = minOf(total, size.toLong()).toInt()
        // Index (counted back from the newest) of the sample at fromMs.
        val back = ((newestMs - fromMs) * rate / 1000).toInt()
        if (back > held || back < n) return null
        val outR = FloatArray(n)
        val outI = FloatArray(n)
        var idx = ((write - back) % size + size) % size
        for (k in 0 until n) { outR[k] = re[idx]; outI[k] = im[idx]; if (++idx == size) idx = 0 }
        return outR to outI
    }
}

/** 12 kS/s complex to the 375 S/s WSPR window: the 1500 Hz audio frequency moved to 0, ±170 Hz kept. */
class WsprFront {
    private val d1 = FloatDecimator(8, 600.0 / 12_000, 96)
    private val d2 = FloatDecimator(4, 170.0 / 1_500, 96)
    private var phase = 0.0
    private val step = -2 * PI * 1_500.0 / 12_000
    private var mr = FloatArray(0)
    private var mi = FloatArray(0)
    private var ar = FloatArray(0)
    private var ai = FloatArray(0)
    private var br = FloatArray(0)
    private var bi = FloatArray(0)

    /** Returns how many samples it wrote to [outR]/[outI] (there must be room for n / 32 + 1). */
    fun process(r: FloatArray, i: FloatArray, n: Int, outR: FloatArray, outI: FloatArray): Int {
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n); ar = FloatArray(n / 8 + 2); ai = FloatArray(n / 8 + 2) }
        for (k in 0 until n) {
            val c = cos(phase).toFloat()
            val s = sin(phase).toFloat()
            mr[k] = r[k] * c - i[k] * s
            mi[k] = r[k] * s + i[k] * c
            phase += step
            if (phase < -PI) phase += 2 * PI
        }
        val a = d1.process(mr, mi, n, ar, ai)
        if (br.size < a) { br = FloatArray(a + 2); bi = FloatArray(a + 2) }
        val b = d2.process(ar, ai, a, br, bi)
        br.copyInto(outR, 0, 0, b); bi.copyInto(outI, 0, 0, b)
        return b
    }
}

/**
 * FT8 and WSPR from the radio: 2.4 MS/s I/Q tuned a quarter of the rate below the dial, brought to 12 kS/s complex
 * (the USB passband at positive frequencies), kept by UTC slot, and decoded on a thread of its own once a slot is
 * over. Decodes come back through [onFt8] (JS8 too) or [onWspr], with the slot's start. [dialHz]: how far a radio's crystal
 * may move the band.
 */
class HfDigitalReceiver(
    val mode: HfMode,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onFt8: (Long, List<Ft8Decode>) -> Unit = { _, _ -> },
    private val onWspr: (Long, List<WsprSpot>) -> Unit = { _, _ -> },
    dialHz: Long = 0,
) {
    private val d1 = Decimator(2, 500_000.0 / SAMPLE_RATE, 32)
    private val d2 = FloatDecimator(25, 20_000.0 / 1_200_000, 128)
    private val d3 = FloatDecimator(4, 5_500.0 / 48_000, 96)
    private val blanker = StaticBlanker()
    private val wsprFront = WsprFront()
    private val buf12k = SlotBuffer(Ft8.SAMPLE_RATE, 17)
    private val buf375 = SlotBuffer(Wspr.RATE, 125)
    private val hashes = CallHashes()
    /** Kept from slot to slot: it remembers what it could not read yet. */
    private val reader = when (mode) { HfMode.Ft8 -> Ft8Slot(Ft8.CODE); HfMode.Js8 -> Ft8Slot(Js8.CODE); HfMode.Wspr -> null }
    private val drift = maxOf(50.0, dialHz * CRYSTAL)
    private val minHz = 100 - drift
    private val maxHz = minOf(3_000 + drift, EDGE_HZ)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "hf-digital").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private var lastSlot = -1L
    @Volatile var levelDb = -120.0; private set
    /** Decoding a slot right now. */
    @Volatile var busy = false; private set

    private val ar = FloatArray(140_000)
    private val ai = FloatArray(ar.size)
    private val br = FloatArray(ar.size / 25 + 8)
    private val bi = FloatArray(br.size)
    private var cr = FloatArray(br.size / 4 + 8)
    private var ci = FloatArray(cr.size)
    private val wr = FloatArray(cr.size / 32 + 8)
    private val wi = FloatArray(wr.size)

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val m = minOf(2 * ar.size, len - off)
            val a = d1.process(buf.copyOfRange(off, off + m), m, ar, ai, 0)
            feed12k(ar, ai, a, decimateFirst = true)
            off += m
        }
    }

    /** Complex samples at 1.2 MS/s ([decimateFirst]) or already at 12 kS/s (tests). */
    fun feed12k(r: FloatArray, i: FloatArray, n: Int, decimateFirst: Boolean = false) {
        if (!decimateFirst && cr.size < n) { cr = FloatArray(n); ci = FloatArray(n) }
        val xr = cr; val xi = ci
        val k = if (decimateFirst) d3.process(br, bi, d2.process(r, i, n, br, bi), xr, xi) else { r.copyInto(xr, 0, 0, n); i.copyInto(xi, 0, 0, n); n }
        if (k == 0) return
        var p = 0.0
        for (j in 0 until k) p += xr[j] * xr[j] + xi[j] * xi[j]
        levelDb = 10 * log10(p / k + 1e-12)
        blanker.process(xr, xi, k, xr, xi)
        val now = clock()
        if (mode != HfMode.Wspr) buf12k.append(xr, xi, k, now)
        else {
            var off = 0
            while (off < k) {
                val m = minOf(k - off, (wr.size - 2) * 32)
                val w = wsprFront.process(xr.copyOfRange(off, off + m), xi.copyOfRange(off, off + m), m, wr, wi)
                buf375.append(wr, wi, w, now)
                off += m
            }
        }
        check(now)
    }

    private fun check(now: Long) {
        val slotMs = mode.slotS * 1000L
        // Decoded once the slot is over (FT8) or the transmission is (WSPR: 116 s into the two minutes).
        val readyAfter = if (mode != HfMode.Wspr) slotMs else 116_000L
        val slot = (now - readyAfter) / slotMs * slotMs
        if (slot <= lastSlot || now - slot < readyAfter) return
        lastSlot = slot
        if (busy) return
        val samples = if (mode != HfMode.Wspr) buf12k.extract(slot, 15f) else buf375.extract(slot, 116f)
        samples ?: return
        busy = true
        worker.execute {
            try {
                when (mode) {
                    HfMode.Ft8 -> onFt8(slot, Ft8.decode(samples.first, samples.second, samples.first.size, hashes, minHz, maxHz, reader!!, slot / slotMs))
                    // JS8 frames shown as FT8 messages are: text, audio frequency, time offset, SNR.
                    HfMode.Js8 -> onFt8(slot, Js8.decode(samples.first, samples.second, samples.first.size, minHz, maxHz, reader!!, slot / slotMs).map { Ft8Decode(it.text, it.freqHz, it.dtS, it.snrDb) })
                    HfMode.Wspr -> onWspr(slot, Wspr.decode(samples.first, samples.second))
                }
            } catch (e: Throwable) {
                DebugLogSafe.e("HF", "decode failed: $e")
            } finally {
                busy = false
            }
        }
    }

    fun close() { worker.shutdownNow() }

    companion object {
        const val SAMPLE_RATE = 2_400_000
        /** A radio's crystal may be 20 ppm out: 280 Hz on 20 m, 1 kHz on 6 m, which moves the whole band. */
        private const val CRYSTAL = 20e-6
        /** Up to here the filters let the band through. */
        private const val EDGE_HZ = 5_400.0
    }
}

/** Logging that also works in unit tests (no Android log there). */
internal object DebugLogSafe {
    fun e(tag: String, msg: String) { runCatching { com.allnetworktools.util.DebugLog.e(tag, msg) } }
}
