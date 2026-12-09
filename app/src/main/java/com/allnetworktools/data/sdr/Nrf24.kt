package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atan2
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
 * Enhanced ShockBurst at 2 Mbit/s from 8 MS/s with the channel centred: the phase turn summed over a bit for each of
 * four sample phases, its sign a bit; a preamble (10 alternating bits) with the signal over the noise starts a packet,
 * read for as long as the longest one can be, then [Nrf24.parse] keeps it if its CRC holds.
 */
class Nrf24Demod(private val onPacket: (Nrf24Packet) -> Unit) {
    var channel = 0
    private var pr = 0f; private var pi = 0f
    private val dLast = FloatArray(SPS)
    private var dsum = 0f
    private var k = 0L
    private var noise = 0.0
    private var power = 0.0
    private val regs = IntArray(SPS)
    private val collecting = arrayOfNulls<IntArray>(SPS)
    private val count = IntArray(SPS)
    private val level = FloatArray(SPS)
    private var lastFoundK = -1_000_000L

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (i in 0 until n) {
            val xr = re[i]; val xi = im[i]
            val p = xr * xr + xi * xi
            power += (p - power) * 0.1
            if (k < 2_000) noise += (p - noise) / (k + 1) else if (p < 2 * noise) noise += 1e-3 * (p - noise) else noise += 1e-6 * (p - noise)
            val d = atan2((xi * pr - xr * pi).toDouble(), (xr * pr + xi * pi).toDouble()).toFloat()
            pr = xr; pi = xi
            val slot = (k and 3).toInt()
            dsum += d - dLast[slot]; dLast[slot] = d
            val bit = if (dsum > 0) 1 else 0
            val c = collecting[slot]
            if (c != null) {
                c[count[slot]++] = bit
                if (count[slot] == MAX_BITS + SLACK) {
                    collecting[slot] = null
                    // Noise just before the preamble can look like its first bits: the packet may start a few bits on.
                    if (k - lastFoundK > 200) {
                        for (s in 0..SLACK) {
                            val pkt = Nrf24.parse(c.copyOfRange(s, s + MAX_BITS), MAX_BITS, channel, level[slot]) ?: continue
                            lastFoundK = k; onPacket(pkt); break
                        }
                    }
                }
            } else {
                regs[slot] = ((regs[slot] shl 1) or bit) and 0xFF
                val loud = power > 6 * noise
                if (loud && (regs[slot] == 0xAA || regs[slot] == 0x55)) {
                    collecting[slot] = IntArray(MAX_BITS + SLACK)
                    count[slot] = 0
                    level[slot] = (10 * log10(maxOf(power, 1e-12))).toFloat()
                }
            }
            k++
        }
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
    }
}
