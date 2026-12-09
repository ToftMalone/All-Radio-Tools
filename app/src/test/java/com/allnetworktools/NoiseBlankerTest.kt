package com.allnetworktools

import com.allnetworktools.data.sdr.NoiseBlanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseBlankerTest {
    private val rate = 2_000_000.0

    @Test fun clicksAreBlankedTheSignalKept() {
        val nb = NoiseBlanker(rate)
        val r = java.util.Random(1)
        var zeroed = 0; var clickZeroed = 0
        for (i in 0 until 200_000) {
            val click = i % 20_000 == 10_000
            val a = if (click) 20f else 0.1f
            val ph = r.nextDouble() * 2 * Math.PI
            val keep = nb.keep((a * Math.cos(ph)).toFloat(), (a * Math.sin(ph)).toFloat())
            if (!keep) { zeroed++; if (click) clickZeroed++ }
        }
        assertEquals(10, nb.events.toInt())
        assertEquals(10, clickZeroed)
        // Each click and its 20 µs: about 40 samples, nothing else.
        assertTrue("$zeroed", zeroed in 350..450)
    }

    @Test fun aLevelStepDoesNotBlankForever() {
        val nb = NoiseBlanker(rate)
        var zeroAtEnd = 0
        for (i in 0 until 400_000) {
            val a = if (i < 100_000) 0.02f else 0.6f
            val keep = nb.keep(a, 0f)
            if (!keep && i > 300_000) zeroAtEnd++
        }
        assertEquals(0, zeroAtEnd)
        assertEquals(1, nb.levelSteps.toInt())
    }
}
