package com.allnetworktools

import com.allnetworktools.data.sdr.AmpCheck
import com.allnetworktools.data.sdr.AmpHealth
import com.allnetworktools.data.sdr.AutoGain
import com.allnetworktools.data.sdr.GainProfile
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How fast the automatic gain gets there, against the figures of the loop it replaced (measured on the same simulated
 * front end before the change, given in each test).
 */
class GainSpeedTest {
    @After fun reset() = AmpHealth.reset()

    /**
     * Runs [g] on [fe]: a buffer of [samples] every [dt] s; a new gain reaches the radio [uiS] after it is decided (the
     * radio's word goes to [AutoGain.applied] then), and samples reach the loop [pipe] buffers after they are taken.
     * Returns the total gain's changes with their time.
     */
    private fun run(fe: FakeFrontEnd, g: AutoGain, seconds: Double, dt: Double = 0.05, samples: Int = 4096, pipe: Int = 0, uiS: Double = 0.0): List<Pair<Double, Int>> {
        val hist = arrayListOf(0.0 to fe.lna + fe.vga)
        val fifo = ArrayDeque<ByteArray>()
        val pending = ArrayList<Pair<Double, Pair<Int, Int>>>()
        var t = 0.0
        while (t < seconds) {
            pending.removeAll { (at, s) -> if (at <= t) { fe.lna = s.first; fe.vga = s.second; g.applied((t * 1e9).toLong()); true } else false }
            fifo.addLast(fe.buffer(samples))
            if (fifo.size > pipe) {
                val b = fifo.removeFirst()
                g.feed(b, b.size, (t * 1e9).toLong())?.let { pending += (t + uiS) to it; hist += t to it.first + it.second }
            }
            t += dt
        }
        return hist
    }

    /** Time after which the total stays within 4 dB of where it ends. */
    private fun lock(h: List<Pair<Double, Int>>): Double {
        val fin = h.last().second
        return h.lastOrNull { Math.abs(it.second - fin) > 4 }?.let { bad -> h.first { it.first > bad.first }.first } ?: 0.0
    }

    private data class Case(val name: String, val p: GainProfile, val l: Int, val v: Int, val setup: FakeFrontEnd.() -> Unit)

    private val cases = listOf(
        Case("weak tone from 24/20", GainProfile.Narrow, 24, 20) { tones += -128.0 to 0.1 },
        Case("weak tone from 0/0", GainProfile.Narrow, 0, 0) { tones += -128.0 to 0.1 },
        Case("weak tone from 32/30", GainProfile.Narrow, 32, 30) { tones += -128.0 to 0.1 },
        Case("-35 dBm from 40/62", GainProfile.Narrow, 40, 62) { tones += -35.0 to 0.2 },
        Case("pulses from 40/62", GainProfile.Pulsed, 40, 62) { pulse = -50.0 to 0.15; tones += -128.0 to 0.1 },
        Case("wideband -90 dBm", GainProfile.Wideband, 24, 20) { tones += -90.0 to 0.25 },
        Case("noise only from 16/20", GainProfile.Narrow, 16, 20) {},
    )

    /** Instant gains: locked within 0.6 s whatever the start. Before: 0.75 to 3.55 s (3.55 s from 0/0). */
    @Test fun locksFastFromAnyStart() {
        for (c in cases) {
            val fe = FakeFrontEnd(7).apply { lna = c.l; vga = c.v; c.setup(this) }
            val h = run(fe, AutoGain(c.p, c.l, c.v), 20.0)
            println("${c.name}: locked at ${lock(h)} s, ${h.size - 1} changes")
            assertTrue("${c.name}: $h", lock(h) <= 0.6)
            // ADS-B's pulses may go 2 dB over full scale, where they are still read.
            val pulse = fe.pulse
            if (pulse != null) assertTrue("${c.name}: ${pulse.first + fe.gainDb()} dBFS", pulse.first + fe.gainDb() <= 3)
            else assertTrue("${c.name}: clip", fe.clipShare() < 0.0005)
        }
    }

    /**
     * Gains that reach the radio 30 ms late, behind 120 ms of queued samples (a HackRF at 2 MS/s): the fence keeps the
     * old samples out, locked within 1.3 s. Before: 0.96 to 3.46 s, the old samples judged as new.
     */
    @Test fun locksFastBehindTheUsbQueue() {
        for (c in cases) {
            val fe = FakeFrontEnd(7).apply { lna = c.l; vga = c.v; c.setup(this) }
            val g = AutoGain(c.p, c.l, c.v, pipelineBytes = 6 * 8192L, confirmed = true)
            val h = run(fe, g, 20.0, dt = 0.02, pipe = 6, uiS = 0.03)
            println("${c.name} behind the queue: locked at ${lock(h)} s, ${h.size - 1} changes")
            assertTrue("${c.name}: $h", lock(h) <= 1.3)
            // No swing: never far under where it ends (old samples taken for new ones make it overshoot).
            val fin = h.last().second
            assertTrue("${c.name}: $h", h.drop(1).all { it.second >= fin - 30 || it.first < 0.5 })
        }
    }

    /** A strong signal on half a second in two: the gain no longer climbs in its gaps. Before: 40, 41 and 17 changes. */
    @Test fun signalThatComesAndGoesDoesNotHunt() {
        for (p in listOf(GainProfile.Narrow, GainProfile.Pulsed, GainProfile.Wideband)) {
            val fe = FakeFrontEnd(3).apply { tones += -128.0 to 0.1 }
            val g = AutoGain(p, 24, 20)
            val strong = -60.0 to 0.2
            var t = 0.0
            var changes = 0
            while (t < 120) {
                val on = (t % 2.0) < 0.5
                if (on && strong !in fe.tones) fe.tones += strong
                if (!on) fe.tones -= strong
                g.feed(fe.buffer(), 8192, (t * 1e9).toLong())?.let { fe.lna = it.first; fe.vga = it.second; if (t >= 20) changes++ }
                t += 0.05
            }
            assertTrue("$p: $changes changes", changes <= 2)
            assertTrue("$p clip", fe.clipShare() < 0.001)
        }
    }

    /** An RTL-SDR's 50 dB over the loop's 102: with its scale the loop gets there in fewer steps, as fast as a HackRF. */
    @Test fun nativeScaleLocksInFewSteps() {
        fun rtl() = FakeFrontEnd(5).apply { scale = 0.49; offsetDb = 20.0; lna = 32; vga = 30; tones += -128.0 to 0.1 }
        val plain = rtl().let { fe -> run(fe, AutoGain(GainProfile.Narrow, 32, 30), 20.0) to fe }
        val scaled = rtl().let { fe -> run(fe, AutoGain(GainProfile.Narrow, 32, 30, scale = 0.49), 20.0) to fe }
        println("RTL-like: unscaled locked at ${lock(plain.first)} s in ${plain.first.size - 1} changes, scaled ${lock(scaled.first)} s in ${scaled.first.size - 1}")
        assertTrue("${scaled.first}", lock(scaled.first) <= 0.6)
        assertTrue("${scaled.first} vs ${plain.first}", scaled.first.size <= plain.first.size)
        assertTrue(scaled.second.clipShare() < 0.0005)
    }

    /** By hand, the slow watch: a dead amplifier at 40/40 with a signal found in under 20 s. Before: 30.9 s. */
    @Test fun manualWatchIsFaster() {
        val fe = FakeFrontEnd(2).apply { ampDead = true; lna = 40; vga = 40; tones += -100.0 to 0.1 }
        val c = AmpCheck()
        var probeOff = false
        var t = 0.0
        while (t < 60 && !AmpHealth.dead) {
            fe.amp = !probeOff && !AmpHealth.dead
            when (c.feed(fe.buffer(), 8192, t, fe.amp, fe.lna, fe.vga)) {
                AmpCheck.Action.ProbeOff -> probeOff = true
                AmpCheck.Action.Restore, AmpCheck.Action.Dead -> probeOff = false
                AmpCheck.Action.None -> Unit
            }
            t += 0.05
        }
        assertTrue("found at $t s", AmpHealth.dead && t < 20)
    }
}
