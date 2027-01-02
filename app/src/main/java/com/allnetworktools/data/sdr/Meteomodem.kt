package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Meteomodem M10 and M20 radiosondes, launched by Météo-France. Frame formats as documented by the open-source
 * rs1729/RS decoders (m10mod, mXXmod): FSK symbols at 9615 Bd (M10) or 9600 Bd (M20), two a bit (BAUD_RATE with
 * symlen 2 there), so 4807 and 4800 bit/s, MSB first, a bit being 1 when its two symbols differ. Byte 0 is the frame
 * length, byte 1 the type, and the last two bytes a 16-bit check over everything before them.
 */
object Meteomodem {
    /** Symbol rates (two symbols a bit). */
    const val M10_BAUD = 9615.0
    const val M20_BAUD = 9600.0
    const val M10_LEN = 0x64 + 1
    const val M20_LEN = 0x45 + 1

    /** Frame starts the demodulator looks for: length and type bytes, with the symbol rate of that model. */
    val HEADERS = listOf(
        Triple(byteArrayOf(0x64, 0x9F.toByte()), M10_BAUD, M10_LEN), // M10, Trimble GPS
        Triple(byteArrayOf(0x64, 0xAF.toByte()), M10_BAUD, M10_LEN), // M10+, Gtop GPS
        Triple(byteArrayOf(0x45, 0x20), M20_BAUD, M20_LEN), // M20
    )

    private fun updateCheck(c: Int, byte: Int): Int {
        var b = byte and 0xFF
        val c1 = c and 0xFF
        b = (b shr 1) or ((b and 1) shl 7)
        b = b xor ((b shr 2) and 0xFF)
        val t6 = (c and 1) xor ((c shr 2) and 1) xor ((c shr 4) and 1)
        val t7 = ((c shr 1) and 1) xor ((c shr 3) and 1) xor ((c shr 5) and 1)
        val t = (c and 0x3F) or (t6 shl 6) or (t7 shl 7)
        var s = (c shr 7) and 0xFF
        s = s xor ((s shr 2) and 0xFF)
        val c0 = b xor t xor s
        return ((c1 shl 8) or c0) and 0xFFFF
    }

    /** The frame check over the first [len] bytes. */
    fun check(f: ByteArray, len: Int): Int {
        var cs = 0
        for (i in 0 until len) cs = updateCheck(cs, f[i].toInt())
        return cs and 0xFFFF
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
    private fun be16s(b: ByteArray, o: Int) = ((u8(b, o) shl 8) or u8(b, o + 1)).toShort().toInt()
    private fun be24(b: ByteArray, o: Int) = (u8(b, o) shl 16) or (u8(b, o + 1) shl 8) or u8(b, o + 2)
    private fun be32(b: ByteArray, o: Int) = (u8(b, o) shl 24) or (u8(b, o + 1) shl 16) or (u8(b, o + 2) shl 8) or u8(b, o + 3)

    /** True when [f] is a complete frame of a known model whose check matches. */
    fun valid(f: ByteArray): Boolean {
        if (f.size < 3) return false
        val len = when {
            u8(f, 0) == 0x64 && (u8(f, 1) == 0x9F || u8(f, 1) == 0xAF) -> M10_LEN
            u8(f, 0) == 0x45 && u8(f, 1) == 0x20 -> M20_LEN
            else -> return false
        }
        if (f.size < len) return false
        val cs = (u8(f, len - 2) shl 8) or u8(f, len - 1)
        return check(f, len - 2) == cs
    }

    private fun course(ve: Double, vn: Double): Double {
        val d = Math.toDegrees(atan2(ve, vn))
        return if (d < 0) d + 360 else d
    }

    /** Decodes a frame that passed [valid]. */
    fun parse(f: ByteArray): SondeFrame? {
        if (!valid(f)) return null
        return when (u8(f, 1)) {
            0x9F -> {
                // Trimble GPS packet: ENU velocity in 0.005 m/s, position in 2^32/360 units, altitude in mm.
                val ve = be16s(f, 0x04) / 200.0
                val vn = be16s(f, 0x06) / 200.0
                val vu = be16s(f, 0x08) / 200.0
                val scale = (1 shl 30) / 90.0
                val lat = be32(f, 0x0E) / scale
                val lon = be32(f, 0x12) / scale
                val alt = be32(f, 0x16) / 1000.0
                val sats = u8(f, 0x1E)
                val ok = u8(f, 0x02) == 0x20 && lat in -90.0..90.0 && lon in -180.0..180.0 && alt in -500.0..60_000.0
                SondeFrame(
                    "M10", m10Serial(f), u8(f, 0x62), m10Battery(f),
                    lat.takeIf { ok }, lon.takeIf { ok }, alt.takeIf { ok },
                    sqrt(ve * ve + vn * vn).takeIf { ok }, course(ve, vn).takeIf { ok }, vu.takeIf { ok }, sats.takeIf { ok },
                )
            }
            0xAF -> {
                // Gtop GPS: position in 1e-6 degrees, altitude in cm (24 bits, signed), ENU velocity in cm/s.
                val lat = be32(f, 0x04) / 1e6
                val lon = be32(f, 0x08) / 1e6
                val alt = (be24(f, 0x0C).let { if (it and 0x800000 != 0) it - 0x1000000 else it }) / 100.0
                val ve = be16s(f, 0x0F) / 100.0
                val vn = be16s(f, 0x11) / 100.0
                val vu = be16s(f, 0x13) / 100.0
                val ok = lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0) && alt in -500.0..60_000.0
                SondeFrame(
                    "M10+", m10Serial(f), u8(f, 0x62), m10Battery(f),
                    lat.takeIf { ok }, lon.takeIf { ok }, alt.takeIf { ok },
                    sqrt(ve * ve + vn * vn).takeIf { ok }, course(ve, vn).takeIf { ok }, vu.takeIf { ok }, null,
                )
            }
            0x20 -> {
                // Position in 1e-6 degrees, altitude in cm, velocities in cm/s.
                val lat = be32(f, 0x1C) / 1e6
                val lon = be32(f, 0x20) / 1e6
                val alt = be24(f, 0x08) / 100.0
                val ve = be16s(f, 0x0B) / 100.0
                val vn = be16s(f, 0x0D) / 100.0
                val vu = be16s(f, 0x18) / 100.0
                val ok = lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0) && alt < 60_000
                SondeFrame(
                    "M20", m20Serial(f), u8(f, 0x15), u8(f, 0x26) * 3.3 / 255, // upper 8 bits of the ADC
                    lat.takeIf { ok }, lon.takeIf { ok }, alt.takeIf { ok },
                    sqrt(ve * ve + vn * vn).takeIf { ok }, course(ve, vn).takeIf { ok }, vu.takeIf { ok }, null,
                )
            }
            else -> null
        }
    }

    /** Battery voltage of an M10 (four AA cells): a 10-bit ADC reading behind a 2.709 divider, 2.5 V full scale. */
    fun m10Battery(f: ByteArray): Double = ((u8(f, 0x46) shl 8) or u8(f, 0x45)) * 2.709 * 2.5 / 1023

    /** Serial number as printed on the M10 label, e.g. "805-2-31234". */
    fun m10Serial(f: ByteArray): String {
        val b2 = u8(f, 0x5D + 2)
        val w = u8(f, 0x5D + 3) or (u8(f, 0x5D + 4) shl 8)
        return "%X%02d-%X-%d%04d".format((b2 shr 4) and 0xF, b2 and 0xF, u8(f, 0x5D) and 0xF, (w shr 13) and 7, w and 0x1FFF)
    }

    /** Serial number of an M20, e.g. "108-2-10123": year and month of make, then the unit. */
    fun m20Serial(f: ByteArray): String {
        val sn = u8(f, 0x12) or (u8(f, 0x13) shl 8) or (u8(f, 0x14) shl 16)
        val ym = sn and 0x7F
        return "%d%02d-%d-%d%04d".format(ym / 12, ym % 12 + 1, ((sn shr 7) and 7) + 1, (sn shr 23) and 1, (sn shr 10) and 0x1FFF)
    }
}

/**
 * Frames of the Meteomodem sondes from complex baseband at [sampleRate] (100 kS/s in the sonde tool), the channel open to a sonde
 * anywhere within 14 kHz of its middle. Each symbol (9615 Bd for the M10, 9600 Bd for the M20, two a bit) is one of two tones, +/-4.3 to
 * 5.8 kHz. A frame is found by the sonde's sync word and the first two bytes of each model ([FarSync]), or by those bytes alone when it
 * is stronger. Every bit ends with a change of level: the symbol that ends it and the next are always opposite and bring the phase back
 * where it was, so they are read as one, following that phase ([CpmReader]), and a bit is 1 when it ends on the same level as the bit
 * before. The weakest levels of a frame that fails its check are mended against it, and only frames whose check matches are passed on.
 * Half the frames are read at 8.9 dB per bit, on tune or 8 kHz off, where comparing the energies of the two tones symbol by symbol needed
 * 10.5 to 10.8.
 */
class MeteomodemDemodulator(sampleRate: Double, private val onFrame: (ByteArray) -> Unit) {
    private val rows = Meteomodem.HEADERS.map { (bytes, _, _) -> row(bytes) }
    // One search for the three models: over the row their symbol rates only drift a tenth of a symbol apart.
    private val longest = Meteomodem.HEADERS.maxOf { it.third }
    private val sync = FarSync(
        sampleRate, Meteomodem.M10_BAUD, BT, INDEXES, rows, REACH_HZ, 0.22f, 0.05, SYNC.length + 16 * longest + 4, alone = 32, leastAlone = 0.42f,
    ) { read(it) }
    private val readers = INDEXES.map { CpmReader(CpmShape.manchester(2 * it, BT), hold = 12.0, clock = 0.02f) }
    /**
     * The levels already known: what the first 16 bits start from and end on. The few where the two M10s part are left to be read (-1):
     * in noise the search takes one for the other.
     */
    private val known = Array(2 * rows.size) { k ->
        ByteArray(16) { i ->
            val at = SYNC.length - 1 + 2 * i
            val level = rows[k / 2][at].toInt()
            val sure = rows.indices.all { Meteomodem.HEADERS[it].third != Meteomodem.HEADERS[k / 2].third || rows[it][at].toInt() == level }
            (if (sure) level xor (k and 1) else -1).toByte()
        }
    }
    private val soft = FloatArray(8 * longest + 9)
    private val levels = ByteArray(8 * longest + 1)

    var frames = 0
        private set
    /** Whether the frame being handed on had to be mended: one in some thousands of those that fail their check is so made into a wrong one. */
    var mended = false
        private set

    fun feed(re: FloatArray, im: FloatArray, n: Int) = sync.feed(re, im, n)

    private fun read(s: FarSync): Int {
        val (_, baud, len) = Meteomodem.HEADERS[s.which]
        val n = len * 8
        val two = 2 * s.sps * Meteomodem.M10_BAUD / baud
        readers[s.index].read(
            s.re, s.im, s.to, s.start + SYNC.length * s.sps, two, s.turn, n + 1, soft, known = known[2 * s.which + if (s.swapped) 1 else 0], trust = SYNC.length,
        )
        for (k in 0..n) { levels[k] = if (soft[k] > 0) 1 else 0; soft[k] = abs(soft[k]) }
        val f = ByteArray(len)
        fun build(): Boolean {
            java.util.Arrays.fill(f, 0)
            for (k in 0 until n) if (levels[k + 1] == levels[k]) f[k / 8] = (f[k / 8].toInt() or (0x80 shr (k % 8))).toByte()
            return Meteomodem.valid(f)
        }
        mended = !build()
        if (mended && SoftMend.mend(levels, soft, 0, n + 1) { build() } == 0) return 0
        frames++
        SdrHealth.good()
        onFrame(f)
        return SYNC.length + 2 * n
    }

    private companion object {
        /** What each sonde sends before its frame, in symbols (rs1729's m10mod). */
        const val SYNC = "10011001100110010100110010011001"
        const val BT = 1.8
        /** Modulation indexes of a symbol: +/-4.3 kHz (0.9) and +/-5.8 (1.2) are both quoted by rs1729; 0.75 for narrower ones. */
        val INDEXES = doubleArrayOf(0.75, 0.9, 1.0, 1.1, 1.2)
        const val REACH_HZ = 14_000.0

        /** The sync word, then the symbols of [bytes]: two that differ for a 1 and repeat for a 0, each pair starting on the other level. */
        fun row(bytes: ByteArray): ByteArray {
            val out = ByteArray(SYNC.length + 16 * bytes.size) { if (it < SYNC.length) (SYNC[it] - '0').toByte() else 0 }
            for (k in 0 until 8 * bytes.size) {
                val at = SYNC.length + 2 * k
                val one = (bytes[k / 8].toInt() shr (7 - k % 8)) and 1
                out[at] = (1 - out[at - 1]).toByte()
                out[at + 1] = (if (one == 1) 1 - out[at] else out[at].toInt()).toByte()
            }
            return out
        }
    }
}
