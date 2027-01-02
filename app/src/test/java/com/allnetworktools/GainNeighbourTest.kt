package com.allnetworktools

import com.allnetworktools.data.sdr.AutoGain
import com.allnetworktools.data.sdr.GainLoop
import com.allnetworktools.data.sdr.GainProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automatic gain next to a loud neighbour, in front of a receiver as noisy as a HackRF One with its amplifier off (17 dB): the weak
 * signals are lost to the converter's own noise, so what counts is how far the band's noise stays over it.
 */
class GainNeighbourTest {
    /** A change of the gain: when, and to what. */
    private data class Change(val t: Double, val total: Int)

    private class Air(profile: GainProfile, seed: Long = 1) {
        val fe = FakeFrontEnd(seed).apply { rxNf = 17.0; fastNoise = true }
        val g = AutoGain(profile, 32, 30)
        val changes = ArrayList<Change>()
        var t = 0.0
        /** The noise's margin in the looks that do not clip, and the share at full scale of what the radio gives. */
        var margin = 0.0
        var clips = false

        init { fe.lna = 32; fe.vga = 30 }

        /** Until [until] seconds, by buffers of 50 ms; [neighbour]: its level now, null when it is silent. */
        fun run(until: Double, each: Air.() -> Unit = {}, neighbour: (Double) -> Double?) {
            while (t < until - 1e-6) {
                fe.tones.clear()
                neighbour(t)?.let { fe.tones += it to 0.2137 }
                val b = fe.buffer()
                clips = b.count { it >= 127 || it <= -127 } > b.size / 1000
                g.feed(b, b.size, Math.round(t * 1e9))?.let { fe.lna = it.first; fe.vga = it.second; changes += Change(t, it.first + it.second) }
                g.last?.let { m -> if (m.clip == 0.0) margin = m.marginDb!! }
                each()
                t += 0.05
            }
        }

        fun since(from: Double) = changes.count { it.t >= from }
        val total get() = fe.lna + fe.vga
    }

    /**
     * A steady neighbour: the gain goes up to where its peaks are just under full scale, and stays there. At -60 dBm the old loop stopped at
     * 32/14, on the level alone, with the noise 5 dB over an ideal converter's (the converter's own is 4): 12 dB lost. Now 40/26 to 40/28 and 11 to 13 dB, 0.6 to 0.9 lost.
     */
    @Test fun steadyNeighbourLeavesTheNoiseOverTheConverter() {
        for (p in listOf(GainProfile.Narrow, GainProfile.Data, GainProfile.Slow, GainProfile.Wideband)) {
            val a = Air(p)
            a.run(10.0) { -60.0 }
            val lost = GainLoop.loss(GainLoop.input(a.margin))
            println("$p next to -60 dBm: ${a.fe.lna}/${a.fe.vga}, margin ${"%.1f".format(a.margin)} dB, ${"%.1f".format(lost)} dB lost, ${a.changes.size} changes")
            assertTrue("$p: $lost dB lost at ${a.fe.lna}/${a.fe.vga}", lost < 2.0)
            assertTrue("$p: peak ${a.g.last}", a.g.last!!.peak < 1.0 && a.fe.clipShare() < 0.0005)
            a.run(130.0) { -60.0 }
            assertEquals("$p: ${a.changes}", 0, a.since(10.0))
        }
    }

    /** Short bursts 10 dB over full scale are left to clip by the tools whose messages survive them, one that stays is not. */
    @Test fun rareBurstsAreLeftToClip() {
        for ((on, every) in listOf(0.05 to 1.0, 0.1 to 10.0)) {
            val a = Air(GainProfile.Data, 2)
            a.run(10.0) { null }
            val before = a.total
            a.run(70.0) { if (it % every < on - 1e-6) -40.0 else null }
            assertEquals("$on s every $every s: ${a.changes}", 0, a.since(10.0))
            assertTrue("margin ${a.margin}", a.margin >= 15)
            a.run(72.0) { -40.0 }
            assertTrue("$on s every $every s, then always: ${a.changes}", a.total <= before - 10 && !a.clips)
        }
    }

    /** Impulses too short to count, 30 dB over full scale, next to a steady station: left alone as longer bursts are. */
    @Test fun impulsesDoNotBringTheGainDown() {
        for (p in listOf(GainProfile.Narrow, GainProfile.Data)) {
            val a = Air(p, 7)
            a.run(10.0) { -70.0 }
            val before = a.total
            // 12 samples in 16384: 0.07 % of a look.
            a.fe.pulseOn = 12; a.fe.pulseEvery = 16384
            a.fe.pulse = 40.0 - before to 0.31
            a.run(40.0) { -70.0 }
            assertTrue("$p: ${a.changes}", a.total >= before - 2 && a.since(10.0) <= 1)
        }
    }

    /** Messages of a second would all be hit by a burst every second: the gain comes down for it there. */
    @Test fun burstsThatSpoilEveryLongMessageAreCut() {
        val a = Air(GainProfile.Slow, 6)
        a.run(10.0) { null }
        val before = a.total
        a.run(40.0) { if (it % 1.0 < 0.05 - 1e-6) -50.0 else null }
        assertTrue("${a.changes}", a.total <= before - 10 && a.since(10.0) in 1..2)
    }

    /**
     * A burst of 3 s, 20 dB over full scale, for a voice on AM: cut at once, by what it is over, and back 4 to 6 s after it has gone. One that
     * comes back every 15 s brings two changes each time at the most (the old loop: up to 23 a minute).
     */
    @Test fun longBurstIsCutAndForgotten() {
        val a = Air(GainProfile.Narrow, 3)
        a.run(10.0) { null }
        val before = a.total
        // Full scale is at 10 - total dBm.
        val loud = 10.0 - before + 20
        a.run(13.0, { if (t >= 10.6) assertTrue("still clips at $t: $changes", !clips) }) { loud }
        assertTrue("${a.changes}", a.total in before - 26..before - 20)
        a.run(16.9) { null }
        assertTrue("back too soon: ${a.changes}", a.total <= before - 20)
        a.run(19.0) { null }
        assertTrue("not back: ${a.changes}", a.total >= before - 2)
        a.run(25.0) { null }
        a.run(145.0) { if ((it - 25) % 15 < 3 - 1e-6) loud else null }
        println("3 s every 15 s: ${a.since(25.0)} changes in 2 minutes")
        assertTrue("${a.changes}", a.since(25.0) <= 16)
    }

    /** A transmitter that comes nearer, 1.5 dB louder each second: the gain follows in a few steps, not in one for each of its levels. */
    @Test fun aNeighbourThatGrowsTakesFewSteps() {
        val a = Air(GainProfile.Narrow, 8)
        a.run(10.0) { -65.0 }
        a.run(26.0) { -65.0 + 1.5 * (it - 10).toInt() }
        assertTrue("${a.changes}", a.since(10.0) <= 7 && !a.clips)
    }

    /**
     * Broadcast FM: with no strong station near, the LNA goes over the 24 dB it was held at, and the receiver's noise comes down (by 6.4 dB here);
     * strong stations whose products rise with it bring it back, and the trials do not go on.
     */
    @Test fun noiseFloorPicksTheLnaInBroadcastFm() {
        val quiet = Air(GainProfile.Strong, 4)
        quiet.run(10.0) { -90.0 }
        assertEquals("${quiet.changes}", 40, quiet.fe.lna)
        quiet.run(20.0) { -90.0 }
        quiet.run(60.0) { -90.0 }
        assertEquals("${quiet.changes}", 0, quiet.since(20.0))
        // A town's stations come in: the LNA is spared again.
        quiet.fe.productsDbm = -62.0
        quiet.run(130.0) { -45.0 }
        assertTrue("${quiet.changes}", quiet.fe.lna <= 24)
        val strong = Air(GainProfile.Strong, 5)
        strong.fe.productsDbm = -62.0
        strong.run(10.0) { -45.0 }
        assertTrue("${strong.changes}", strong.fe.lna <= 24)
        strong.run(310.0) { -45.0 }
        assertTrue("LNA ${strong.fe.lna}", strong.fe.lna <= 24)
        // Two changes a trial, after 1, 2 and 4 minutes.
        assertTrue("${strong.changes}", strong.since(10.0) <= 6)
    }
}
