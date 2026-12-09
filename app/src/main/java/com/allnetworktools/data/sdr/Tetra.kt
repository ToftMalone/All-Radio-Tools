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

    /** A signalling block's MAC PDU, as far as this tool reads it. */
    sealed interface Mac {
        /** A message to or from a terminal; [cmce] the call-control message type when it carries one, [encrypted] when it is. */
        data class Resource(val encrypted: Boolean, val cmce: Int?) : Mac
        /** The cell's broadcast: its location area and whether the air interface is encrypted. */
        data class SysInfo(val locationArea: Int, val airEncryption: Boolean) : Mac
        data object Other : Mac
    }

    /** CMCE message types of the downlink that set up or carry a call or short data. */
    const val CMCE_SETUP = 7
    const val CMCE_SDS = 15

    fun parseMac(b: IntArray): Mac = when (value(b, 0, 2)) {
        0 -> {
            val enc = value(b, 4, 2) != 0
            val len = value(b, 7, 6)
            var cmce: Int? = null
            if (!enc && len in 1..61) {
                var at = 16
                when (value(b, 13, 3)) { 1, 3, 4 -> at += 24; 2 -> at += 10; 5, 7 -> at += 34; 6 -> at += 30 }
                if (at + 20 < b.size) {
                    if (b[at++] == 1) at += 4
                    if (b[at++] == 1) at += 8
                    if (b[at++] == 0 && at + 12 < b.size) {
                        val llc = value(b, at, 4); at += 4
                        when (llc) { 0, 1 -> at += 2; 2, 3, 6, 7 -> at += 1 }
                        if (at + 8 <= b.size && value(b, at, 3) == 1) cmce = value(b, at + 3, 5)
                    }
                }
            }
            Mac.Resource(enc, cmce)
        }
        2 -> if (value(b, 2, 2) == 0 && b.size >= 123) Mac.SysInfo(value(b, 82, 14), b[122] == 1) else Mac.Other
        else -> Mac.Other
    }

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

    /** One normal downlink slot (for the tests): two SCH/HD halves with training 2, or one SCH/F with training 1. */
    fun normalSlot(scrambling: Int, full: IntArray?, half1: IntArray?, rnd: java.util.Random = java.util.Random(2)): IntArray {
        val b = IntArray(SLOT_BITS) { rnd.nextInt(2) }
        if (full != null) {
            val e = encodeBlock(SCH_F, full, scrambling)
            e.copyInto(b, NB_BLOCK1, 0, 216); e.copyInto(b, NB_BLOCK1 + 216 + 14 + 22 + 16, 216, 432)
            N_TRAIN.copyInto(b, NB_BLOCK1 + 216 + 14)
        } else {
            encodeBlock(SCH_HD, half1 ?: IntArray(124), scrambling).copyInto(b, NB_BLOCK1)
            P_TRAIN.copyInto(b, NB_BLOCK1 + 216 + 14)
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
    data class Block(val ok: Boolean, val mac: Tetra.Mac?) : TetraEvent
}

/**
 * The bits of one symbol phase: finds the training sequences in them and decodes the blocks around each. A cell's
 * normal bursts are scrambled with its codes, so they are read once a synchronisation burst gave them.
 */
internal class TetraBits(private val onEvent: (Long, TetraEvent) -> Unit) {
    private val ring = IntArray(RING)
    private var count = 0L
    private var reg = 0L
    private var pendingSb = -1L
    private var pendingNb = -1L
    private var pendingNbP = false
    var scrambling: Int? = null

    fun push(d: Int) { bit((d shr 1) and 1); bit(d and 1) }

    private fun bit(v: Int) {
        ring[(count % RING).toInt()] = v
        count++
        reg = ((reg shl 1) or v.toLong())
        if (count >= 38 && pendingSb < 0 && java.lang.Long.bitCount((reg and Y_MASK) xor Y) <= 3) pendingSb = count - 38
        if (count >= 22 && pendingNb < 0) {
            val t = reg and T_MASK
            val n = java.lang.Long.bitCount(t xor N)
            val p = java.lang.Long.bitCount(t xor P)
            if (n <= 1 || p <= 1) { pendingNb = count - 22; pendingNbP = p < n }
        }
        if (pendingSb >= 0 && count >= pendingSb + 38 + 30 + 216) { sync(pendingSb); pendingSb = -1 }
        if (pendingNb >= 0 && count >= pendingNb + 22 + 16 + 216) { normal(pendingNb, pendingNbP); pendingNb = -1 }
    }

    private fun take(from: Long, n: Int): IntArray? {
        if (from < 0 || from < count - RING) return null
        return IntArray(n) { ring[((from + it) % RING).toInt()] }
    }

    private fun sync(y: Long) {
        val b1 = take(y - 120, 120) ?: return
        val s = Tetra.decodeBlock(Tetra.BSCH, b1, Tetra.SCRAMB_BSCH)?.let(Tetra::parseSync) ?: return
        scrambling = Tetra.cellScrambling(s.mcc, s.mnc, s.colour)
        onEvent(y, TetraEvent.Cell(s))
        val b2 = take(y + 38 + 30, 216) ?: return
        val hd = Tetra.decodeBlock(Tetra.SCH_HD, b2, scrambling!!)
        onEvent(y, TetraEvent.Block(hd != null, hd?.let(Tetra::parseMac)))
    }

    private fun normal(t: Long, half: Boolean) {
        val sc = scrambling ?: return
        val b1 = take(t - 14 - 216, 216) ?: return
        val b2 = take(t + 22 + 16, 216) ?: return
        if (half) {
            val a = Tetra.decodeBlock(Tetra.SCH_HD, b1, sc)
            onEvent(t, TetraEvent.Block(a != null, a?.let(Tetra::parseMac)))
        } else {
            val f = Tetra.decodeBlock(Tetra.SCH_F, b1 + b2, sc)
            // Training 1 is also a traffic slot (speech): not a signalling block, so not counted when it fails.
            if (f != null) onEvent(t, TetraEvent.Block(true, Tetra.parseMac(f)))
        }
    }

    private companion object {
        const val RING = 2048
        val Y = 0x30673A7067L
        const val Y_MASK = (1L shl 38) - 1
        val N = 0x343A74L
        val P = 0x1E90DEL
        const val T_MASK = (1L shl 22) - 1
    }
}

/**
 * π/4-DQPSK at 4 samples per symbol: matched filter, the carrier's residual offset taken out (the 4th power of the
 * phase steps), and the four sampling phases each read as bits. Events of the same burst found in several phases are
 * passed on once.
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
    /** A burst's events wait for the other phases to report the same burst: the best of them is passed on. */
    private var pendingCell: Pair<Long, TetraEvent.Cell>? = null
    private var pendingBlock: Pair<Long, TetraEvent.Block>? = null
    private val phases = Array(SPS) { p ->
        TetraBits { bitAt, e ->
            val sym = bitAt / 2
            when (e) {
                is TetraEvent.Cell -> { if (pendingCell == null || sym - pendingCell!!.first > SAME) { flush(true); pendingCell = sym to e }; shareScrambling(p) }
                is TetraEvent.Block -> {
                    val q = pendingBlock
                    if (q == null || sym - q.first > SAME) { flush(true); pendingBlock = sym to e }
                    else if (!q.second.ok && e.ok) pendingBlock = q.first to e
                }
            }
        }
    }

    private fun flush(force: Boolean) {
        val now = n / SPS
        pendingCell?.let { if (force || now - it.first > SAME + 300) { onEvent(it.second); pendingCell = null } }
        pendingBlock?.let { if (force || now - it.first > SAME + 300) { onEvent(it.second); pendingBlock = null } }
    }

    private fun shareScrambling(from: Int) { val s = phases[from].scrambling; phases.forEach { it.scrambling = s } }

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
            phases[p].push(Tetra.dibit(dr * c + di * s, di * c - dr * s))
        }
        flush(false)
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
