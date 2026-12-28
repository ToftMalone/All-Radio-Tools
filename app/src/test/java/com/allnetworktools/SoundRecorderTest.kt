package com.allnetworktools

import android.net.Uri
import com.allnetworktools.data.sdr.RecordingStore
import com.allnetworktools.data.sdr.SoundRecorder
import com.allnetworktools.data.sdr.WavWriter
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Recordings in a plain folder, with what goes wrong on demand. */
internal class FolderRecordings(private val dir: File) : RecordingStore {
    var free = Long.MAX_VALUE
    var broken = false
    val shown = mutableListOf<String>()

    override fun create(name: String): RecordingStore.Open {
        if (broken) error("no storage")
        val f = File(dir, name)
        return RecordingStore.Open(Uri.fromFile(f), name, RandomAccessFile(f, "rw").channel)
    }
    override fun finish(o: RecordingStore.Open, keep: Boolean) {
        o.file.close()
        if (keep) shown += o.name else File(dir, o.name).delete()
    }
    override fun freeBytes() = free
    override fun recover() = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class SoundRecorderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val store by lazy { FolderRecordings(tmp.root) }

    private fun waitFor(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!what()) { check(System.currentTimeMillis() < end) { "never happened" }; Thread.sleep(5) }
    }

    /** Left a tone, right its opposite at half the level. */
    private fun tone(from: Int, n: Int) = FloatArray(2 * n) { i ->
        val v = 0.8f * sin(2 * PI * 1000 * (from + i / 2) / 50_000).toFloat()
        if (i % 2 == 0) v else -v / 2
    }

    @Test fun whatIsHeardIsWhatIsWritten() {
        val r = SoundRecorder(store)
        r.start("a.wav", stereo = true, rate = 50_000)
        repeat(100) { r.write(tone(it * 1000, 1000), 1000) }
        r.stop()
        waitFor { !r.active }
        assertNull(r.problem)
        assertEquals(listOf("a.wav"), store.shown)
        assertEquals(2, r.last!!.seconds)
        val f = File(tmp.root, "a.wav")
        assertEquals(f.length(), r.last!!.bytes)
        // Read by another program than the one that wrote it.
        AudioSystem.getAudioInputStream(f).use { a ->
            assertEquals(50_000f, a.format.sampleRate)
            assertEquals(2, a.format.channels)
            assertEquals(16, a.format.sampleSizeInBits)
            assertEquals(100_000L, a.frameLength)
            val b = ByteBuffer.wrap(a.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val want = tone(0, 100_000)
            for (i in want.indices) assertTrue("sample $i", abs(want[i] * 32767f - b[i]) <= 1f)
        }
    }

    @Test fun aVoiceIsWrittenInMono() {
        val r = SoundRecorder(store)
        r.start("m.wav", stereo = false, rate = 50_000)
        r.write(floatArrayOf(0.5f, 0.5f, 2f, 2f, -2f, -2f), 3)
        r.stop()
        waitFor { !r.active }
        val b = ByteBuffer.wrap(File(tmp.root, "m.wav").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(6, b.getInt(40))
        // Too loud is held at full scale, not wrapped round.
        assertEquals(listOf(16383, 32767, -32767), listOf(44, 46, 48).map { b.getShort(it).toInt() })
    }

    /** The app killed while recording: the file already says how much sound it holds. */
    @Test fun aFileCutShortStillPlays() {
        val f = File(tmp.root, "cut.wav")
        RandomAccessFile(f, "rw").channel.use { ch ->
            val w = WavWriter(ch, 50_000, 1)
            w.write(ShortArray(50_000) { 7 })
            w.sync()
            w.write(ShortArray(100) { 7 })
        }
        AudioSystem.getAudioInputStream(f).use { assertEquals(50_000L, it.frameLength) }
    }

    @Test fun nothingHeardLeavesNoFile() {
        val r = SoundRecorder(store)
        r.start("e.wav", stereo = true, rate = 50_000)
        r.stop()
        waitFor { !r.active }
        assertNull(r.last)
        assertTrue(tmp.root.list()!!.isEmpty())
    }

    @Test fun aFullPhoneStopsAndKeepsWhatWasHeard() {
        store.free = SoundRecorder.MIN_FREE - 1
        val r = SoundRecorder(store)
        r.start("f.wav", stereo = true, rate = 50_000)
        r.write(tone(0, 1000), 1000)
        waitFor { !r.active }
        assertEquals(SoundRecorder.Problem.Full, r.problem)
        assertEquals(listOf("f.wav"), store.shown)
    }

    @Test fun aFailureIsSaidAndTheNextOneWorks() {
        store.broken = true
        val r = SoundRecorder(store)
        r.start("x.wav", stereo = true, rate = 50_000)
        waitFor { !r.active }
        assertEquals(SoundRecorder.Problem.Failed, r.problem)
        store.broken = false
        r.start("y.wav", stereo = true, rate = 50_000)
        assertNull(r.problem)
        r.write(tone(0, 1000), 1000)
        r.stop()
        waitFor { !r.active }
        assertEquals("y.wav", r.last!!.name)
        assertFalse(r.active)
    }
}
