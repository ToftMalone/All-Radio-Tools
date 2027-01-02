package com.allnetworktools

import com.allnetworktools.data.sdr.AdsbDecode
import com.allnetworktools.data.sdr.AdsbDemodulator
import com.allnetworktools.data.sdr.AdsbInfo
import com.allnetworktools.data.sdr.AdsbTracker
import com.allnetworktools.data.sdr.CommBDecode
import com.allnetworktools.data.sdr.Cpr
import com.allnetworktools.data.sdr.ModeS
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reference messages from "The 1090 MHz Riddle" (J. Sun, TU Delft). */
class AdsbTest {
    private fun m(hex: String) = ModeS.fromHex(hex)

    @Test fun parityAndIdentification() {
        val msg = m("8D4840D6202CC371C32CE0576098")
        assertTrue(ModeS.parityOk(msg))
        assertEquals(17, ModeS.df(msg))
        assertEquals(0x4840D6, ModeS.icao(msg))
        assertEquals(AdsbInfo.Identification("KLM1023", 0), AdsbDecode.decode(msg))
        // One flipped bit breaks the parity.
        val bad = msg.copyOf().also { it[6] = (it[6].toInt() xor 0x04).toByte() }
        assertFalse(ModeS.parityOk(bad))
    }

    @Test fun airbornePositionGlobalDecoding() {
        val even = AdsbDecode.decode(m("8D40621D58C382D690C8AC2863A7")) as AdsbInfo.Position
        val odd = AdsbDecode.decode(m("8D40621D58C386435CC412692AD6")) as AdsbInfo.Position
        assertFalse(even.odd)
        assertTrue(odd.odd)
        assertEquals(38000, even.altitudeFt)
        // The even frame is the newer one in the book's example.
        val (lat, lon) = Cpr.global(even.latCpr, even.lonCpr, odd.latCpr, odd.lonCpr, oddNewer = false)!!
        assertEquals(52.25720, lat, 1e-4)
        assertEquals(3.91937, lon, 1e-4)
        assertEquals(59, Cpr.nl(0.0))
        assertEquals(36, Cpr.nl(52.2572))
        assertEquals(1, Cpr.nl(88.0))
    }

    @Test fun velocities() {
        val gs = AdsbDecode.decode(m("8D485020994409940838175B284F")) as AdsbInfo.Velocity
        assertEquals(159.20, gs.speedKt!!, 0.01)
        assertEquals(182.88, gs.headingDeg!!, 0.01)
        assertEquals(-832, gs.verticalFtMin)
        assertFalse(gs.airspeed)
        val tas = AdsbDecode.decode(m("8DA05F219B06B6AF189400CBC33F")) as AdsbInfo.Velocity
        assertEquals(243.98, tas.headingDeg!!, 0.01)
        assertEquals(375.0, tas.speedKt!!, 0.01)
        assertEquals(-2304, tas.verticalFtMin)
        assertTrue(tas.airspeed)
    }

    @Test fun altitudeWithoutQBitIsNotGuessed() {
        assertNull(AdsbDecode.baroAltitude(0))
        assertNull(AdsbDecode.baroAltitude(0b1100_0010_0000)) // Q = 0: Gillham code
    }

    @Test fun trackerNeedsBothFramesWithinTenSeconds() {
        val t = AdsbTracker()
        t.update(m("8D40621D58C386435CC412692AD6"), -20.0, 1_000)
        assertNull(t.aircraft[0x40621D]!!.lat)
        t.update(m("8D40621D58C382D690C8AC2863A7"), -20.0, 3_000)
        val a = t.aircraft[0x40621D]!!
        assertEquals(52.2572, a.lat!!, 1e-3)
        assertEquals(38000, a.altitudeFt)
        t.update(m("8D4840D6202CC371C32CE0576098"), -25.0, 4_000)
        assertEquals("KLM1023", t.aircraft[0x4840D6]!!.callsign)
        t.prune(70_000)
        assertTrue(t.aircraft.isEmpty())
    }

    /** An altitude or a callsign that only a mended message gives, against what was just heard, waits for a second one. */
    @Test fun aMendedMessageDoesNotOverruleAlone() {
        val t = AdsbTracker()
        val even = m("8D40621D58C382D690C8AC2863A7") // 38000 ft
        fun at(altitude: Int) = even.copyOf().also { b -> // 12 bits from the 41st, 25 ft steps with the Q bit
            val n = (altitude + 1000) / 25
            val code = ((n shr 4) shl 5) or 0x10 or (n and 0xF)
            b[5] = (code shr 4).toByte()
            b[6] = (((code and 0xF) shl 4) or (b[6].toInt() and 0xF)).toByte()
        }
        fun hear(msg: ByteArray, ms: Long, mended: Boolean) = t.update(msg, -20.0, ms, mended)
        assertEquals(38_000, hear(even, 1_000, false).altitudeFt)
        assertEquals("near enough", 37_000, hear(at(37_000), 2_000, true).altitudeFt)
        assertEquals("alone", 37_000, hear(at(12_000), 3_000, true).altitudeFt)
        assertEquals("another wrong one", 37_000, hear(at(25_000), 3_500, true).altitudeFt)
        assertEquals("said twice", 25_000, hear(at(25_100), 4_000, true).altitudeFt!! / 1000 * 1000)
        assertEquals("not mended", 5_000, hear(at(5_000), 5_000, false).altitudeFt)
        assertEquals("nothing heard for 10 s", 30_000, hear(at(30_000), 16_000, true).altitudeFt)
        // The callsign: the Riddle's KLM1023 and the same with another last letter.
        val klm = m("8D4840D6202CC371C32CE0576098")
        val other = klm.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }.also { it[9] = (it[9].toInt() xor 0x04).toByte() }
        assertEquals("KLM1023", hear(klm, 1_000, true).callsign)
        assertEquals("KLM1023", hear(other, 2_000, true).callsign)
        val twice = hear(other, 3_000, true).callsign
        assertTrue("$twice", twice != "KLM1023")
        assertEquals("KLM1023", hear(klm, 4_000, false).callsign)
    }

    /** PPM waveform of [msgs] at 2 MS/s with random carrier phase, a frequency offset and noise, as HackRF bytes. */
    internal fun waveform(msgs: List<ByteArray>, amp: Double, noise: Double, offsetHz: Double, seed: Long, blurred: Set<Pair<Int, Int>> = emptySet()): ByteArray {
        val rnd = Random(seed)
        val fs = 2_000_000.0
        val total = 4000 + msgs.size * 900
        val env = DoubleArray(total)
        var at = 1000 + 13 // odd start: frames do not land on a nice boundary
        msgs.forEachIndexed { k, msg ->
            for (p in intArrayOf(0, 2, 7, 9)) env[at + p] = 1.0
            for (bit in 0 until 112) {
                val one = (msg[bit / 8].toInt() shr (7 - bit % 8)) and 1 == 1
                // A blurred bit reads a little more on its wrong half, as when interference falls on it: read wrongly, and
                // among the least certain of the frame.
                if (k to bit in blurred) { env[at + 16 + 2 * bit + (if (one) 0 else 1)] = 0.45; env[at + 16 + 2 * bit + (if (one) 1 else 0)] = 0.55; continue }
                env[at + 16 + 2 * bit + (if (one) 0 else 1)] = 1.0
            }
            at += 700 + rnd.nextInt(80)
        }
        val ph0 = rnd.nextDouble() * 2 * PI
        return ByteArray(total * 2) { i ->
            val n = i / 2
            val ph = ph0 + 2 * PI * offsetHz * n / fs
            val s = env[n] * amp * (if (i % 2 == 0) cos(ph) else sin(ph)) + rnd.nextGaussian() * noise + 6 // + DC offset
            s.toInt().coerceIn(-128, 127).toByte()
        }
    }

    @Test fun demodulatesFramesFromHackRfSamples() {
        val msgs = listOf("8D4840D6202CC371C32CE0576098", "8D40621D58C382D690C8AC2863A7", "8D485020994409940838175B284F", "8D40621D58C386435CC412692AD6").map(::m)
        val iq = waveform(msgs, amp = 60.0, noise = 6.0, offsetHz = 35_000.0, seed = 4)
        val got = ArrayList<String>()
        val d = AdsbDemodulator { msg, _ -> got += ModeS.hex(msg) }
        // Odd-sized chunks so frames straddle buffers.
        var i = 0
        while (i < iq.size) {
            val len = minOf(1234 * 2, iq.size - i)
            d.feed(iq.copyOfRange(i, i + len), len)
            i += len
        }
        assertEquals(msgs.map(ModeS::hex), got)
    }

    @Test fun uncertainBitsMendedForAKnownAircraftOnly() {
        val klm = m("8D4840D6202CC371C32CE0576098")
        // Bits 45 and 58 of the second copy read wrongly and uncertainly: two bits to mend.
        val iq = waveform(listOf(klm, klm), amp = 60.0, noise = 0.0, offsetHz = 0.0, seed = 2, blurred = setOf(1 to 45, 1 to 58))
        val got = ArrayList<String>()
        val d = AdsbDemodulator { msg, _ -> got += ModeS.hex(msg) }
        d.feed(iq, iq.size)
        assertEquals(listOf(ModeS.hex(klm), ModeS.hex(klm)), got)
        assertEquals(1, d.mended)
        // Never heard cleanly: the same uncertain copy is not trusted.
        val lone = waveform(listOf(klm), amp = 60.0, noise = 0.0, offsetHz = 0.0, seed = 2, blurred = setOf(0 to 45))
        val none = ArrayList<ByteArray>()
        AdsbDemodulator { msg, _ -> none += msg }.feed(lone, lone.size)
        assertTrue(none.isEmpty())
    }

    /** TC 29 target state and status (pyModeS's reference message): what the crew set. */
    @Test fun targetStateAndStatus() {
        val msg = m("8DA05629EA21485CBF3F8CADAEEB")
        assertTrue(ModeS.parityOk(msg))
        val ts = AdsbDecode.decode(msg) as AdsbInfo.TargetState
        assertEquals(16_992, ts.selAltFt)
        assertFalse("MCP / FCU, not FMS", ts.selAltFms)
        assertEquals(1012.8, ts.qnhHpa!!, 1e-9)
        assertEquals(66.8, ts.selHeadingDeg!!, 0.05)
        assertEquals(setOf("AP", "LNAV", "VNAV"), ts.modes)
        val a = AdsbTracker().update(msg, -20.0, 1_000)
        assertEquals(16_992, a.selectedAltFt)
        assertEquals(1_000L, a.crewMs)
    }

    private fun mb(hex: String) = m(hex).let { b -> IntArray(7) { b[4 + it].toInt() and 0xFF } }

    /** The Riddle's Comm-B replies: each register is told from the others by its own content alone. */
    @Test fun commBRegistersInferred() {
        CommBDecode.infer(mb("A000083E202CC371C31DE0AA1CCF"), null)!!.let { assertEquals(0x20, it.bds); assertEquals("KLM1017", it.callsign) }
        CommBDecode.infer(mb("A8001EBCAEE57730A80106DE1344"), null)!!.let {
            assertEquals(0x40, it.bds)
            assertEquals(24_000, it.selAltMcpFt)
            assertEquals(24_000, it.selAltFmsFt)
            assertEquals(1013.2, it.baroHpa!!, 0.05)
        }
        CommBDecode.infer(mb("A80006ACF9363D3BBF9CE98F1E1D"), null)!!.let {
            assertEquals(0x50, it.bds)
            assertEquals(-9.668, it.rollDeg!!, 0.01)
            assertEquals(140.273, it.trackDeg!!, 0.001)
            assertEquals(476, it.groundSpeedKt)
            assertEquals(-0.40625, it.trackRateDps!!, 1e-4)
            assertEquals(466, it.tasKt)
        }
        CommBDecode.infer(mb("A80004AAA74A072BFDEFC1D5CB4F"), null)!!.let {
            assertEquals(0x60, it.bds)
            assertEquals(110.391, it.headingDeg!!, 0.001)
            assertEquals(259, it.iasKt)
            assertEquals(0.7, it.mach!!, 1e-9)
            assertEquals(-2144, it.baroRateFpm)
            assertEquals(-2016, it.inertialRateFpm)
        }
        // Random fields are almost never taken for a register (OnAir measures 0.05 %).
        val rnd = Random(3)
        var hits = 0
        repeat(200_000) { if (CommBDecode.infer(IntArray(7) { rnd.nextInt(256) }, 35_000) != null) hits++ }
        assertTrue("$hits of 200000 random fields", hits < 120)
    }

    /** A Comm-B reply has no checksum of its own: it is kept only for an address heard cleanly in an extended squitter. */
    @Test fun commBRepliesFromKnownAircraftOnly() {
        // An identification squitter from 4008B4, the address of the Riddle's BDS 5,0 reply.
        val id = m("8D4008B4202CC371C32CE0000000")
        val pi = ModeS.crc(id, 11)
        id[11] = (pi shr 16).toByte(); id[12] = (pi shr 8).toByte(); id[13] = pi.toByte()
        val reply = m("A80006ACF9363D3BBF9CE98F1E1D")
        assertEquals(0x4008B4, ModeS.apAddress(reply))
        fun heard(msgs: List<ByteArray>): List<ByteArray> {
            val iq = waveform(msgs, amp = 60.0, noise = 4.0, offsetHz = 20_000.0, seed = 7)
            val got = ArrayList<ByteArray>()
            AdsbDemodulator { msg, _ -> got += msg }.feed(iq, iq.size)
            return got
        }
        val both = heard(listOf(id, reply))
        assertEquals(listOf(ModeS.hex(id), ModeS.hex(reply)), both.map(ModeS::hex))
        assertTrue("an unknown address", heard(listOf(reply)).isEmpty())
        // Through the tracker: the roll and the true airspeed land on the aircraft of the squitter.
        val t = AdsbTracker()
        both.forEach { t.update(it, -20.0, 5_000) }
        val a = t.aircraft.getValue(0x4008B4)
        assertEquals(-9.668, a.rollDeg!!, 0.01)
        assertEquals(466, a.tasKt)
        assertEquals(1, t.aircraft.size)
    }

    @Test fun noiseAloneDecodesNothing() {
        val rnd = Random(9)
        val iq = ByteArray(2_000_000) { (rnd.nextGaussian() * 25).toInt().coerceIn(-128, 127).toByte() }
        val got = ArrayList<ByteArray>()
        AdsbDemodulator { msg, _ -> got += msg }.feed(iq, iq.size)
        assertTrue(got.isEmpty())
    }
}
