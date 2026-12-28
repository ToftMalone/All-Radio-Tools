package com.allnetworktools

import com.allnetworktools.data.sdr.Ism
import com.allnetworktools.data.sdr.IsmBits
import com.allnetworktools.data.sdr.IsmPulse
import com.allnetworktools.data.sdr.IsmReading
import com.allnetworktools.data.sdr.IsmTrain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Lidl (Auriol), Hideki, Ecowitt WH31 and further Oregon Scientific sensors, from captures in rtl_433's sources where it has them. */
class IsmMoreTest {
    private fun bitsOf(hex: String, n: Int): List<Int> {
        val b = hex.chunked(2).map { it.toInt(16) }
        return (0 until n).map { (b[it / 8] shr (7 - it % 8)) and 1 }
    }

    private fun row(bits: List<Int>, rows: Int = 1): IsmBits {
        val b = IsmBits()
        repeat(rows) { r -> if (r > 0) b.addRow(); bits.forEach { b.addBit(it) } }
        return b
    }

    private fun field(r: IsmReading, name: String) = r.fields.first { it.name == name }.value

    /** PPM rows: a pulse, then a short or long gap per bit; one more pulse closes each row. */
    private fun ppm(bits: List<Int>, rows: Int, pulse: Float, zero: Float, one: Float, between: Float): IsmTrain {
        val p = ArrayList<IsmPulse>()
        repeat(rows) { r ->
            bits.forEach { p += IsmPulse(pulse, if (it == 1) one else zero) }
            p += IsmPulse(pulse, if (r == rows - 1) 1e6f else between)
        }
        return IsmTrain(false, p)
    }

    @Test fun auriolAft77b2FromItsCapture() {
        // rtl_433's example: {68} a5 cf 80 20 17 30 0c ac 90, 17.3 °C.
        val r = Ism.decodeBits("Auriol AFT", row(bitsOf("a5cf802017300cac90", 68))).single()
        assertEquals("Auriol-AFT77B2", r.model)
        assertEquals("248", r.id)
        assertEquals(17.3, field(r, "Temperature"), 1e-9)
        // One bit off and the sum or the LFSR digest says no.
        assertTrue(Ism.decodeBits("Auriol AFT", row(bitsOf("a5cf802017310cac90", 68))).isEmpty())
    }

    @Test fun auriolAfw2a1ThroughThePpmSlicer() {
        // rtl_433's example: {36} 90 80 ba a3 a0, id 144, 18.6 °C, 58 %; sent 12 times.
        val t = ppm(bitsOf("9080baa3a0", 36), 12, 500f, 576f, 1536f, 3000f)
        val r = Ism.decode(t).single { it.model == "Auriol-AFW2A1" }
        assertEquals("144", r.id)
        assertEquals(18.6, field(r, "Temperature"), 1e-9)
        assertEquals(58.0, field(r, "Humidity"), 1e-9)
        assertEquals(1, r.channel)
    }

    @Test fun auriolAhflAnd4ld5661FromTheirCaptures() {
        // {42} f2 00 ef 7c 41 40: 23.9 °C, 62 %, its 6-bit nibble sum 5.
        val a = Ism.decodeBits("Auriol AHFL", row(bitsOf("f200ef7c4140", 42), rows = 2)).single()
        assertEquals("242", a.id)
        assertEquals(23.9, field(a, "Temperature"), 1e-9)
        assertEquals(62.0, field(a, "Humidity"), 1e-9)
        // {52} 1a 80 88 f0 00 14 5: 13.6 °C and 325 bucket tips.
        val r = Ism.decodeBits("Auriol 4-LD", row(bitsOf("1a8088f0001450", 52))).single()
        assertEquals("1a", r.id)
        assertEquals(13.6, field(r, "Temperature"), 1e-9)
        assertEquals(325.0, field(r, "Rain"), 1e-9)
        assertEquals(true, r.battery)
    }

    /** NRZ bits to FSK marks and spaces of [us] each. */
    private fun pcm(b: List<Int>, us: Float): List<IsmPulse> {
        val p = ArrayList<IsmPulse>()
        var i = b.indexOf(1)
        while (i < b.size) {
            var a = i
            while (i < b.size && b[i] == 1) i++
            val marks = i - a
            a = i
            while (i < b.size && b[i] == 0) i++
            p += IsmPulse(marks * us, if (i >= b.size) 30_000f else (i - a) * us)
        }
        return p
    }

    @Test fun ecowittWh31eFromItsPayloads() {
        for ((payload, expect) in listOf(
            "30c381d55c2acf08354424" to listOf(195.0, 1.0, 6.9, 92.0),
            "30449213 3e0e65074504 5f".replace(" ", "") to listOf(68.0, 2.0, 13.1, 62.0),
        )) {
            val bits = bitsOf("aaaaaaaaaaaa2dd4$payload" + "00", 8 * (8 + payload.length / 2 + 1))
            val r = Ism.decode(IsmTrain(true, pcm(bits, 56f))).single { it.model == "Ecowitt-WH31E" }
            assertEquals(expect[0], r.id.toDouble(), 1e-9)
            assertEquals(expect[1], r.channel!!.toDouble(), 1e-9)
            assertEquals(expect[2], field(r, "Temperature"), 1e-9)
            assertEquals(expect[3], field(r, "Humidity"), 1e-9)
        }
    }

    private fun reflect8(x: Int): Int { var r = 0; for (i in 0 until 8) r = r or (((x shr i) and 1) shl (7 - i)); return r }

    @Test fun hidekiTs04ThroughTheDmcSlicer() {
        // Logical bytes: channel 1 and rolling code 5, length 7, 21.5 °C (sign and battery bits set), 55 %.
        val pk = intArrayOf(0x25, 0x0E, 0x1E, 0x15, 0xC2, 0x55, 0x00)
        val air = IntArray(9)
        for (i in 0 until 7) air[i] = reflect8(pk[i])
        air[7] = air.take(7).fold(0) { a, x -> a xor x }
        air[8] = Ism.crc8(air, 8, 0x07, 0x00)
        // Sync 0000 0110 1 as sent, then each byte inverted with its even parity bit.
        val raw = ArrayList(listOf(0, 0, 0, 0, 0, 1, 1, 0, 1))
        for (x in air) {
            for (k in 7 downTo 0) raw += 1 - ((x shr k) and 1)
            raw += 1 - (Integer.bitCount(x) and 1)
        }
        if (raw.size % 2 == 0) raw += 0
        // Differential Manchester: a 1 is two short half-bits, a 0 one long bit, marks and spaces alternating.
        val sym = ArrayList<Float>()
        for (b in raw) if (b == 1) { sym += 520f; sym += 520f } else sym += 1040f
        if (sym.size % 2 == 1) sym += 1e6f else sym[sym.lastIndex] = 1e6f
        val t = IsmTrain(false, (0 until sym.size / 2).map { IsmPulse(sym[2 * it], sym[2 * it + 1]) })
        val r = Ism.decode(t).single { it.model.startsWith("Hideki") }
        assertEquals("Hideki-TS04", r.model)
        assertEquals("5", r.id)
        assertEquals(1, r.channel)
        assertEquals(21.5, field(r, "Temperature"), 1e-9)
        assertEquals(55.0, field(r, "Humidity"), 1e-9)
    }

    private fun reflect4(x0: Int): Int { var x = ((x0 and 0xCC) shr 2) or ((x0 and 0x33) shl 2); x = ((x and 0xAA) shr 1) or ((x and 0x55) shl 1); return x and 0xFF }

    /** The Oregon checksum (sum of nibbles before [idx], swapped), put where the sensor puts it. */
    private fun osSum(m: IntArray, idx: Int) {
        var sum = 0
        var i = 0
        while (i < idx - 1) { sum += (m[i shr 1] shr 4) + (m[i shr 1] and 0x0f); i += 2 }
        if (idx and 1 != 0) {
            sum += m[idx shr 1] shr 4
            m[idx shr 1] = (m[idx shr 1] and 0xf0) or (sum and 0x0f)
            m[(idx + 1) shr 1] = (m[(idx + 1) shr 1] and 0x0f) or (sum and 0xf0)
        } else m[idx shr 1] = ((sum and 0x0f) shl 4) or ((sum and 0xf0) shr 4)
    }

    @Test fun oregonThn132nV21() {
        // 0xEC40, channel 1, house code 0x2A, 21.5 °C; 64 bits, checksum over 12 nibbles.
        val m = intArrayOf(0xEC, 0x40, 0x1A, 0x20, 0x51, 0x20, 0, 0)
        osSum(m, 12)
        // As the slicer gives it: preamble, the 5599 sync, then each bit as a Manchester pair (01 is a 1), nibbles reflected.
        val raw = ArrayList(bitsOf("ff55555599", 40))
        for (i in 0 until 64) { val x = (reflect4(m[i / 8]) shr (7 - i % 8)) and 1; raw += 1 - x; raw += x }
        raw += 0; raw += 0
        val r = Ism.decodeBits("Oregon", row(raw)).single()
        assertEquals("Oregon-THN132N", r.model)
        assertEquals(1, r.channel)
        assertEquals("42", r.id)
        assertEquals(21.5, field(r, "Temperature"), 1e-9)
        // A checksum off by one is refused.
        m[6] = m[6] xor 0x10
        val bad = ArrayList(bitsOf("ff55555599", 40))
        for (i in 0 until 64) { val x = (reflect4(m[i / 8]) shr (7 - i % 8)) and 1; bad += 1 - x; bad += x }
        bad += 0; bad += 0
        assertTrue(Ism.decodeBits("Oregon", row(bad)).isEmpty())
    }

    @Test fun oregonWgr800V3() {
        // 0x1984 anemometer: from the east, gust 12.3 m/s, average 8.4 m/s; checksum over 17 nibbles.
        val m = intArrayOf(0x19, 0x84, 0x10, 0x20, 0x40, 0x03, 0x21, 0x48, 0x00, 0x00)
        osSum(m, 17)
        val raw = bitsOf("00000005", 32) + (0 until 80).map { (reflect4(m[it / 8]) shr (7 - it % 8)) and 1 }
        val r = Ism.decodeBits("Oregon", row(raw)).single()
        assertEquals("Oregon-WGR800", r.model)
        assertEquals(8.4 * 3.6, field(r, "Wind speed"), 1e-9)
        assertEquals(12.3 * 3.6, field(r, "Wind gust"), 1e-9)
        assertEquals(90.0, field(r, "Wind direction"), 1e-9)
    }

    private fun text(r: IsmReading, name: String) = r.fields.first { it.name == name }.text

    /** KeeLoq HCS200: 12 warm-up pulses and a 4.4 ms gap, then 66 PWM bits LSB first (short 370 µs = 1, long 772 µs = 0). */
    @Test fun keeloqRemote() {
        fun frame(hop: Long, serial: Int, button: Int, batteryLow: Int, warm: Boolean = true): IsmTrain {
            val b = IntArray(66)
            for (k in 0 until 32) b[k] = ((hop shr k) and 1).toInt()
            for (j in 0 until 28) b[32 + j] = (serial shr j) and 1
            b[60] = (button shr 3) and 1; b[61] = button and 1; b[62] = (button shr 1) and 1; b[63] = (button shr 2) and 1
            b[64] = batteryLow
            val p = ArrayList<IsmPulse>()
            if (warm) repeat(12) { p += IsmPulse(370f, if (it == 11) 4400f else 370f) }
            b.forEachIndexed { i, v -> p += IsmPulse(if (v == 1) 370f else 772f, if (i == 65) 17_500f else 300f) }
            return IsmTrain(false, p)
        }
        val r = Ism.decode(frame(0x1A2B3C4DL, 0x0ABCDEF, 5, 0)).single { it.model == "KeeLoq HCS200" }
        assertEquals("0ABCDEF", r.id) // the serial number goes out in clear with every press
        assertEquals("Button 5", text(r, "Button"))
        assertEquals("1A2B3C4D", text(r, "Hopping code"))
        assertEquals(true, r.battery)
        assertEquals(false, Ism.decode(frame(1L, 0x1234567, 1, 1)).single { it.model == "KeeLoq HCS200" }.battery)
        assertTrue("no warm-up, no frame", Ism.decode(frame(1L, 0x1234567, 1, 0, warm = false)).none { it.model == "KeeLoq HCS200" })
    }

    /** Security+ 2.0: two Manchester packets of 230 µs chips, built from the layout (order 0010, invert 1001). */
    @Test fun securityPlus2() {
        fun half(h: Int, fixed20: Int, d4: IntArray): List<Int> {
            val b = mutableListOf(0, h, 0, 0)
            for (i in 7 downTo 0) b += (0x29 shr i) and 1
            val parts = Array(3) { IntArray(10) }
            for (j in 0 until 10) { parts[0][j] = (fixed20 shr (19 - j)) and 1; parts[1][j] = (fixed20 shr (9 - j)) and 1 }
            for (j in 0 until 5) { parts[2][2 * j] = d4[j] shr 1; parts[2][2 * j + 1] = d4[j] and 1 }
            for (j in 0 until 10) for (k in 0 until 3) b += parts[k][j]
            return b
        }
        fun chips(bits: List<Int>) = bits.flatMap { if (it == 1) listOf(0, 1) else listOf(1, 0) }
        fun packet(h: Int, fixed20: Int, d4: IntArray) = chips(List(16) { 0 } + List(4) { 1 } + half(h, fixed20, d4))
        fun burst(d4b: IntArray) = List(60) { 0 } + packet(0, 0x1A234, intArrayOf(0, 1, 2, 0, 1)) + List(33) { 0 } + packet(1, 0x56789, d4b) + List(60) { 0 }
        val r = Ism.decode(IsmTrain(false, pcm(burst(intArrayOf(2, 1, 0, 2, 1)), 230f))).single { it.model == "Security+ 2.0" }
        assertEquals("23456789", r.id)
        assertEquals("Button 26", text(r, "Button"))
        // The rolling code: the 18 ternary digits of both halves in the reference order, bit-reversed over 28 bits.
        val r1 = intArrayOf(0, 2, 2, 1, 0, 1, 2, 0, 1)
        val r2 = intArrayOf(0, 2, 2, 1, 2, 1, 0, 2, 1)
        var v = 0L
        for (d in intArrayOf(r2[8], r1[8], r2[4], r2[5], r2[6], r2[7], r1[4], r1[5], r1[6], r1[7], r2[0], r2[1], r2[2], r2[3], r1[0], r1[1], r1[2], r1[3])) v = v * 3 + d
        var rolling = 0L
        repeat(28) { rolling = (rolling shl 1) or (v and 1); v = v shr 1 }
        assertEquals("%07X".format(rolling), text(r, "Rolling code"))
        assertTrue("3 is not a ternary digit", Ism.decode(IsmTrain(false, pcm(burst(intArrayOf(3, 1, 0, 2, 2)), 230f))).none { it.model == "Security+ 2.0" })
    }

    /** io-homecontrol: 38.4 kbit/s FSK, a 0x55 preamble, FF 33, then UART bytes and CRC-16/KERMIT. */
    @Test fun ioHomecontrol() {
        fun kermit(m: List<Int>): Int { var c = 0; for (x in m) { c = c xor x; repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 } }; return c }
        assertEquals(0x2189, kermit("123456789".map { it.code }))
        fun train(f: List<Int>, badCrc: Boolean = false): IsmTrain {
            val c = kermit(f)
            val all = f + (c and 0xFF) + ((c shr 8) xor (if (badCrc) 1 else 0))
            val b = mutableListOf(1)
            repeat(64) { b += it and 1 }
            b += "01111111110110011001".map { it - '0' }
            for (x in all) { b += 0; for (i in 0 until 8) b += (x shr i) and 1; b += 1 }
            b += listOf(0, 0)
            return IsmTrain(true, pcm(b, 26.04f))
        }
        // One-way, 10 bytes after CTRL0: CTRL1, destination 00003F, source A1B2C3, command 01, two bytes of data.
        val frame = listOf(0x2A, 0x00, 0x00, 0x00, 0x3F, 0xA1, 0xB2, 0xC3, 0x01, 0x43, 0x00)
        val r = Ism.decode(train(frame)).single { it.model == "io-homecontrol" }
        assertEquals("A1B2C3", r.id)
        assertEquals("→ 00003F", text(r, "Destination"))
        assertEquals("Command 01", text(r, "Command"))
        assertEquals("One-way", text(r, "Mode"))
        assertEquals("2 B", text(r, "Data"))
        assertTrue("bad CRC", Ism.decode(train(frame, badCrc = true)).none { it.model == "io-homecontrol" })
    }

    /** Davis Vantage Pro2: GFSK 19.2 kbit/s, AA preamble, CB 89, ten bytes LSB first; an outside temperature packet of 72.1 °F. */
    @Test fun davisVantage() {
        val b = intArrayOf(0x82, 12, 128, (721 * 16) shr 8, (721 * 16) and 0xFF, 0, 0, 0, 0xFF, 0xFF)
        val c = Ism.crc16(b, 6, 0x1021, 0)
        b[6] = c shr 8; b[7] = c and 0xFF
        fun reversed(x: Int) = (0 until 8).sumOf { ((x shr it) and 1) shl (7 - it) }
        val bits = bitsOf("AAAAAAAACB89", 48) + b.flatMap { x -> (0 until 8).map { (reversed(x) shr (7 - it)) and 1 } } + 0
        val r = Ism.decode(IsmTrain(true, pcm(bits, 52.083f))).single { it.model == "Davis Vantage Pro2 / Vue" }
        assertEquals("3", r.id)
        assertEquals((72.1 - 32) / 1.8, field(r, "Temperature"), 1e-9)
        assertEquals(12 * 1.609344, field(r, "Wind speed"), 1e-9)
        assertEquals(128 * 360.0 / 255, field(r, "Wind direction"), 1e-9)
        assertEquals(true, r.battery)
    }

    /** An Emax W6 off the air (pulse and gap, µs): the capture of OnAir's issue 981, three messages of which the middle one is damaged. */
    private val emaxPulses =
            "1260 1303, 90 86, 88 90, 90 86, 90 88, 88 88, 88 88, 90 84, 92 86, 88 88, 90 86, 90 86, 90 86, 90 88, 88 88, 92 84, " +
            "92 88, 84 92, 86 88, 90 88, 90 84, 169 158, 90 88, 84 92, 176 176, 88 88, 92 172, 64 82, 90 86, 92 176, 90 86, 90 88, " +
            "90 88, 88 531, 90 262, 354 178, 178 146, 90 174, 178 442, 90 86, 178 88, 88 352, 90 90, 92 174, 176 793, 92 88, 64 174, 262 622, " +
            "90 531, 90 795, 178 90, 144 264, 90 619, 90 352, 66 437, 92 172, 90 86, 94 441, 90 621, 90 86, 90 441, 178 534, 266 351, 92 621, " +
            "90 176, 88 264, 88 592, 90 264, 88 266, 90 176, 75 336, 90 178, 180 262, 90 88, 88 442, 88 88, 90 88, 92 264, 88 90, 176 351, " +
            "90 90, 266 86, 270 90, 88 441, 180 352, 266 88, 88 88, 88 1423, 1781 1275, 92 88, 88 88, 88 88, 90 86, 90 86, 90 86, 90 90, " +
            "88 84, 90 88, 92 84, 90 88, 88 86, 90 92, 86 88, 86 88, 88 88, 92 86, 88 88, 90 86, 90 84, 182 176, 88 86, 90 86, " +
            "180 178, 88 84, 90 174, 88 88, 90 88, 90 174, 92 56, 88 86, 92 84, 90 501, 92 264, 352 178, 174 178, 88 174, 180 441, 94 84, " +
            "178 88, 90 349, 64 88, 88 180, 176 795, 90 88, 90 176, 236 617, 92 529, 90 795, 180 86, 178 262, 90 619, 90 354, 90 444, 86 178, " +
            "88 88, 90 442, 90 559, 92 86, 92 442, 178 529, 268 352, 90 592, 88 176, 92 257, 68 591, 90 264, 88 266, 90 176, 90 324, 88 178, " +
            "178 264, 90 90, 88 441, 88 90, 86 90, 90 264, 90 88, 178 354, 90 88, 268 88, 270 86, 90 439, 182 352, 266 88, 88 88, 90 1421, " +
            "1783 1305, 88 86, 92 86, 90 86, 90 86, 90 88, 88 86, 90 86, 90 88, 90 86, 92 84, 90 88, 92 84, 90 88, 90 86, 90 86, " +
            "88 88, 88 88, 92 84, 90 86, 88 90, 178 176, 88 88, 90 88, 176 176, 88 90, 88 174, 92 84, 92 86, 90 172, 92 88, 88 86, " +
            "88 88, 92 527, 92 262, 358 176, 178 176, 90 174, 176 444, 90 84, 180 90, 88 322, 90 90, 88 176, 180 791, 92 96, 52 180, 264 619, " +
            "90 531, 88 797, 180 90, 176 264, 62 619, 90 326, 88 442, 88 176, 62 86, 92 450, 81 591, 86 92, 86 442, 180 531, 264 354, 92 617, " +
            "92 171, 64 266, 88 591, 88 266, 90 264, 90 176, 90 351, 90 178, 178 262, 92 86, 88 411, 94 86, 90 86, 90 264, 90 88, 150 354, " +
            "88 88, 270 88, 266 88, 90 441, 178 354, 262 90, 90 84, 92 9077, 19 10729"

    private fun emaxFrame(b: IntArray, flip: Int = -1): IsmTrain {
        val all = intArrayOf(0xff, 0xff, 0xaa, 0xaa, 0xaa, 0xaa, 0xaa, 0xca, 0xca, 0x54) + b
        val bits = IntArray(8 * all.size) { (all[it / 8] shr (7 - it % 8)) and 1 }
        if (flip >= 0) bits[80 + flip] = bits[80 + flip] xor 1
        val p = ArrayList<IsmPulse>()
        var i = 0
        while (i < bits.size) {
            var a = i
            while (i < bits.size && bits[i] == 1) i++
            val on = (i - a) * 88f
            a = i
            while (i < bits.size && bits[i] == 0) i++
            p += IsmPulse(on, (i - a) * 88f + if (i >= bits.size) 9500f else 0f)
        }
        return IsmTrain(true, p)
    }

    @Test fun emaxStationOffTheAir() {
        val p = emaxPulses.split(", ").map { val (a, b) = it.split(" "); IsmPulse(a.toFloat(), b.toFloat()) }
        val r = Ism.decode(IsmTrain(true, p)).single()
        assertEquals("Emax-W6", r.model); assertEquals("799", r.id); assertEquals(4, r.channel); assertEquals(true, r.battery)
        assertEquals(12.28, field(r, "Temperature"), 0.06)
        assertEquals(76.0, field(r, "Humidity"), 0.0)
        assertEquals(15.4, field(r, "Wind speed"), 0.06)
        assertEquals(259.0, field(r, "Wind direction"), 0.0)
        assertEquals(35.2, field(r, "Rain"), 0.06)
        assertEquals(0.0, field(r, "UV index"), 0.0)
        assertEquals(1828.0, field(r, "Light"), 0.0)
    }

    @Test fun emaxFamily() {
        fun ints(h: String) = h.chunked(2).map { it.toInt(16) }.toIntArray()
        fun one(b: IntArray) = Ism.decode(emaxFrame(b)).single()
        fun summed(b: IntArray, minus: Int = 0): IntArray {
            val f = IntArray(34) { b.getOrElse(it) { 0xaa } }
            f[31] = (f.take(31).sum() - minus) and 0xff
            return f
        }
        // rtl_433's own examples: the X7064 sensor, then a station.
        var r = one(ints("AAA16E95A6BAA53B" + "AA".repeat(23) + "D4AA00"))
        assertEquals("Altronics-X7064", r.model); assertEquals("6e9", r.id); assertEquals(1, r.channel); assertEquals(59.0, field(r, "Humidity"), 0.0)
        assertEquals((0x6b5 - 900) * 0.1 / 1.8 - 32 / 1.8, field(r, "Temperature"), 0.06)
        val st = ints("aa04594106" + "1f420101018101160101010405060708091011121314151617" + "9dad9e00")
        r = one(st)
        assertEquals("Emax-W6", r.model); assertEquals(128.0, field(r, "Wind direction"), 0.0); assertEquals(4.2, field(r, "Rain"), 0.06); assertEquals(66.0, field(r, "Humidity"), 0.0)
        st[29] = 0x16; st[14] = 0x91; st[15] = 0x03; st[16] = 30; st[4] = 2; st[5] = 0xc6
        r = one(summed(st))
        assertEquals("LaCrosse-WS6262", r.model); assertEquals(21.0, field(r, "Temperature"), 0.06); assertEquals(20.0, field(r, "Wind gust"), 0.06); assertEquals(0x1002 * 10.0, field(r, "Light"), 0.0)
        // One wrong bit anywhere: nothing of this family is reported.
        for (k in 0 until 256 step 5) assertTrue("bit $k", Ism.decode(emaxFrame(summed(st), k)).none { it.model.startsWith("Emax") || it.model.startsWith("Altronics") || it.model == "LaCrosse-WS6262" })
        st[14] = 1; st[15] = 1
        r = one(summed(st))
        assertEquals("Emax-EM3551H", r.model); assertTrue(r.fields.none { it.name == "Light" })
        r = one(summed(intArrayOf(0xaa, 0xa2, 0x12, 0x3b, 0xa2, 0xca, 0xa6, 40), 0x9a))
        assertEquals("Altronics-X7064A", r.model); assertEquals(false, r.battery); assertEquals((0x2c6 - 500) * 0.1, field(r, "Temperature"), 0.06)
    }
}
