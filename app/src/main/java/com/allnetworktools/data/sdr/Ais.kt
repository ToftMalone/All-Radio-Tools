package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import com.allnetworktools.R
import com.allnetworktools.util.S

/** One decoded AIS message, reduced to what the app shows. Fields a message type does not carry stay null. */
data class AisMessage(
    val type: Int,
    val mmsi: Int,
    val lat: Double? = null,
    val lon: Double? = null,
    val sogKn: Double? = null,
    val cogDeg: Double? = null,
    val heading: Int? = null,
    val navStatus: Int? = null,
    val name: String? = null,
    val callsign: String? = null,
    val shipType: Int? = null,
    val destination: String? = null,
    /** Aid to navigation (buoy, light…) or coastal base station, which are not ships. */
    val aid: Boolean = false,
    val base: Boolean = false,
    /** Its CRC only passed once a few bits were changed, or it says what no station should: one in a thousand or so is wrong, or was never sent. */
    val doubtful: Boolean = false,
)

/** Automatic Identification System (ITU-R M.1371): message layouts, 6-bit text and lookups. */
object Ais {
    private fun u(b: ByteArray, from: Int, len: Int): Int {
        var v = 0
        for (i in from until from + len) v = (v shl 1) or b[i].toInt()
        return v
    }

    private fun s(b: ByteArray, from: Int, len: Int): Int {
        val v = u(b, from, len)
        return if (v and (1 shl (len - 1)) != 0) v - (1 shl len) else v
    }

    /** 6-bit characters: 0–31 are '@'…'_', 32–63 are ' '…'?'. Trailing '@' and spaces are padding. */
    private fun text(b: ByteArray, from: Int, chars: Int): String? {
        val sb = StringBuilder()
        for (i in 0 until chars) {
            val v = u(b, from + 6 * i, 6)
            sb.append(if (v < 32) (v + 64).toChar() else v.toChar())
        }
        val t = sb.toString().trimEnd('@', ' ')
        return t.takeIf { it.isNotEmpty() && !t.all { c -> c == '@' } }
    }

    private fun lat(raw: Int) = if (raw == 91 * 600_000) null else (raw / 600_000.0).takeIf { it in -90.0..90.0 }
    private fun lon(raw: Int) = if (raw == 181 * 600_000) null else (raw / 600_000.0).takeIf { it in -180.0..180.0 }

    /**
     * The message bits from the bits as sent: like any HDLC frame, AIS sends each byte least significant bit first
     * (ITU-R M.1371 annex 2), so every group of eight is put back the other way round.
     */
    fun fromAir(air: ByteArray, n: Int): ByteArray = ByteArray(n) { i ->
        val j = (i and 7.inv()) + 7 - (i and 7)
        if (j < n) air[j] else air[i]
    }

    /** [b] holds one bit per byte (0 or 1), in message order, without the CRC. */
    fun decode(b: ByteArray, n: Int): AisMessage? {
        if (n < 38) return null
        val type = u(b, 0, 6)
        val mmsi = u(b, 8, 30)
        if (mmsi == 0) return null
        return when (type) {
            1, 2, 3 -> if (n < 137) null else {
                val sog = u(b, 50, 10)
                val cog = u(b, 116, 12)
                val hdg = u(b, 128, 9)
                AisMessage(
                    type, mmsi, lat(s(b, 89, 27)), lon(s(b, 61, 28)),
                    sog.takeIf { it < 1023 }?.let { it / 10.0 }, cog.takeIf { it < 3600 }?.let { it / 10.0 }, hdg.takeIf { it < 360 },
                    u(b, 38, 4),
                )
            }
            18, 19 -> if (n < 133) null else {
                val sog = u(b, 46, 10)
                val cog = u(b, 112, 12)
                val hdg = u(b, 124, 9)
                AisMessage(
                    type, mmsi, lat(s(b, 85, 27)), lon(s(b, 57, 28)),
                    sog.takeIf { it < 1023 }?.let { it / 10.0 }, cog.takeIf { it < 3600 }?.let { it / 10.0 }, hdg.takeIf { it < 360 },
                    name = if (type == 19 && n >= 263) text(b, 143, 20) else null,
                    shipType = if (type == 19 && n >= 271) u(b, 263, 8).takeIf { it > 0 } else null,
                )
            }
            5 -> if (n < 302) null else AisMessage(
                type, mmsi, callsign = text(b, 70, 7), name = text(b, 112, 20), shipType = u(b, 232, 8).takeIf { it > 0 },
                destination = if (n >= 422) text(b, 302, 20) else null,
            )
            24 -> when (u(b, 38, 2)) {
                0 -> if (n < 160) null else AisMessage(type, mmsi, name = text(b, 40, 20))
                1 -> if (n < 132) null else AisMessage(type, mmsi, callsign = text(b, 90, 7), shipType = u(b, 40, 8).takeIf { it > 0 })
                else -> null
            }
            21 -> if (n < 219) null else AisMessage(type, mmsi, lat(s(b, 192, 27)), lon(s(b, 164, 28)), name = text(b, 43, 20), aid = true)
            4 -> if (n < 134) null else AisMessage(type, mmsi, lat(s(b, 107, 27)), lon(s(b, 79, 28)), base = true)
            else -> null
        }
    }

    /** How many bits the messages the app shows have, by type. */
    internal fun lengths(type: Int): IntRange = when (type) {
        1, 2, 3, 4, 18 -> 168..168
        5 -> 424..424
        19 -> 312..312
        21 -> 272..360
        24 -> 160..168
        else -> IntRange.EMPTY
    }

    /**
     * Whether a station could have said the [n] bits in [b] (as [decode] takes them). One row of noise in 65 536 passes the CRC, and a receiver left
     * running meets that many: of those that pass, this turns nearly all away.
     */
    internal fun possible(b: ByteArray, n: Int): Boolean {
        val type = u(b, 0, 6)
        if (n % 8 != 0 || n !in lengths(type)) return false
        fun place(lon: Int, lat: Int) = abs(s(b, lon, 28)) <= 181 * 600_000 && abs(s(b, lat, 27)) <= 91 * 600_000
        fun course(at: Int) = u(b, at, 12) <= 3600 && u(b, at + 12, 9).let { it < 360 || it == 511 }
        // Once a text's padding has begun there is only padding.
        fun words(at: Int, chars: Int): Boolean {
            var k = 0
            while (k < chars && u(b, at + 6 * k, 6) != 0) k++
            while (k < chars && u(b, at + 6 * k, 6).let { it == 0 || it == 32 }) k++
            return k == chars
        }
        val mmsi = u(b, 8, 30)
        // Ships by their country, distress beacons (970, 972, 974), and the boats of a ship.
        val ship = mmsi / 1_000_000 in 200..799 || mmsi / 1_000_000 in 970..974 || mmsi / 10_000_000 == 98
        return when (type) {
            1, 2, 3 -> ship && place(61, 89) && course(116) && u(b, 145, 3) == 0
            4 -> mmsi / 10_000 in 200..799 && u(b, 52, 4) <= 12 && u(b, 61, 5) <= 24 && u(b, 66, 6) <= 60 && u(b, 72, 6) <= 60 && place(79, 107)
            5 -> ship && u(b, 232, 8) <= 99 && u(b, 274, 4) <= 12 && u(b, 283, 5) <= 24 && u(b, 288, 6) <= 60 &&
                words(70, 7) && words(112, 20) && words(302, 20)
            18 -> ship && place(57, 85) && course(112)
            19 -> ship && place(57, 85) && course(112) && words(143, 20) && u(b, 263, 8) <= 99
            21 -> mmsi / 10_000 in 99_200..99_799 && place(164, 192) && words(43, 20)
            24 -> ship && if (u(b, 38, 2) == 0) words(40, 20) else n == 168 && u(b, 38, 2) == 1 && u(b, 40, 8) <= 99 && words(90, 7)
            else -> false
        }
    }

    fun shipTypeName(t: Int): String? = when (t) {
        in 20..29 -> S(R.string.hovercraft)
        30 -> S(R.string.fishing); 31, 32 -> S(R.string.towing); 33 -> S(R.string.dredging); 34 -> S(R.string.diving); 35 -> S(R.string.military); 36 -> S(R.string.sailing); 37 -> S(R.string.pleasure_craft)
        in 40..49 -> S(R.string.high_speed_craft)
        50 -> S(R.string.pilot); 51 -> S(R.string.search_and_rescue); 52 -> S(R.string.tug); 53 -> S(R.string.port_tender); 54 -> S(R.string.anti_pollution)
        55 -> S(R.string.law_enforcement); 58 -> S(R.string.medical)
        in 60..69 -> S(R.string.passenger)
        in 70..79 -> S(R.string.cargo)
        in 80..89 -> S(R.string.tanker)
        in 90..99 -> S(R.string.other)
        else -> null
    }

    fun navStatusName(s: Int): String? = when (s) {
        0 -> S(R.string.under_way); 1 -> S(R.string.at_anchor); 2 -> S(R.string.not_under_command); 3 -> S(R.string.restricted_manoeuvrability); 4 -> S(R.string.constrained_by_draught)
        5 -> S(R.string.moored); 6 -> S(R.string.aground); 7 -> S(R.string.fishing_2); 8 -> S(R.string.under_sail)
        else -> null
    }

    /** Flag state from the Maritime Identification Digits at the start of a ship's MMSI (the common ones). */
    fun country(mmsi: Int): String? = when (mmsi / 1_000_000) {
        226, 227, 228 -> S(R.string.france); 232, 233, 234, 235 -> S(R.string.united_kingdom); 211, 218 -> S(R.string.germany); 244, 245, 246 -> S(R.string.netherlands)
        205 -> S(R.string.belgium); 224, 225 -> S(R.string.spain); 247 -> S(R.string.italy); 263, 255 -> S(R.string.portugal); 219, 220 -> S(R.string.denmark); 257, 258, 259 -> S(R.string.norway)
        265, 266 -> S(R.string.sweden); 230 -> S(R.string.finland); 250 -> S(R.string.ireland); 237, 239, 240, 241 -> S(R.string.greece); 215, 248, 249, 256 -> S(R.string.malta)
        636, 637 -> S(R.string.liberia); 351, 352, 353, 354, 355, 356, 357, 370, 371, 372, 373 -> S(R.string.panama); 538 -> S(R.string.marshall_islands)
        209, 210, 212 -> S(R.string.cyprus); 253 -> S(R.string.luxembourg); 201 -> S(R.string.albania); 203 -> S(R.string.austria); 272 -> S(R.string.ukraine)
        273 -> S(R.string.russia); 271 -> S(R.string.turkey); 308, 309, 311 -> S(R.string.bahamas); 338, 366, 367, 368, 369 -> S(R.string.united_states); 412, 413, 414 -> S(R.string.china)
        else -> null
    }
}

/** What is known about one vessel or aid, built from successive messages. */
class Vessel(val mmsi: Int) {
    var name: String? = null
    var callsign: String? = null
    var shipType: Int? = null
    var destination: String? = null
    var navStatus: Int? = null
    var lat: Double? = null
    var lon: Double? = null
    var sogKn: Double? = null
    var cogDeg: Double? = null
    var heading: Int? = null
    var aid = false
    var base = false
    var messages = 0
    var lastSeenMs = 0L
    /** When it was at [lat] and [lon]. */
    var placedMs = 0L
}

class AisTracker {
    val vessels = LinkedHashMap<Int, Vessel>()
    /** The last doubtful message of a ship not on the map, or that puts a ship where it cannot have got to: kept until a second one agrees. */
    private val alone = HashMap<Int, Pair<AisMessage, Long>>()

    fun update(m: AisMessage, nowMs: Long) {
        val v = vessels[m.mmsi]
        // One of those may name a ship that does not exist, or make one leap across the map.
        if (m.doubtful && (v == null || far(v.lat, v.lon, v.placedMs, m, nowMs))) {
            val (other, thenMs) = alone.put(m.mmsi, m to nowMs) ?: return
            if (far(other.lat, other.lon, thenMs, m, nowMs)) return
            if (v == null) take(other, thenMs)
        }
        alone -= m.mmsi
        take(m, nowMs)
    }

    private fun take(m: AisMessage, nowMs: Long) {
        val v = vessels.getOrPut(m.mmsi) { Vessel(m.mmsi) }
        v.messages++
        v.lastSeenMs = nowMs
        m.name?.let { v.name = it }
        m.callsign?.let { v.callsign = it }
        m.shipType?.let { v.shipType = it }
        m.destination?.let { v.destination = it }
        m.navStatus?.let { v.navStatus = it }
        if (m.lat != null && m.lon != null) {
            v.lat = m.lat; v.lon = m.lon; v.placedMs = nowMs
            v.sogKn = m.sogKn; v.cogDeg = m.cogDeg; v.heading = m.heading
        }
        if (m.aid) v.aid = true
        if (m.base) v.base = true
    }

    /** Whether a ship would have to go faster than 60 knots from where it was to where [m] says it is, half a mile aside. */
    private fun far(lat: Double?, lon: Double?, thenMs: Long, m: AisMessage, nowMs: Long): Boolean {
        if (lat == null || lon == null || m.lat == null || m.lon == null) return false
        val north = 60 * (m.lat - lat)
        val east = 60 * ((m.lon - lon + 540) % 360 - 180) * cos(Math.toRadians(lat))
        return hypot(north, east) > 0.5 + maxOf(0L, nowMs - thenMs) / 60_000.0
    }

    /** Vessels not heard for 30 minutes (class A ships report every 2–10 s moving, 3 min at anchor) are forgotten. */
    fun prune(nowMs: Long) {
        vessels.values.removeAll { nowMs - it.lastSeenMs > 30 * 60_000 }
        alone.values.removeAll { nowMs - it.second > 30 * 60_000 }
    }
}

/** Shifts a channel [offsetHz] from the centre to 0 Hz, low-passes it and decimates. */
class ChannelDown(offsetHz: Double, fs: Double, decim: Int, cutoff: Double, taps: Int) {
    private val inc = -2 * PI * offsetHz / fs
    private var phase = 0.0
    private val dec = FloatDecimator(decim, cutoff, taps)
    private var tr = FloatArray(0)
    private var ti = FloatArray(0)

    fun process(re: FloatArray, im: FloatArray, n: Int, outRe: FloatArray, outIm: FloatArray): Int {
        if (tr.size < n) { tr = FloatArray(n); ti = FloatArray(n) }
        // Turned on from one sample to the next, and set right at every call: a sine and a cosine a sample cost more than the filter.
        val turnRe = cos(inc); val turnIm = sin(inc)
        var c = cos(phase); var s = sin(phase)
        for (i in 0 until n) {
            tr[i] = (re[i] * c - im[i] * s).toFloat()
            ti[i] = (re[i] * s + im[i] * c).toFloat()
            val t = c * turnRe - s * turnIm; s = c * turnIm + s * turnRe; c = t
        }
        phase = (phase + n * inc) % (2 * PI)
        return dec.process(tr, ti, n, outRe, outIm)
    }
}

/**
 * HDLC deframer: NRZI-decoded bits in, frames with a valid CRC-16 out as one bit per byte (CRC removed). [maxBits]
 * bounds a frame: 1200 is plenty for AIS; an AX.25 frame with eight repeaters and 256 bytes of text needs about 2700.
 *
 * Fed line levels with [level] instead, it also keeps how sure each level was. A frame whose CRC fails is then tried
 * again with its least certain levels flipped, one, then two at a time (as Dire Wolf does): a weak signal mostly loses a
 * frame to one or two marginal bits, and those are the ones a noise spike nudged across the decision threshold. One level
 * flips two decoded bits through NRZI and can move the bit stuffing, so the frame is decoded afresh from the levels.
 * Only levels close to the threshold are suspects, and the frame must keep its length: at most 27 tries, so a corrupt
 * frame has about one chance in 2400 of passing the CRC, and the callers' own checks (AX.25 addresses, AIS message
 * sizes) turn away nearly all of those.
 */
class Hdlc(
    private val maxBits: Int = 1200,
    /** G3RUH 9600 baud: after NRZI each bit is descrambled (x^17 + x^12 + 1) before HDLC. */
    private val scrambled: Boolean = false,
    private val onFrame: (ByteArray, Int) -> Unit,
) {
    private var sreg = 0
    private val buf = ByteArray(maxBits)
    private var n = 0
    private var ones = 0
    private var inFrame = false

    // Soft mode: the line levels of the frame being read and how sure each was, in a ring indexed by level count.
    private val ring = 1 shl (32 - Integer.numberOfLeadingZeros(maxBits * 5 / 4 + 64))
    private var levels: ByteArray? = null
    private var sure: FloatArray? = null
    private var raw = 0L
    private var lastLevel = 0
    /** Index of the first level after the opening flag. */
    private var frameStart = -1L
    private val tmp = ByteArray(maxBits)
    private val pick = IntArray(WEAK)
    private var conf = FloatArray(0)

    /** Frames that passed only after mending. */
    var mended = 0
        private set

    /** One line level (before NRZI) and how far it was from the decision threshold, in any unit (only compared). */
    fun level(lv: Int, confidence: Float) {
        if (levels == null) { levels = ByteArray(ring); sure = FloatArray(ring) }
        val i = (raw and (ring - 1).toLong()).toInt()
        levels!![i] = lv.toByte()
        sure!![i] = confidence
        val b0 = if (lv == lastLevel) 1 else 0 // NRZI: no change is a 1
        lastLevel = lv
        val b = if (scrambled) b0 xor ((sreg shr 11) and 1) xor ((sreg shr 16) and 1) else b0
        if (scrambled) sreg = (sreg shl 1) or b0
        step(b)
        raw++
    }

    fun bit(b: Int) = step(b)

    private fun step(b: Int) {
        if (b == 1) {
            if (++ones > 6) { inFrame = false; n = 0; return } // abort
            if (inFrame) { if (n < maxBits) buf[n++] = 1 else { inFrame = false; n = 0 } }
            return
        }
        when (ones) {
            5 -> { ones = 0; return } // stuffed zero
            6 -> { // flag 0 111111 0: its leading zero and six ones were appended to the frame
                if (inFrame && n >= 7) { n -= 7; if (!check() && levels != null && mending && SoftMend.enabled) mend(raw - 8, n) }
                inFrame = true; n = 0; ones = 0; frameStart = raw + 1; return
            }
        }
        ones = 0
        if (inFrame) { if (n < maxBits) buf[n++] = 0 else { inFrame = false; n = 0 } }
    }

    private fun crcOk(b: ByteArray, len: Int): Boolean {
        var crc = 0xFFFF
        for (i in 0 until len) crc = if ((crc xor b[i].toInt()) and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
        return crc == 0xF0B8
    }

    private fun check(): Boolean {
        if (n < MIN_BITS || !crcOk(buf, n)) return false
        SdrHealth.good()
        onFrame(buf, n - 16)
        return true
    }

    /** Levels [frameStart, lastIdx] hold the frame (the level before frameStart ends the opening flag). */
    private fun mend(lastIdx: Long, hardBits: Int) {
        val first = frameStart
        val count = lastIdx - first + 1
        // Descrambling looks 17 bits back, so the levels before the frame are needed too.
        val back = if (scrambled) 19 else 1
        if (first < back || count < MIN_BITS || count > maxBits * 5 / 4 || raw - first + back >= ring) return
        val lv = levels!!
        val sr = sure!!
        val mask = (ring - 1).toLong()
        // Mending is for a real frame with a few marginal levels, not for noise between two chance flags: most levels
        // must sit well clear of the threshold, which noise's levels do not.
        val size = count.toInt()
        val sorted = if (conf.size >= size) conf else FloatArray(maxBits * 5 / 4 + 64).also { conf = it }
        for (o in 0 until size) sorted[o] = sr[((first + o) and mask).toInt()]
        java.util.Arrays.sort(sorted, 0, size)
        val median = sorted[size / 2]
        var faint = 0
        for (o in 0 until size) { if (sorted[o] < median * 0.25f) faint++ else break }
        if (faint > size / 25 + 2) return
        // Only a level close to the threshold is a suspect: one far from it is almost never the error.
        val suspect = median * SUSPECT
        // The WEAK least certain levels, kept sorted with an insertion pass. The last level is left alone: the closing
        // flag's leading zero depends on it; scrambled, a level reaches 18 bits on, so the last 18 are.
        var k = 0
        var idx = first
        val lastFlip = if (scrambled) lastIdx - 18 else lastIdx - 1
        while (idx <= lastFlip) {
            val c = sr[(idx and mask).toInt()]
            val off = (idx - first).toInt()
            if (c < suspect && (k < WEAK || c < sr[((first + pick[k - 1]) and mask).toInt()])) {
                var j = if (k < WEAK) k++ else WEAK - 1
                while (j > 0 && sr[((first + pick[j - 1]) and mask).toInt()] > c) { pick[j] = pick[j - 1]; j-- }
                pick[j] = off
            }
            idx++
        }
        fun flip(off: Int) { val r = ((first + off) and mask).toInt(); lv[r] = (lv[r].toInt() xor 1).toByte() }
        fun tryDecode(): Boolean {
            val len = redecode(first, lastIdx) ?: return false
            // A mended frame must also fill whole bytes, as AX.25 and AIS frames do, and keep the length read: a flip that
            // moves the bit stuffing is far likelier to forge a frame than to fix one.
            if (len != hardBits || (len - 16) % 8 != 0 || !crcOk(tmp, len)) return false
            mended++
            SdrHealth.good()
            onFrame(tmp, len - 16)
            return true
        }
        for (x in 0 until k) {
            flip(pick[x])
            val ok = tryDecode()
            flip(pick[x])
            if (ok) return
        }
        val pairs = minOf(k, WEAK_PAIRS)
        for (x in 0 until pairs) for (y in x + 1 until pairs) {
            flip(pick[x]); flip(pick[y])
            val ok = tryDecode()
            flip(pick[x]); flip(pick[y])
            if (ok) return
        }
    }

    /** NRZI, descrambling when [scrambled], and destuffing of the levels into [tmp]; null on an abort or a flag. */
    private fun redecode(first: Long, last: Long): Int? {
        val lv = levels!!
        val mask = (ring - 1).toLong()
        var prev = lv[((first - 1) and mask).toInt()].toInt()
        var sr = 0
        if (scrambled) {
            // The descrambler's 17 bits before the frame, from the levels that carried them.
            var p = lv[((first - 19) and mask).toInt()].toInt()
            for (j in first - 18 until first) {
                val c = lv[(j and mask).toInt()].toInt()
                sr = (sr shl 1) or (if (c == p) 1 else 0)
                p = c
            }
        }
        var o = 0
        var run = 0
        var idx = first
        while (idx <= last) {
            val cur = lv[(idx and mask).toInt()].toInt()
            val b0 = if (cur == prev) 1 else 0
            prev = cur
            idx++
            val b = if (scrambled) b0 xor ((sr shr 11) and 1) xor ((sr shr 16) and 1) else b0
            if (scrambled) sr = (sr shl 1) or b0
            if (b == 1) {
                if (++run > 5) return null
                if (o >= maxBits) return null
                tmp[o++] = 1
            } else {
                if (run == 5) { run = 0; continue } // stuffed zero
                run = 0
                if (o >= maxBits) return null
                tmp[o++] = 0
            }
        }
        return o
    }

    companion object {
        /** An AX.25 frame at its largest, as destuffed bits with the FCS. */
        const val AX25_MAX_BITS = 2800
        private const val MIN_BITS = 16 + 38
        /** Levels tried one at a time when the CRC fails. */
        private const val WEAK = 12
        /** Of those, the weakest few tried in pairs: 6 give 15 pairs. At most 27 tries: a corrupt frame passes the CRC
         *  about once in 2400 failures, before the callers' checks. */
        private const val WEAK_PAIRS = 6
        /** A level is a suspect below this fraction of the frame's median margin. */
        private const val SUSPECT = 0.4f
        /** Off only to measure what mending wins, in tests. */
        @Volatile internal var mending = true
    }
}

/**
 * The most sensitive of the ways AIS is read here, some 6 dB ahead of the others: a burst is found by its training
 * sequence and flag on the I/Q samples, whatever the radio's error, its bits read by following its phase ([CpmReader]),
 * and it ends where its message type says. One whose CRC fails is tried again with the rows of bits that came closest;
 * it must then say possible things too.
 */
private class AisBurstReader(private val onFrame: (bits: ByteArray, count: Int, mended: Boolean) -> Unit) {
    private val half = FloatDecimator(2, 0.235, 33)
    private var hRe = FloatArray(4096)
    private var hIm = FloatArray(4096)
    private val watch = CpmWatch(SHAPE, ROWS, SPS, OFF_TUNE, 0.0, LEAST, 2, KNOWN + onAir(168), true, KNOWN + onAir(424)) { read(it) }
    /** Measures a ship's deviation too, for the second reading: done on all that the watch looks at, it would take a phone several times its time. */
    private val loose = ROWS.map { CpmSync(SHAPE, it, SPS, NEAR, LOOSE) }
    /** For most ships, then for those whose deviation is up to a tenth off: it is followed, for which the phase is trusted less long. */
    private val readers = arrayOf(CpmReader(SHAPE), CpmReader(SHAPE, hold = 8.0, stretch = 0.01f))
    private var reader = readers[0]
    private val soft = FloatArray(KNOWN + onAir(424) + 8)
    private val frame = ByteArray(soft.size)
    private val known = List(4) { k -> ByteArray(KNOWN) { (ROWS[k / 2][it].toInt() xor (k and 1)).toByte() } }
    /** Where the last messages read start and end, and which were read whole. */
    private val starts = DoubleArray(8) { -1.0 }
    private val ends = DoubleArray(8) { -1.0 }
    private val sure = BooleanArray(8)
    private var told = 0
    /** Symbols to read, the known ones included. */
    private var end = 0

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        if (hRe.size <= count / 2) { hRe = FloatArray(count / 2 + 1); hIm = FloatArray(count / 2 + 1) }
        val n = half.process(re, im, count, hRe, hIm)
        for (i in 0 until n) watch.put(hRe[i], hIm[i])
    }

    /** Whether the sample [at] of the channel (48 kS/s) lies in a message read here, [whole] if asked. */
    fun has(at: Double, whole: Boolean): Boolean {
        for (k in starts.indices) if (at / 2 > starts[k] && at / 2 < ends[k] && (sure[k] || !whole)) return true
        return false
    }

    private fun read(w: CpmWatch): Int {
        // No other message starts within the last one.
        if (w.time < ends[told]) return 0
        val row = known[2 * w.row + if (w.swapped) 1 else 0]
        var at = w.at; var turn = w.turn; var wider = 0f
        for (r in readers) {
            if (r !== readers[0]) {
                val s = loose[w.row]
                if (!s.place(w.re, w.im, w.to, (at - SPS / 2).roundToInt(), w.swapped, turn)) return 0
                at = s.at; turn = s.turn; wider = s.wider
            }
            if (r.read(w.re, w.im, w.to, at, SPS, turn, w.symbols, soft, known = row, wider = wider) < w.symbols) return 0
            look(r)
            // Of a type longer than what has come: again once it is all there.
            if (end > w.symbols) return end
            val n = unstuff()
            if (n > 0) { hand(w, n, false); return 0 }
        }
        // Mended only now that neither reads it whole, and first from the one that follows the signal best: the other is wrong in more places,
        // where what passes the CRC is oftener a chance.
        val best = if (readers[1].fit > readers[0].fit) 1 else 0
        for (k in 0..1) {
            look(readers[best xor k])
            var n = 0
            reader.mend(KNOWN, end, TRIES, WRONG) { n = unstuff(); if (n > 0 && !Ais.possible(Ais.fromAir(frame, n), n)) n = 0; n > 0 }
            if (n > 0) { hand(w, n, true); break }
        }
        return 0
    }

    /** Takes the bits from [r]: they end where the message type they start with says. */
    private fun look(r: CpmReader) { reader = r; end = KNOWN + onAir(maxOf(168, Ais.lengths(type()).last)) }

    private fun hand(w: CpmWatch, n: Int, mended: Boolean) {
        told = (told + 1) % starts.size
        starts[told] = w.time; ends[told] = w.time + (KNOWN + n) * SPS; sure[told] = !mended
        SdrHealth.good()
        onFrame(frame, n, mended)
    }

    /** NRZI: a one is a level that stays. */
    private fun bit(k: Int) = if (reader.symbols[k] == reader.symbols[k - 1]) 1 else 0

    /** The message type, in the first byte, which is sent last bit first. */
    private fun type(): Int {
        var v = 0; var n = 0; var ones = 0; var k = KNOWN
        while (n < 8) {
            val b = bit(k++)
            val stuffed = b == 0 && ones == 5
            ones = if (b == 1) ones + 1 else 0
            if (!stuffed) v = v or (b shl n++)
        }
        return v shr 2
    }

    /** The bits after the flag into [frame], without those stuffed in: how many a message has where its CRC passes, or 0. */
    private fun unstuff(): Int {
        var n = 0; var ones = 0; var crc = 0xFFFF; var type = 0
        for (k in KNOWN until end) {
            val b = bit(k)
            val stuffed = b == 0 && ones == 5
            ones = if (b == 1) ones + 1 else 0
            if (ones > 5) return 0
            if (stuffed) continue
            frame[n++] = b.toByte()
            crc = if ((crc xor b) and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
            if (n == 8) for (i in 7 downTo 2) type = 2 * type + frame[i]
            if (crc == 0xF0B8 && n % 8 == 0 && n - 16 in Ais.lengths(type)) return n - 16
        }
        return 0
    }

    private companion object {
        /** Samples a bit, at 24 kS/s. */
        const val SPS = 2.5
        val SHAPE = CpmShape.gaussian(0.5, 0.4)
        /** The last 20 bits of the training sequence and the flag, as levels: the training sequence may end either way. */
        const val KNOWN = 28
        val ROWS = List(2) { last ->
            var level = 1
            ByteArray(KNOWN) {
                if (if (it < 20) (it + last) % 2 == 0 else it == 20 || it == 27) level = 1 - level
                level.toByte()
            }
        }
        /** Turns a bit: the radio's error (20 ppm) and the ship's (500 Hz). */
        const val OFF_TUNE = 0.39
        /** The share of the power a burst's start must explain. At 2.5 dB a bit, below what can be read, it explains 0.41. */
        const val LEAST = 0.33f
        /** How far off the standard's a ship's deviation may be, and how close its carrier is known before it is measured, in turns a bit. */
        const val LOOSE = 0.1
        const val NEAR = 0.02
        /** Rows of bits tried on a burst whose CRC fails, and how many errors it may have at the most to be worth it. */
        const val TRIES = 60
        const val WRONG = 3f

        /** What [bits] of message last on the air: with the CRC, and twice the bits that are stuffed in on average. */
        fun onAir(bits: Int) = bits + 16 + (bits + 16) / 24 + 2
    }
}

/**
 * GMSK demodulator at 48 kS/s (5 per bit): [AisBurstReader], the most sensitive, and beside it two that need no training
 * sequence, for a burst whose start another one covered, each with NRZI and HDLC decoders on each of the five sampling
 * phases (the one with the best timing decodes). A frame found more than once is kept once.
 * - wide: an FM discriminator on the whole channel, a short DC removal and a light smoothing, which takes any carrier
 *   offset;
 * - narrow, some 3.5 dB more sensitive: the channel brought back onto its carrier by the offset learned from the signals
 *   heard (this radio's frequency error, which a narrow filter would otherwise cut into), narrowed to the signal, then the
 *   phase turned over a whole bit (no 2π clicks) against a long DC estimate.
 */
class AisDemodulator(private val onMessage: (AisMessage) -> Unit) {
    private var count = 0L
    /** The frames read of late, by what they hold: when, and whether the bits had to be mended. */
    private val recent = HashMap<Int, Read>()
    private class Read(val at: Long, val mended: Boolean)
    private val burst = AisBurstReader { bits, n, mended -> frame(bits, n, mended) }
    private val held = ArrayList<Held>()
    private val wide = Array(SPS) { hdlc() }
    private val narrow = Array(SPS) { hdlc() }

    private fun hdlc(): Hdlc {
        lateinit var h: Hdlc
        var mended = 0
        h = Hdlc { bits, n ->
            held += Held(bits.copyOf(n), n, count, h.mended > mended)
            mended = h.mended
        }
        return h
    }

    /**
     * These decoders are for the bursts that [burst] does not read: of ten of them at work on one, half at a bad phase, one comes up in the end
     * with something wrong whose CRC passes, mended or not. So what they say waits until [burst], which may hear of a burst
     * later than them, has had its say, and of the frames they make of one burst only one is kept: read whole if any is, and
     * the one most of them agree on.
     */
    private fun release() {
        val first = held[0]
        val same = held.filter { it.middle < first.end }
        held.removeAll(same)
        val best = same.maxBy { a -> same.count { it.mended == a.mended && it.bits.contentEquals(a.bits) } - if (a.mended) SPS * 2 else 0 }
        if (!burst.has(best.middle, !best.mended)) frame(best.bits, best.n, best.mended)
    }

    /** What a decoder read, its last bit at [end], until [release]. */
    private class Held(val bits: ByteArray, val n: Int, val end: Long, val mended: Boolean) { val middle = end - n * SPS / 2.0 }

    // Wide path.
    private var pr = 0f
    private var pi = 0f
    private var mean = 0f
    private val d = FloatArray(3)

    // The carrier offset learned from the signal (radians per sample), only while one stands over the noise.
    private var power = 0f
    private var floor = 0f
    private var offset = 0.0
    private var ncoPhase = 0.0

    // Narrow path.
    private val hCh = kaiserLowPass(CH_TAPS, CH_CUT / 48_000.0)
    private val hRe = FloatArray(2 * CH_TAPS)
    private val hIm = FloatArray(2 * CH_TAPS)
    private var hPos = 0
    private val zRe = FloatArray(SPS)
    private val zIm = FloatArray(SPS)
    private var nMean = 0f

    /** The carrier offset learned, Hz. */
    val offsetHz: Double get() = offset * 48_000 / (2 * PI)

    private fun frame(bits: ByteArray, n: Int, mended: Boolean) {
        var h = n
        for (i in 0 until n) h = h * 31 + bits[i]
        val last = recent[h]
        // The same frame from a neighbouring phase or another path, unless it was a mended one that now comes whole, which takes the doubt away.
        if (last != null && count - last.at < 4800 && (mended || !last.mended)) return
        recent[h] = Read(count, mended)
        if (recent.size > 64) recent.values.removeAll { count - it.at > 48_000 }
        val b = Ais.fromAir(bits, n)
        val possible = Ais.possible(b, n)
        // One that came whole may be right all the same: not every ship keeps to the standard.
        if (possible || !mended) Ais.decode(b, n)?.let { onMessage(if (mended || !possible) it.copy(doubtful = true) else it) }
    }

    fun feed(re: FloatArray, im: FloatArray, len: Int) {
        burst.feed(re, im, len)
        for (i in 0 until len) {
            val xr = re[i]
            val xi = im[i]
            val slot = (count % SPS).toInt()
            // Wide: the step of the phase from the last sample, its DC taken out, three samples averaged.
            val a = xr * pr + xi * pi
            val b = xi * pr - xr * pi
            pr = xr; pi = xi
            val f = atan2(b, a)
            mean += (f - mean) / 100f
            d[2] = d[1]; d[1] = d[0]; d[0] = f - mean
            val v = (d[0] + d[1] + d[2]) / 3f
            wide[slot].level(if (v > 0) 1 else 0, abs(v))
            // The offset: followed slowly while a signal stands 6 dB over the floor, kept between bursts.
            val p2 = xr * xr + xi * xi
            power += (p2 - power) * 0.05f
            floor = if (floor == 0f || power < floor) power else floor + (power - floor) * 2e-5f
            if (power > 4 * floor) offset += (f - offset) * LEARN
            // Narrow: back onto the carrier, narrowed, then the phase turned over one bit.
            val c = cos(ncoPhase).toFloat()
            val s = sin(ncoPhase).toFloat()
            ncoPhase -= offset
            if (ncoPhase < -PI) ncoPhase += 2 * PI else if (ncoPhase > PI) ncoPhase -= 2 * PI
            val mr = xr * c - xi * s
            val mi = xr * s + xi * c
            hRe[hPos] = mr; hRe[hPos + CH_TAPS] = mr
            hIm[hPos] = mi; hIm[hPos + CH_TAPS] = mi
            if (++hPos == CH_TAPS) hPos = 0
            var yr = 0f
            var yi = 0f
            for (k in 0 until CH_TAPS) { val h = hCh[k]; yr += h * hRe[hPos + k]; yi += h * hIm[hPos + k] }
            val qr = zRe[slot]
            val qi = zIm[slot]
            zRe[slot] = yr; zIm[slot] = yi
            val g = atan2(yi * qr - yr * qi, yr * qr + yi * qi)
            nMean += (g - nMean) / 400f
            val w = g - nMean
            narrow[slot].level(if (w > 0) 1 else 0, abs(w))
            count++
            if (held.size > 0 && count - held[0].end > HOLD) release()
        }
    }

    companion object {
        const val SPS = 5
        private const val CH_TAPS = 41
        /** The narrow channel: the signal is ±4.8 kHz, ships within ±500 Hz of their channel once the radio's error is out. */
        private const val CH_CUT = 6_500.0
        /** Per sample over the noise: the offset settles within a few bursts. */
        private const val LEARN = 2e-4
        /** Samples a frame waits: [AisBurstReader] takes up to a hundred bits more than a short message of its type has, and some for its filters. */
        private const val HOLD = 600
    }
}

/**
 * Both AIS channels (161.975 and 162.025 MHz) from one HackRF capture at [SAMPLE_RATE] tuned so that 162.000 MHz sits at
 * fs/4 above the tuning frequency. The channels are 25 kHz either side of that centre.
 */
class AisReceiver(private val onMessage: (AisMessage, Int) -> Unit) {
    /** Flat over the two channels, and 80 dB down where the lower rate would fold something onto them. */
    private val d1 = Decimator(8, 0.0625, taps = 56, kaiserDb = 80.0)
    private val aRe = FloatArray(16384)
    private val aIm = FloatArray(16384)
    private val chRe = FloatArray(4096)
    private val chIm = FloatArray(4096)
    private val down = arrayOf(
        ChannelDown(-25_000.0, SAMPLE_RATE / 8, 6, 0.038, 96),
        ChannelDown(25_000.0, SAMPLE_RATE / 8, 6, 0.038, 96),
    )
    private val demod = Array(2) { ch -> AisDemodulator { onMessage(it, ch) } }

    fun feed(buf: ByteArray, len: Int) {
        val n = d1.process(buf, len, aRe, aIm, 0)
        for (ch in 0 until 2) {
            val m = down[ch].process(aRe, aIm, n, chRe, chIm)
            demod[ch].feed(chRe, chIm, m)
        }
    }

    companion object {
        /** 48 000 × 48: each channel ends at exactly five samples per 9 600 bit/s symbol. */
        const val SAMPLE_RATE = 2_304_000.0
        const val CENTER_HZ = 162_000_000L
    }
}
