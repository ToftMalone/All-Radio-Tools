package com.allnetworktools.ui.pages.sdr

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * The last [ROWS] spectra of the Listen tool as lines of colour, newest first. Listen's view moves and zooms, so each
 * line remembers the frequencies it covers and is drawn at its own place in the view shown now: a signal stays under
 * its frequency when the view slides.
 *
 * The bitmap is a ring: a new line overwrites the oldest one and nothing is moved or allocated. Main thread only.
 */
class ListenWaterfall {
    val bitmap: Bitmap = Bitmap.createBitmap(WIDTH, ROWS, Bitmap.Config.ARGB_8888).apply { eraseColor(COLD) }
    /** The lines filled so far, at most [ROWS]. */
    var count = 0
        private set
    /** Changes with each new line: what is drawn reads it to be drawn again. */
    var version by mutableIntStateOf(0)
        private set

    private var head = 0
    private val mids = LongArray(ROWS)
    private val spans = LongArray(ROWS)
    private val line = IntArray(WIDTH)
    private var sorted = FloatArray(0)

    /** Adds the spectrum [db], which covers [spanHz] around [midHz]. */
    fun add(db: FloatArray, midHz: Long, spanHz: Long) {
        if (db.size < WIDTH || spanHz <= 0) return
        // From just under the noise (the median) up over 55 dB, as the analyser's automatic scale.
        if (sorted.size != db.size) sorted = FloatArray(db.size)
        System.arraycopy(db, 0, sorted, 0, db.size)
        sorted.sort()
        val floor = sorted[sorted.size / 2] - 4f
        val per = db.size / WIDTH
        for (x in 0 until WIDTH) {
            var m = -200f
            for (k in 0 until per) m = maxOf(m, db[x * per + k])
            line[x] = Palette[((m - floor) / 55f * (Palette.size - 1)).toInt().coerceIn(0, Palette.size - 1)]
        }
        head = (head + ROWS - 1) % ROWS
        mids[head] = midHz
        spans[head] = spanHz
        bitmap.setPixels(line, 0, WIDTH, 0, head, WIDTH, 1)
        if (count < ROWS) count++
        version++
    }

    /** The bitmap's row that holds the line [age] lines old. */
    fun rowOf(age: Int): Int = (head + age) % ROWS
    fun midOf(age: Int): Long = mids[rowOf(age)]
    fun spanOf(age: Int): Long = spans[rowOf(age)]

    /** How many lines from [age] on cover the same frequencies and follow each other in the bitmap: they are drawn in one go. */
    fun runFrom(age: Int): Int {
        val row = rowOf(age)
        var n = 1
        while (age + n < count && row + n < ROWS && mids[row + n] == mids[row] && spans[row + n] == spans[row]) n++
        return n
    }

    companion object {
        const val WIDTH = 512
        /** Fifteen seconds at ten lines a second. */
        const val ROWS = 150
        internal const val COLD = 0xFF0B1026.toInt()
        /** The analyser's colours, worked out once. */
        private val Palette = IntArray(256) { SpectrumController.color(it / 255f) }
    }
}

/** Where [hz] falls across [width], in a view of [spanHz] around [midHz]. */
internal fun viewX(hz: Double, midHz: Long, spanHz: Long, width: Float): Float =
    (width * (0.5 + (hz - midHz) / spanHz)).toFloat()
