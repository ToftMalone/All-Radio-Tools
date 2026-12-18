package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/** What an nRF24 device looks like from its packets. */
enum class Nrf24Kind { LogitechMouse, LogitechKeyboard, Logitech, Microsoft, Other }

/** One Enhanced ShockBurst packet: its address, payload, channel and level. */
class Nrf24Packet(val address: ByteArray, val payload: ByteArray, val channel: Int, val levelDb: Float) {
    val addressText: String get() = address.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
}

/**
 * Nordic nRF24 Enhanced ShockBurst, the 2.4 GHz link of many wireless mice, keyboards and presenters (Logitech
 * Unifying, Microsoft, and the cheap ones): preamble, a 3 to 5-byte address, a 9-bit control field (length, packet id,
 * no-ack), up to 32 bytes, CRC-16. Read without knowing the address, as MouseJack does: any preamble followed by bits
 * whose CRC holds. Detection only: which devices are around, of what kind, on which channels; keystrokes are not shown.
 * After the Mayhem firmware's nrf_rx.
 */
object Nrf24 {
    fun channelHz(ch: Int): Long = 2_400_000_000L + ch * 1_000_000L

    /** CRC-16-CCITT over [n] bits, from all ones. */
    fun crc16(bits: IntArray, from: Int, n: Int): Int {
        var crc = 0xFFFF
        for (i in 0 until n) {
            val b = bits[from + i]
            crc = crc xor (b shl 15)
            crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            crc = crc and 0xFFFF
        }
        return crc
    }

    /** A packet's bits on the air, preamble first (for the tests). */
    fun airBits(address: ByteArray, payload: ByteArray, pid: Int = 0): IntArray {
        val body = ArrayList<Int>()
        for (b in address) for (k in 7 downTo 0) body += (b.toInt() shr k) and 1
        for (k in 5 downTo 0) body += (payload.size shr k) and 1
        body += (pid shr 1) and 1; body += pid and 1; body += 0
        for (b in payload) for (k in 7 downTo 0) body += (b.toInt() shr k) and 1
        val crc = crc16(body.toIntArray(), 0, body.size)
        for (k in 15 downTo 0) body += (crc shr k) and 1
        val first = body[0]
        return p8(first) + body.toIntArray()
    }

    /** The preamble before an address starting with [first]: alternating, its last bit unlike the address's first. */
    private fun p8(first: Int) = IntArray(8) { i -> if (i % 2 == 0) first else 1 - first }.let { p -> if (p[7] == first) IntArray(8) { 1 - p[it] } else p }

    /**
     * The packet in [bits] (from just after a preamble), trying 5, 4 and 3-byte addresses: the one whose CRC holds.
     */
    fun parse(bits: IntArray, n: Int, channel: Int, levelDb: Float): Nrf24Packet? {
        for (alen in intArrayOf(5, 4, 3)) {
            val a = alen * 8
            if (n < a + 9 + 16) continue
            var len = 0
            for (k in 0 until 6) len = (len shl 1) or bits[a + k]
            if (len > 32) continue
            val total = a + 9 + len * 8
            if (n < total + 16) continue
            var crc = 0
            for (k in 0 until 16) crc = (crc shl 1) or bits[total + k]
            if (crc16(bits, 0, total) != crc) continue
            val addr = ByteArray(alen) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or bits[i * 8 + k]; v.toByte() }
            // An address of all zeros or all ones is noise that happened to pass.
            if (addr.all { it.toInt() == 0 } || addr.all { it.toInt() == -1 }) continue
            val pay = ByteArray(len) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or bits[a + 9 + i * 8 + k]; v.toByte() }
            return Nrf24Packet(addr, pay, channel, levelDb)
        }
        return null
    }

    /** What a device is, from one of its payloads. */
    fun kind(p: ByteArray): Nrf24Kind {
        if (p.isEmpty()) return Nrf24Kind.Other
        // Logitech Unifying: the last byte makes the sum zero.
        if (p.size >= 5 && p.sumOf { it.toInt() and 0xFF } and 0xFF == 0) {
            return when (p[1].toInt() and 0xFF) {
                0xC2 -> Nrf24Kind.LogitechMouse
                0xD3, 0xC1, 0x4B -> Nrf24Kind.LogitechKeyboard
                else -> Nrf24Kind.Logitech
            }
        }
        // Microsoft: a device type byte, then 0x78 (keyboard) or 0x38.
        if (p.size >= 16 && (p[1].toInt() and 0xFF) in intArrayOf(0x78, 0x38)) return Nrf24Kind.Microsoft
        return Nrf24Kind.Other
    }

    /** Logitech mouse frames are not encrypted: a receiver takes forged ones (MouseJack). */
    fun unencryptedMouse(kind: Nrf24Kind) = kind == Nrf24Kind.LogitechMouse

    /** GFSK at [sps] samples a bit, 2 Mbit/s with ±320 kHz (for the tests). */
    fun modulate(bits: IntArray, sps: Int = 4, devHz: Double = 320_000.0, rate: Double = 8e6, leadBits: Int = 40): Pair<FloatArray, FloatArray> {
        val n = (bits.size + 2 * leadBits) * sps
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = 0.0
        var f = 0.0
        for (k in 0 until n) {
            val b = (k / sps) - leadBits
            val target = if (b in bits.indices) (if (bits[b] == 1) devHz else -devHz) else 0.0
            f += (target - f) * 0.5
            ph += 2 * PI * f / rate
            val on = b in -8 until bits.size + 8
            re[k] = if (on) cos(ph).toFloat() else 0f; im[k] = if (on) sin(ph).toFloat() else 0f
        }
        return re to im
    }
}
/**
 * Enhanced ShockBurst at 2 Mbit/s from 8 MS/s with the channel centred. A 15-tap filter keeps the channel (about
 * ±1.4 MHz: the GFSK main lobe and a carrier offset of some 100 kHz) so that the 8 MHz of noise around it does not reach
 * the discriminator; the sine of the phase turn summed over a bit, for each of four sample phases, against the
 * power-weighted mean turn of the last 8 bits (the carrier offset), gives the bit. A preamble (8 alternating bits) with
 * the signal over the noise floor starts a packet, read for as long as the longest one can be with the offset frozen;
 * [Nrf24.parse] keeps it if its CRC holds and its bits stand clear of the threshold as a packet's do (noise that passed
 * a 16-bit CRC by chance does not).
 */
class Nrf24Demod(private val onPacket: (Nrf24Packet) -> Unit) {
    var channel = 0
    private var dcR = 0.0
    private var dcI = 0.0
    private val nt = 15
    private val taps = FloatArray(nt).also { t ->
        val fc = 0.18
        val v = DoubleArray(nt) { i ->
            val m = i - (nt - 1) / 2.0
            (if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)) * (0.54 - 0.46 * cos(2 * PI * i / (nt - 1)))
        }
        val s = v.sum()
        for (i in 0 until nt) t[i] = (v[i] / s).toFloat()
    }
    private val hr = FloatArray(2 * nt)
    private val hi = FloatArray(2 * nt)
    private var hp = 0
    private var pr = 0f; private var pi = 0f; private var pp = 0f
    private val dLast = FloatArray(SPS)
    private var dsum = 0f
    private val wRing = FloatArray(BIAS_BITS * SPS)
    private val qRing = FloatArray(BIAS_BITS * SPS)
    private var wPos = 0
    private var sumW = 0.0
    private var sumQ = 0.0
    private var k = 0L
    private var power = 0.0
    // The noise floor: the quietest of the last block means of the filtered power.
    private var blockSum = 0.0
    private var blockN = 0
    private val blocks = DoubleArray(NOISE_BLOCKS) { Double.MAX_VALUE }
    private var blockPos = 0
    private var noise = Double.MAX_VALUE
    private val regs = IntArray(SPS)

    /** One sample phase: its bit sums kept a while, and the preambles found in them still to be read. */
    private inner class Slot {
        val sums = FloatArray(RING)
        var n = 0L
        /** Bits up to here belong to a packet already found. */
        var until = 0L
        val at = LongArray(PENDING)
        val bias = FloatArray(PENDING)
        val last = IntArray(PENDING)
        val level = FloatArray(PENDING)
        var pending = 0
        /** The bit of the last preamble match, and whether the run of matches it ends was taken. */
        private var lastMatch = -10L
        private var runTaken = false
        private val bits = IntArray(MAX_BITS + SLACK)
        private val margin = FloatArray(MAX_BITS + SLACK)

        fun push(sum: Float) {
            sums[(n and (RING - 1).toLong()).toInt()] = sum
            n++
            while (pending > 0 && n - at[0] >= MAX_BITS + SLACK) {
                val a = at[0]; val b = bias[0]; val l = last[0]; val lv = level[0]
                pending--
                for (j in 0 until pending) { at[j] = at[j + 1]; bias[j] = bias[j + 1]; last[j] = last[j + 1]; level[j] = level[j + 1] }
                read(a, b, l, lv)
            }
        }

        fun trigger(b: Float, lastBit: Int, lv: Float) {
            // A longer alternation matches on every bit: its first match, read a few bits on, covers the rest of it.
            val more = n == lastMatch + 1
            lastMatch = n
            if (more && runTaken) return
            runTaken = false
            if (n < until) return
            // Full: the youngest start (most likely alternating bits inside a packet still to be read) gives way.
            if (pending == PENDING) pending--
            at[pending] = n; bias[pending] = b; last[pending] = lastBit; level[pending] = lv; pending++
            runTaken = true
        }

        /** Starts inside a packet already found are dropped at once, so that they leave room for the next one. */
        fun prune() {
            var w = 0
            for (j in 0 until pending) if (at[j] >= until) { at[w] = at[j]; bias[w] = bias[j]; last[w] = last[j]; level[w] = level[j]; w++ }
            pending = w
        }

        private fun read(from: Long, b: Float, lastBit: Int, lv: Float) {
            if (from < until) return
            for (j in 0 until MAX_BITS + SLACK) {
                val v = sums[((from + j) and (RING - 1).toLong()).toInt()] - b
                bits[j] = if (v > 0) 1 else 0
                margin[j] = kotlin.math.abs(v)
            }
            // The preamble alternates into the address's first bit: a start a few bits on must keep alternating. Noise
            // just before the preamble can look like its first bits, so the packet may start a few bits on.
            var prev = lastBit
            for (s in 0..SLACK) {
                if (bits[s] == prev) break
                prev = bits[s]
                val pkt = Nrf24.parse(bits.copyOfRange(s, s + MAX_BITS), MAX_BITS, channel, lv) ?: continue
                val used = pkt.address.size * 8 + 9 + pkt.payload.size * 8 + 16
                if (!clear(margin, s, used)) continue
                // The packet ends at from + s + used; the other sample phases hear the same packet (their bit counts
                // differ from this one's by at most one).
                val end = from + s + used
                for (o in slots) { o.until = end + (o.n - n); o.prune() }
                SdrHealth.good(); onPacket(pkt)
                return
            }
        }
    }

    private val slots = Array(SPS) { Slot() }

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (i in 0 until n) {
            // The HackRF's DC spike, taken away slowly: quick at first, then a notch the 2 MHz signal hardly feels.
            val a = if (k < 10_000) 1.0 / (k + 1) else 1e-4
            dcR += a * (re[i] - dcR); dcI += a * (im[i] - dcI)
            val ur = (re[i] - dcR).toFloat(); val ui = (im[i] - dcI).toFloat()
            hr[hp] = ur; hr[hp + nt] = ur; hi[hp] = ui; hi[hp + nt] = ui
            hp = (hp + 1) % nt
            var xr = 0f; var xi = 0f
            for (j in 0 until nt) { xr += taps[j] * hr[hp + j]; xi += taps[j] * hi[hp + j] }
            val p = xr * xr + xi * xi
            power += (p - power) * 0.05
            blockSum += p
            if (++blockN == NOISE_BLOCK) {
                blocks[blockPos] = blockSum / NOISE_BLOCK; blockPos = (blockPos + 1) % NOISE_BLOCKS
                blockSum = 0.0; blockN = 0
                noise = blocks.min()
            }
            val cross = xi * pr - xr * pi
            // The sine of the phase turn, bounded so that the silence between packets cannot swamp anything.
            val d = (cross / ((p + pp) * 0.5f + 1e-12f)).coerceIn(-1f, 1f)
            pr = xr; pi = xi; pp = p
            val slot = (k and 3).toInt()
            dsum += d - dLast[slot]; dLast[slot] = d
            sumW += cross - wRing[wPos]; wRing[wPos] = cross
            sumQ += p - qRing[wPos]; qRing[wPos] = p
            wPos = (wPos + 1) % wRing.size
            val sl = slots[slot]
            sl.push(dsum)
            val bias = (sumW / maxOf(sumQ, 1e-12) * SPS).toFloat()
            regs[slot] = ((regs[slot] shl 1) or (if (dsum > bias) 1 else 0)) and 0xFF
            if ((regs[slot] == 0xAA || regs[slot] == 0x55) && k > NOISE_BLOCK && power > LOUD * noise) {
                // The preamble's 8 bits hold as many ones as zeros: their mean turn is the carrier offset, frozen for the packet.
                sl.trigger(bias, regs[slot] and 1, (10 * log10(maxOf(power, 1e-12))).toFloat())
            }
            k++
        }
    }

    /** A packet's bits stand clear of the threshold; noise's often fall near it, even when they passed a CRC by chance. */
    private fun clear(m: FloatArray, from: Int, n: Int): Boolean {
        val s = m.copyOfRange(from, from + n)
        s.sort()
        val median = s[n / 2]
        var faint = 0
        for (v in s) if (v < FAINT * median) faint++ else break
        return faint <= n * FAINT_SHARE
    }

    /** Signed 8-bit IQ pairs. */
    fun feed(buf: ByteArray, len: Int, re: FloatArray, im: FloatArray) {
        var off = 0
        while (off + 1 < len) {
            val m = minOf(re.size, (len - off) / 2)
            for (i in 0 until m) { re[i] = buf[off + 2 * i] / 128f; im[i] = buf[off + 2 * i + 1] / 128f }
            feed(re, im, m)
            off += 2 * m
        }
    }

    companion object {
        const val SPS = 4
        const val SAMPLE_RATE = 8_000_000
        /** 5-byte address, control field, 32 bytes, CRC. */
        const val MAX_BITS = 40 + 9 + 256 + 16
        const val SLACK = 8
        private const val RING = 1024
        /** Preambles a sample phase may have waiting to be read. */
        private const val PENDING = 8
        private const val BIAS_BITS = 8
        /** The noise floor: the quietest mean over 512 samples (64 µs) in the last 2 ms. */
        private const val NOISE_BLOCK = 512
        private const val NOISE_BLOCKS = 32
        /** A preamble must stand this far over the noise floor (4.8 dB). */
        private const val LOUD = 3.0
        private const val FAINT = 0.25f
        private const val FAINT_SHARE = 0.08
    }
}
