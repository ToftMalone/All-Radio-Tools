package com.allnetworktools

import com.allnetworktools.data.sdr.AisMessage
import com.allnetworktools.data.sdr.AisReceiver
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How weak AIS bursts can be, from the radio's samples to the messages. Energy is per bit, over the noise's in one hertz. */
class AisSensitivityTest {
    /** One burst at a time on channel A, the radio [radioOffHz] off and the ship up to 500 Hz more: the messages that come out. */
    private fun heard(lines: List<IntArray>, ebN0: Double, radioOffHz: Double = 0.0, deviation: Double = 2_400.0): List<AisMessage> {
        val rnd = Random(5)
        val got = ArrayList<AisMessage>()
        val rx = AisReceiver { m, _ -> got += m }
        val fs = AisReceiver.SAMPLE_RATE
        for (line in lines) {
            val off = fs / 4 - 25_000 + radioOffHz + (rnd.nextDouble() - 0.5) * 1_000
            feed(rx, Air.fsk(line, fs, 9_600.0, deviation, 0.4, off, ebN0, rnd, lead = 12_000))
        }
        return got
    }

    private fun feed(rx: AisReceiver, iq: ByteArray) {
        for (at in iq.indices step 131_072) iq.copyOfRange(at, minOf(iq.size, at + 131_072)).let { rx.feed(it, it.size) }
    }

    private fun reports(count: Int, first: Int = 227_000_000): List<IntArray> {
        val rnd = Random(3)
        return List(count) { Air.hdlcLine(Air.aisType1(first + it, rnd)) }
    }

    /** The bursts followed by their phase: 9 of 10 position reports at 6 dB, where a discriminator needs 14. */
    @Test fun weakReports() {
        val got = heard(reports(40), 6.0).map { it.mmsi }.toSet()
        assertTrue("${got.size} of 40", got.size >= 36 && got.all { it in 227_000_000 until 227_000_040 })
    }

    /** The same with the radio's crystal 20 ppm off: before the first message as after it. */
    @Test fun weakReportsOffTune() {
        for (off in listOf(-3_240.0, 3_240.0)) {
            val got = heard(reports(20), 6.0, off).map { it.mmsi }.toSet()
            assertTrue("${got.size} of 20 at $off Hz", got.size >= 17 && got.all { it in 227_000_000 until 227_000_020 })
        }
    }

    /** Ships whose deviation is a tenth too small or too large, which the first reading hardly hears: 9 of 10 at 7 dB. */
    @Test fun weakReportsOffDeviation() {
        for (dev in listOf(2_160.0, 2_640.0)) {
            val got = heard(reports(20), 7.0, deviation = dev).map { it.mmsi }.toSet()
            assertTrue("${got.size} of 20 at $dev Hz", got.size >= 17 && got.all { it in 227_000_000 until 227_000_020 })
        }
    }

    /** Such a ship is read whole by the reading that follows its deviation, not mended from the one that does not, where what passes the CRC may be a chance. */
    @Test fun offDeviationIsNoDoubt() {
        val got = heard(reports(40), 12.0, deviation = 2_160.0)
        assertEquals(List(40) { 227_000_000 + it to false }, got.map { it.mmsi to it.doubtful }.sortedBy { it.first })
    }

    /** Bursts whose training sequence was lost, under another or while the transmitter came up: the discriminators need none, and mend what they must. */
    @Test fun weakBurstsWithoutTheirStart() {
        val got = heard(reports(60).map { it.copyOfRange(21, it.size) }, 13.0)
        assertTrue("${got.size} of 60", got.size >= 30 && got.all { it.mmsi in 227_000_000 until 227_000_060 })
        assertTrue("${got.count { it.doubtful }} mended", got.count { it.doubtful } >= 5)
    }

    /** A burst that lasts two slots says so in its first byte: the whole of it is waited for. */
    @Test fun weakLongMessages() {
        val t = AisTest()
        val lines = List(20) { t.frameBits(t.type5(227_000_000 + it, "FABC", "BRETAGNE $it", 60, "ROSCOFF")) }
        val got = heard(lines, 7.5).filter { it.type == 5 }
        assertTrue("${got.size} of 20", got.size >= 15)
        for (m in got) { assertEquals("BRETAGNE ${m.mmsi - 227_000_000}", m.name); assertEquals("ROSCOFF", m.destination) }
    }

    /** The beacon of a man overboard or of a liferaft, a watt at the water's surface: its number is no ship's. */
    @Test fun weakDistressBeacons() {
        val got = heard(reports(20, 970_012_000), 6.0).map { it.mmsi }.toSet()
        assertTrue("${got.size} of 20", got.size >= 17)
    }

    /** Every way of reading hears a strong burst: it is one message all the same. */
    @Test fun strongBurstsOnce() {
        val got = heard(reports(12), 25.0).map { it.mmsi }
        assertEquals(List(12) { 227_000_000 + it }, got.sorted())
    }

    /** This thread's own time: the machine may be shared. */
    private fun cpu() = java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime

    /**
     * A burst in every slot of both channels, as off a big harbour: a phone, some four times slower than a computer, must keep up with the radio. Nor does one of the
     * decoders beside the burst reader make up another ship from a burst already read: with these bursts one of them passes the CRC by chance.
     */
    @Test fun aFullHarbourInTime() {
        val rnd = Random(9)
        val fs = AisReceiver.SAMPLE_RATE
        val slot = 61_440
        val iq = ByteArray(2 * slot * 20)
        for (ch in 0..1) for (k in 0 until 20) {
            val line = Air.hdlcLine(Air.aisType1(227_000_000 + 20 * ch + k, rnd))
            val one = Air.fsk(line, fs, 9_600.0, 2_400.0, 0.4, fs / 4 + (if (ch == 0) -25_000 else 25_000), 15.0, rnd, lead = (slot - line.size * 240) / 2)
            for (i in one.indices) iq[2 * slot * k + i] = (iq[2 * slot * k + i] + one[i]).coerceIn(-127, 127).toByte()
        }
        val heard = HashSet<Int>()
        val rx = AisReceiver { m, _ -> heard += m.mmsi }
        var least = Long.MAX_VALUE
        repeat(8) { val t = cpu(); feed(rx, iq); least = minOf(least, cpu() - t) }
        assertEquals((227_000_000 until 227_000_040).toSet(), heard)
        val share = least / 1e9 / (iq.size / 2 / fs)
        assertTrue("$share of real time", share < 1.0)
    }

    @Test fun noiseSaysNothing() {
        val rnd = Random(8)
        val got = ArrayList<AisMessage>()
        val rx = AisReceiver { m, _ -> got += m }
        val iq = ByteArray(2 * 2_304_000)
        repeat(12) {
            for (i in iq.indices) iq[i] = (rnd.nextGaussian() * 12).toInt().coerceIn(-127, 127).toByte()
            feed(rx, iq)
        }
        assertEquals(emptyList<AisMessage>(), got)
    }
}
