package com.allnetworktools.data.sdr

/** A sub-channel of the MSC: where it sits in each CIF and how it is protected. Only EEP ones can be played here. */
data class DabSubchannel(val id: Int, val startCu: Int, val sizeCu: Int, val eep: Boolean, val level: Int, val optionB: Boolean, val bitrate: Int) {
    /** Protection as receivers print it: "EEP 3-A", "UEP 3". */
    val protection: String get() = if (eep) "EEP $level-${if (optionB) "B" else "A"}" else "UEP $level"
}

/** A radio programme of the ensemble. */
data class DabService(
    val sid: Int,
    val label: String?,
    val shortLabel: String?,
    /** Sub-channel of its primary audio component. */
    val subchannel: Int?,
    /** DAB+ (HE-AAC); false for the older DAB (MPEG Layer II). */
    val dabPlus: Boolean,
    /** Programme type (genre), 0 when not sent. */
    val pty: Int = 0,
    /** X-PAD application type carrying its slideshow, when announced (FIG 0/13). */
    val slideshowApp: Int? = null,
)

/** What the FIC says about the ensemble so far. */
data class DabEnsemble(
    val eid: Int?,
    val label: String?,
    val shortLabel: String?,
    val services: List<DabService>,
    val subchannels: Map<Int, DabSubchannel>,
    /** UTC from FIG 0/10, ms since the epoch, with the local clock when it was read. */
    val utcMs: Long? = null,
) {
    /** Services that can be listed: named, with an audio sub-channel. */
    val audio: List<DabService> get() = services.filter { it.subchannel != null && it.label != null }
}

/**
 * The Fast Information Channel: each frame's four blocks are punctured (PI_16 then PI_15, then the tail), decoded,
 * de-scrambled, then split into FIBs of 30 bytes and a CRC; the FIGs inside describe the ensemble.
 */
class DabFic {
    private val viterbi = Viterbi7(Viterbi7.DAB)
    private val mother = FloatArray(MOTHER)
    private val bits = ByteArray(DECODED + 6)
    private val prbs = Dab.prbs(DECODED)
    private val fib = ByteArray(32)
    private val pi16 = Dab.puncture(16)
    private val pi15 = Dab.puncture(15)

    /** FIBs whose CRC was right, and wrong, since the last [reset]. */
    var good = 0
        private set
    var bad = 0
        private set
    /** Changes each time the ensemble gains or changes something. */
    var version = 0
        private set

    private var eid: Int? = null
    private var label: String? = null
    private var shortLabel: String? = null
    private var utcMs: Long? = null
    private val subchannels = HashMap<Int, DabSubchannel>()
    private class Svc(val sid: Int) {
        var label: String? = null
        var shortLabel: String? = null
        var subchannel: Int? = null
        var dabPlus = false
        var pty = 0
        var slideshowApp: Int? = null
    }
    private val services = LinkedHashMap<Int, Svc>()

    fun reset() {
        good = 0; bad = 0; version++
        eid = null; label = null; shortLabel = null; utcMs = null
        subchannels.clear(); services.clear()
    }

    fun ensemble(): DabEnsemble = DabEnsemble(
        eid, label, shortLabel,
        services.values.map { DabService(it.sid, it.label, it.shortLabel, it.subchannel, it.dabPlus, it.pty, it.slideshowApp) },
        HashMap(subchannels), utcMs,
    )

    /** The 3 × 3072 soft bits of a frame's FIC symbols. */
    fun frame(soft: FloatArray) {
        for (b in 0 until Dab.FIC_BLOCKS) block(soft, b * Dab.FIC_BLOCK)
    }

    private fun block(soft: FloatArray, off: Int) {
        var i = off
        var o = 0
        for (blk in 0 until 24) {
            val pi = if (blk < 21) pi16 else pi15
            for (k in 0 until 128) { mother[o++] = if (pi[k and 31]) soft[i++] else 0f }
        }
        for (k in 0 until 24) mother[o++] = if (Dab.PI_X[k]) soft[i++] else 0f
        viterbi.decode(mother, 0, DECODED + 6, bits)
        for (n in 0 until DECODED) bits[n] = (bits[n].toInt() xor prbs[n].toInt()).toByte()
        for (f in 0 until 3) {
            for (by in 0 until 32) {
                var v = 0
                for (bt in 0 until 8) v = (v shl 1) or bits[f * 256 + by * 8 + bt].toInt()
                fib[by] = v.toByte()
            }
            if (Dab.crc16(fib, 0, 30) == ((fib[30].toInt() and 0xFF) shl 8 or (fib[31].toInt() and 0xFF))) {
                good++
                parseFib(fib)
            } else bad++
        }
    }

    /** The FIGs of one FIB whose CRC is right (30 bytes). */
    fun parseFib(d: ByteArray) {
        var p = 0
        while (p < 30) {
            val h = d[p].toInt() and 0xFF
            if (h == 0xFF) break
            val type = h ushr 5
            val n = h and 0x1F
            p++
            if (n == 0 || p + n > 30) break
            when (type) {
                0 -> fig0(d, p, n)
                1 -> fig1(d, p, n)
            }
            p += n
        }
    }

    private fun u8(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
    private fun u16(d: ByteArray, i: Int) = (u8(d, i) shl 8) or u8(d, i + 1)

    private fun service(sid: Int) = services.getOrPut(sid) { version++; Svc(sid) }

    private fun fig0(d: ByteArray, at: Int, n: Int) {
        val h = u8(d, at)
        val cn = h and 0x80 != 0
        val oe = h and 0x40 != 0
        val pd = h and 0x20 != 0
        val ext = h and 0x1F
        // The next configuration, other ensembles and data services are not shown.
        if (cn || oe) return
        val end = at + n
        var p = at + 1
        when (ext) {
            0 -> if (end - p >= 4) {
                val e = u16(d, p)
                if (eid != e) { eid = e; version++ }
            }
            1 -> while (p + 3 <= end) {
                val id = u8(d, p) ushr 2
                val start = ((u8(d, p) and 3) shl 8) or u8(d, p + 1)
                val form = u8(d, p + 2)
                val sc: DabSubchannel?
                if (form and 0x80 != 0) {
                    if (p + 4 > end) break
                    val option = (form ushr 4) and 7
                    val level = ((form ushr 2) and 3) + 1
                    val size = ((form and 3) shl 8) or u8(d, p + 3)
                    sc = if (option <= 1) DabSubchannel(id, start, size, true, level, option == 1, Dab.eepBitrate(size, level, option == 1)) else null
                    p += 4
                } else {
                    val index = form and 0x3F
                    sc = if (form and 0x40 == 0 && index < UEP_SIZE.size) DabSubchannel(id, start, UEP_SIZE[index], false, UEP_LEVEL[index], false, UEP_RATE[index]) else null
                    p += 3
                }
                if (sc != null && subchannels[id] != sc) { subchannels[id] = sc; version++ }
            }
            2 -> {
                if (pd) return
                while (p + 3 <= end) {
                    val sid = u16(d, p)
                    val comps = u8(d, p + 2) and 0x0F
                    p += 3
                    repeat(comps) {
                        if (p + 2 > end) return
                        val tmid = u8(d, p) ushr 6
                        if (tmid == 0) {
                            val ascty = u8(d, p) and 0x3F
                            val sub = u8(d, p + 1) ushr 2
                            val primary = u8(d, p + 1) and 0x02 != 0
                            val ca = u8(d, p + 1) and 0x01 != 0
                            if (!ca && (ascty == 0 || ascty == 63)) {
                                val s = service(sid)
                                if (primary || s.subchannel == null) {
                                    if (s.subchannel != sub || s.dabPlus != (ascty == 63)) { s.subchannel = sub; s.dabPlus = ascty == 63; version++ }
                                }
                            }
                        }
                        p += 2
                    }
                }
            }
            10 -> if (end - p >= 4) {
                val mjd = ((u8(d, p) and 0x7F) shl 10) or (u8(d, p + 1) shl 2) or (u8(d, p + 2) ushr 6)
                val hour = ((u8(d, p + 2) and 0x07) shl 2) or (u8(d, p + 3) ushr 6)
                val minute = u8(d, p + 3) and 0x3F
                val long = u8(d, p + 2) and 0x08 != 0
                val sec = if (long && end - p >= 6) u8(d, p + 4) ushr 2 else 0
                // MJD 40587 is 1 January 1970.
                utcMs = ((mjd - 40587L) * 86_400L + hour * 3600L + minute * 60L + sec) * 1000L
            }
            13 -> {
                if (pd) return
                while (p + 3 <= end) {
                    val sid = u16(d, p)
                    val count = u8(d, p + 2) and 0x0F
                    p += 3
                    repeat(count) {
                        if (p + 2 > end) return
                        val type = (u8(d, p) shl 3) or (u8(d, p + 1) ushr 5)
                        val len = u8(d, p + 1) and 0x1F
                        p += 2
                        // The slideshow (user application 2) in X-PAD: the first byte names the application type.
                        if (type == 0x002 && len >= 1 && p < end) {
                            val app = u8(d, p) and 0x1F
                            val s = service(sid)
                            if (s.slideshowApp != app) { s.slideshowApp = app; version++ }
                        }
                        p += len
                    }
                }
            }
            17 -> {
                if (pd) return
                while (p + 4 <= end) {
                    val sid = u16(d, p)
                    val flags = u8(d, p + 2)
                    p += 3
                    // An optional language byte, the genre, an optional complementary code.
                    if (flags and 0x20 != 0) p++
                    if (p >= end) return
                    val pty = u8(d, p) and 0x1F
                    p++
                    if (flags and 0x10 != 0) p++
                    val s = service(sid)
                    if (s.pty != pty) { s.pty = pty; version++ }
                }
            }
        }
    }

    private fun fig1(d: ByteArray, at: Int, n: Int) {
        val h = u8(d, at)
        val charset = h ushr 4
        val oe = h and 0x08 != 0
        val ext = h and 0x07
        if (oe) return
        val idLen = when (ext) { 0, 1 -> 2; else -> return }
        if (n - 1 != idLen + 18) return
        val p = at + 1
        val text = Dab.text(d, p + idLen, 16, charset).ifEmpty { null } ?: return
        val mask = u16(d, p + idLen + 16)
        val short = Dab.shortLabel(Dab.labelChars(d, p + idLen, charset), mask)
        when (ext) {
            0 -> if (label != text) { label = text; shortLabel = short; version++ }
            1 -> {
                val s = service(u16(d, p))
                if (s.label != text) { s.label = text; s.shortLabel = short; version++ }
            }
        }
    }

    companion object {
        /** Decoded bits of a FIC block: three FIBs. */
        const val DECODED = 768
        private const val MOTHER = (DECODED + 6) * 4

        // UEP (short form, DAB audio): sizes in CU, protection levels and bit rates for table index 0..63 (§6.2.1).
        private val UEP_SIZE = intArrayOf(
            16, 21, 24, 29, 35, 24, 29, 35, 42, 52, 29, 35, 42, 52, 32, 42, 48, 58, 70, 40, 52, 58, 70, 84, 48, 58, 70, 84,
            104, 58, 70, 84, 104, 64, 84, 96, 116, 140, 80, 104, 116, 140, 168, 96, 116, 140, 168, 208, 116, 140, 168, 208,
            232, 128, 168, 192, 232, 280, 160, 208, 280, 192, 280, 416,
        )
        private val UEP_LEVEL = intArrayOf(
            5, 4, 3, 2, 1, 5, 4, 3, 2, 1, 5, 4, 3, 2, 5, 4, 3, 2, 1, 5, 4, 3, 2, 1, 5, 4, 3, 2,
            1, 5, 4, 3, 2, 5, 4, 3, 2, 1, 5, 4, 3, 2, 1, 5, 4, 3, 2, 1, 5, 4, 3, 2,
            1, 5, 4, 3, 2, 1, 5, 4, 2, 5, 3, 1,
        )
        private val UEP_RATE = intArrayOf(
            32, 32, 32, 32, 32, 48, 48, 48, 48, 48, 56, 56, 56, 56, 64, 64, 64, 64, 64, 80, 80, 80, 80, 80, 96, 96, 96, 96,
            96, 112, 112, 112, 112, 128, 128, 128, 128, 128, 160, 160, 160, 160, 160, 192, 192, 192, 192, 192, 224, 224, 224, 224,
            224, 256, 256, 256, 256, 256, 320, 320, 320, 384, 384, 384,
        )
    }
}
