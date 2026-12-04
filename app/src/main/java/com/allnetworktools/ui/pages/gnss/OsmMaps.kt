package com.allnetworktools.ui.pages.gnss

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.view.MotionEvent
import java.io.File
import org.osmdroid.config.Configuration
import org.osmdroid.views.MapView

/** OpenStreetMap tiles need an identifying User-Agent; the tile cache stays in app storage. */
internal fun configureOsm(context: Context) {
    val c = Configuration.getInstance()
    if (c.userAgentValue == context.packageName) return
    c.userAgentValue = context.packageName
    c.osmdroidBasePath = File(context.cacheDir, "osmdroid")
    c.osmdroidTileCache = File(context.cacheDir, "osmdroid/tiles")
    c.tileFileSystemCacheMaxBytes = 60L * 1024 * 1024
    c.tileFileSystemCacheTrimBytes = 45L * 1024 * 1024
}

/** A MapView that keeps its gestures instead of letting the scrolling page steal vertical drags. */
@SuppressLint("ViewConstructor")
internal class TouchMapView(context: Context) : MapView(context) {
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return super.dispatchTouchEvent(ev)
    }
}

/** Inverts the light OSM style so the map follows the dark theme. */
internal val darkTilesFilter = ColorMatrixColorFilter(
    ColorMatrix(
        floatArrayOf(
            -0.9f, 0f, 0f, 0f, 235f,
            0f, -0.9f, 0f, 0f, 235f,
            0f, 0f, -0.9f, 0f, 240f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ).apply { postConcat(ColorMatrix().apply { setSaturation(0.35f) }) },
)
