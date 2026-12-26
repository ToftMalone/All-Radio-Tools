package com.allnetworktools

import com.allnetworktools.ui.pages.sdr.dspStep
import com.allnetworktools.ui.pages.sdr.lend
import java.util.concurrent.ArrayBlockingQueue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A decoder that keeps failing loses frames, never buffers: the tool would go deaf once its pool ran dry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DspPoolTest {
    @Test
    fun aDecoderThatKeepsThrowingLeavesThePoolFull() {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        repeat(POOL) { free.add(ByteArray(2)) }
        var decoded = 0
        for (i in 1..101) {
            dspStep {
                val b = free.poll() ?: error("the pool ran dry at buffer $i")
                free.lend(b) {
                    if (i <= 100) error("crafted")
                    decoded++
                }
            }
            assertEquals(POOL, free.size)
        }
        assertEquals("the buffer after 100 failures", 1, decoded)
    }

    @Test
    fun whatTheDecoderFoundComesBack() {
        val free = ArrayBlockingQueue<ByteArray>(1)
        assertEquals(42, free.lend(ByteArray(2)) { 42 })
        assertEquals(1, free.size)
    }

    private companion object {
        const val POOL = 32
    }
}
