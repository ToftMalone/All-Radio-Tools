package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What a hunted carrier was proven to be. */
enum class HuntKind(val label: String) { Dmr("DMR"), Tetra("TETRA") }

/**
 * One carrier of a hunt's step, brought to 0 Hz and down to 72 kHz as the samples come: [offHz] from the tuned
 * frequency, out of 8-bit I/Q at [rate]. A running sum over each output's share of input (any rate: the share is a
 * fraction) does the first cut; the proofs narrow it further.
 */
class HuntChannel(private val rate: Int, offHz: Double, private val wanted: Int) {
    val re = FloatArray(wanted)
    val im = FloatArray(wanted)
    var size = 0
        private set
    val full: Boolean get() = size >= wanted
    private val dw = -2 * PI * offHz / rate
    private var pr = 1.0
    private var pi = 0.0
    private val cr = cos(dw)
    private val ci = sin(dw)
    private val per = rate.toDouble() / OUT_RATE
    private var acc = 0.0
    private var sr = 0.0
    private var si = 0.0
    private var cnt = 0
    private var renorm = 0

    fun feed(buf: ByteArray, len: Int) {
        var i = 0
        while (i + 1 < len && size < wanted) {
            val x = buf[i].toDouble(); val y = buf[i + 1].toDouble()
            i += 2
            sr += x * pr - y * pi
            si += x * pi + y * pr
            cnt++
            val npr = pr * cr - pi * ci
            pi = pr * ci + pi * cr
            pr = npr
            if (++renorm == 4096) { renorm = 0; val m = sqrt(pr * pr + pi * pi); pr /= m; pi /= m }
            acc += 1.0
            if (acc >= per) {
                acc -= per
                re[size] = (sr / cnt / 128).toFloat(); im[size] = (si / cnt / 128).toFloat()
                size++
                sr = 0.0; si = 0.0; cnt = 0
            }
        }
    }

    companion object { const val OUT_RATE = 72_000 }
}

/**
 * Proves what a carrier found by the transmitter hunt is, from a fraction of a second of it: TETRA by its training
 * sequences (in step with its slots), DMR by its 48-bit sync patterns. As in OnAir's hunt, the channel is low-passed
 * just wider than the signal before the sync proof: a strong carrier or the radio's DC spike a few tens of kHz away
 * otherwise reaches the discriminator, and a clean DMR base station was never proven.
 */
object HuntProof {
    /** Samples at 72 kHz to capture for a proof (150 ms: five DMR bursts, ten TETRA slots). */
    const val SAMPLES = 10_800

    fun prove(re: FloatArray, im: FloatArray, n: Int): HuntKind? {
        if (n < 4096) return null
        val (cr, ci) = centred(re, im, n) ?: return null
        val (tr, ti) = lowpass(cr, ci, n, 13_500.0)
        if (TetraProof.count(tr, ti, n) >= 3) return HuntKind.Tetra
        if (dmr(cr, ci, n)) return HuntKind.Dmr
        return null
    }

    /**
     * The carrier moved onto 0 Hz: the hunt knows it to its 25 kHz cell only. The middle of the bins standing 6 dB
     * over the floor within ±20 kHz.
     */
    fun centred(re: FloatArray, im: FloatArray, n: Int): Pair<FloatArray, FloatArray>? {
        val size = 512
        val fft = Fft(size)
        val acc = DoubleArray(size)
        val r = FloatArray(size); val i2 = FloatArray(size)
        var blocks = 0
        var off = 0
        while (off + size <= n) {
            for (k in 0 until size) { val w = (0.5 - 0.5 * cos(2 * PI * k / size)).toFloat(); r[k] = re[off + k] * w; i2[k] = im[off + k] * w }
            fft.forward(r, i2)
            for (k in 0 until size) acc[k] += (r[k] * r[k] + i2[k] * i2[k]).toDouble()
            blocks++
            off += size / 2
        }
        if (blocks == 0) return null
        val binHz = HuntChannel.OUT_RATE.toDouble() / size
        val sorted = acc.copyOf().also { it.sort() }
        val floor = sorted[size / 4]
        var sw = 0.0; var s = 0.0
        val reach = (20_000 / binHz).toInt()
        for (b in -reach..reach) {
            val p = acc[(b + size) % size]
            if (p > 4 * floor) { sw += p; s += p * b * binHz }
        }
        if (sw <= 0) return null
        val shift = s / sw
        val w = -2 * PI * shift / HuntChannel.OUT_RATE
        val or = FloatArray(n); val oi = FloatArray(n)
        for (k in 0 until n) { val c = cos(w * k).toFloat(); val sn = sin(w * k).toFloat(); or[k] = re[k] * c - im[k] * sn; oi[k] = re[k] * sn + im[k] * c }
        return or to oi
    }

    /** A 31-tap Hamming-windowed sinc low-pass at [cutHz] (72 kHz). */
    fun lowpass(re: FloatArray, im: FloatArray, n: Int, cutHz: Double): Pair<FloatArray, FloatArray> {
        val fc = cutHz / HuntChannel.OUT_RATE
        val taps = 31
        val h = DoubleArray(taps) { i ->
            val m = i - (taps - 1) / 2.0
            val sn = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
            sn * (0.54 - 0.46 * cos(2 * PI * i / (taps - 1)))
        }
        val sum = h.sum()
        val or = FloatArray(n); val oi = FloatArray(n)
        for (i in 0 until n) {
            var ar = 0.0; var ai = 0.0
            for (k in 0 until taps) { val j = i - k; if (j >= 0) { ar += h[k] * re[j]; ai += h[k] * im[j] } }
            or[i] = (ar / sum).toFloat(); oi[i] = (ai / sum).toFloat()
        }
        return or to oi
    }

    /**
     * DMR: the channel low-passed to 6.9 kHz, FM-discriminated, at 24 kHz (5 samples a symbol), against the syncs; then,
     * if that finds none, the same averaged over each symbol (the matched filter of its 4FSK symbols), which leaves the
     * syncs whole and takes away most of the discriminator's noise, the strongest at high frequencies: proven some
     * 3 dB weaker.
     */
    fun dmr(re: FloatArray, im: FloatArray, n: Int): Boolean {
        val (lr, li) = lowpass(re, im, n, 0.55 * 12_500)
        val m = n / 3
        val f = FloatArray(m)
        var pr = lr[0]; var pi = li[0]
        for (k in 1 until m) {
            val xr = lr[3 * k]; val xi = li[3 * k]
            f[k] = atan2((xi * pr - xr * pi).toDouble(), (xr * pr + xi * pi).toDouble()).toFloat()
            pr = xr; pi = xi
        }
        if (dmrSyncs(f, m)) return true
        val sps = 5
        val g = FloatArray(m)
        var acc = 0f
        for (k in 0 until m) {
            acc += f[k]
            if (k >= sps) acc -= f[k - sps]
            // Centred on the symbol: the mean of k-4..k lands at k-2.
            if (k >= sps - 1) g[k - sps / 2] = acc / sps
        }
        return dmrSyncs(g, m)
    }

    private fun dmrSyncs(f: FloatArray, m: Int): Boolean {
        val sps = 5
        val len = 24 * sps
        val patterns = Dmr.SYNC.indices.map { s -> val sy = Dmr.syncSymbols(s); FloatArray(len) { sy[it / sps].toFloat() } }
        val pn = patterns.map { p -> val mean = p.average().toFloat(); val c = FloatArray(len) { p[it] - mean }; c to sqrt(c.sumOf { (it * it).toDouble() }) }
        var hits = 0
        var best = 0.0
        var lastHit = -10_000
        var k = 0
        while (k + len <= m) {
            var mean = 0.0
            for (j in 0 until len) mean += f[k + j]
            mean /= len
            var e = 0.0
            for (j in 0 until len) { val d = f[k + j] - mean; e += d * d }
            var top = 0.0
            if (e > 0) for ((p, norm) in pn) {
                var dot = 0.0
                for (j in 0 until len) dot += (f[k + j] - mean) * p[j]
                val r = abs(dot) / (sqrt(e) * norm)
                if (r > top) top = r
            }
            if (top >= 0.8 && k - lastHit > 24 * sps * 4) { hits++; lastHit = k }
            if (top > best) best = top
            k++
        }
        return hits >= 2 || best >= 0.9
    }
}
