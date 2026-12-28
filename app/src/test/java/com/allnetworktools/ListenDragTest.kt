package com.allnetworktools

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class ListenDragTest {
    /** Issue #28: a drag held at an edge of the spectrum moves a quarter of the view every 0.7 s, not at every move. */
    @Test fun dragAtTheEdgeStepsInsteadOfRunningAway() {
        val c = com.allnetworktools.ui.pages.sdr.ListenController(com.allnetworktools.data.sdr.SdrRepository(org.robolectric.RuntimeEnvironment.getApplication()), kotlinx.coroutines.MainScope())
        c.tune(100_000_000L)
        c.markRunningForTest()
        c.tune(105_000_000L)
        val span = c.viewSpanHz
        val centre = c.centerHz
        val mid = (c.centerHz + c.viewOffsetHz()).toDouble()
        val step = c.stepHz.toDouble()
        c.startDrag()
        // Inside the view: the channel follows the finger, the radio and the view stay.
        c.dragFraction(0.75f, 0)
        assertEquals(mid + span / 4, c.frequencyHz.toDouble(), step)
        assertEquals(centre, c.centerHz)
        // Near the edge but inside: held where the radio need not move.
        c.dragFraction(0.95f, 10)
        assertEquals(centre, c.centerHz)
        // Held at the right edge, moving a little 15 times over 1.4 s: three quarter-view steps, not fifteen.
        val f0 = c.frequencyHz.toDouble()
        for (k in 0..14) c.dragFraction(0.99f, 1_000L + k * 100L)
        c.endDrag()
        assertEquals(f0 + 3 * span / 4, c.frequencyHz.toDouble(), step)
    }

    /** PMR446's channels sit half a step off whole ones: the dial's buttons go from one to the next. */
    @Test fun stepsFollowTheChannels() {
        fun snap(hz: Long, step: Long, raster: Long = 0) = com.allnetworktools.ui.pages.sdr.ListenController.snap(hz, step, raster)
        var f = 446_006_250L
        for (ch in 2..8) { f = snap(f + 12_500, 12_500); assertEquals(446_006_250L + 12_500L * (ch - 1), f) }
        assertEquals(446_081_250L, snap(446_093_750L - 12_500, 12_500))
        // Off the band the steps are whole again, unless they started from a channel that is not.
        assertEquals(145_512_500L, snap(145_500_000L + 12_500, 12_500))
        assertEquals(27_195_000L, snap(27_185_000L + 10_000, 10_000, 27_185_000))
        assertEquals(100_100_000L, snap(100_003_000L + 100_000, 100_000, 100_003_000))
        assertEquals(100_300L, snap(100_340L, 100))
        // Far from the channel the raster no longer holds.
        assertEquals(433_500_000L, snap(433_501_000L, 12_500, 446_006_250))
        // Out of PMR446 by its lower end and back: channel 1 is not skipped.
        fun next(hz: Long, d: Int) = com.allnetworktools.ui.pages.sdr.ListenController.next(hz, d, 12_500, 0)
        assertEquals(446_000_000L, next(446_006_250, -1))
        assertEquals(446_006_250L, next(446_000_000, 1))
        assertEquals(446_018_750L, next(446_006_250, 1))
        assertEquals(446_200_000L, next(446_193_750, 1))
        assertEquals(446_193_750L, next(446_200_000, -1))
    }
}
