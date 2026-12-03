package com.allnetworktools

import com.allnetworktools.util.readAtMost
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamsTest {
    /** The Android 12 stand-in for readNBytes: stops at the limit, or at the end of a shorter stream. */
    @Test fun readAtMost() {
        val data = ByteArray(100_000) { (it % 251).toByte() }
        assertArrayEquals(data.copyOf(65_536), ByteArrayInputStream(data).readAtMost(65_536))
        assertArrayEquals(data, ByteArrayInputStream(data).readAtMost(1_000_000))
        assertEquals(0, ByteArrayInputStream(ByteArray(0)).readAtMost(10).size)
        // A stream that never ends (a server that keeps talking) still stops at the limit.
        val endless = object : InputStream() {
            override fun read() = 42
            override fun read(b: ByteArray, off: Int, len: Int): Int { b.fill(42, off, off + len); return len }
        }
        assertEquals(4096, endless.readAtMost(4096).size)
    }
}
