package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.fadeUp
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HostInputField
import com.allnetworktools.util.S
import java.util.Locale
import kotlin.math.roundToInt

/**
 * How the Reception page shares the screen between what stays (the spectrum, the waterfall, the tuning line) and the
 * settings that scroll. Heights in dp.
 */
internal data class ListenLayout(
    /** A wide window, or a phone on its side: the settings beside the spectrum rather than under it. */
    val sideBySide: Boolean,
    /** The Reception / Transmission tabs stay on top; on a short screen they scroll with the settings. */
    val tabsOnTop: Boolean,
    val spectrum: Int,
    val waterfall: Int,
) {
    /** Everything that does not scroll, with its gaps. */
    val fixed: Int get() = spectrum + waterfall + AROUND_GRAPHS + (if (tabsOnTop) TABS else 0)

    companion object {
        /** The margins (4 and 8), the two gaps (8 each) and the tuning line (48) that go with the graphs. */
        const val AROUND_GRAPHS = 76
        /** The tabs (48) and the gap under them (8). */
        const val TABS = 56

        /** For a page of [width] x [height] dp, without the system's navigation bar; [wide] when its window is a wide one. */
        fun of(width: Float, height: Float, wide: Boolean = false): ListenLayout {
            val short = height < 420
            val side = (short && width >= 480 && width > height) || wide
            val graphs = if (side) (height - AROUND_GRAPHS).coerceAtLeast(84f) else (height * 0.34f).coerceIn(84f, 270f)
            // With height to spare, the waterfall, which holds the past, gets more of it.
            val spectrum = (graphs * if (graphs > 400) 0.45f else 0.6f).roundToInt()
            return ListenLayout(side, !short && !side, spectrum, graphs.roundToInt() - spectrum)
        }
    }
}

/** Where a finger at [x] is along the spectrum: 0 on its left edge, 1 on its right one, the side insets left out. */
internal fun plotFraction(x: Float, width: Float, inset: Float): Float =
    ((x - inset) / (width - 2 * inset).coerceAtLeast(1f)).coerceIn(0f, 1f)

/** The part of the Reception page that stays: the spectrum and its waterfall, then the line to tune, start and stop. */
@Composable
internal fun ListenTop(c: ListenController, device: SdrDevice?, layout: ListenLayout, modifier: Modifier = Modifier) {
    var typing by remember { mutableStateOf(false) }
    val haptics = AntTheme.haptics
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (layout.tabsOnTop) RxTxRow(LISTEN_KEY)
        Box {
            Column(Modifier.fadeUp().listenGestures(c) { haptics.confirm() }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    ListenSpectrum(c, layout.spectrum, hint = device != null)
                    ListenStatus(c, device, Modifier.align(Alignment.BottomEnd))
                    if (c.recorder.active) RecordMark(c, Modifier.align(Alignment.TopStart))
                }
                ListenWaterfallView(c, layout.waterfall)
            }
            // Over the graphs, so that it takes no height from the page; beside their gestures, so that a tap never tunes.
            SoundMutedRow(c.sound, Modifier.align(Alignment.TopCenter).padding(6.dp))
        }
        TuningLine(c, device) { typing = true }
    }
    if (typing) FrequencyDialog(c) { typing = false }
}

/**
 * On the spectrum and the waterfall alike: a tap or a drag tunes, a long press puts a notch, a pinch zooms. Each
 * doubling of the pinch is one zoom step.
 */
private fun Modifier.listenGestures(c: ListenController, onNotch: () -> Unit): Modifier = this
    .pointerInput(c) {
        val inset = SPECTRUM_INSET.toPx()
        detectTapGestures(
            onTap = { p -> c.tuneFraction(plotFraction(p.x, size.width.toFloat(), inset)) },
            // A long press puts a notch there: a carrier or whistle on the signal is taken out of the sound.
            onLongPress = { p -> onNotch(); c.addNotch(c.hzAt(plotFraction(p.x, size.width.toFloat(), inset))) },
        )
    }
    .pointerInput(c) {
        val inset = SPECTRUM_INSET.toPx()
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var pinch = 1f
            c.startDrag()
            try {
                do {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.size >= 2) {
                        pinch *= event.calculateZoom()
                        if (pinch > 1.6f) { c.chooseZoom(c.zoom * 2); pinch = 1f }
                        if (pinch < 0.62f) { c.chooseZoom(c.zoom / 2); pinch = 1f }
                        event.changes.forEach { it.consume() }
                    } else if (pressed.size == 1 && pressed[0].positionChanged()) {
                        // Only a drag moves the view at an edge: a tap there just tunes.
                        c.dragFraction(plotFraction(pressed[0].position.x, size.width.toFloat(), inset))
                        pressed[0].consume()
                    }
                } while (event.changes.any { it.pressed })
            } finally {
                // Also when the page goes under the finger: the view must not stay held.
                c.endDrag()
            }
        }
    }

/**
 * The spectrum shown (all the window, or part of it when zoomed in), with the channel and the notches marked. The frames
 * are read while drawing only: ten a second redraw this canvas and nothing else.
 */
@Composable
private fun ListenSpectrum(c: ListenController, height: Int, hint: Boolean) {
    val accent = AntTheme.accent.accent
    val grid = cs.outlineVariant
    val notchColor = cs.error
    val line = remember { Path() }
    val fill = remember { Path() }
    val stroke = remember { Stroke(2f) }
    val dashes = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) }
    val empty by remember(c) { derivedStateOf { c.spectrum == null && !c.running && !c.starting } }
    Box(Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerHigh)) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = SPECTRUM_INSET, vertical = 8.dp)) {
            val minDb = -100f
            val maxDb = -10f
            val w = size.width
            val h = size.height
            fun y(v: Float) = h * (1 - ((v - minDb) / (maxDb - minDb)).coerceIn(0f, 1f))
            clipRect {
                for (k in 1..3) drawLine(grid, Offset(0f, h * k / 4), Offset(w, h * k / 4), 1f)
                val db = c.spectrum
                if (db != null && db.isNotEmpty()) {
                    val n = db.size
                    line.rewind()
                    fill.rewind()
                    fill.moveTo(binX(0, n, w), h)
                    for (i in 0 until n) {
                        val x = binX(i, n, w)
                        val v = y(db[i])
                        if (i == 0) line.moveTo(x, v) else line.lineTo(x, v)
                        fill.lineTo(x, v)
                    }
                    fill.lineTo(binX(n - 1, n, w), h)
                    fill.close()
                    drawPath(fill, accent.copy(alpha = 0.25f))
                    drawPath(line, accent, style = stroke)
                }
                // The channel: what the demodulator lets through as a band (on one side of the carrier in USB and LSB),
                // its carrier as a line. Never narrower than a few pixels, so it shows on the full 2 MHz too.
                val mid = c.shownMidHz
                val span = c.viewSpanHz
                val x = viewX(c.frequencyHz.toDouble(), mid, span, w)
                val band = channelWidth(c, w)
                drawRect(accent.copy(alpha = 0.25f), Offset(channelLeft(c.mode, x, band), 0f), Size(band, h))
                drawLine(accent, Offset(x, 0f), Offset(x, h), 3f)
                // The notches, dashed.
                for (i in c.notches.indices) {
                    val nx = viewX(c.notches[i].toDouble(), mid, span, w)
                    drawLine(notchColor, Offset(nx, 0f), Offset(nx, h), 3f, pathEffect = dashes)
                }
            }
        }
        // How to start, while there is nothing to see (not in a strip too low for it and the status line).
        if (empty && hint && height >= 90) Text(
            S(R.string.listen_press_play), Modifier.align(Alignment.Center).padding(horizontal = 16.dp),
            style = rf(13, 18), color = cs.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun channelWidth(c: ListenController, width: Float): Float = (width * c.mode.bandwidthHz / c.viewSpanHz).coerceAtLeast(8f)

/** Where the channel's band starts, for a carrier at [x]: above it in USB, below it in LSB, around it otherwise. */
private fun channelLeft(mode: ListenMode, x: Float, band: Float): Float = when (mode) {
    ListenMode.Usb -> x
    ListenMode.Lsb -> x - band
    else -> x - band / 2
}

/** The last seconds under the spectrum, newest at the top, in the same view: each line is put where its frequencies are now. */
@Composable
private fun ListenWaterfallView(c: ListenController, height: Int) {
    val wf = c.waterfall
    val image = remember(wf) { wf.bitmap.asImageBitmap() }
    Box(Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(if (height < 60) 16.dp else 24.dp)).background(Color(ListenWaterfall.COLD))) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = SPECTRUM_INSET)) {
            // Read here so that each new line draws the picture again.
            val lines = if (wf.version >= 0) wf.count else 0
            val mid = c.shownMidHz
            val span = c.viewSpanHz
            val w = size.width
            val h = size.height.toInt()
            clipRect {
                var age = 0
                while (age < lines) {
                    val n = wf.runFrom(age)
                    val half = wf.spanOf(age) / 2.0
                    val left = viewX(wf.midOf(age) - half, mid, span, w).roundToInt()
                    val right = viewX(wf.midOf(age) + half, mid, span, w).roundToInt()
                    val top = age * h / ListenWaterfall.ROWS
                    val bottom = (age + n) * h / ListenWaterfall.ROWS
                    if (right > 0 && left < w && right > left && bottom > top) drawImage(
                        image, IntOffset(0, wf.rowOf(age)), IntSize(ListenWaterfall.WIDTH, n),
                        IntOffset(left, top), IntSize(right - left, bottom - top), filterQuality = FilterQuality.Low,
                    )
                    age += n
                }
                val x = viewX(c.frequencyHz.toDouble(), mid, span, w)
                val band = channelWidth(c, w)
                drawRect(Color.White.copy(alpha = 0.14f), Offset(channelLeft(c.mode, x, band), 0f), Size(band, size.height))
            }
        }
    }
}

/**
 * What matters now, at the foot of the spectrum: an error, the radio's state, or what the station says (its RDS name,
 * the Morse decoded, the digital call). Nothing while an ordinary station plays.
 */
@Composable
private fun ListenStatus(c: ListenController, device: SdrDevice?, modifier: Modifier) {
    val net = AntTheme.net
    val error = c.error
    val call = c.dvCall
    val name = c.rds?.ps?.trim().orEmpty()
    val morse = c.mode == ListenMode.Cw && (c.running || c.cwText.isNotEmpty())
    val (label, tint) = when {
        error != null -> error to net.poor
        c.starting -> S(R.string.starting_the_hackrf) to net.fair
        !c.running && device == null -> S(R.string.no_hackrf_plugged_in) to net.poor
        morse -> c.cwText.takeLast(CW_LINE).ifEmpty { S(R.string.listen_cw_waiting) } to cs.onSurface
        c.mode == ListenMode.Dv && call != null -> dvText(call) to cs.onSurface
        c.running -> (if (c.mode == ListenMode.Wfm) name else "") to cs.onSurface
        else -> S(R.string.ready, device?.name.orEmpty()) to net.good
    }
    if (label.isEmpty()) return
    val decoded = morse && error == null && !c.starting && (c.running || device != null)
    Text(
        label,
        modifier.padding(horizontal = 14.dp, vertical = 6.dp).clip(RoundedCornerShape(8.dp))
            .background(cs.surfaceContainerHigh.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 1.dp),
        style = if (c.running && error == null) rf(13, 17, 700, tnum = true) else rf(11, 14, 600, tnum = true), color = tint,
        fontFamily = if (decoded) FontFamily.Monospace else null,
        // The Morse is cut on the left when too long: its latest letters are the ones to see (issue #42).
        maxLines = if (decoded) 1 else if (error != null) 3 else 2,
        overflow = if (decoded) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
    )
}

/** While recording, wherever the settings are scrolled: a red dot and the time. */
@Composable
private fun RecordMark(c: ListenController, modifier: Modifier) {
    Row(
        modifier.padding(horizontal = 14.dp, vertical = 6.dp).clip(RoundedCornerShape(8.dp))
            .background(cs.surfaceContainerHigh.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(cs.error))
        Text(recTime(c.recorder.seconds), style = rf(13, 17, 700, tnum = true), color = cs.onSurface)
    }
}

/** A digital call as shown, saying so when it is encrypted. */
@Composable
internal fun dvText(call: Pair<String, Boolean>): String =
    if (call.second) call.first + " · " + S(R.string.listen_dv_encrypted) else call.first

/** One line: a step down or up, the frequency (a tap to type it) with the mode and level, and start or stop. */
@Composable
private fun TuningLine(c: ListenController, device: SdrDevice?, onType: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        DialButton(Sym.Remove, S(R.string.spectrum_move_left)) { c.step(-1) }
        Column(
            Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerHigh)
                .clickable(onClickLabel = S(R.string.frequency), role = Role.Button, onClick = onType).padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            Text(fineMhz(c.frequencyHz.toDouble()) + " MHz", style = rf(16, 20, 700, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
            ModeAndLevel(c)
        }
        DialButton(Sym.Add, S(R.string.spectrum_move_right)) { c.step(1) }
        PlayButton(c, device)
    }
}

/** "WFM · Stereo · -28 dB": on its own, as the level changes ten times a second. */
@Composable
private fun ModeAndLevel(c: ListenController) {
    val l = Locale.getDefault()
    val parts = listOfNotNull(
        c.mode.label,
        if (c.mode == ListenMode.Wfm && c.running) S(if (c.stereo) R.string.listen_stereo else R.string.listen_mono) else null,
        if (c.mode == ListenMode.Cw) c.cwWpm?.let { S(R.string.hftext_wpm, "%.0f".format(l, it)) } else null,
        if (c.running) "%.0f dB".format(l, c.levelDb) else null,
    )
    Text(parts.joinToString(" · "), style = rf(11, 14, 500, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun PlayButton(c: ListenController, device: SdrDevice?) {
    val on = c.running || c.starting
    val enabled = on || device != null
    val acc = AntTheme.accent
    val label = S(if (on) R.string.stop else R.string.listen_start)
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(if (enabled) acc.accent else cs.onSurface.copy(alpha = 0.12f))
            .clickable(enabled = enabled, role = Role.Button) { if (on) c.stop() else device?.let(c::start) }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Symbol(if (on) Sym.Stop else Sym.PlayArrow, size = 26.dp, filled = true, tint = if (enabled) acc.onAccent else cs.onSurface.copy(alpha = 0.38f), description = null)
    }
}

/** The frequency typed in a window, so the keyboard cannot hide the field; leaving it changes nothing. */
@Composable
internal fun FrequencyDialog(c: ListenController, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(ListenController.mhz(c.frequencyHz)) }
    val hz = ListenController.parseMhz(text)
    val apply = { if (hz != null) { c.tune(hz); onDismiss() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(S(R.string.frequency)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                HostInputField(text, { text = it }, S(R.string.frequency_mhz), Sym.Antenna, keyboardType = KeyboardType.Decimal) { apply() }
            }
        },
        confirmButton = { TextButton({ apply() }, enabled = hz != null) { Text(S(R.string.spectrum_tune)) } },
        dismissButton = { TextButton(onDismiss) { Text(S(R.string.cancel)) } },
    )
}
