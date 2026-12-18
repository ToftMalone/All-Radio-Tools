package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * TETRA downlink (EN 300 392-2): the training sequences, and the channel coding of the synchronisation block (BSCH)
 * and the signalling blocks (SCH/HD, SCH/F). Ported from the PortaPack Mayhem firmware's tetra_rx (GPL-3.0): the
 * scrambler, the block interleaver, the rate 2/3 puncturing of the 1/4 mother code, the Viterbi decoder and the CRC.
 * The encoder is here too, for the tests.
 */
object Tetra {
    const val SYMBOL_RATE = 18_000
    /** Bits in a downlink timeslot (255 symbols). */
    const val SLOT_BITS = 510

    /** Synchronisation training sequence (in the synchronisation burst). */
    val Y_SYNC = bitsOf(0x30673A7067L, 38)
    /** Normal training sequence 1 (a full slot: SCH/F or traffic) and 2 (two half slots: SCH/HD with BNCH). */
    val N_TRAIN = bitsOf(0x343A74L, 22)
    val P_TRAIN = bitsOf(0x1E90DEL, 22)

    /** Scrambling of the synchronisation block. */
    const val SCRAMB_BSCH = 3

    fun bitsOf(v: Long, n: Int) = IntArray(n) { ((v shr (n - 1 - it)) and 1L).toInt() }

    fun value(b: IntArray, from: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = (v shl 1) or b[from + i]; return v }

    /** The scrambling code of a cell, from its country, network and colour codes. */
    fun cellScrambling(mcc: Int, mnc: Int, colour: Int): Int =
        ((((mcc.toLong() shl 20) or (mnc.toLong() shl 6) or colour.toLong()) shl 2) or 3L).toInt()

    /** The scrambling sequence: a 32-stage LFSR started from [init]. */
    fun scramble(bits: IntArray, init: Int): IntArray {
        var s = init
        return IntArray(bits.size) { i ->
            var b = 0
            for (t in TAPS) b = b xor ((s ushr (32 - t)) and 1)
            s = (s ushr 1) or (b shl 31)
            bits[i] xor b
        }
    }
    private val TAPS = intArrayOf(32, 26, 23, 22, 16, 12, 11, 10, 8, 7, 5, 4, 2, 1)

    /** Block interleaving over [k] bits: bit i goes to 1 + (a·i mod K). */
    fun interleave(b: IntArray, k: Int, a: Int): IntArray { val o = IntArray(k); for (i in 1..k) o[(a.toLong() * i % k).toInt()] = b[i - 1]; return o }
    fun deinterleave(b: IntArray, k: Int, a: Int): IntArray = IntArray(k) { b[((a.toLong() * (it + 1)) % k).toInt()] }

    /** The 16-state rate 1/4 mother code (G1 = 1+D+D⁴, G2 = 1+D²+D³+D⁴, G3 = 1+D+D²+D⁴, G4 = 1+D+D³+D⁴). */
    fun outputs(state: Int, u: Int): Int {
        val d1 = state and 1; val d2 = (state shr 1) and 1; val d3 = (state shr 2) and 1; val d4 = (state shr 3) and 1
        val g1 = u xor d1 xor d4
        val g2 = u xor d2 xor d3 xor d4
        val g3 = u xor d1 xor d2 xor d4
        val g4 = u xor d1 xor d3 xor d4
        return (g1 shl 3) or (g2 shl 2) or (g3 shl 1) or g4
    }

    private val KEEP = intArrayOf(1, 2, 5)

    /** Type-2 bits to type-3 bits: the mother code, punctured to rate 2/3. */
    fun encode23(type2: IntArray): IntArray {
        val mother = IntArray(4 * type2.size)
        var s = 0
        for ((i, u) in type2.withIndex()) {
            val o = outputs(s, u)
            for (b in 0 until 4) mother[4 * i + b] = (o shr (3 - b)) and 1
            s = ((s shl 1) or u) and 15
        }
        val n = type2.size * 3 / 2
        return IntArray(n) { j -> mother[8 * (j / 3) + KEEP[j % 3] - 1] }
    }

    /** Type-3 bits back to [n] type-2 bits (hard decisions, punctured bits erased); null when too damaged. */
    fun decode23(type3: IntArray, n: Int): IntArray {
        val mother = IntArray(4 * n) { -1 }
        for (j in type3.indices) { val k = 8 * (j / 3) + KEEP[j % 3] - 1; if (k < mother.size) mother[k] = type3[j] }
        val inf = Int.MAX_VALUE / 4
        var cost = IntArray(16) { if (it == 0) 0 else inf }
        val prev = Array(n) { IntArray(16) }
        for (step in 0 until n) {
            val nc = IntArray(16) { inf }
            for (s in 0 until 16) {
                if (cost[s] >= inf) continue
                for (u in 0..1) {
                    val o = outputs(s, u)
                    var d = 0
                    for (b in 0 until 4) { val r = mother[4 * step + b]; if (r >= 0 && r != ((o shr (3 - b)) and 1)) d++ }
                    val ns = ((s shl 1) or u) and 15
                    if (cost[s] + d < nc[ns]) { nc[ns] = cost[s] + d; prev[step][ns] = s }
                }
            }
            cost = nc
        }
        // The four tail bits bring the coder back to state 0.
        var s = 0
        val out = IntArray(n)
        for (step in n - 1 downTo 0) { out[step] = s and 1; s = prev[step][s] }
        return out
    }

    /**
     * Soft type-3 values (positive = 1, larger = surer) back to [n] type-2 bits: the same trellis as [decode23], each
     * branch weighed by how sure its received bits are rather than by how many disagree, punctured bits weighing
     * nothing. Some 2 dB better than hard decisions on the noise of a π/4-DQPSK carrier; the CRC still decides.
     */
    fun decode23Soft(type3: FloatArray, n: Int): IntArray {
        val mother = FloatArray(4 * n)
        for (j in type3.indices) { val k = 8 * (j / 3) + KEEP[j % 3] - 1; if (k < mother.size) mother[k] = type3[j] }
        val ninf = -1e30f
        var cost = FloatArray(16) { if (it == 0) 0f else ninf }
        var nc = FloatArray(16)
        val prev = Array(n) { ByteArray(16) }
        for (step in 0 until n) {
            nc.fill(ninf)
            val m0 = mother[4 * step]; val m1 = mother[4 * step + 1]; val m2 = mother[4 * step + 2]; val m3 = mother[4 * step + 3]
            for (s in 0 until 16) {
                val c = cost[s]
                if (c <= ninf) continue
                for (u in 0..1) {
                    val o = OUT[2 * s + u]
                    val m = c + (if (o and 8 != 0) m0 else -m0) + (if (o and 4 != 0) m1 else -m1) + (if (o and 2 != 0) m2 else -m2) + (if (o and 1 != 0) m3 else -m3)
                    val ns = ((s shl 1) or u) and 15
                    if (m > nc[ns]) { nc[ns] = m; prev[step][ns] = s.toByte() }
                }
            }
            val t = cost; cost = nc; nc = t
        }
        var s = 0
        val out = IntArray(n)
        for (step in n - 1 downTo 0) { out[step] = s and 1; s = prev[step][s].toInt() }
        return out
    }
    private val OUT = IntArray(32) { outputs(it shr 1, it and 1) }

    /** CRC-16 (ITU-T) over bits, from all ones. */
    fun crc16(b: IntArray, n: Int): Int {
        var crc = 0xFFFF
        for (i in 0 until n) {
            crc = crc xor (b[i] shl 15)
            crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            crc = crc and 0xFFFF
        }
        return crc
    }
    private const val CRC_GOOD = 0x1D0F

    /** A logical block's coding: its type-1 bits, interleaving parameter and scrambling. */
    class BlockType(val type1: Int, val a: Int) { val type2 get() = type1 + 20; val type5 get() = type2 * 3 / 2 }
    val BSCH = BlockType(60, 11)
    val SCH_HD = BlockType(124, 101)
    val SCH_F = BlockType(268, 103)

    fun encodeBlock(t: BlockType, type1: IntArray, scrambling: Int): IntArray {
        val crc = crc16(type1, t.type1) xor 0xFFFF
        val type2 = IntArray(t.type2) { i -> when { i < t.type1 -> type1[i]; i < t.type1 + 16 -> (crc shr (15 - (i - t.type1))) and 1; else -> 0 } }
        return scramble(interleave(encode23(type2), t.type5, t.a), scrambling)
    }

    /** The type-1 bits of a received block, or null when its CRC fails. */
    fun decodeBlock(t: BlockType, type5: IntArray, scrambling: Int): IntArray? {
        val type3 = deinterleave(scramble(type5, scrambling), t.type5, t.a)
        val type2 = decode23(type3, t.type2)
        if (crc16(type2, t.type1 + 16) != CRC_GOOD) return null
        return type2.copyOf(t.type1)
    }

    /** A received block from soft values (positive = 1), or null when its CRC fails: [decodeBlock] with soft decisions. */
    fun decodeBlockSoft(t: BlockType, type5: FloatArray, scrambling: Int): IntArray? {
        val sc = scramble(IntArray(t.type5), scrambling)
        val k = t.type5
        val type3 = FloatArray(k) { val j = ((t.a.toLong() * (it + 1)) % k).toInt(); if (sc[j] != 0) -type5[j] else type5[j] }
        val type2 = decode23Soft(type3, t.type2)
        if (crc16(type2, t.type1 + 16) != CRC_GOOD) return null
        return type2.copyOf(t.type1)
    }

    /** What a synchronisation block (D-MLE-SYNC with the MAC's SYNC) says about the cell. */
    data class Sync(val colour: Int, val timeslot: Int, val frame: Int, val multiframe: Int, val mcc: Int, val mnc: Int)

    fun parseSync(b: IntArray): Sync = Sync(
        colour = value(b, 4, 6), timeslot = value(b, 10, 2) + 1, frame = value(b, 12, 5), multiframe = value(b, 17, 6),
        mcc = value(b, 31, 10), mnc = value(b, 41, 14),
    )

    fun syncBits(s: Sync): IntArray {
        val b = IntArray(60)
        fun put(at: Int, n: Int, v: Int) { for (i in 0 until n) b[at + i] = (v shr (n - 1 - i)) and 1 }
        put(4, 6, s.colour); put(10, 2, s.timeslot - 1); put(12, 5, s.frame); put(17, 6, s.multiframe); put(31, 10, s.mcc); put(41, 14, s.mnc)
        return b
    }

    /** A signalling block's MAC PDU, as far as this tool reads it. No address is ever kept (issue #41). */
    sealed interface Mac {
        /**
         * A message to or from a terminal (MAC-RESOURCE, 21.4.3.1): [encrypted] when the air interface encryption mode
         * is set (then nothing after the address can be read), the [alloc] that sends a call to its traffic channel,
         * the MLE protocol discriminator [mle] of the TM-SDU and, for call control, the [cmce] message.
         */
        data class Resource(val encrypted: Boolean, val alloc: ChannelAlloc? = null, val mle: Int? = null, val cmce: Cmce? = null) : Mac
        /**
         * The cell's broadcast (MAC SYSINFO with D-MLE-SYSINFO, 21.4.4.1): its location area, whether the air interface
         * is encrypted, and the main carrier with the band data that turn a carrier number into a frequency.
         */
        data class SysInfo(
            val locationArea: Int,
            val airEncryption: Boolean,
            val mainCarrier: Int = 0,
            val band: Int = 0,
            val offset: Int = 0,
            val duplexSpacing: Int = 0,
            val reverse: Boolean = false,
        ) : Mac {
            /** The main carrier's downlink frequency, Hz. */
            val mainHz: Long get() = downlinkHz(band, mainCarrier, offset)
        }
        data object Other : Mac
    }

    /**
     * The channel allocation element (21.5.2): [timeslots] a bitmap, timeslot 1 the most significant bit (0: the
     * timeslots of the current channel); [band] and [offset] only when the carrier is numbered in another band.
     */
    data class ChannelAlloc(
        val type: Int,
        val timeslots: Int,
        val upDown: Int,
        val clchPermission: Boolean,
        val cellChange: Boolean,
        val carrier: Int,
        val band: Int? = null,
        val offset: Int? = null,
        val duplexSpacing: Int? = null,
        val reverse: Boolean? = null,
        val monitoring: Int = 0,
    ) {
        val slots: List<Int> get() = (1..4).filter { timeslots and (1 shl (4 - it)) != 0 }
    }

    /** Basic service information (14.8.2): the kind of call. */
    data class BasicService(val circuitMode: Int, val endToEnd: Boolean, val communication: Int) {
        /** Circuit mode 0 is speech (TCH/S); the others are data channels. */
        val speech: Boolean get() = circuitMode == 0
    }

    /**
     * A downlink call control message (14.7.1), as far as it says what kind of call it is: never the parties. [txGrant]
     * 0 granted, 1 not granted, 2 queued, 3 granted to another user; [endToEnd] the encryption control of D-TX GRANTED.
     */
    data class Cmce(
        val type: Int,
        val callId: Int? = null,
        val duplex: Boolean? = null,
        val basic: BasicService? = null,
        val txGrant: Int? = null,
        val priority: Int? = null,
        val endToEnd: Boolean? = null,
    )

    /** MLE protocol discriminators (18.5.21): 1 is mobility management, 2 call control. */
    const val MLE_MM = 1
    const val MLE_CMCE = 2

    /** Downlink CMCE message types (14.8.28). */
    const val D_ALERT = 0
    const val D_CALL_PROCEEDING = 1
    const val D_CONNECT = 2
    const val D_CONNECT_ACK = 3
    const val D_DISCONNECT = 4
    const val D_INFO = 5
    const val D_RELEASE = 6
    const val D_SETUP = 7
    const val D_STATUS = 8
    const val D_TX_CEASED = 9
    const val D_TX_CONTINUE = 10
    const val D_TX_GRANTED = 11
    const val D_TX_WAIT = 12
    const val D_TX_INTERRUPT = 13
    const val D_CALL_RESTORE = 14
    const val D_SDS_DATA = 15
    const val D_FACILITY = 16

    /** Kept for the counters: the messages that set up a call and carry short data. */
    const val CMCE_SETUP = D_SETUP
    const val CMCE_SDS = D_SDS_DATA

    /** The carrier offsets (21.4.4.1): none, +6.25, −6.25 and +12.5 kHz. */
    private val OFFSETS = intArrayOf(0, 6_250, -6_250, 12_500)

    /** A downlink carrier's frequency: the band's 100 MHz base, 25 kHz per carrier number, then the offset. */
    fun downlinkHz(band: Int, carrier: Int, offset: Int): Long = band * 100_000_000L + carrier * 25_000L + OFFSETS[offset and 3]

    /** Reads bits in order, failing past [end]: a field that does not fit means a truncated or misread PDU. */
    private class Reader(val b: IntArray, var at: Int, val end: Int) {
        fun left() = end - at
        fun bits(n: Int): Int { if (at + n > end) throw Truncated; val v = value(b, at, n); at += n; return v }
        fun flag() = bits(1) == 1
        fun skip(n: Int) { if (at + n > end) throw Truncated; at += n }
    }
    private object Truncated : RuntimeException()

    /** The first MAC PDU of a block. */
    fun parseMac(b: IntArray): Mac = parseMacs(b).firstOrNull() ?: Mac.Other

    /**
     * Every MAC PDU of a block: a MAC-RESOURCE gives its length, so others may follow it in the same block (PDU
     * association, 23.4.2.3), until a null PDU or the end.
     */
    fun parseMacs(b: IntArray): List<Mac> {
        val out = ArrayList<Mac>()
        var at = 0
        while (b.size - at >= 16) {
            when (value(b, at, 2)) {
                0 -> { val (m, next) = parseResource(b, at) ?: break; out += m; at = next ?: break }
                2 -> { if (at == 0) out += parseBroadcast(b); break }
                else -> { if (at == 0) out += Mac.Other; break }
            }
        }
        return out
    }

    private fun parseBroadcast(b: IntArray): Mac =
        if (value(b, 2, 2) == 0 && b.size >= 124) Mac.SysInfo(
            locationArea = value(b, 82, 14), airEncryption = b[122] == 1,
            mainCarrier = value(b, 4, 12), band = value(b, 16, 4), offset = value(b, 20, 2),
            duplexSpacing = value(b, 22, 3), reverse = b[25] == 1,
        ) else Mac.Other

    /**
     * A MAC-RESOURCE from bit [start]: the PDU and where the next one starts (null when it fills the block), or null for
     * a null PDU (nothing more in the block). The address is read past, never kept.
     */
    private fun parseResource(b: IntArray, start: Int): Pair<Mac.Resource, Int?>? {
        val r = Reader(b, start, b.size)
        return try {
            r.skip(2)
            val fill = r.flag()
            r.skip(1) // position of grant
            val enc = r.bits(2) != 0
            r.skip(1) // random access flag
            val li = r.bits(6)
            // 62: the second half slot is stolen, 63: the start of a fragmented PDU; both fill the rest of the block.
            val end = when (li) { 0 -> return null; in 62..63 -> b.size; else -> minOf(b.size, start + 8 * li) }
            val next = if (li < 62 && end + 16 <= b.size) end else null
            when (r.bits(3)) {
                0 -> return null
                1, 3, 4 -> r.skip(24) // SSI, USSI, SMI
                2 -> r.skip(10) // event label
                5, 7 -> r.skip(34) // SSI or SMI with an event label
                6 -> r.skip(30) // SSI with a usage marker
            }
            if (enc) return Mac.Resource(true) to next
            if (r.flag()) r.skip(4) // power control
            if (r.flag()) r.skip(8) // slot granting
            val alloc = if (r.flag()) parseAlloc(r) else null
            // Fill bits close the PDU: a 1 then 0s up to the octet boundary.
            var sduEnd = end
            if (fill) { var i = end - 1; while (i >= r.at && b[i] == 0) i--; sduEnd = maxOf(r.at, i) }
            val (mle, cmce) = parseLlc(b, r.at, sduEnd, fragment = li == 63)
            Mac.Resource(false, alloc, mle, cmce) to next
        } catch (_: Truncated) {
            Mac.Resource(value(b, start + 4, 2) != 0) to null
        }
    }

    /** The channel allocation element (21.5.2), every field read in order so what follows is at the right place. */
    private fun parseAlloc(r: Reader): ChannelAlloc {
        val type = r.bits(2)
        val ts = r.bits(4)
        val ud = r.bits(2)
        val clch = r.flag()
        val change = r.flag()
        val carrier = r.bits(12)
        var band: Int? = null; var offset: Int? = null; var duplex: Int? = null; var reverse: Boolean? = null
        if (r.flag()) { band = r.bits(4); offset = r.bits(2); duplex = r.bits(3); reverse = r.flag() }
        val monitoring = r.bits(2)
        if (monitoring == 0) r.skip(2) // frame 18 monitoring pattern
        if (ud == 0) {
            // The augmented channel allocation (V3, 21.5.2): bandwidth, modulation, levels, napping, and two optional elements.
            r.skip(2 + 3 + 3 + 3 + 3 + 3 + 4 + 5)
            if (r.bits(2) == 1) r.skip(11) // napping information
            r.skip(4)
            if (r.flag()) r.skip(16) // conditional element A
            if (r.flag()) r.skip(16) // conditional element B
            r.skip(1) // further augmentation flag
        }
        return ChannelAlloc(type, ts, ud, clch, change, carrier, band, offset, duplex, reverse, monitoring)
    }

    /**
     * The LLC PDU (21.2.1) in a TM-SDU: its type, then N(R) and N(S) as the type has them (BL-ADATA both, BL-DATA
     * N(S), BL-ACK N(R), BL-UDATA none); types 4 to 7 are the same with a 32-bit FCS after the TL-SDU. The advanced
     * link's PDUs are not read. Then the MLE discriminator and, for call control, the CMCE message.
     */
    private fun parseLlc(b: IntArray, from: Int, to: Int, fragment: Boolean): Pair<Int?, Cmce?> {
        val r = Reader(b, from, to)
        return try {
            val type = r.bits(4)
            when (type) { 0, 4 -> r.skip(2); 1, 3, 5, 7 -> r.skip(1); 2, 6 -> {}; else -> return null to null }
            // A fragment's FCS comes with its last part, not this one.
            val end = if (type >= 4 && !fragment) to - 32 else to
            if (end - r.at < 3) return null to null
            val mle = Reader(b, r.at, end)
            val pd = mle.bits(3)
            pd to if (pd == MLE_CMCE) parseCmce(mle) else null
        } catch (_: Truncated) { null to null }
    }

    /** A downlink CMCE PDU (14.7.1): the fields that say what kind of call it is, read until one does not fit. */
    private fun parseCmce(r: Reader): Cmce? {
        val type = try { r.bits(5) } catch (_: Truncated) { return null }
        var c = Cmce(type)
        try {
            if (type in 0..14 && type != D_STATUS) c = c.copy(callId = r.bits(14))
            when (type) {
                D_ALERT, D_CALL_PROCEEDING -> {
                    r.skip(3) // call time-out, set-up phase
                    r.skip(1) // reserved (D-ALERT) or hook method (D-CALL PROCEEDING)
                    c = c.copy(duplex = r.flag())
                    if (type == D_ALERT) r.skip(1) // call queued
                    if (r.flag() && r.flag()) c = c.copy(basic = basic(r.bits(8)))
                }
                D_CONNECT -> {
                    r.skip(4 + 1) // call time-out, hook method
                    c = c.copy(duplex = r.flag(), txGrant = r.bits(2))
                    r.skip(1 + 1) // transmission request permission, call ownership
                    if (r.flag()) {
                        if (r.flag()) c = c.copy(priority = r.bits(4))
                        if (r.flag()) c = c.copy(basic = basic(r.bits(8)))
                    }
                }
                D_CONNECT_ACK -> { r.skip(4); c = c.copy(txGrant = r.bits(2)) }
                D_SETUP -> {
                    r.skip(4 + 1) // call time-out, hook method
                    c = c.copy(duplex = r.flag())
                    c = c.copy(basic = basic(r.bits(8)))
                    c = c.copy(txGrant = r.bits(2))
                    r.skip(1)
                    c = c.copy(priority = r.bits(4))
                }
                D_TX_GRANTED, D_TX_INTERRUPT -> {
                    c = c.copy(txGrant = r.bits(2))
                    r.skip(1)
                    c = c.copy(endToEnd = r.flag())
                }
                D_CALL_RESTORE -> c = c.copy(txGrant = r.bits(2))
            }
        } catch (_: Truncated) {}
        return c
    }

    private fun basic(v: Int) = BasicService(circuitMode = v shr 5, endToEnd = (v shr 4) and 1 == 1, communication = (v shr 2) and 3)

    /** The π/4-DQPSK dibit of a phase step (the step as a complex number). */
    fun dibit(re: Float, im: Float): Int = when {
        re > 0 && im > 0 -> 0
        re < 0 && im > 0 -> 1
        re < 0 && im < 0 -> 3
        else -> 2
    }

    /** The phase step of a dibit. */
    fun step(d: Int): Double = when (d) { 0 -> PI / 4; 1 -> 3 * PI / 4; 3 -> -3 * PI / 4; else -> -PI / 4 }

    /** Root-raised-cosine taps (roll-off 0.35) at [sps] samples per symbol, over [span] symbols. */
    fun rrc(sps: Int, span: Int = 8): FloatArray {
        val n = sps * span + 1
        val a = 0.35
        val h = DoubleArray(n) { i ->
            val t = (i - (n - 1) / 2.0) / sps
            when {
                t == 0.0 -> 1 - a + 4 * a / PI
                kotlin.math.abs(kotlin.math.abs(4 * a * t) - 1) < 1e-9 -> a / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
                else -> (sin(PI * t * (1 - a)) + 4 * a * t * cos(PI * t * (1 + a))) / (PI * t * (1 - (4 * a * t) * (4 * a * t)))
            }
        }
        val e = sqrt(h.sumOf { it * it })
        return FloatArray(n) { (h[it] / e).toFloat() }
    }

    /** Baseband I/Q at [sps] samples per symbol for these bits (for the tests). */
    fun modulate(bits: IntArray, sps: Int, freqOffsetHz: Double = 0.0): Pair<FloatArray, FloatArray> {
        val syms = bits.size / 2
        val h = rrc(sps)
        val n = syms * sps + h.size
        val re = FloatArray(n)
        val im = FloatArray(n)
        var ph = 0.0
        for (s in 0 until syms) {
            ph += step(2 * bits[2 * s] + bits[2 * s + 1])
            val cr = cos(ph).toFloat(); val ci = sin(ph).toFloat()
            for (k in h.indices) { re[s * sps + k] += cr * h[k]; im[s * sps + k] += ci * h[k] }
        }
        if (freqOffsetHz != 0.0) {
            val w = 2 * PI * freqOffsetHz / (SYMBOL_RATE * sps)
            for (i in 0 until n) { val c = cos(w * i).toFloat(); val s = sin(w * i).toFloat(); val r = re[i]; re[i] = r * c - im[i] * s; im[i] = r * s + im[i] * c }
        }
        return re to im
    }

    /** One downlink slot holding a synchronisation burst (for the tests): filler, BSCH, Y, broadcast block, SCH/HD. */
    fun syncSlot(sync: Sync, sysInfo: IntArray? = null, rnd: java.util.Random = java.util.Random(1)): IntArray {
        val b = IntArray(SLOT_BITS) { rnd.nextInt(2) }
        encodeBlock(BSCH, syncBits(sync), SCRAMB_BSCH).copyInto(b, SB_BLOCK1)
        Y_SYNC.copyInto(b, SB_BLOCK1 + 120)
        val hd = sysInfo ?: IntArray(124)
        encodeBlock(SCH_HD, hd, cellScrambling(sync.mcc, sync.mnc, sync.colour)).copyInto(b, SB_BLOCK2)
        return b
    }

    /**
     * One normal downlink slot (for the tests): two SCH/HD halves with training 2 (the second left random without
     * [half2]), or one SCH/F with training 1.
     */
    fun normalSlot(scrambling: Int, full: IntArray?, half1: IntArray?, rnd: java.util.Random = java.util.Random(2), half2: IntArray? = null): IntArray {
        val b = IntArray(SLOT_BITS) { rnd.nextInt(2) }
        if (full != null) {
            val e = encodeBlock(SCH_F, full, scrambling)
            e.copyInto(b, NB_BLOCK1, 0, 216); e.copyInto(b, NB_BLOCK1 + 216 + 14 + 22 + 16, 216, 432)
            N_TRAIN.copyInto(b, NB_BLOCK1 + 216 + 14)
        } else {
            encodeBlock(SCH_HD, half1 ?: IntArray(124), scrambling).copyInto(b, NB_BLOCK1)
            P_TRAIN.copyInto(b, NB_BLOCK1 + 216 + 14)
            half2?.let { encodeBlock(SCH_HD, it, scrambling).copyInto(b, NB_BLOCK1 + 216 + 14 + 22 + 16) }
        }
        return b
    }

    const val SB_BLOCK1 = 94
    const val SB_BLOCK2 = 282
    const val NB_BLOCK1 = 14
}

/** What a TETRA receiver reports. */
sealed interface TetraEvent {
    data class Cell(val sync: Tetra.Sync) : TetraEvent
    /**
     * A signalling block, intact or not, with the MAC PDUs it holds. [counted] is false for a half slot's second half:
     * it is only passed on when intact (it may be traffic), so it must stay out of the error rate (issue #41).
     */
    data class Block(val ok: Boolean, val macs: List<Tetra.Mac>, val counted: Boolean = true) : TetraEvent {
        constructor(ok: Boolean, mac: Tetra.Mac?) : this(ok, listOfNotNull(mac))
        val mac: Tetra.Mac? get() = macs.firstOrNull()
    }
    /**
     * A full slot of [timeslot] (1 to 4) that is not a signalling block: speech or circuit data, counted, never decoded
     * (issue #41).
     */
    data class Traffic(val timeslot: Int) : TetraEvent
}

/**
 * The bits of one symbol phase: finds the training sequences in them and decodes the blocks around each. A cell's
 * normal bursts are scrambled with its codes, so they are read once a synchronisation burst gave them; that burst's
 * timeslot and frame numbers also number the slots that follow, the downlink being continuous.
 */
internal class TetraBits(private val onEvent: (Long, TetraEvent, Int) -> Unit) {
    private val ring = IntArray(RING)
    /** How sure each bit was (positive = 1), for the soft-decision Viterbi. */
    private val soft = FloatArray(RING)
    private var count = 0L
    private var reg = 0L
    private var pendingSb = -1L
    private var pendingNb = -1L
    private var pendingNbP = false
    /** Whether the pending normal burst's training sequence was only taken through the looser check. */
    private var pendingNbLoose = false
    /** The bit after the last block that passed its CRC (synchronisation included): the cell is still being heard. */
    private var lastGood = -1L
    var scrambling: Int? = null
    /** The first bit of the last synchronisation burst's slot, with its timeslot (1-4) and frame (1-18) numbers. */
    var anchor: Triple<Long, Int, Int>? = null

    /** One dibit, with the soft value of each of its bits (positive = 1). */
    fun push(d: Int, hi: Float, lo: Float) { bit((d shr 1) and 1, hi); bit(d and 1, lo) }

    fun push(d: Int) = push(d, if (d and 2 != 0) 1f else -1f, if (d and 1 != 0) 1f else -1f)

    private fun bit(v: Int, sv: Float) {
        ring[(count % RING).toInt()] = v
        soft[(count % RING).toInt()] = sv
        count++
        reg = ((reg shl 1) or v.toLong())
        // Anywhere, a training sequence is taken with few errors; where the last synchronisation burst says a slot's
        // sequence lies, with more: the sequences differ from themselves shifted by 6 bits or more, so this only lets
        // a weak burst through, and its blocks still have to pass their CRC.
        if (count >= 38 && pendingSb < 0) {
            val e = java.lang.Long.bitCount((reg and Y_MASK) xor Y)
            if (e <= 3 || (e <= Y_LOOSE && inSlot(count - 38 - Y_AT))) pendingSb = count - 38
        }
        if (count >= 22 && pendingNb < 0) {
            val t = reg and T_MASK
            val n = java.lang.Long.bitCount(t xor N)
            val p = java.lang.Long.bitCount(t xor P)
            val e = minOf(n, p)
            if (e <= 1 || (e <= T_LOOSE && inSlot(count - 22 - N_AT))) { pendingNb = count - 22; pendingNbP = p < n; pendingNbLoose = e > 1 }
        }
        if (pendingSb >= 0 && count >= pendingSb + 38 + 30 + 216) { sync(pendingSb); pendingSb = -1 }
        if (pendingNb >= 0 && count >= pendingNb + 22 + 16 + 216) { normal(pendingNb, pendingNbP, pendingNbLoose); pendingNb = -1 }
    }

    private fun take(from: Long, n: Int): FloatArray? {
        if (from < 0 || from < count - RING) return null
        return FloatArray(n) { soft[((from + it) % RING).toInt()] }
    }

    private fun sync(y: Long) {
        val b1 = take(y - 120, 120) ?: return
        val s = Tetra.decodeBlockSoft(Tetra.BSCH, b1, Tetra.SCRAMB_BSCH)?.let(Tetra::parseSync) ?: return
        scrambling = Tetra.cellScrambling(s.mcc, s.mnc, s.colour)
        anchor = Triple(y - Y_AT, s.timeslot, s.frame)
        lastGood = count
        onEvent(y, TetraEvent.Cell(s), 0)
        val b2 = take(y + 38 + 30, 216) ?: return
        val hd = Tetra.decodeBlockSoft(Tetra.SCH_HD, b2, scrambling!!)
        onEvent(y, TetraEvent.Block(hd != null, hd?.let(Tetra::parseMacs).orEmpty()), 0)
    }

    /**
     * The timeslot of the slot starting at bit [start], from the last synchronisation burst: null when there was none,
     * when the slot is not a whole number of slots after it (a training sequence found by chance in the data), or in
     * frame 18, which only carries control.
     */
    fun timeslotAt(start: Long): Int? {
        val (at, tn, fn) = anchor ?: return null
        val d = start - at
        val r = Math.floorMod(d, Tetra.SLOT_BITS.toLong())
        if (r > SLACK && r < Tetra.SLOT_BITS - SLACK) return null
        val k = Math.floorDiv(d + SLACK, Tetra.SLOT_BITS.toLong())
        val total = Math.floorMod((fn - 1) * 4L + (tn - 1) + k, 18 * 4L)
        if (total / 4 == 17L) return null
        return (total % 4).toInt() + 1
    }

    /**
     * Whether a slot of the cell starts at bit [start], give or take [SLACK], after the last synchronisation burst, and
     * a block passed its CRC within the last [RECENT] bits: once the carrier is gone, the timing is no longer trusted,
     * or noise would pass the looser check at some slot or other.
     */
    private fun inSlot(start: Long): Boolean {
        val at = anchor?.first ?: return false
        if (lastGood < 0 || count - lastGood > RECENT) return false
        val r = Math.floorMod(start - at, Tetra.SLOT_BITS.toLong())
        return r <= SLACK || r >= Tetra.SLOT_BITS - SLACK
    }

    /**
     * The blocks of a normal burst whose training sequence ends before bit [t]. One taken only through the looser
     * check ([loose]) is passed on only when a block of it decodes: noise passes that check now and then, and would
     * otherwise be counted as damaged blocks or as traffic.
     */
    private fun normal(t: Long, half: Boolean, loose: Boolean) {
        val sc = scrambling ?: return
        val b1 = take(t - 14 - 216, 216) ?: return
        val b2 = take(t + 22 + 16, 216) ?: return
        if (half) {
            val a = Tetra.decodeBlockSoft(Tetra.SCH_HD, b1, sc)
            if (a != null) lastGood = count
            if (a != null || !loose) onEvent(t, TetraEvent.Block(a != null, a?.let(Tetra::parseMacs).orEmpty()), 0)
            // The second half: signalling too (SCH/HD, BNCH), or traffic when a traffic slot's first half was stolen,
            // so only passed on when intact, for its PDUs, and kept out of the error rate: a failure there is not
            // known to be a damaged block, so counting the successes alone would lower the rate.
            Tetra.decodeBlockSoft(Tetra.SCH_HD, b2, sc)?.let { lastGood = count; onEvent(t, TetraEvent.Block(true, Tetra.parseMacs(it), counted = false), 1) }
        } else {
            val f = Tetra.decodeBlockSoft(Tetra.SCH_F, b1 + b2, sc)
            // Training 1 is also a traffic slot (speech or circuit data): not a signalling block, so not counted as
            // damaged when it fails, but as traffic when it falls on a slot (issue #41).
            if (f != null) { lastGood = count; onEvent(t, TetraEvent.Block(true, Tetra.parseMacs(f)), 0) }
            else if (!loose) timeslotAt(t - N_AT)?.let { onEvent(t, TetraEvent.Traffic(it), 0) }
        }
    }

    private companion object {
        const val RING = 2048
        val Y = 0x30673A7067L
        const val Y_MASK = (1L shl 38) - 1
        val N = 0x343A74L
        val P = 0x1E90DEL
        const val T_MASK = (1L shl 22) - 1
        /** Where the training sequences sit in their slots, bits. */
        const val Y_AT = Tetra.SB_BLOCK1 + 120
        const val N_AT = Tetra.NB_BLOCK1 + 216 + 14
        /** Bits a slot may be off its place: the phases differ by a symbol, and the clocks drift between bursts. */
        const val SLACK = 4L
        /** Errors allowed in a training sequence found where a slot's lies (22 bits, 38 for the synchronisation one). */
        const val T_LOOSE = 4
        const val Y_LOOSE = 7
        /** How long after the last intact block the looser check still applies: two multiframes, bits. */
        const val RECENT = 2L * 18 * 4 * Tetra.SLOT_BITS
    }
}

/**
 * π/4-DQPSK at 4 samples per symbol: matched filter, the carrier's residual offset taken out (the 4th power of the
 * phase steps), and the four sampling phases each read as bits. Events of the same burst found in several phases are
 * passed on once, in the order of the bursts.
 */
class TetraDemod(private val onEvent: (TetraEvent) -> Unit) {
    private val h = Tetra.rrc(SPS)
    private val hr = FloatArray(2 * h.size)
    private val hi = FloatArray(2 * h.size)
    private var pos = 0
    private var n = 0L
    private val lastR = FloatArray(SPS)
    private val lastI = FloatArray(SPS)
    private var accR = 0.0
    private var accI = 0.0

    /** An event waiting for the other phases to report the same burst ([key]: the cell, or a block's half). */
    private class Pending(val key: Int, val sym: Long, var event: TetraEvent)
    private val pending = ArrayList<Pending>()

    private val phases = Array(SPS) { p ->
        TetraBits { bitAt, e, half ->
            val sym = bitAt / 2
            flushBefore(sym - SAME)
            val key = if (e is TetraEvent.Cell) 0 else 1 + half
            val q = pending.firstOrNull { it.key == key && kotlin.math.abs(sym - it.sym) <= SAME }
            if (q == null) pending += Pending(key, sym, e) else if (better(e, q.event)) q.event = e
            if (e is TetraEvent.Cell) share(p)
        }
    }

    /** An intact block beats a damaged one or a traffic slot (a block another phase could not decode). */
    private fun better(e: TetraEvent, old: TetraEvent) = e is TetraEvent.Block && e.ok && !(old is TetraEvent.Block && old.ok)

    private fun flushBefore(sym: Long) {
        if (pending.none { it.sym < sym }) return
        val done = pending.filter { it.sym < sym }.sortedBy { it.sym }
        pending.removeAll(done.toSet())
        done.forEach { onEvent(it.event) }
    }

    private fun share(from: Int) { val s = phases[from].scrambling; val a = phases[from].anchor; phases.forEach { it.scrambling = s; it.anchor = a } }

    /** The residual offset, Hz. */
    val offsetHz: Double get() = atan2(-accI, -accR) / 4 * Tetra.SYMBOL_RATE / (2 * PI)

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        val m = h.size
        for (i in 0 until count) {
            hr[pos] = re[i]; hr[pos + m] = re[i]
            hi[pos] = im[i]; hi[pos + m] = im[i]
            if (++pos == m) pos = 0
            var yr = 0f
            var yi = 0f
            for (k in 0 until m) { yr += h[k] * hr[pos + k]; yi += h[k] * hi[pos + k] }
            val p = (n % SPS).toInt()
            n++
            // The phase step from the same phase one symbol before.
            val dr = yr * lastR[p] + yi * lastI[p]
            val di = yi * lastR[p] - yr * lastI[p]
            lastR[p] = yr; lastI[p] = yi
            val mag = dr * dr + di * di
            if (mag <= 0f) continue
            // (dr + j di)^4, normalised: its angle is 4 × the offset plus π.
            val r2 = dr * dr - di * di
            val i2 = 2 * dr * di
            val r4 = (r2 * r2 - i2 * i2) / mag
            val i4 = (2 * r2 * i2) / mag
            accR += (r4 - accR) * 0.002
            accI += (i4 - accI) * 0.002
            val th = atan2(-accI, -accR) / 4
            val c = cos(th).toFloat()
            val s = sin(th).toFloat()
            val x = dr * c + di * s
            val y = di * c - dr * s
            // Soft values in amplitude units (the step's length is the square of the carrier's): the high bit is set
            // by a negative imaginary part, the low by a negative real one.
            val g = 1f / sqrt(sqrt(mag))
            phases[p].push(Tetra.dibit(x, y), -y * g, -x * g)
        }
        flushBefore(n / SPS - SAME - 300)
    }

    companion object {
        const val SPS = 4
        /** Events closer than this (symbols) are the same burst. */
        private const val SAME = 100L
    }
}

/**
 * A TETRA carrier from the radio's bytes: the channel [offsetHz] from the tuning brought to 0 Hz and narrowed to 72 kHz
 * (the radio tuned a quarter of the rate below, as the other tools), centred on the carrier, demodulated.
 */
class TetraReceiver(onEvent: (TetraEvent) -> Unit) {
    private val d1 = Decimator(8, 0.045, taps = 48)
    private val d2 = FloatDecimator(4, 14_000.0 / 288_000.0, 64)
    private val centre = CarrierCentre(72_000.0, 13_000.0, bursty = false)
    private val demod = TetraDemod(onEvent)
    private val aR = FloatArray(65536); private val aI = FloatArray(65536)
    private val bR = FloatArray(16384); private val bI = FloatArray(16384)
    private val cR = FloatArray(16384); private val cI = FloatArray(16384)
    private var powerSum = 0.0
    private var powerN = 0

    /** The carrier's offset from the tuned channel, Hz. */
    val offsetHz: Double get() = centre.offsetHz + demod.offsetHz

    /** Mean power of the channel since the last call, dB of full scale. */
    fun takePowerDb(): Double { val v = if (powerN > 0) 10 * kotlin.math.log10(powerSum / powerN + 1e-15) else -150.0; powerSum = 0.0; powerN = 0; return v }

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = minOf(len - off, 2 * 8 * 8192)
            val chunk = if (off == 0 && n == len) buf else buf.copyOfRange(off, off + n)
            val k = d1.process(chunk, n, aR, aI, 0)
            val m = d2.process(aR, aI, k, bR, bI)
            centre.process(bR, bI, m, cR, cI)
            for (i in 0 until m) { powerSum += (cR[i] * cR[i] + cI[i] * cI[i]).toDouble(); powerN++ }
            demod.feed(cR, cI, m)
            off += n
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_304_000
        /** The 380-400 MHz band of the emergency services, and the 410-430 and 450-470 MHz of the others. */
        val BANDS = listOf(380_000_000L..400_000_000L, 410_000_000L..430_000_000L, 450_000_000L..470_000_000L)
    }
}

/**
 * Whether a carrier is TETRA, from a short capture (a fraction of a second): its training sequences, found in the
 * phase steps at 4 samples per symbol. A downlink carrier sends one in every slot (about 70 a second).
 */
object TetraProof {
    /**
     * How many training sequences [re]/[im] (72 kHz, centred on the carrier) hold that come back a whole number of
     * slots after another: noise matches a sequence now and then, never in step with the slots.
     */
    fun count(re: FloatArray, im: FloatArray, n: Int): Int {
        val sps = TetraDemod.SPS
        val h = Tetra.rrc(sps)
        val fr = FloatArray(n); val fi = FloatArray(n)
        for (i in 0 until n) {
            var yr = 0f; var yi = 0f
            for (k in h.indices) { val j = i - k; if (j >= 0) { yr += h[k] * re[j]; yi += h[k] * im[j] } }
            fr[i] = yr; fi[i] = yi
        }
        // The residual offset from the whole capture.
        var ar = 0.0; var ai = 0.0
        for (i in sps until n) {
            val dr = fr[i] * fr[i - sps] + fi[i] * fi[i - sps]; val di = fi[i] * fr[i - sps] - fr[i] * fi[i - sps]
            val m = dr * dr + di * di
            if (m <= 0f) continue
            val r2 = dr * dr - di * di; val i2 = 2 * dr * di
            ar += (r2 * r2 - i2 * i2) / m; ai += 2 * r2 * i2 / m
        }
        val th = atan2(-ai, -ar) / 4
        val c = cos(th).toFloat(); val s = sin(th).toFloat()
        val counters = Array(sps) { TrainCounter() }
        for (i in sps until n) {
            val dr = fr[i] * fr[i - sps] + fi[i] * fi[i - sps]; val di = fi[i] * fr[i - sps] - fr[i] * fi[i - sps]
            counters[i % sps].push(Tetra.dibit(dr * c + di * s, di * c - dr * s))
        }
        return counters.maxOf { it.inStep() }
    }

    private class TrainCounter {
        private var reg = 0L
        private var n = 0
        private val hits = ArrayList<Int>()
        fun push(d: Int) { bit((d shr 1) and 1); bit(d and 1) }
        private fun bit(v: Int) {
            reg = (reg shl 1) or v.toLong(); n++
            val t = reg and ((1L shl 22) - 1)
            if (n >= 22 && (java.lang.Long.bitCount(t xor 0x343A74L) <= 1 || java.lang.Long.bitCount(t xor 0x1E90DEL) <= 1)) hits += n
        }
        /** Hits a whole number of slots (±2 bits) after an earlier one. */
        fun inStep(): Int = hits.withIndex().count { (i, h) ->
            (0 until i).any { j -> val d = h - hits[j]; val r = d % Tetra.SLOT_BITS; d > 0 && (r <= 2 || r >= Tetra.SLOT_BITS - 2) }
        }
    }
}

/**
 * A call in progress as the tool shows it (issue #41): what kind of call and where it is on the air, never who is in it
 * nor what is said. No address, identity or call identifier is kept here.
 */
data class TetraCall(
    val kind: Kind?,
    /** Speech (TCH/S), circuit data, or not said yet. */
    val speech: Boolean?,
    val cipher: Cipher,
    val duplex: Boolean?,
    /** 1 (lowest) to 15 (pre-emptive), null when not given. */
    val priority: Int?,
    val timeslots: List<Int>,
    val carrier: Int?,
    val frequencyHz: Long?,
    /** On the carrier the tool is tuned to, so its traffic slots can be seen; null when unknown. */
    val onThisCarrier: Boolean?,
    val startMs: Long,
    val durationMs: Long,
    /** Someone was granted the floor and has not ceased. */
    val transmitting: Boolean,
) {
    enum class Kind { INDIVIDUAL, GROUP, BROADCAST }
    /**
     * Clear, or end to end (the call said so). There is no air-encrypted call: a call is only listed when its call
     * control was read, that is received with MAC encryption mode 00, and the cell's SYSINFO bit only says that the
     * cell offers air interface encryption, not that this call uses it (issue #41).
     */
    enum class Cipher { CLEAR, END_TO_END }
}

/**
 * The calls a cell's call control announces, followed by their call identifier from set-up to release: kind, speech or
 * data, encryption, timeslots and carrier from the MAC channel allocation, the floor from D-TX GRANTED and D-TX
 * CEASED. A call nobody speaks of any more ends after a while, as a release may be missed. The identifier is only the
 * key here and never leaves this class.
 */
class TetraCallTracker {
    private class Live(val startMs: Long) {
        var lastMs = startMs
        var kind: TetraCall.Kind? = null
        var speech: Boolean? = null
        var endToEnd = false
        var duplex: Boolean? = null
        var priority: Int? = null
        var timeslots = emptyList<Int>()
        var carrier: Int? = null
        var band: Int? = null
        var offset: Int? = null
        var transmitting = false
    }

    private val live = LinkedHashMap<Int, Live>()
    private var cell: Tetra.Mac.SysInfo? = null
    /** The frequency the radio is tuned to, Hz, to tell a carrier heard by its number alone. */
    var tunedHz: Long? = null

    fun sysInfo(s: Tetra.Mac.SysInfo) { cell = s }

    fun resource(r: Tetra.Mac.Resource, nowMs: Long) {
        val m = r.cmce ?: return
        val id = m.callId ?: return
        if (m.type == Tetra.D_RELEASE || m.type == Tetra.D_DISCONNECT) { live.remove(id); return }
        val c = live[id] ?: Live(nowMs).also {
            if (live.size >= MAX) live.remove(live.keys.first())
            live[id] = it
        }
        c.lastMs = nowMs
        m.basic?.let { b ->
            c.kind = when (b.communication) { 0 -> TetraCall.Kind.INDIVIDUAL; 3 -> TetraCall.Kind.BROADCAST; else -> TetraCall.Kind.GROUP }
            c.speech = b.speech
            if (b.endToEnd) c.endToEnd = true
        }
        if (m.endToEnd == true) c.endToEnd = true
        m.duplex?.let { c.duplex = it }
        m.priority?.takeIf { it > 0 }?.let { c.priority = it }
        r.alloc?.let { a ->
            if (a.timeslots != 0) c.timeslots = a.slots
            c.carrier = a.carrier
            c.band = a.band; c.offset = a.offset
        }
        when (m.type) {
            // Granted, or granted to another user: someone speaks.
            Tetra.D_SETUP, Tetra.D_CONNECT, Tetra.D_CONNECT_ACK, Tetra.D_TX_GRANTED, Tetra.D_TX_INTERRUPT, Tetra.D_CALL_RESTORE ->
                if (m.txGrant == 0 || m.txGrant == 3) c.transmitting = true
            Tetra.D_TX_CEASED, Tetra.D_TX_WAIT -> c.transmitting = false
        }
    }

    /** A traffic slot in [timeslot] of the tuned carrier: the calls there are alive. */
    fun traffic(timeslot: Int, nowMs: Long) {
        live.values.forEach { if (timeslot in it.timeslots && onThisCarrier(it) == true) it.lastMs = nowMs }
    }

    /** Drops the calls not heard of for a while: sooner when nobody had the floor. */
    fun expire(nowMs: Long) {
        live.values.removeAll { nowMs - it.lastMs > (if (it.transmitting) ON_AIR_TIMEOUT_MS else IDLE_TIMEOUT_MS) }
    }

    fun calls(nowMs: Long): List<TetraCall> = live.values.reversed().map { c ->
        TetraCall(
            kind = c.kind, speech = c.speech,
            cipher = if (c.endToEnd) TetraCall.Cipher.END_TO_END else TetraCall.Cipher.CLEAR,
            duplex = c.duplex, priority = c.priority, timeslots = c.timeslots, carrier = c.carrier, frequencyHz = frequencyHz(c),
            onThisCarrier = onThisCarrier(c), startMs = c.startMs, durationMs = (nowMs - c.startMs).coerceAtLeast(0), transmitting = c.transmitting,
        )
    }

    /** The carrier's frequency: its own band when the allocation gave one, else the cell's. */
    private fun frequencyHz(c: Live): Long? {
        val carrier = c.carrier ?: return null
        val band = c.band ?: cell?.band ?: return null
        val offset = c.offset ?: cell?.offset ?: return null
        return Tetra.downlinkHz(band, carrier, offset)
    }

    /**
     * The call's frequency against the tuning, nearest carrier (carriers are 25 kHz apart): the radio may be on a
     * secondary carrier, which hears the cell's SYSINFO too, and it names the main carrier. Only without a tuning is
     * the tuned carrier taken to be the main one.
     */
    private fun onThisCarrier(c: Live): Boolean? {
        val carrier = c.carrier ?: return null
        val hz = frequencyHz(c)
        val tuned = tunedHz
        if (hz != null && tuned != null) return kotlin.math.abs(hz - tuned) < 12_500
        val s = cell ?: return null
        return if (c.band == null || c.band == s.band) carrier == s.mainCarrier else null
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 30_000L
        const val ON_AIR_TIMEOUT_MS = 90_000L
        const val MAX = 32
    }
}
