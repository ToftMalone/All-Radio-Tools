package com.allnetworktools

import com.allnetworktools.ui.pages.sdr.dspStep
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A receive loop turn survives what a decoder throws on hostile input, an OutOfMemoryError included. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DspStepTest {
    @Test
    fun aDecoderOutOfMemoryDoesNotEndTheThread() {
        var dropped = false
        var after = false
        // What a crafted SSDV header did: a picture too large to allocate.
        dspStep({ dropped = true }) { throw OutOfMemoryError("crafted") }
        dspStep { after = true }
        assertTrue(dropped)
        assertTrue(after)
    }

    @Test
    fun anExceptionLeavesTheDecoderAlone() {
        var dropped = false
        dspStep({ dropped = true }) { error("crafted") }
        assertTrue(!dropped)
    }
}
