package com.allnetworktools.data.sdr

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allnetworktools.util.DebugLog
import com.allnetworktools.util.Res
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A 16-bit WAV file written as the sound comes. The sizes at its head are brought up to date by [sync], so that a file
 * cut short (the app killed) still plays up to there.
 */
class WavWriter(private val file: FileChannel, private val rate: Int, val channels: Int) {
    /** Bytes of sound written so far. */
    var dataBytes = 0L
        private set
    val seconds: Int get() = (dataBytes / (2L * channels * rate)).toInt()

    init { sync() }

    fun write(samples: ShortArray) {
        val b = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(samples)
        putAt(b, HEADER + dataBytes)
        dataBytes += samples.size * 2L
    }

    fun sync() {
        val b = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt((HEADER - 8 + dataBytes).toInt()).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
        b.putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        b.put("data".toByteArray()).putInt(dataBytes.toInt())
        b.flip()
        putAt(b, 0)
    }

    private fun putAt(b: ByteBuffer, at: Long) {
        var p = at
        while (b.hasRemaining()) p += file.write(b, p)
    }

    companion object { const val HEADER = 44 }
}

/** A recording kept on the phone. */
data class Recording(val uri: Uri, val name: String, val seconds: Int, val bytes: Long)

/** Where recordings go; the tests put their own. Called away from the main thread. */
interface RecordingStore {
    /** A file being written, hidden from the other apps until [finish]. */
    class Open(val uri: Uri, val name: String, val file: FileChannel)

    fun create(name: String): Open
    /** Closes the file and shows it to the other apps; [keep] false: removes it. */
    fun finish(o: Open, keep: Boolean)
    /** Room left for recordings, in bytes. */
    fun freeBytes(): Long
    /** Shows the recordings that the app, stopped while recording, left hidden (Android would delete them after a week). */
    fun recover()
}

/**
 * Records a tool's sound to a WAV file. The receiver's thread hands the sound over with [write] and never waits for the
 * storage: a thread of its own writes it.
 */
class SoundRecorder(private val store: RecordingStore = PhoneRecordings) {
    enum class Problem { Failed, Full }

    var active by mutableStateOf(false)
        private set
    /** The length recorded so far. */
    var seconds by mutableIntStateOf(0)
        private set
    /** The last recording finished in this session. */
    var last by mutableStateOf<Recording?>(null)
        private set
    /** Why the last recording stopped by itself, or never began. */
    var problem by mutableStateOf<Problem?>(null)
        private set

    @Volatile private var run: Run? = null
    private var recovered = false

    /** Starts a file called [name], in stereo or mono, for a sound at [rate]. Nothing when one is being written. */
    @Synchronized
    fun start(name: String, stereo: Boolean, rate: Int) {
        if (run != null) return
        problem = null
        seconds = 0
        active = true
        run = Run(name, if (stereo) 2 else 1, rate).also { Thread(it, "sound-record").start() }
    }

    /** [n] frames of left and right samples, from -1 to 1. Any thread. */
    fun write(stereo: FloatArray, n: Int) { run?.offer(stereo, n) }

    /** Ends the file once what was handed over is written. */
    fun stop() { run?.ending = true }

    /** To call when the tool opens: see [RecordingStore.recover]. Only the first call does anything. */
    @Synchronized
    fun recover() {
        if (recovered || run != null) return
        recovered = true
        Thread({ runCatching { store.recover() }.onFailure { DebugLog.w("Record", "Recovery: ${it.message}") } }, "sound-recover").start()
    }

    @Synchronized
    private fun ended(r: Run, saved: Recording?, why: Problem?) {
        if (run !== r) return
        run = null
        if (saved != null) last = saved
        problem = why
        active = false
    }

    private inner class Run(private val name: String, private val channels: Int, private val rate: Int) : Runnable {
        private val queue = ArrayBlockingQueue<ShortArray>(QUEUE)
        @Volatile var ending = false

        fun offer(s: FloatArray, n: Int) {
            if (ending || n <= 0) return
            fun pcm(v: Float) = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            val out = if (channels == 2) ShortArray(2 * n) { pcm(s[it]) } else ShortArray(n) { pcm((s[2 * it] + s[2 * it + 1]) / 2) }
            // Full only when the storage stalls for seconds: that sound is lost, reception goes on.
            queue.offer(out)
        }

        override fun run() {
            var why: Problem? = null
            var saved: Recording? = null
            var open: RecordingStore.Open? = null
            var wav: WavWriter? = null
            try {
                val o = store.create(name)
                open = o
                val w = WavWriter(o.file, rate, channels)
                wav = w
                var checked = -1
                while (true) {
                    // Read before the queue: what was handed over before the stop is all written.
                    val last = ending
                    val s = if (last) queue.poll() ?: break else queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    w.write(s)
                    if (w.seconds == checked) continue
                    checked = w.seconds
                    seconds = checked
                    w.sync()
                    if (w.dataBytes >= MAX_BYTES || store.freeBytes() < MIN_FREE) { why = Problem.Full; ending = true; break }
                }
            } catch (e: Exception) {
                DebugLog.e("Record", "Recording failed", e)
                why = Problem.Failed
            }
            ending = true
            val o = open
            if (o != null) try {
                // Whatever came before a failure is kept, when there is some.
                val w = wav
                val keep = w != null && w.dataBytes > 0
                if (keep) runCatching { w!!.sync() }
                store.finish(o, keep)
                if (keep) saved = Recording(o.uri, o.name, w!!.seconds, WavWriter.HEADER + w.dataBytes)
            } catch (e: Exception) {
                DebugLog.e("Record", "Recording not closed", e)
                why = Problem.Failed
            }
            ended(this, saved, why)
        }
    }

    companion object {
        /** Blocks waiting for the storage: several seconds of sound. */
        private const val QUEUE = 512
        /** Many players refuse a WAV file above 2 GB. */
        const val MAX_BYTES = 2_000_000_000L
        /** Room left on the phone under which a recording stops. */
        const val MIN_FREE = 200_000_000L
    }
}

/** The phone's own Recordings folder, where the other apps find them; needs no permission. */
object PhoneRecordings : RecordingStore {
    private val FOLDER = Environment.DIRECTORY_RECORDINGS + "/All Radio Tools"
    private val table: Uri get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val context: Context get() = checkNotNull(Res.context)

    override fun create(name: String): RecordingStore.Open {
        val cr = context.contentResolver
        val uri = checkNotNull(
            cr.insert(
                table,
                ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/x-wav")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, FOLDER)
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                },
            ),
        ) { "no media entry" }
        try {
            val fd = checkNotNull(cr.openFileDescriptor(uri, "rw")) { "no file" }
            return RecordingStore.Open(uri, name, ParcelFileDescriptor.AutoCloseOutputStream(fd).channel)
        } catch (e: Exception) {
            runCatching { cr.delete(uri, null, null) }
            throw e
        }
    }

    override fun finish(o: RecordingStore.Open, keep: Boolean) {
        try { o.file.close() } finally {
            if (keep) publish(o.uri) else context.contentResolver.delete(o.uri, null, null)
        }
    }

    private fun publish(uri: Uri) {
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
    }

    override fun freeBytes(): Long = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    override fun recover() {
        val cr = context.contentResolver
        val mine = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(context.packageName, "$FOLDER%"))
        }
        val left = cr.query(table, arrayOf(MediaStore.Audio.Media._ID), mine, null)?.use { c ->
            buildList { while (c.moveToNext()) add(ContentUris.withAppendedId(table, c.getLong(0))) }
        }.orEmpty()
        left.forEach { runCatching { publish(it) } }
        if (left.isNotEmpty()) DebugLog.i("Record", "${left.size} unfinished recording(s) shown")
    }
}
