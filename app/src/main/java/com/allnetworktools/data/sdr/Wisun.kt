package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * Wi-SUN FAN (smart meters, street lights) over the IEEE 802.15.4g SUN FSK PHY, receive only and keyless: the PHY
 * header (FCS type, whitening, length), PN9 whitening, the CRC-32 or CRC-16 FCS, the 802.15.4-2015 MAC header and the
 * Wi-SUN IEs: the frame type (UTT), and where the frame is not secured (PAN advertisements, their solicits, EAPOL) the
 * PAN IE, the network name, the PAN version and the EAP exchange. Secured frames are shown as such. Ported from
 * OnAir (GPL-3).
 */
object Wisun {
    const val SFD = 0x904E

    class Phr(val fcs2: Boolean, val whitened: Boolean, val length: Int)
    fun phr(v: Int) = Phr((v shr 12) and 1 != 0, (v shr 11) and 1 != 0, v and 0x7FF)

    /** PN9 whitening (x^9 + x^5 + 1, all ones, the first 9 outputs skipped as in OnAir), self-inverse. */
    fun whiten(d: ByteArray) {
        var r = 0x1FF
        fun step(): Int { val o = r and 1; val nb = (r xor (r shr 5)) and 1; r = (r shr 1) or (nb shl 8); return o }
        repeat(9) { step() }
        for (i in d.indices) { var v = 0; for (j in 0 until 8) v = v or (step() shl j); d[i] = (d[i].toInt() xor v).toByte() }
    }

    fun crc32(d: ByteArray, n: Int): Int {
        var c = -1
        for (i in 0 until n) { c = c xor (d[i].toInt() and 0xFF); repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 } }
        return c.inv()
    }

    fun fcsOk(p: ByteArray, fcs2: Boolean): Boolean {
        val n = p.size
        if (fcs2) { if (n < 3) return false; return Zigbee.crc16(p, n - 2) == ((p[n - 2].toInt() and 0xFF) or ((p[n - 1].toInt() and 0xFF) shl 8)) }
        if (n < 5) return false
        val f = (p[n - 4].toInt() and 0xFF) or ((p[n - 3].toInt() and 0xFF) shl 8) or ((p[n - 2].toInt() and 0xFF) shl 16) or ((p[n - 1].toInt() and 0xFF) shl 24)
        return crc32(p, n - 4) == f
    }

    fun uttName(t: Int) = when (t) {
        0 -> "PAN Advertisement"; 1 -> "PAN Advertisement Solicit"; 2 -> "PAN Configuration"; 3 -> "PAN Configuration Solicit"; 4 -> "Data"
        5 -> "Ack"; 6 -> "EAPOL"; 7 -> "LFN PAN Advertisement"; 8 -> "LFN PAN Advertisement Solicit"; 9 -> "LFN PAN Configuration"
        10 -> "LFN PAN Configuration Solicit"; 11 -> "LFN Time Sync"; 15 -> "Extended"; else -> "Frame type $t"
    }

    /** What a Wi-SUN frame says in the clear. */
    data class Frame(
        val utt: Int = -1, val secured: Boolean = false, val src: Long = 0, val dst: Long = 0, val panId: Int = -1,
        val netName: String? = null, val panSize: Int = -1, val routingCost: Int = -1, val panVersion: Int = -1,
        val rslDbm: Int? = null, val eap: String? = null, val ies: List<String> = emptyList(),
    ) {
        val kind get() = if (utt >= 0) uttName(utt) else "802.15.4"
    }

    private fun le16(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
    private fun le64(d: ByteArray, o: Int): Long { var v = 0L; for (i in 7 downTo 0) v = (v shl 8) or (d[o + i].toLong() and 0xFF); return v }

    /** An MPDU (FCS excluded): its header and IEs, or null when the header does not read. */
    fun parse(d: ByteArray): Frame? {
        val n = d.size
        if (n < 3) return null
        val fc = le16(d, 0)
        val secured = (fc shr 3) and 1 != 0
        val pc = (fc shr 6) and 1 != 0
        val seqSup = (fc shr 8) and 1 != 0
        val ieList = (fc shr 9) and 1 != 0
        val dm = (fc shr 10) and 3; val ver = (fc shr 12) and 3; val sm = (fc shr 14) and 3
        if (ver != 2 || dm == 1 || sm == 1) return null
        var i = 2
        if (!seqSup) i++
        val dA = dm != 0; val sA = sm != 0
        var hasDp = false; var hasSp = false
        when {
            !dA && !sA -> hasDp = pc
            dA && !sA -> hasDp = !pc
            !dA && sA -> hasSp = !pc
            dm == 3 && sm == 3 -> hasDp = !pc
            else -> { hasDp = true; hasSp = !pc }
        }
        var pan = -1; var dst = 0L; var src = 0L
        fun need(k: Int) = i + k <= n
        if (hasDp) { if (!need(2)) return null; pan = le16(d, i); i += 2 }
        if (dm == 2) { if (!need(2)) return null; dst = le16(d, i).toLong(); i += 2 } else if (dm == 3) { if (!need(8)) return null; dst = le64(d, i); i += 8 }
        if (hasSp) { if (!need(2)) return null; pan = le16(d, i); i += 2 }
        if (sm == 2) { if (!need(2)) return null; src = le16(d, i).toLong(); i += 2 } else if (sm == 3) { if (!need(8)) return null; src = le64(d, i); i += 8 }
        if (secured) {
            if (!need(5)) return null
            val sc = d[i].toInt() and 0xFF
            val kim = (sc shr 3) and 3
            i += 1 + (if ((sc shr 5) and 1 != 0) 0 else 4) + intArrayOf(0, 1, 5, 9)[kim]
            if (i > n) return null
        }
        var f = Frame(secured = secured, src = src, dst = dst, panId = pan)
        val ies = ArrayList<String>()
        var payloadIes = false
        if (ieList) {
            while (i + 2 <= n) {
                val ie = le16(d, i); val len = ie and 0x7F; val id = (ie shr 7) and 0xFF
                i += 2
                if (i + len > n) break
                when (id) {
                    0x2A -> if (len >= 1) {
                        val sub = d[i].toInt() and 0xFF
                        when (sub) {
                            0x01 -> { if (len >= 5) f = f.copy(utt = d[i + 1].toInt() and 0x0F); ies += "UTT" }
                            0x02 -> ies += "BT"
                            0x03 -> ies += "FC"
                            0x04 -> { if (len >= 2) f = f.copy(rslDbm = (d[i + 1].toInt() and 0xFF) - 174); ies += "RSL" }
                            0x09 -> ies += "EA"
                            else -> ies += "WH%02X".format(sub)
                        }
                    }
                    0x7E -> { i += len; payloadIes = true; break }
                    0x7F -> { i += len; break }
                    else -> ies += "H%02X".format(id)
                }
                i += len
            }
        }
        if (!secured && payloadIes) {
            while (i + 2 <= n) {
                val ie = le16(d, i); val len = ie and 0x7FF; val group = (ie shr 11) and 0x0F
                i += 2
                if (i + len > n) break
                when (group) {
                    0x4 -> {
                        var k = i
                        while (k + 2 <= i + len) {
                            val s = le16(d, k); k += 2
                            val lng = s shr 15 != 0
                            val l = if (lng) s and 0x7FF else s and 0xFF
                            val sub = if (lng) (s shr 11) and 0x0F else (s shr 8) and 0x7F
                            if (k + l > i + len) break
                            if (lng) ies += when (sub) { 1 -> "US"; 2 -> "BS"; else -> "WPL$sub" }
                            else when (sub) {
                                0x04 -> { if (l >= 5) f = f.copy(panSize = le16(d, k), routingCost = le16(d, k + 2)); ies += "PAN" }
                                0x05 -> { f = f.copy(netName = String(d, k, minOf(l, 32), Charsets.US_ASCII).filter { it.code in 32..126 }); ies += "NETNAME" }
                                0x06 -> { if (l >= 2) f = f.copy(panVersion = le16(d, k)); ies += "PANVER" }
                                0x07 -> ies += "GTKHASH"
                                0x08 -> ies += "POM"
                                else -> ies += "WP%02X".format(sub)
                            }
                            k += l
                        }
                    }
                    0x3 -> {
                        ies += "MPX"
                        val q = i
                        if (len >= 4 && (d[q].toInt() and 7) <= 1 && le16(d, q + 1) == 1 && (d[q + 3].toInt() and 0xFF) == 1 && len >= 8) {
                            val eapol = d[q + 5].toInt() and 0xFF
                            f = f.copy(eap = if (eapol == 0 && len >= 9) when (d[q + 8].toInt() and 0xFF) { 1 -> "EAP Request"; 2 -> "EAP Response"; 3 -> "EAP Success"; 4 -> "EAP Failure"; else -> "EAP" } else if (eapol == 3) "EAPOL-Key" else "EAPOL")
                        }
                    }
                    0xF -> { i += len; break }
                    else -> ies += "P${"%X".format(group)}"
                }
                i += len
            }
        }
        return f.copy(ies = ies)
    }

    // ---- test signal

    /** A PAN advertisement from [src] on [pan] named [name], with its UTT IE, as an MPDU with its CRC-32. */
    fun panAdvert(src: Long, pan: Int, name: String, panSize: Int, cost: Int): ByteArray {
        val o = ArrayList<Byte>()
        fun b(v: Int) { o += v.toByte() }
        fun h16(v: Int) { b(v); b(v shr 8) }
        // data frame, IE list, PAN ID compression off, frame version 2, sequence suppressed, source EUI-64, no destination
        h16(1 or (1 shl 8) or (1 shl 9) or (2 shl 12) or (3 shl 14))
        h16(pan)
        for (k in 0 until 8) b((src shr (8 * k)).toInt())
        // WH-IE UTT: sub-id 1, frame type 0, UFSI 3 bytes
        h16(5 or (0x2A shl 7)); b(0x01); b(0x00); b(0x11); b(0x22); b(0x33)
        h16(0 or (0x7E shl 7)) // HT1: payload IEs follow
        val wp = ArrayList<Byte>()
        fun wsub(sub: Int, data: ByteArray) { val s = (data.size and 0xFF) or ((sub and 0x7F) shl 8); wp += s.toByte(); wp += (s shr 8).toByte(); wp.addAll(data.toList()) }
        wsub(0x04, byteArrayOf(panSize.toByte(), (panSize shr 8).toByte(), cost.toByte(), (cost shr 8).toByte(), 0x02))
        wsub(0x05, name.toByteArray())
        h16((wp.size and 0x7FF) or (0x4 shl 11) or 0x8000); o.addAll(wp)
        val m = o.toByteArray()
        val c = crc32(m, m.size)
        return m + byteArrayOf(c.toByte(), (c shr 8).toByte(), (c shr 16).toByte(), (c shr 24).toByte())
    }

    /** The bits of a whole PPDU (preamble, SFD, PHR, whitened PSDU), as sent. */
    fun ppduBits(psdu: ByteArray, preambleBytes: Int = 8): IntArray {
        val out = ArrayList<Int>()
        repeat(preambleBytes * 8) { out += if (it % 2 == 0) 0 else 1 }
        for (k in 15 downTo 0) out += (SFD shr k) and 1
        val phr = (1 shl 11) or (psdu.size and 0x7FF)
        for (k in 15 downTo 0) out += (phr shr k) and 1
        val w = psdu.copyOf(); whiten(w)
        for (b in w) for (k in 0 until 8) out += (b.toInt() shr k) and 1
        return out.toIntArray()
    }
}

/** A frame heard: the channel's frequency, the bit rate, the level and what the MAC says. */
class WisunHeard(val hz: Long, val bitRate: Int, val rssiDb: Double, val frame: Wisun.Frame)

/**
 * Wi-SUN monitor for a 2 MS/s capture: the power of every 100 kHz channel from an FFT every 512 samples; a channel that
 * rises 10 dB over its floor opens a burst, which is mixed to 0 Hz, filtered and FM-demodulated, then read at 50 and
 * 100 kbit/s in both polarities from the SFD after the preamble; the PHR gives the length, whitening and FCS type.
 */
class WisunReceiver(private val centerHz: Long, private val spacingHz: Int = 100_000, private val onFrame: (WisunHeard) -> Unit) {
    private val rate = SAMPLE_RATE.toDouble()
    // the channels sit on whole multiples of the spacing from the centre (863.1 MHz + n × 100 kHz in Europe)
    private val nCh = 2 * (800_000 / spacingHz) + 1
    private val chOff = DoubleArray(nCh) { (it - nCh / 2).toDouble() * spacingHz }
    private val fft = Fft(FFT)
    private val fr = FloatArray(FFT); private val fi = FloatArray(FFT)
    private val win = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / (FFT - 1))).toFloat() }
    private val ringR = FloatArray(RING); private val ringI = FloatArray(RING)
    private var n = 0L
    private var fill = 0
    private val floorDb = DoubleArray(nCh) { -200.0 }
    private val startAt = LongArray(nCh) { -1 }
    private val quiet = IntArray(nCh)
    private val peakDb = DoubleArray(nCh)
    private val recent = HashMap<Int, Long>()
    private val lp = kaiserLowPass(63, WIDE_HZ / rate)
    /**
     * Each rate's channel filter at 400 kS/s, as wide as 2-FSK needs: 50 kbit/s with an index of 0.5 (±37 kHz) and of 1
     * with a carrier offset (±50 kHz), 100 kbit/s with an index of 0.5 (±75 kHz). A filter fitted to the signal, not
     * the channel spacing, gained 2 to 3 dB on the wider ones and 1.5 dB on the narrowest.
     */
    private val rates = listOf(35_000.0 to 50_000, 50_000.0 to 50_000, 80_000.0 to 100_000).map { (hz, br) -> br to kaiserLowPass(41, hz / (rate / DEC)) }
    @Volatile var frames = 0; private set

    fun feed(buf: ByteArray, len: Int) {
        val k = len / 2
        val re = FloatArray(k); val im = FloatArray(k)
        for (i in 0 until k) { re[i] = buf[2 * i] / 128f; im[i] = buf[2 * i + 1] / 128f }
        feedComplex(re, im, k)
    }

    fun feedComplex(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            ringR[(n and MASK).toInt()] = re[i]; ringI[(n and MASK).toInt()] = im[i]
            n++
            if (++fill == FFT) { fill = 0; block() }
        }
    }

    private fun block() {
        for (k in 0 until FFT) { val idx = ((n - FFT + k) and MASK).toInt(); fr[k] = ringR[idx] * win[k]; fi[k] = ringI[idx] * win[k] }
        fft.forward(fr, fi)
        val binHz = rate / FFT
        val ended = ArrayList<Triple<Int, Long, Double>>()
        for (c in 0 until nCh) {
            var p = 0.0; var cnt = 0
            val lo = ((chOff[c] - spacingHz * 0.35) / binHz).toInt(); val hi = ((chOff[c] + spacingHz * 0.35) / binHz).toInt()
            for (b in lo..hi) { val j = ((b % FFT) + FFT) % FFT; p += fr[j] * fr[j] + fi[j] * fi[j]; cnt++ }
            val db = 10 * log10(p / cnt + 1e-20)
            if (floorDb[c] < -199) floorDb[c] = db
            if (startAt[c] < 0) {
                if (db > floorDb[c] + 10) { startAt[c] = n - 2 * FFT; quiet[c] = 0; peakDb[c] = db }
                else floorDb[c] += (db - floorDb[c]) * (if (db < floorDb[c]) 0.2 else 0.01)
            } else {
                if (db < floorDb[c] + 6) {
                    if (++quiet[c] >= 2) { ended += Triple(c, startAt[c], peakDb[c]); startAt[c] = -1 }
                } else { quiet[c] = 0; if (db > peakDb[c]) peakDb[c] = db }
                if (startAt[c] >= 0 && n - startAt[c] > RING / 2) { ended += Triple(c, startAt[c], peakDb[c]); startAt[c] = -1 }
            }
            if (startAt[c] >= 0 && quiet[c] == 0 && db > peakDb[c]) peakDb[c] = db
        }
        // a strong burst also rises in the channels beside it: the strongest first, and a frame already read is not read again
        for ((c, s, db) in ended.sortedByDescending { it.third }) burst(c, s, n, db)
    }

    private fun burst(c: Int, from: Long, to: Long, db: Double) {
        if (to - from < 2000 || from < n - RING) return
        // To 0 Hz, filtered wide enough for the fastest rate, every 5th sample: 400 kS/s.
        val len = (to - from).toInt()
        val hr = FloatArray(lp.size); val hi = FloatArray(lp.size); var hp = 0
        val w = -2 * PI * chOff[c] / rate
        val m = len / DEC + 1
        val br = FloatArray(m); val bi = FloatArray(m)
        var nb = 0
        // The mixer: a phasor turned by w each sample, set right again every 1024.
        val wr = cos(w); val wi = sin(w)
        var or = 1.0; var oi = 0.0
        for (k in 0 until len) {
            val idx = ((from + k) and MASK).toInt()
            val cr = or.toFloat(); val sn = oi.toFloat()
            val nr = or * wr - oi * wi; oi = or * wi + oi * wr; or = nr
            if (k and 1023 == 1023) { val g = 1 / kotlin.math.hypot(or, oi); or *= g; oi *= g }
            hr[hp] = ringR[idx] * cr - ringI[idx] * sn; hi[hp] = ringR[idx] * sn + ringI[idx] * cr
            hp = (hp + 1) % lp.size
            if (k % DEC != 0) continue
            var yr = 0f; var yi = 0f; var q = hp
            for (t in lp.indices) { yr += hr[q] * lp[t]; yi += hi[q] * lp[t]; q++; if (q == lp.size) q = 0 }
            br[nb] = yr; bi[nb] = yi; nb++
        }
        // Then for each rate the channel it fills (2-FSK with an index up to 1, and a carrier offset), FM-demodulated.
        for ((bitRate, f) in rates) {
            val fr = FloatArray(f.size); val fi = FloatArray(f.size); var fp = 0
            val disc = FloatArray(nb)
            var lr = 0f; var li = 0f
            for (k in 0 until nb) {
                fr[fp] = br[k]; fi[fp] = bi[k]; fp = (fp + 1) % f.size
                var yr = 0f; var yi = 0f; var q = fp
                for (t in f.indices) { yr += fr[q] * f[t]; yi += fi[q] * f[t]; q++; if (q == f.size) q = 0 }
                val zr = yr * lr + yi * li; val zi = yi * lr - yr * li
                lr = yr; li = yi
                disc[k] = atan2(zi, zr)
            }
            if (read(disc, bitRate, chOff[c], db)) return
        }
    }

    /** Looks for the SFD at [bitRate] in both polarities and every sample phase; true when a frame was read. */
    private fun read(d: FloatArray, bitRate: Int, off: Double, db: Double): Boolean {
        val sps = rate / DEC / bitRate
        val step = sps.toInt().coerceAtLeast(1)
        for (ph in 0 until step) {
            val nb = ((d.size - ph) / sps).toInt()
            if (nb < 64) continue
            val v = FloatArray(nb)
            for (b in 0 until nb) { var s = 0f; val a = (ph + b * sps).toInt(); val e = minOf(d.size, (ph + (b + 1) * sps).toInt()); for (k in a until e) s += d[k]; v[b] = s }
            val mean = v.average().toFloat()
            for (inv in listOf(false, true)) {
                var reg = 0
                for (b in 0 until nb) {
                    val bit = if ((v[b] > mean) != inv) 1 else 0
                    reg = ((reg shl 1) or bit) and 0xFFFF
                    if (b >= 15 && Integer.bitCount(reg xor Wisun.SFD) <= 1) {
                        if (b + 16 >= nb) break
                        var phr = 0
                        for (k in 1..16) phr = (phr shl 1) or (if ((v[b + k] > mean) != inv) 1 else 0)
                        val h = Wisun.phr(phr)
                        if (h.length < 5 || h.length > 2047 || b + 16 + h.length * 8 >= nb) continue
                        val psdu = ByteArray(h.length)
                        val nbits = 8 * h.length
                        val hard = ByteArray(nbits) { if ((v[b + 17 + it] > mean) != inv) 1 else 0 }
                        fun build() {
                            SoftMend.packLsb(hard, 0, psdu, h.length)
                            if (h.whitened) Wisun.whiten(psdu)
                        }
                        build()
                        if (!Wisun.fcsOk(psdu, h.fcs2)) {
                            if (h.fcs2) continue
                            // The SFD matched: a frame that fails its FCS is mended from its least clear bits (the
                            // whitening flips the same bits whatever they are).
                            val margin = FloatArray(nbits) { kotlin.math.abs(v[b + 17 + it] - mean) }
                            if (SoftMend.mend(hard, margin, 0, nbits, SoftMend.Gate.Synced) { build(); Wisun.fcsOk(psdu, h.fcs2) } == 0) continue
                        }
                        val f = Wisun.parse(psdu.copyOf(psdu.size - if (h.fcs2) 2 else 4)) ?: continue
                        val key = psdu.contentHashCode()
                        recent.entries.removeAll { n - it.value > SAMPLE_RATE }
                        if (recent.put(key, n) != null) return true
                        frames++
                        onFrame(WisunHeard(centerHz + off.toLong(), bitRate, db, f))
                        return true
                    }
                }
            }
        }
        return false
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
        private const val FFT = 512
        private const val DEC = 5
        /** The first filter, at 2 MS/s before the decimation: wide enough for the fastest rate, it only keeps aliases out. */
        private const val WIDE_HZ = 110_000.0
        private const val RING = 1 shl 20
        private const val MASK = (RING - 1).toLong()
    }
}
