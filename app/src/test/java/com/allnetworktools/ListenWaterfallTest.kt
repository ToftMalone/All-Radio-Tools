package com.allnetworktools

import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.pages.sdr.ListenController
import com.allnetworktools.ui.pages.sdr.ListenLayout
import com.allnetworktools.ui.pages.sdr.ListenWaterfall
import com.allnetworktools.ui.pages.sdr.plotFraction
import com.allnetworktools.ui.pages.sdr.viewX
import kotlinx.coroutines.MainScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Listen tool's waterfall, which follows a view that moves and zooms, and how its page shares the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class)
class ListenWaterfallTest {
    private fun carrierAt(bin: Int) = FloatArray(1024) { if (it == bin) -30f else -95f }

    @Test fun aLineShowsItsCarrier() {
        val w = ListenWaterfall()
        w.add(carrierAt(600), 100_000_000L, 2_000_000L)
        assertEquals(1, w.count)
        val noise = w.bitmap.getPixel(10, w.rowOf(0))
        // Two bins a column.
        assertNotEquals(noise, w.bitmap.getPixel(300, w.rowOf(0)))
        assertEquals(noise, w.bitmap.getPixel(299, w.rowOf(0)))
        assertEquals(noise, w.bitmap.getPixel(301, w.rowOf(0)))
    }

    /** Lines of the same view are drawn together; a view that moved or zoomed starts another group with its own place. */
    @Test fun linesKeepTheFrequenciesTheyCover() {
        val w = ListenWaterfall()
        repeat(3) { w.add(carrierAt(1), 100_000_000L, 2_000_000L) }
        repeat(2) { w.add(carrierAt(1), 100_250_000L, 500_000L) }
        assertEquals(2, w.runFrom(0))
        assertEquals(100_250_000L, w.midOf(0))
        assertEquals(500_000L, w.spanOf(1))
        assertEquals(3, w.runFrom(2))
        assertEquals(100_000_000L, w.midOf(2))
        assertEquals(2_000_000L, w.spanOf(4))
    }

    /** The history is bounded: once full, the oldest line goes, and every line left is still drawn once. */
    @Test fun historyIsBounded() {
        val w = ListenWaterfall()
        repeat(ListenWaterfall.ROWS + 40) { w.add(carrierAt(1), it.toLong(), 2_000_000L) }
        assertEquals(ListenWaterfall.ROWS, w.count)
        assertEquals(ListenWaterfall.ROWS + 39L, w.midOf(0))
        assertEquals(40L, w.midOf(ListenWaterfall.ROWS - 1))
        val same = ListenWaterfall()
        repeat(ListenWaterfall.ROWS + 40) { same.add(carrierAt(1), 7L, 2_000_000L) }
        // The ring's end cuts the lines in two groups, no more.
        val first = same.runFrom(0)
        assertTrue(first < ListenWaterfall.ROWS)
        assertEquals(ListenWaterfall.ROWS, first + same.runFrom(first))
    }

    @Test fun aSpectrumTooShortIsLeftOut() {
        val w = ListenWaterfall()
        w.add(FloatArray(8), 1L, 2_000_000L)
        assertEquals(0, w.count)
    }

    /** A signal stays under its frequency when the view slides or zooms. */
    @Test fun placeInTheView() {
        assertEquals(500f, viewX(100e6, 100_000_000L, 2_000_000L, 1000f), 0.01f)
        assertEquals(750f, viewX(100.5e6, 100_000_000L, 2_000_000L, 1000f), 0.01f)
        assertEquals(1000f, viewX(100.5e6, 100_250_000L, 500_000L, 1000f), 0.01f)
        assertEquals(0f, plotFraction(5f, 1000f, 20f), 0f)
        assertEquals(0.5f, plotFraction(500f, 1000f, 20f), 1e-6f)
        assertEquals(1f, plotFraction(990f, 1000f, 20f), 0f)
    }

    /** What stays on top leaves room for the settings, whatever the phone. */
    @Test fun theFixedPartLeavesRoom() {
        // A small phone of 360 x 640 dp, its bars taken off.
        val small = ListenLayout.of(360f, 504f)
        assertFalse(small.sideBySide)
        assertTrue(small.tabsOnTop)
        assertTrue("${small.fixed}", 504 - small.fixed >= 180)
        // On its side: the settings beside the spectrum, which fits in the height.
        val side = ListenLayout.of(640f, 248f)
        assertTrue(side.sideBySide)
        assertFalse(side.tabsOnTop)
        assertTrue("${side.fixed}", side.fixed <= 248)
        // Half a screen, or what a keyboard leaves.
        val split = ListenLayout.of(360f, 300f)
        assertFalse(split.sideBySide)
        assertTrue("${split.fixed}", 300 - split.fixed >= 100)
        // A tall phone: no more than the analyser's own spectrum and waterfall.
        val tall = ListenLayout.of(412f, 827f)
        assertEquals(270, tall.spectrum + tall.waterfall)
    }

    /** Stopped too, the window goes along with a frequency far away: the channel stays in view and a tap tunes near it. */
    @Test fun theViewFollowsWhileStopped() {
        val c = ListenController(SdrRepository(RuntimeEnvironment.getApplication()), MainScope())
        c.tune(14_200_000L)
        assertTrue(kotlin.math.abs(c.frequencyHz - c.shownMidHz) < c.viewSpanHz / 2)
        c.tuneFraction(0.5f)
        assertEquals(c.centerHz.toDouble(), c.frequencyHz.toDouble(), c.stepHz.toDouble())
        assertTrue(c.frequencyHz in 13_000_000L..15_000_000L)
    }

    @Test fun typedFrequencies() {
        assertEquals(145_500_000L, ListenController.parseMhz(" 145,5 "))
        assertEquals(446_006_250L, ListenController.parseMhz("446.00625"))
        assertNull(ListenController.parseMhz("0"))
        assertNull(ListenController.parseMhz("7000"))
        assertNull(ListenController.parseMhz(""))
    }
}
