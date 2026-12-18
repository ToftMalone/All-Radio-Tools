package com.allnetworktools

import com.allnetworktools.data.sdr.FfskDemodulator
import com.allnetworktools.data.sdr.Mdc1200
import com.allnetworktools.data.sdr.Mdc1200Framer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sin

class Mdc1200Test {
    private fun blockOf(burst: IntArray) = burst.copyOfRange(56 + 40, burst.size)

    @Test fun blockRoundTripsAndCrcCatchesErrors() {
        for ((op, arg, unit) in listOf(Triple(0x01, 0x80, 0x1234), Triple(0x01, 0x00, 0x1777), Triple(0x00, 0x80, 0xABCD), Triple(0x12, 0x05, 0x0001))) {
            assertEquals(Mdc1200.Message(op, arg, unit), Mdc1200.decode(blockOf(Mdc1200.burst(op, arg, unit))))
        }
        val b = blockOf(Mdc1200.burst(0x01, 0x80, 0x1234))
        b[3] = b[3] xor 1
        // One wrong bit: the CRC alone catches it, the convolutional parity mends it.
        assertNull(Mdc1200.decode(b, ecc = false))
        assertEquals(Mdc1200.Message(0x01, 0x80, 0x1234), Mdc1200.decode(b))
        assertEquals(Mdc1200.Operation.PttEnd, Mdc1200.label(0x01, 0x00))
        assertEquals(Mdc1200.Operation.Ptt, Mdc1200.label(0x01, 0x80))
        assertEquals(Mdc1200.Operation.Emergency, Mdc1200.label(0x00, 0x80))
        assertNull(Mdc1200.label(0x7F, 0))
    }

    @Test fun burstThroughTheDemodulator() {
        for (invert in listOf(false, true)) {
            val got = ArrayList<Mdc1200.Message>()
            val framer = Mdc1200Framer { got += it }
            val demod = FfskDemodulator(50_000.0) { framer.tone(it) }
            val tones = Mdc1200.precode(Mdc1200.burst(0x01, 0x80, 0x4321))
            val rate = 50_000.0
            var ph = 0.0
            val rnd = java.util.Random(5)
            repeat(20_000) { demod.push((rnd.nextGaussian() * 800).toFloat()) }
            val spb = rate / (1200 * 0.996)
            for (i in 0 until (tones.size * spb).toInt()) {
                val t = tones[(i / spb).toInt()]
                ph += 2 * PI * (if (t == 1) 1200.0 else 1800.0) / rate
                demod.push(((if (invert) -1 else 1) * 3000 * sin(ph) + rnd.nextGaussian() * 300).toFloat())
            }
            repeat(20_000) { demod.push((rnd.nextGaussian() * 800).toFloat()) }
            assertEquals("invert=$invert", listOf(Mdc1200.Message(0x01, 0x80, 0x4321)), got)
        }
    }

    @Test fun noiseGivesNothing() {
        val got = ArrayList<Mdc1200.Message>()
        val framer = Mdc1200Framer { got += it }
        val demod = FfskDemodulator(50_000.0) { framer.tone(it) }
        val rnd = java.util.Random(1)
        repeat(3_000_000) { demod.push((rnd.nextGaussian() * 2000).toFloat()) }
        assertTrue(got.toString(), got.isEmpty())
    }

    private fun run(demod: FfskDemodulator, file: String, iq: Boolean) {
        val bb = ByteBuffer.wrap(javaClass.classLoader!!.getResourceAsStream("mdc1200/$file")!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var pr = 1f
        var pi = 0f
        if (!iq) { while (bb.remaining() >= 2) demod.push(bb.short / 32768f * 5000f); return }
        while (bb.remaining() >= 4) {
            val re = bb.short / 32768f
            val im = bb.short / 32768f
            demod.push(atan2(im * pr - re * pi, re * pr + im * pi) * 48_000f / (2 * PI.toFloat()))
            pr = re; pi = im
        }
    }

    /** A real Motorola radio (unit 1777, PTT ID at release), FM-demodulated here. */
    @Test fun realMotorolaCapture() {
        val got = ArrayList<Mdc1200.Message>()
        val framer = Mdc1200Framer { got += it }
        run(FfskDemodulator(48_000.0) { framer.tone(it) }, "mdc1200_unit1777_pttid_end_48k.cs16", true)
        assertTrue("${got.size} bursts", got.isNotEmpty())
        assertTrue(got.toString(), got.all { it == Mdc1200.Message(0x01, 0x00, 0x1777) })
    }

    /** The reference modem's audio (op 01, arg 80, unit 1234), used as discriminator output. */
    @Test fun referenceModemAudio() {
        val got = ArrayList<Mdc1200.Message>()
        val framer = Mdc1200Framer { got += it }
        run(FfskDemodulator(48_000.0) { framer.tone(it) }, "mdc1200_ref_01_80_1234_48k.s16", false)
        assertTrue("${got.size} bursts", got.isNotEmpty())
        assertTrue(got.toString(), got.all { it == Mdc1200.Message(0x01, 0x80, 0x1234) })
    }

    /** Random wrong bits in the block: the convolutional parity mends most frames the CRC alone would lose. */
    @Test fun paritySavesFramesWithWrongBits() {
        val rnd = java.util.Random(42)
        val trials = 2_000
        for ((ber, minGain) in listOf(0.01 to 400, 0.02 to 600)) {
            var raw = 0
            var mended = 0
            var wrong = 0
            repeat(trials) {
                val unit = rnd.nextInt(0x10000)
                val want = Mdc1200.Message(0x01, 0x80, unit)
                val b = blockOf(Mdc1200.burst(0x01, 0x80, unit))
                for (k in b.indices) if (rnd.nextDouble() < ber) b[k] = b[k] xor 1
                if (Mdc1200.decode(b, ecc = false) == want) raw++
                when (Mdc1200.decode(b)) { want -> mended++; null -> {}; else -> wrong++ }
            }
            println("MDC-1200 at BER $ber: $raw/$trials frames without the parity, $mended/$trials with it")
            assertTrue("ber=$ber raw=$raw mended=$mended", mended - raw >= minGain)
            assertEquals(0, wrong)
        }
    }

    /** Random blocks: mending never makes a CRC pass more often than chance (1 in 65536). */
    @Test fun parityOnNoiseBlocksGivesNothing() {
        val rnd = java.util.Random(7)
        var hits = 0
        repeat(200_000) { if (Mdc1200.decode(IntArray(Mdc1200.FRAME_BITS) { rnd.nextInt(2) }) != null) hits++ }
        assertTrue("$hits", hits <= 10)
    }

    /** One wrong tone in the block turns every data bit after it over: found and turned back, wherever it is. */
    @Test fun oneWrongToneIsFound() {
        val rnd = java.util.Random(9)
        var raw = 0
        var found = 0
        for (k in 0 until Mdc1200.FRAME_BITS) {
            val unit = rnd.nextInt(0x10000)
            val want = Mdc1200.Message(0x01, 0x80, unit)
            val b = blockOf(Mdc1200.burst(0x01, 0x80, unit))
            for (m in k until b.size) b[m] = b[m] xor 1
            // and one plain wrong bit elsewhere, for the parity to mend
            val e = (k + 37) % b.size
            b[e] = b[e] xor 1
            if (Mdc1200.decode(b) == want) raw++
            if ((Mdc1200.decode(b) ?: Mdc1200.decodeOneWrongTone(b)) == want) found++
        }
        println("MDC-1200, one wrong tone and one wrong bit: $raw/112 read straight, $found/112 with the search")
        assertTrue("raw=$raw found=$found", found >= 105)
    }

    /** Random blocks through the wrong-tone search too: nothing. */
    @Test fun oneWrongToneSearchOnNoiseGivesNothing() {
        val rnd = java.util.Random(13)
        var hits = 0
        repeat(30_000) { if (Mdc1200.decodeOneWrongTone(IntArray(Mdc1200.FRAME_BITS) { rnd.nextInt(2) }) != null) hits++ }
        assertEquals(0, hits)
    }

    /** Whole bursts at falling levels through the FFSK demodulator, as before (data-bit sync, no mending, clock pulled by 0.3) and now. */
    @Test fun weakBurstsThroughTheDemodulator() {
        fun count(ecc: Boolean, noise: Double): Int {
            val rnd = java.util.Random(3)
            var ok = 0
            repeat(60) { trial ->
                val got = ArrayList<Mdc1200.Message>()
                val framer = Mdc1200Framer { got += it }
                framer.ecc = ecc
                framer.toneSync = ecc
                val demod = FfskDemodulator(50_000.0) { framer.tone(it) }
                if (!ecc) demod.gain = 0.3
                val unit = 0x1000 + trial
                val tones = Mdc1200.precode(Mdc1200.burst(0x01, 0x80, unit))
                val rate = 50_000.0
                var ph = rnd.nextDouble() * 2 * PI
                repeat(5_000) { demod.push((rnd.nextGaussian() * noise).toFloat()) }
                val spb = rate / 1200
                for (i in 0 until (tones.size * spb).toInt()) {
                    ph += 2 * PI * (if (tones[(i / spb).toInt()] == 1) 1200.0 else 1800.0) / rate
                    demod.push((3000 * sin(ph) + rnd.nextGaussian() * noise).toFloat())
                }
                repeat(5_000) { demod.push((rnd.nextGaussian() * noise).toFloat()) }
                if (got == listOf(Mdc1200.Message(0x01, 0x80, unit))) ok++
                assertTrue(got.toString(), got.all { it == Mdc1200.Message(0x01, 0x80, unit) })
            }
            return ok
        }
        var old = 0
        var new = 0
        for (noise in listOf(1_400.0, 1_600.0, 1_800.0, 2_000.0, 2_200.0)) {
            val o = count(false, noise)
            val n = count(true, noise)
            println("MDC-1200 noise $noise: $o/60 as before, $n/60 now")
            assertTrue("noise=$noise old=$o new=$n", n >= o)
            old += o; new += n
        }
        assertTrue("old=$old new=$new", new >= old + 60)
    }
}
