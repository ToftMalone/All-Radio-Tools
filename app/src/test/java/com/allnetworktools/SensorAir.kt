package com.allnetworktools

import com.allnetworktools.data.sdr.Ism
import com.allnetworktools.data.sdr.TpmsBits
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A 433 MHz transmitter as the HackRF hears it: 8-bit samples at 2 MS/s, the carrier [offHz] from the tuning at [dbHz] of C/N0
 * (its power over the noise's in 1 Hz), in Gaussian noise of 16 steps a component. [dbHz] null: noise alone.
 */
class SensorAir(dbHz: Double?, private val offHz: Double, seed: Long, private val sink: (ByteArray, Int) -> Unit) {
    private val amp = if (dbHz == null) 0f else (SIGMA * sqrt(2 * 10.0.pow(dbHz / 10) / RATE)).toFloat()
    private val rnd = Random(seed)
    private val buf = ByteArray(131_072)
    private var at = 0
    private var phase = rnd.nextInt()
    private var rest = 0.0
    private var bits = 0L
    private var left = 0

    private fun gauss(): Float {
        if (left == 0) { bits = rnd.nextLong(); left = 4 }
        val v = GAUSS[(bits and 0xFFFF).toInt()]
        bits = bits ushr 16; left--
        return v
    }

    /** [us] microseconds of a carrier [hz] away from its place, or of nothing. */
    fun send(us: Double, on: Boolean, hz: Double = 0.0) {
        val step = Math.round((offHz + hz) / RATE * 4294967296.0).toInt()
        val a = if (on) amp else 0f
        rest += us * RATE / 1e6
        while (rest >= 1) {
            rest--
            phase += step
            buf[at++] = Math.round(a * COS[phase ushr 16] + SIGMA * gauss()).coerceIn(-127, 127).toByte()
            buf[at++] = Math.round(a * COS[(phase - 0x40000000) ushr 16] + SIGMA * gauss()).coerceIn(-127, 127).toByte()
            if (at == buf.size) flush()
        }
    }

    fun silence(us: Double) = send(us, false)

    fun flush() { if (at > 0) sink(buf, at); at = 0 }

    fun send(m: SensorMessage) { for ((us, level) in m.levels) if (m.devHz > 0) send(us, true, if (level == 1) m.devHz else -m.devHz) else send(us, level == 1) }

    private companion object {
        const val RATE = 2e6
        const val SIGMA = 16f
        val COS = FloatArray(65_536) { cos(2 * PI * it / 65_536).toFloat() }
        /** The quantiles of a Gaussian, from a large sorted draw of it. */
        val GAUSS = Random(1).let { r -> FloatArray(65_536 * 16) { r.nextGaussian().toFloat() }.also { it.sort() }.let { s -> FloatArray(65_536) { i -> s[16 * i + 8] } } }
    }
}

/** Marks (1) and spaces (0) in µs, or the two tones [devHz] either side, and what must be read from them. */
class SensorMessage(val levels: List<Pair<Double, Int>>, val model: String, val id: String, val tempC: Double? = null, val devHz: Double = 0.0)

/** Messages of random contents; `k` stretches the sender's clock. */
object SensorMessages {
    private fun bits(b: IntArray, n: Int = b.size * 8) = List(n) { (b[it / 8] shr (7 - it % 8)) and 1 }
    private fun hex(s: String) = s.flatMap { c -> val v = c.digitToInt(16); (3 downTo 0).map { (v shr it) and 1 } }
    private fun manchester(b: List<Int>) = b.flatMap { listOf(1 - it, it) }

    private fun ppm(row: List<Int>, rows: Int, pulse: Double, zero: Double, one: Double, gap: Double, k: Double): List<Pair<Double, Int>> = buildList {
        repeat(rows) { r ->
            for (b in row) { add(pulse * k to 1); add((if (b == 1) one else zero) * k to 0) }
            add(pulse * k to 1)
            if (r < rows - 1) add(gap * k to 0)
        }
    }

    fun nexus(r: Random, k: Double = 1.0, rows: Int = 12): SensorMessage {
        while (true) {
            val id = 1 + r.nextInt(254); val t = r.nextInt(500) - 100; val h = 20 + r.nextInt(79)
            val b = intArrayOf(id, 0x80 or (r.nextInt(3) shl 4) or ((t shr 8) and 15), t and 255, 0xF0 or (h shr 4), (h and 15) shl 4)
            if (Ism.crc8(intArrayOf(b[0], b[1], b[2], 0xf0, h), 5, 0x31, 0x6c) == 0) continue // would be a Rubicson
            return SensorMessage(ppm(bits(b, 36), rows, 500.0, 1000.0, 2000.0, 3900.0, k), "Nexus-TH", "$id", t * 0.1)
        }
    }

    fun tx141(r: Random, k: Double = 1.0): SensorMessage {
        val id = 1 + r.nextInt(254); val t = 400 + r.nextInt(500)
        val b = intArrayOf(id, (r.nextInt(3) shl 4) or (t shr 8), t and 255, 20 + r.nextInt(79), 0)
        b[4] = Ism.lfsrDigest8Reflect(b, 4, 0x31, 0xf4)
        val p = buildList {
            repeat(12) {
                repeat(4) { add(833 * k to 1); add(833 * k to 0) }
                for (v in bits(b)) { val w = if (v == 1) 417.0 else 208.0; add(w * k to 1); add((625 - w) * k to 0) }
            }
        }
        return SensorMessage(p.dropLast(1), "LaCrosse-TX141THBv2", "%02x".format(id), (t - 500) * 0.1)
    }

    fun wh2(r: Random, k: Double = 1.0): SensorMessage {
        val id = r.nextInt(256); val t = r.nextInt(400)
        val b = intArrayOf(0xFF, 0x40 or (id shr 4), ((id and 15) shl 4) or (t shr 8), t and 255, 20 + r.nextInt(79), 0)
        b[5] = Ism.crc8(b.copyOfRange(1, 5), 4, 0x31, 0)
        return SensorMessage(bits(b).flatMap { v -> listOf((if (v == 1) 500.0 else 1500.0) * k to 1, 1000.0 * k to 0) }.dropLast(1), "Fineoffset-WH2", "$id", t * 0.1)
    }

    /** EV1527: 24 bits and a stop pulse, six times. */
    fun remote(r: Random, k: Double = 1.0): SensorMessage {
        val code = 0x010101 or r.nextInt(1 shl 24); val u = 464.0 * k
        val row = (23 downTo 0).flatMap { i -> if ((code shr i) and 1 == 1) listOf(3 * u to 1, u to 0) else listOf(u to 1, 3 * u to 0) } + (u to 1)
        return SensorMessage(List(6) { row + (31 * u to 0) }.flatten().dropLast(1), "Generic-Remote", "${code shr 8}")
    }

    /** THGR122N, Oregon Scientific v2.1: each bit sent with its complement, in Manchester, twice. */
    fun oregon(r: Random, k: Double = 1.0): SensorMessage {
        fun rev(v: Int) = ((v and 1) shl 3) or ((v and 2) shl 1) or ((v and 4) shr 1) or ((v and 8) shr 3)
        val id = 1 + r.nextInt(254); val t = r.nextInt(400); val h = 20 + r.nextInt(79)
        val m = intArrayOf(0x1d, 0x20, 0x10 or (id and 15), id and 0xf0, ((t % 10) shl 4) or ((t / 10) % 10), (t / 100) shl 4, ((h % 10) shl 4) or (h / 10), 0x80, 0, 0)
        val sum = (0..6).sumOf { (m[it] shr 4) + (m[it] and 15) } + 8
        m[7] = m[7] or (sum and 15); m[8] = sum and 0xf0
        val data = bits(IntArray(10) { (rev(m[it] shr 4) shl 4) or rev(m[it] and 15) }, 76)
        val row = (hex("5555555599") + data.flatMap { listOf(1 - it, it) }).flatMap { listOf(488.3 * k to it, 488.3 * k to 1 - it) }
        return SensorMessage(row + (10_900.0 to 0) + row, "Oregon-THGR122N", "$id", t * 0.1)
    }

    fun tx29(r: Random): SensorMessage {
        val id = r.nextInt(64); val t = 300 + r.nextInt(400)
        val b = intArrayOf(0x90 or (id shr 2), ((id and 3) shl 6) or (t / 100), (((t / 10) % 10) shl 4) or (t % 10), 20 + r.nextInt(79), 0)
        b[4] = Ism.crc8(b, 4, 0x31, 0)
        return SensorMessage((hex("aaaaaa2dd4") + bits(b) + hex("00")).map { 55.0 to it }, "LaCrosse-TX29IT", "$id", (t - 400) * 0.1, 35_000.0)
    }

    fun wh65(r: Random): SensorMessage {
        val t = r.nextInt(400)
        val b = IntArray(17) { r.nextInt(100) }
        b[0] = 0x24; b[3] = (t + 400) shr 8; b[4] = (t + 400) and 255; b[12] = 0
        b[15] = Ism.crc8(b, 15, 0x31, 0); b[16] = (0 until 16).sumOf { b[it] } and 255
        return SensorMessage((hex("aaaaaaaaaaaaaa2dd4") + bits(b) + hex("0")).map { 58.0 to it }, "Fineoffset-WH65B", "${b[1]}", t * 0.1, 35_000.0)
    }

    fun renault(r: Random): SensorMessage {
        val b = IntArray(9) { r.nextInt(256) }
        b[0] = 0xd0; b[2] = 30 + r.nextInt(60); b[6] = 0xff; b[7] = 0xff; b[8] = TpmsBits.crc8(b, 8, 0x07, 0x00)
        return SensorMessage((hex("aaaaaaaaaaa9") + manchester(bits(b)) + hex("7e00")).map { 52.0 to it }, "Renault / Dacia", TpmsBits.hex(b[5], b[4], b[3]), devHz = 40_000.0)
    }

    /** Schrader's on/off keyed valve: 68 bits in Manchester of 120 µs half bits. */
    fun schrader(r: Random): SensorMessage {
        val b = IntArray(8) { r.nextInt(256) }
        b[1] = 0x30 or r.nextInt(16); b[5] = 90 + r.nextInt(30); b[6] = 60 + r.nextInt(30); b[7] = TpmsBits.crc8(b, 7, 0x07, 0xf0)
        val row = listOf(0, 1, 1, 1) + bits(b)
        return SensorMessage(row.flatMap { listOf(120.0 to it, 120.0 to 1 - it) }, "Schrader", "%07X".format(((b[1] and 15) shl 24) or (b[2] shl 16) or (b[3] shl 8) or b[4]))
    }
}
