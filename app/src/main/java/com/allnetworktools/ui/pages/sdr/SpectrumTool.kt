package com.allnetworktools.ui.pages.sdr

import com.allnetworktools.ui.pages.PagePane
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.components.SideBySide
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.combinedClickable
import kotlinx.coroutines.launch
import com.allnetworktools.ui.components.fadeUp
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HostInputField
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import java.util.Locale
import com.allnetworktools.R
import com.allnetworktools.util.S

/** The widest width the radio offers that is not wider than [wanted], or its narrowest one. */
internal fun fitSpan(wanted: Int, spans: List<Int>?): Int =
    if (spans.isNullOrEmpty()) wanted else spans.filter { it <= wanted }.maxOrNull() ?: spans.min()

internal fun mhzLabel(hz: Double) = "%.3f".format(Locale.getDefault(), hz / 1e6)

/** The side inset of the spectrum and of the waterfall: both must share it, or their edges drift apart. */
internal val SPECTRUM_INSET = 8.dp

/**
 * Where bin [i] of [n] sits across [width]: at the middle of its slice, as each waterfall column is drawn over its
 * own slice. Spreading the points from edge to edge instead put the outer ones half a column off.
 */
internal fun binX(i: Int, n: Int, width: Float): Float = width * (i + 0.5f) / n

/** A frequency in MHz to the 100 Hz, as the centre button and the marker show it. */
internal fun fineMhz(hz: Double) = "%.4f".format(Locale.getDefault(), hz / 1e6)

/** The level under the marker: the highest of the points around it, so a narrow signal is not missed. */
internal fun markerLevel(db: FloatArray, at: Float): Float {
    val i = (at * db.size).toInt().coerceIn(0, db.size - 1)
    return (maxOf(0, i - 1)..minOf(db.size - 1, i + 1)).maxOf { db[it] }
}

/** A width in MHz without useless decimals: "10", "2.5", "0.125". */
internal fun widthLabel(hz: Double): String {
    val mhz = hz / 1e6
    return java.math.BigDecimal(mhz).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().let {
        if (Locale.getDefault().let { l -> java.text.DecimalFormatSymbols.getInstance(l).decimalSeparator } == ',') it.replace('.', ',') else it
    }
}

/** Two fingers zoom in or out one step each time the pinch doubles or halves; one finger is left alone. */
internal fun Modifier.pinchZoom(zoom: Int, onZoom: (Int) -> Unit): Modifier = pointerInput(zoom) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var pinch = 1f
        do {
            val event = awaitPointerEvent()
            if (event.changes.count { it.pressed } >= 2) {
                pinch *= event.calculateZoom()
                if (pinch > 1.6f) { onZoom(zoom * 2); pinch = 1f }
                if (pinch < 0.62f) { onZoom(zoom / 2); pinch = 1f }
                event.changes.forEach { it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}

@Composable
fun SpectrumTool(vm: MainViewModel) {
    val c = vm.tools.spectrum
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val range = device?.let { com.allnetworktools.data.sdr.SdrSettings.tunable(it.kind, it.usb?.productName) }
    val bandPresets = SpectrumPreset.entries.filter { range == null || (it.centerMhz * 1e6).toLong() in range }
    // The width follows the radio plugged in: an RTL-SDR shows at most 2 MHz (issue #38), so a 3 MHz
    // picked before falls back to 2.
    androidx.compose.runtime.LaunchedEffect(device) { device?.let { if (!c.running && !c.starting) c.spanMhz = fitSpan(c.spanMhz, it.spectrumSpans) } }
    val db = c.spectrum
    val center = if (c.running) c.tunedHz.toDouble() else (c.parsedCenterHz() ?: 0L).toDouble()
    val span = c.spanMhz * 1e6 / c.zoom
    // The strongest line, not the radio's own DC spike on the centre.
    val peakIdx = db?.let { com.allnetworktools.data.sdr.SpectrumPeak.index(it, c.dcPoint) }
    val peakHz = peakIdx?.let { center - span / 2 + (it + 0.5) * span / db.size }
    // The marker, as a place along the spectrum shown (null when off it).
    val marker = c.markerHz
    val markerAt = marker?.let { ((it - (center - span / 2)) / span).toFloat() }?.takeIf { it in 0f..1f }
    // A tap or a drag places the marker; held against an edge, it takes the spectrum along (a quarter of the width at a
    // time), as the Listen tool's dial does.
    var lastEdgeMs by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    val put: (Float) -> Unit = { f -> c.markerHz = (center - span / 2 + f * span).toLong() }
    // A tap puts the marker on the middle of the signal under the finger (as OnAir's auto setup), so Listen and the
    // decoders get the carrier, not its edge; off any signal, where it was tapped.
    val tapPut: (Float) -> Unit = { f ->
        val m = db?.let { com.allnetworktools.data.sdr.SignalId.measure(it, f, center, span) }
        c.markerHz = if (m != null && m.present && !m.truncated) m.hz else (center - span / 2 + f * span).toLong()
    }
    // Only a drag scrolls: a tap near an edge just puts the marker there.
    val drag: (Float) -> Unit = { f ->
        put(f)
        val now = System.currentTimeMillis()
        if ((f < EDGE || f > 1 - EDGE) && now - lastEdgeMs > EDGE_MS) {
            lastEdgeMs = now
            c.retune((center + (if (f < EDGE) -span else span) / 4).toLong())
        }
    }
    // A picture of what is on screen, to share (OnAir-style snapshot): only while there is a spectrum to show.
    val shareActions = com.allnetworktools.ui.LocalActions.current
    val shareContext = androidx.compose.ui.platform.LocalContext.current
    val shareScope = androidx.compose.runtime.rememberCoroutineScope()
    if (db != null) com.allnetworktools.ui.pages.TopBarAction(Sym.PhotoCamera) {
        val snapDb = db
        val snapHold = c.hold
        val markerDb = markerAt?.let { markerLevel(snapDb, it) }
        val caption = SpectrumSnapshot.caption(center, span, marker, markerDb, System.currentTimeMillis(), com.allnetworktools.BuildConfig.VERSION_NAME)
        val wf = c.waterfall.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        shareScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val png = SpectrumSnapshot.render(snapDb, snapHold, wf, center, span, marker, caption)
            val dir = java.io.File(shareContext.cacheDir, "share").apply { mkdirs() }
            val f = java.io.File(dir, "spectrum-${com.allnetworktools.util.Export.stamp(System.currentTimeMillis())}.png")
            f.outputStream().use { png.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                shareActions.copy(S(R.string.spectrum_snapshot), caption)
                shareActions.shareFile(S(R.string.spectrum_snapshot), f, "image/png")
            }
        }
    }
    var analysis by remember { androidx.compose.runtime.mutableStateOf(false) }
    var sound by remember { androidx.compose.runtime.mutableStateOf(false) }
    if (sound) SoundDialog(vm, c, center.toLong()) { sound = false }
    // The demodulated channel, as a part of the view, and what it is ("USB 2,4")
    val band = if (c.demodOn) c.markerHz?.let { m -> demodBand(c.demodMode, m, center, span) } else null
    val bandLabel = if (band != null) c.demodLabel() else null
    var editCenter by remember { androidx.compose.runtime.mutableStateOf(false) }
    val pickBand: (SpectrumPreset) -> Unit = { p ->
        // A band with another width opens the radio again at that rate, running or not (issue 32).
        val span = fitSpan(p.spanMhz, device?.spectrumSpans)
        if (span != c.spanMhz) c.restartWith(device) { c.spanMhz = span; c.centerMhz = "%.3f".format(java.util.Locale.US, p.centerMhz) }
        else c.retune((p.centerMhz * 1e6).toLong())
    }
    // The spectrum, the waterfall, the line that moves them and the marker's own line.
    val graphs: @Composable (Modifier, Int, Int) -> Unit = { modifier, spectrumDp, waterfallDp ->
        // No header line (issue #22): the peak sits at the foot of the spectrum, the centre in the button under it.
        Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.fadeUp().pinchZoom(c.zoom, c::chooseZoom), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    SpectrumView(db, c.hold, peakIdx, markerAt, height = spectrumDp, onDrag = drag, onTap = tapPut, scaleDb = c.scaleDb, band = band, bandLabel = bandLabel)
                    SoundMutedRow(c.sound, Modifier.align(Alignment.TopCenter).padding(6.dp))
                    val (label, tint) = when {
                        c.error != null -> c.error!! to AntTheme.net.poor
                        c.starting -> S(R.string.starting_the_hackrf) to AntTheme.net.fair
                        // Listening in CW: the Morse decoded takes the place of the peak (issue #42).
                        c.running && c.demodOn && c.demodMode == com.allnetworktools.data.sdr.ListenMode.Cw ->
                            c.cwText.takeLast(CW_LINE).ifEmpty { S(R.string.listen_cw_waiting) } to cs.onSurface
                        c.running && peakHz != null ->
                            S(R.string.peak_mhz_dbfs, mhzLabel(peakHz)).format(Locale.getDefault(), db[peakIdx]) to cs.onSurfaceVariant
                        device == null -> S(R.string.no_hackrf_plugged_in) to AntTheme.net.poor
                        else -> S(R.string.ready, device!!.name) to AntTheme.net.good
                    }
                    Text(
                        label,
                        Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 8.dp, start = 18.dp)
                            .clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerHigh.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 1.dp),
                        style = rf(11, 14, 600, tnum = true), color = tint, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                WaterfallView(c, markerAt, waterfallDp, onDrag = drag, onTap = tapPut, band = band)
            }
            // Move (by half a width, or a twentieth in fine mode: a long press on either arrow switches), zoom out and in,
            // and the centre: a tap on it to type another frequency.
            val move = if (c.fineMove) span / 20 else span / 2
            val actions = com.allnetworktools.ui.LocalActions.current
            val haptics = AntTheme.haptics
            val switchMove = {
                c.fineMove = !c.fineMove
                haptics.confirm()
                val step = moveLabel(if (c.fineMove) span / 20 else span / 2)
                actions.toast(S(if (c.fineMove) R.string.spectrum_move_fine else R.string.spectrum_move_coarse, step))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MoveButton(left = true, fine = c.fineMove, onLongClick = switchMove) { c.retune((center - move).toLong()) }
                RoundButton(Sym.Remove, enabled = c.zoom > SpectrumController.Zooms.first()) {
                    SpectrumController.Zooms.lastOrNull { it < c.zoom }?.let(c::chooseZoom)
                }
                Column(
                    Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerHigh).clickable { editCenter = true },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Text(fineMhz(center), style = rf(16, 20, 700, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("± ${widthLabel(span / 2)} MHz", style = rf(11, 14, 500, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                RoundButton(Sym.Add, enabled = c.zoom < SpectrumController.Zooms.last()) {
                    SpectrumController.Zooms.firstOrNull { it > c.zoom }?.let(c::chooseZoom)
                }
                MoveButton(left = false, fine = c.fineMove, onLongClick = switchMove) { c.retune((center + move).toLong()) }
            }
            if (marker != null) MarkerBar(vm, c, db, markerAt, marker, center, span, onSound = { sound = true }) { analysis = true }
            else if (db != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(S(R.string.spectrum_marker_hint), Modifier.weight(1f).padding(horizontal = 8.dp), style = rf(12, 16), color = cs.onSurfaceVariant)
                // Sound without a marker: the middle of the view
                RoundButton(Sym.Headphones) { sound = true }
            }
        }
    }
    val settings: @Composable ColumnScope.() -> Unit = {
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_the_analysis), Sym.PlayArrow, enabled = device != null && c.parsedCenterHz() != null) { device?.let(c::start) }
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S(R.string.bands), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    bandPresets.forEach { p ->
                        AntFilterChip(p.label, false, { pickBand(p) })
                    }
                }
                Text(S(R.string.sp_width), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    (device?.spectrumSpans ?: listOf(2, 5, 10, 20)).forEach { s -> AntFilterChip("$s MHz", c.spanMhz == s, { if (c.spanMhz != s && !c.starting) { c.restartWith(device) { c.spanMhz = s } } }) }
                }
                GainSettings(c.gain) { c.applyGains() }
                Text(S(R.string.display_2), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AntFilterChip(S(R.string.peak_hold), c.peakHold, { c.peakHold = !c.peakHold })
                    AntFilterChip(S(R.string.deep_average), c.deepAverage, { c.toggleDeepAverage() })
                }
                if (c.deepAverage) Text(S(R.string.deep_average_note), style = rf(12, 16), color = cs.onSurfaceVariant)
                ScaleSettings(c)
                // While the sound is on, its volume and squelch here too
                if (c.demodOn) {
                    Text(S(R.string.sp_sound_title) + " · " + c.demodLabel() + " kHz", style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    androidx.compose.material3.Slider(c.volume, { c.setVolumeLevel(it) }, valueRange = 0f..1f)
                    Text(
                        if (c.squelch <= ListenController.SQUELCH_MIN) S(R.string.listen_squelch_off) else S(R.string.listen_squelch, "%.0f".format(Locale.getDefault(), c.squelch)),
                        style = rf(13, 18), color = cs.onSurfaceVariant,
                    )
                    androidx.compose.material3.Slider(c.squelch, { c.setSquelchLevel(it) }, valueRange = ListenController.SQUELCH_MIN..-5f)
                }
            }
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(
                    S(R.string.receive_only_the_level_is_in) +
                        S(R.string.the_line_in_the_middle_is) + (if (c.aside) " " + S(R.string.sp_sound_aside) else ""),
                    style = rf(13, 18), color = cs.onSurfaceVariant,
                )
            }
        }
    }
    if (wideScreen) SideBySide(
        left = { PagePane(settings) },
        right = {
            BoxWithConstraints(Modifier.padding(end = 16.dp, top = 4.dp, bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
                // What the lines under the graphs leave: the frequency (48), the marker (84 at most) and the gaps.
                val room = (maxHeight.value - 48 - 84 - 3 * 8).coerceAtLeast(96f).toInt()
                // On a very low window the column scrolls, so the marker's buttons can always be reached.
                graphs(Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState()), room * 45 / 100, room * 55 / 100)
            }
        },
    ) else Column(Modifier.fillMaxSize()) {
        // The spectrum stays at the top (issue #16); only the settings under it scroll.
        graphs(Modifier.padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 8.dp), 160, 110)
        Box(Modifier.weight(1f)) { PageColumn(settings) }
    }
    if (editCenter) {
        // In a window, so the keyboard cannot hide the field (issue #22).
        val apply = { c.parsedCenterHz()?.let(c::retune); editCenter = false }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editCenter = false },
            title = { Text(S(R.string.centre_frequency_mhz)) },
            text = {
                Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HostInputField(c.centerMhz, { c.centerMhz = it }, S(R.string.centre_frequency_mhz), Sym.Antenna, keyboardType = KeyboardType.Decimal) { apply() }
                    Text(S(R.string.bands), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        bandPresets.forEach { p -> AntFilterChip(p.label, false, { pickBand(p); editCenter = false }) }
                    }
                }
            },
            confirmButton = { androidx.compose.material3.TextButton({ apply() }, enabled = c.parsedCenterHz() != null) { Text(S(R.string.spectrum_tune)) } },
            dismissButton = { androidx.compose.material3.TextButton({ editCenter = false }) { Text(S(R.string.cancel)) } },
        )
    }
    if (analysis && marker != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { analysis = false },
            title = { Text(S(R.string.spectrum_marker, mhzLabel(marker.toDouble()))) },
            text = {
                Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    SignalGuess(vm, c, db, markerAt, marker, center, span) { analysis = false }
                }
            },
            confirmButton = { androidx.compose.material3.TextButton({ analysis = false }) { Text(S(R.string.close)) } },
        )
    }
}

/** Held this close to an edge (a fraction of the width), the marker moves the spectrum. */
private const val EDGE = 0.04f
private const val EDGE_MS = 700L

/**
 * A move button: a double arrow for coarse moves (half the view), a single one for fine moves (a twentieth); a long
 * press switches between the two (the icon font holds only the single chevron, so the double one is two of them).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MoveButton(left: Boolean, fine: Boolean, onLongClick: () -> Unit, onClick: () -> Unit) {
    val icon = if (left) Sym.ChevronLeft else Sym.ChevronRight
    val label = S(if (left) R.string.spectrum_move_left else R.string.spectrum_move_right)
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(cs.surfaceContainerHigh)
            .combinedClickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = label, onLongClickLabel = S(R.string.spectrum_move_switch), onLongClick = onLongClick, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.animation.AnimatedContent(fine, label = "move") { f ->
            if (f) Symbol(icon, size = 22.dp, tint = cs.onSurface)
            else Row(horizontalArrangement = Arrangement.spacedBy((-14).dp)) {
                Symbol(icon, size = 22.dp, tint = cs.onSurface)
                Symbol(icon, size = 22.dp, tint = cs.onSurface)
            }
        }
    }
}

/** A step as people read it: 250 Hz, 2.5 kHz, 50 kHz, 1 MHz, 2.5 MHz. */
internal fun moveLabel(hz: Double): String = when {
    hz >= 1e6 -> "${java.math.BigDecimal(hz / 1e6).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()} MHz"
    hz >= 1e3 -> "${java.math.BigDecimal(hz / 1e3).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()} kHz"
    else -> "${Math.round(hz)} Hz"
}

@Composable
private fun RoundButton(icon: String, tint: Color = cs.onSurface, background: Color = cs.surfaceContainerHigh, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(background).clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Symbol(icon, size = 22.dp, tint = if (enabled) tint else tint.copy(alpha = 0.38f))
    }
}

/**
 * The marker on one line that does not change height: where it is and its level, a step either way, the analysis (its
 * button lit when the signal looks like something known, the details in a window), Listen, and away.
 */
@Composable
private fun MarkerBar(vm: MainViewModel, c: SpectrumController, db: FloatArray?, markerAt: Float?, marker: Long, center: Double, span: Double, onSound: () -> Unit, onAnalysis: () -> Unit) {
    val level = if (db != null && markerAt != null) markerLevel(db, markerAt) else null
    val id = com.allnetworktools.data.sdr.SignalId
    val known = remember(db, markerAt, marker, center, span) {
        db != null && markerAt != null && id.identify(id.measure(db, markerAt, center, span)).isNotEmpty()
    }
    val acc = AntTheme.accent
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerLow).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.Bottom) {
            // In fine steps, which can be a few hundred hertz, one more decimal (10 Hz).
            val shown = if (c.fineMarker) "%.5f".format(Locale.getDefault(), marker / 1e6) else fineMhz(marker.toDouble())
            Text("$shown MHz", Modifier.weight(1f), style = rf(16, 20, 700, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(level?.let { "%.0f dBFS".format(Locale.getDefault(), it) } ?: "—", style = rf(13, 18, 500, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // A long press on either arrow switches between coarse steps and fine ones, a tenth as long (issue #29).
            val actions = com.allnetworktools.ui.LocalActions.current
            val haptics = AntTheme.haptics
            val switchStep = {
                c.fineMarker = !c.fineMarker
                haptics.confirm()
                val step = moveLabel((if (c.fineMarker) c.fineMarkerStepHz() else c.markerStepHz()).toDouble())
                actions.toast(S(if (c.fineMarker) R.string.spectrum_marker_fine else R.string.spectrum_marker_coarse, step))
            }
            MarkerStepButton(left = true, fine = c.fineMarker, onLongClick = switchStep) { c.nudgeMarker(-1, center.toLong()) }
            MarkerStepButton(left = false, fine = c.fineMarker, onLongClick = switchStep) { c.nudgeMarker(1, center.toLong()) }
            // The marker becomes the centre.
            FlatButton(Sym.GpsFixed) { c.retune(marker) }
            FlatButton(Sym.Search, lit = known, onClick = onAnalysis)
            // The sound window (issue 31): demodulate here, or go on to the Listen tool.
            FlatButton(Sym.Headphones, lit = c.demodOn, onClick = onSound)
            FlatButton(Sym.Close) { c.markerHz = null; c.setDemod(false, center.toLong()) }
        }
    }
}

/**
 * A marker arrow: a double chevron for coarse steps, a single one for fine steps (a tenth); a long press switches,
 * as on the move buttons.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun androidx.compose.foundation.layout.RowScope.MarkerStepButton(left: Boolean, fine: Boolean, onLongClick: () -> Unit, onClick: () -> Unit) {
    val icon = if (left) Sym.ChevronLeft else Sym.ChevronRight
    val label = S(if (left) R.string.spectrum_marker_left else R.string.spectrum_marker_right)
    Box(
        Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(18.dp)).background(cs.surfaceContainerHigh)
            .combinedClickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = label, onLongClickLabel = S(R.string.spectrum_marker_switch), onLongClick = onLongClick, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.animation.AnimatedContent(fine, label = "markerStep") { f ->
            if (f) Symbol(icon, size = 20.dp, tint = cs.onSurface)
            else Row(horizontalArrangement = Arrangement.spacedBy((-13).dp)) {
                Symbol(icon, size = 20.dp, tint = cs.onSurface)
                Symbol(icon, size = 20.dp, tint = cs.onSurface)
            }
        }
    }
}

/** A low, wide button of the marker bar's second floor. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.FlatButton(icon: String, lit: Boolean = false, onClick: () -> Unit) {
    val acc = AntTheme.accent
    Box(
        Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(18.dp)).background(if (lit) acc.accent else cs.surfaceContainerHigh).clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Symbol(icon, size = 20.dp, tint = if (lit) acc.onAccent else cs.onSurface) }
}

@Composable
internal fun SpectrumView(
    db: FloatArray?, hold: FloatArray?, peakIdx: Int?, markerAt: Float? = null, height: Int = 180, onDrag: ((Float) -> Unit)? = null,
    onTap: ((Float) -> Unit)? = null, scaleDb: Pair<Float, Float> = -110f to -10f, band: ClosedFloatingPointRange<Float>? = null, bandLabel: String? = null,
) {
    val line = AntTheme.accent.accent
    val grid = cs.outlineVariant
    val holdColor = AntTheme.net.fair
    val markerColor = cs.tertiary
    Box(Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerHigh)) {
        // The handler is read again at every gesture: it holds the centre and the width shown now, not those of the first frame.
        val tap = Modifier.markerGestures(onTap, onDrag)
        Canvas(Modifier.fillMaxSize().padding(horizontal = SPECTRUM_INSET, vertical = 12.dp).then(tap)) {
            val (minDb, maxDb) = scaleDb
            fun y(v: Float) = size.height * (1 - ((v - minDb) / (maxDb - minDb)).coerceIn(0f, 1f))
            // a grid line every 10, 20 or 25 dB, about five across the scale
            val stepDb = listOf(10, 20, 25).firstOrNull { (maxDb - minDb) / it <= 6 } ?: 50
            var g = kotlin.math.ceil(minDb / stepDb).toInt() * stepDb
            while (g < maxDb) { if (g > minDb) drawLine(grid, Offset(0f, y(g.toFloat())), Offset(size.width, y(g.toFloat())), 1f); g += stepDb }
            drawLine(grid, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1f)
            fun path(a: FloatArray) = Path().apply {
                a.forEachIndexed { i, v ->
                    val x = binX(i, a.size, size.width)
                    if (i == 0) moveTo(x, y(v)) else lineTo(x, y(v))
                }
            }
            // the channel being listened to, shaded
            band?.let { b -> drawRect(markerColor.copy(alpha = 0.18f), Offset(size.width * b.start, 0f), androidx.compose.ui.geometry.Size(size.width * (b.endInclusive - b.start).coerceAtLeast(0.004f), size.height)) }
            hold?.let { drawPath(path(it), holdColor.copy(alpha = 0.7f), style = Stroke(1.5f)) }
            if (db != null) {
                drawPath(path(db), line, style = Stroke(2f))
                peakIdx?.let { drawCircle(line, 5f, Offset(binX(it, db.size, size.width), y(db[it]))) }
            }
            markerAt?.let { m ->
                val x = size.width * m
                drawLine(markerColor, Offset(x, 0f), Offset(x, size.height), 3f)
                if (db != null) drawCircle(markerColor, 7f, Offset(x, y(markerLevel(db, m))))
            }
        }
        if (db == null) Text(S(R.string.the_spectrum_shows_here_during_the), Modifier.align(Alignment.Center), style = rf(13, 18), color = cs.onSurfaceVariant)
        bandLabel?.let {
            Text(
                it, Modifier.align(Alignment.TopStart).padding(start = 18.dp, top = 8.dp).clip(RoundedCornerShape(8.dp))
                    .background(cs.surfaceContainerHigh.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 1.dp),
                style = rf(11, 14, 700, tnum = true), color = markerColor,
            )
        }
    }
}

/**
 * A tap puts the marker, one finger sliding sideways drags it; a vertical slide is left to the page and two fingers to
 * the pinch. The handlers are read again at every gesture: they hold the centre and the width shown now.
 */
@Composable
internal fun Modifier.markerGestures(onTap: ((Float) -> Unit)?, onDrag: ((Float) -> Unit)?): Modifier {
    if (onTap == null) return this
    val current by androidx.compose.runtime.rememberUpdatedState(onTap)
    val dragging by androidx.compose.runtime.rememberUpdatedState(onDrag ?: onTap)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            fun at(x: Float) = (x / size.width).coerceIn(0f, 1f)
            var moved = false
            var scrolling = false
            while (true) {
                val event = awaitPointerEvent()
                // Two fingers are a pinch (the zoom), not a marker.
                if (event.changes.count { it.pressed } > 1) { scrolling = true; break }
                val ch = event.changes.firstOrNull() ?: break
                if (!ch.pressed) break
                val dx = ch.position.x - down.position.x
                val dy = ch.position.y - down.position.y
                if (!moved && kotlin.math.abs(dy) > viewConfiguration.touchSlop && kotlin.math.abs(dy) > kotlin.math.abs(dx)) { scrolling = true; break }
                if (kotlin.math.abs(dx) > viewConfiguration.touchSlop) moved = true
                // One finger sliding along moves the marker, as the dial of the Listen tool.
                if (moved) { dragging(at(ch.position.x)); ch.consume() }
            }
            if (!moved && !scrolling) current(at(down.position.x))
        }
    }
}

@Composable
private fun WaterfallView(c: SpectrumController, markerAt: Float?, height: Int, onDrag: (Float) -> Unit, onTap: (Float) -> Unit, band: ClosedFloatingPointRange<Float>? = null) {
    val frames = c.frames // recompose on each new row
    val image = remember { c.waterfall.asImageBitmap() }
    val markerColor = cs.tertiary
    Box(Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(24.dp)).background(Color(0xFF0B1026))) {
        // The marker can be placed on the waterfall too: a signal that comes and goes shows there better.
        // The same side inset as the spectrum above, so a signal sits at the same place in both.
        Canvas(Modifier.fillMaxSize().padding(horizontal = SPECTRUM_INSET).markerGestures(onTap, onDrag)) {
            if (frames >= 0) {
                drawImage(
                    image, IntOffset.Zero, IntSize(SpectrumController.WIDTH, SpectrumController.HEIGHT),
                    dstSize = IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Low,
                )
            }
            band?.let { b -> drawRect(Color.White.copy(alpha = 0.14f), Offset(size.width * b.start, 0f), androidx.compose.ui.geometry.Size(size.width * (b.endInclusive - b.start).coerceAtLeast(0.004f), size.height)) }
            markerAt?.let { m -> drawLine(markerColor, Offset(size.width * m, 0f), Offset(size.width * m, size.height), 2f) }
        }
        Text(S(R.string.waterfall_newest_at_the_top), Modifier.align(Alignment.BottomStart).padding(10.dp), style = rf(11, 14), color = Color.White.copy(alpha = 0.7f))
    }
}

/** Names and descriptions of [SignalId.Kinds], by key. */
internal val SignalTexts: Map<String, Pair<Int, Int>> = mapOf(
    "fm" to (R.string.sig_name_fm to R.string.sig_fm),
    "dab" to (R.string.sig_name_dab to R.string.sig_dab),
    "dvbt" to (R.string.sig_name_dvbt to R.string.sig_dvbt),
    "sw" to (R.string.sig_name_sw to R.string.sig_sw),
    "air" to (R.string.sig_name_air to R.string.sig_air),
    "acars" to (R.string.sig_name_acars to R.string.sig_acars),
    "vdl2" to (R.string.sig_name_vdl2 to R.string.sig_vdl2),
    "adsb" to (R.string.sig_name_adsb to R.string.sig_adsb),
    "modes_up" to (R.string.sig_name_modes_up to R.string.sig_modes_up),
    "milair" to (R.string.sig_name_milair to R.string.sig_milair),
    "flarm" to (R.string.sig_name_flarm to R.string.sig_flarm),
    "marine" to (R.string.sig_name_marine to R.string.sig_marine),
    "dsc" to (R.string.sig_name_dsc to R.string.sig_dsc),
    "ais" to (R.string.sig_name_ais to R.string.sig_ais),
    "sarsat" to (R.string.sig_name_sarsat to R.string.sig_sarsat),
    "meteor" to (R.string.sig_name_meteor to R.string.sig_meteor),
    "wxsat" to (R.string.sig_name_wxsat to R.string.sig_wxsat),
    "sonde" to (R.string.sig_name_sonde to R.string.sig_sonde),
    "gnss" to (R.string.sig_name_gnss to R.string.sig_gnss),
    "iridium" to (R.string.sig_name_iridium to R.string.sig_iridium),
    "inmarsat" to (R.string.sig_name_inmarsat to R.string.sig_inmarsat),
    "amsat" to (R.string.sig_name_amsat to R.string.sig_amsat),
    "ham_hf" to (R.string.sig_name_ham_hf to R.string.sig_ham_hf),
    "ft8" to (R.string.sig_name_ft8 to R.string.sig_ft8),
    "cb" to (R.string.sig_name_cb to R.string.sig_cb),
    "ham2m" to (R.string.sig_name_ham2m to R.string.sig_ham2m),
    "aprs" to (R.string.sig_name_aprs to R.string.sig_aprs),
    "ham70" to (R.string.sig_name_ham70 to R.string.sig_ham70),
    "lora_aprs" to (R.string.sig_name_lora_aprs to R.string.sig_lora_aprs),
    "ham23" to (R.string.sig_name_ham23 to R.string.sig_ham23),
    "pmr446" to (R.string.sig_name_pmr446 to R.string.sig_pmr446),
    "ism433" to (R.string.sig_name_ism433 to R.string.sig_ism433),
    "tpms" to (R.string.sig_name_tpms to R.string.sig_tpms),
    "srd868" to (R.string.sig_name_srd868 to R.string.sig_srd868),
    "audio863" to (R.string.sig_name_audio863 to R.string.sig_audio863),
    "lorawan" to (R.string.sig_name_lorawan to R.string.sig_lorawan),
    "sigfox" to (R.string.sig_name_sigfox to R.string.sig_sigfox),
    "meshtastic" to (R.string.sig_name_meshtastic to R.string.sig_meshtastic),
    "meshcore" to (R.string.sig_name_meshcore to R.string.sig_meshcore),
    "zwave" to (R.string.sig_name_zwave to R.string.sig_zwave),
    "wmbus" to (R.string.sig_name_wmbus to R.string.sig_wmbus),
    "pocsag" to (R.string.sig_name_pocsag to R.string.sig_pocsag),
    "ism915" to (R.string.sig_name_ism915 to R.string.sig_ism915),
    "dect" to (R.string.sig_name_dect to R.string.sig_dect),
    "wifi24" to (R.string.sig_name_wifi24 to R.string.sig_wifi24),
    "ble" to (R.string.sig_name_ble to R.string.sig_ble),
    "zigbee" to (R.string.sig_name_zigbee to R.string.sig_zigbee),
    "ant" to (R.string.sig_name_ant to R.string.sig_ant),
    "wifi5" to (R.string.sig_name_wifi5 to R.string.sig_wifi5),
    "fpv" to (R.string.sig_name_fpv to R.string.sig_fpv),
    "gsmr" to (R.string.sig_name_gsmr to R.string.sig_gsmr),
    "dl900" to (R.string.sig_name_dl900 to R.string.sig_dl900),
    "dl800" to (R.string.sig_name_dl800 to R.string.sig_dl800),
    "dl700" to (R.string.sig_name_dl700 to R.string.sig_dl700),
    "dl1800" to (R.string.sig_name_dl1800 to R.string.sig_dl1800),
    "dl2100" to (R.string.sig_name_dl2100 to R.string.sig_dl2100),
    "dl2600" to (R.string.sig_name_dl2600 to R.string.sig_dl2600),
    "nr3500" to (R.string.sig_name_nr3500 to R.string.sig_nr3500),
    "ul" to (R.string.sig_name_ul to R.string.sig_ul),
    "tetra" to (R.string.sig_name_tetra to R.string.sig_tetra),
    "pmse" to (R.string.sig_name_pmse to R.string.sig_pmse)
)

/** What the signals of a family are, for the kinds without a text of their own in [SignalTexts]. */
internal fun familyText(f: com.allnetworktools.data.sdr.SignalId.Family): Int = when (f) {
    com.allnetworktools.data.sdr.SignalId.Family.Pro -> R.string.sigf_pro
    com.allnetworktools.data.sdr.SignalId.Family.Analog -> R.string.sigf_analog
    com.allnetworktools.data.sdr.SignalId.Family.HamVoice -> R.string.sigf_hamvoice
    com.allnetworktools.data.sdr.SignalId.Family.HamData -> R.string.sigf_hamdata
    com.allnetworktools.data.sdr.SignalId.Family.Broadcast -> R.string.sigf_broadcast
    com.allnetworktools.data.sdr.SignalId.Family.AirNav -> R.string.sigf_airnav
    com.allnetworktools.data.sdr.SignalId.Family.Radar -> R.string.sigf_radar
    com.allnetworktools.data.sdr.SignalId.Family.Gnss -> R.string.sigf_gnss
    com.allnetworktools.data.sdr.SignalId.Family.Satellite -> R.string.sigf_satellite
    com.allnetworktools.data.sdr.SignalId.Family.Time -> R.string.sigf_time
    com.allnetworktools.data.sdr.SignalId.Family.Hf -> R.string.sigf_hf
    com.allnetworktools.data.sdr.SignalId.Family.Srd -> R.string.sigf_srd
    com.allnetworktools.data.sdr.SignalId.Family.Home -> R.string.sigf_home
    com.allnetworktools.data.sdr.SignalId.Family.Rc -> R.string.sigf_rc
    com.allnetworktools.data.sdr.SignalId.Family.Cell -> R.string.sigf_cell
    com.allnetworktools.data.sdr.SignalId.Family.Wlan -> R.string.sigf_wlan
    com.allnetworktools.data.sdr.SignalId.Family.Sea -> R.string.sigf_sea
    com.allnetworktools.data.sdr.SignalId.Family.Rfid -> R.string.sigf_rfid
    com.allnetworktools.data.sdr.SignalId.Family.Pager -> R.string.sigf_pager
    com.allnetworktools.data.sdr.SignalId.Family.Noise -> R.string.sigf_noise
}

/** What the samples showed: the modulation, and how it is sent. */
@Composable
private fun SignalTraitsText(c: SpectrumController, found: SignalProbe.Found?) {
    val t = found?.traits
    val line = when {
        t?.present == true -> null
        !c.running -> R.string.sig_start_to_examine
        t == null -> R.string.sig_listening
        else -> R.string.sig_silent
    }
    if (line != null) { Text(S(line), style = rf(12, 16), color = cs.onSurfaceVariant); return }
    val label = t!!.label()
    if (label.isNotEmpty()) Text(S(R.string.sig_modulation, label), style = rf(13, 18, 600))
    fun ms(v: Double) = (if (v < 10) "%.1f" else "%.0f").format(Locale.getDefault(), v)
    val length = t.burstMs
    val every = t.everyMs
    Text(
        when {
            length == null -> S(R.string.sig_continuous)
            every == null -> S(R.string.sig_bursts, ms(length))
            else -> S(R.string.sig_bursts_every, ms(length), ms(every))
        },
        style = rf(12, 16), color = cs.onSurfaceVariant,
    )
}

/** What the signal under the marker probably is, with a way to the tool that decodes it. */
@Composable
internal fun SignalGuess(vm: MainViewModel, c: SpectrumController, db: FloatArray?, markerAt: Float?, marker: Long, center: Double, span: Double, onOpen: () -> Unit = {}) {
    val id = com.allnetworktools.data.sdr.SignalId
    val live = remember(db, markerAt, marker, center, span) {
        if (db != null && markerAt != null) id.measure(db, markerAt, center, span)
        else com.allnetworktools.data.sdr.SignalId.Measure(marker, 0f, null, span / 1024, false)
    }
    // The window open and the radio running: what is sent at the marker is listened to, from scratch when it moves.
    val now by androidx.compose.runtime.rememberUpdatedState(live)
    androidx.compose.runtime.LaunchedEffect(marker, span, c.running) { c.probeSignal(marker) { now } }
    val found = c.probe.found?.takeIf { c.probe.marker == marker }
    // Heard, the signal is described as it was then: the live spectrum no longer makes the names jump.
    val m = if (found?.traits?.present == true) found.seen else live
    val guesses = remember(m, found) { if (found?.traits?.present == true) found.guesses else id.identify(m) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            when {
                !m.present -> S(R.string.sig_no_signal)
                m.bwHz != null && m.truncated -> S(R.string.sig_width_min, id.widthLabel(m.bwHz))
                m.bwHz != null -> S(R.string.sig_width, id.widthLabel(m.bwHz))
                else -> S(R.string.sig_too_narrow, id.widthLabel(m.resolutionHz * 3))
            },
            style = rf(12, 16), color = cs.onSurfaceVariant,
        )
        SignalTraitsText(c, found)
        // The tool opens on the signal: its centre as measured, else the marker (issue #21).
        val hz = if (m.present) m.hz else marker
        val open: (com.allnetworktools.model.Tool) -> Unit = { tool ->
            onOpen()
            if (c.running || c.starting) c.stop()
            if (tool == com.allnetworktools.model.Tool.Listen) {
                // Listen in the sound's mode (picked by hand, else the band's), as the sound window's own button does.
                val mode = c.demodMode
                c.setDemod(false, center.toLong())
                vm.tools.listen.chooseMode(mode)
                vm.tools.listen.tune(hz)
            } else SdrHandoff.offer(tool, hz)
            vm.navigate { it.copy(page = com.allnetworktools.Page.ToolPage(tool)) }
        }
        if (guesses.isEmpty()) Text(S(R.string.sig_unknown), style = rf(13, 18))
        else {
            val proof = guesses.first().proof
            if (proof == null) Text(S(R.string.sig_title), style = rf(13, 18, 600), color = AntTheme.accent.accent)
            else Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Symbol(Sym.CheckCircle, size = 18.dp, tint = AntTheme.accent.accent)
                Text(S(R.string.sig_confirmed), style = rf(13, 18, 600), color = AntTheme.accent.accent)
            }
            guesses.forEach { g ->
                val t = SignalTexts[g.kind.key]
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(t?.let { S(it.first) } ?: g.kind.name, style = rf(14, 20, 600))
                        g.proof?.detail?.takeIf { it.isNotEmpty() }?.let { Text(it, style = rf(12, 16, 600, tnum = true)) }
                        val about = t?.second ?: g.kind.family?.let(::familyText)
                        if (about != null) Text(S(about), style = rf(12, 16), color = cs.onSurfaceVariant)
                    }
                    Text("%.0f %%".format(Locale.getDefault(), g.confidence * 100), style = rf(13, 18, 600, tnum = true))
                }
            }
        }
        // The decoder of the likeliest kind, when the app has one (the Listen tool has its own button above).
        val tool = guesses.firstOrNull()?.kind?.tool
        if (tool != null && tool != com.allnetworktools.model.Tool.Listen) {
            ToolButtons(ToolButton(S(R.string.sig_open, tool.title), Sym.OpenInNew, BtnKind.Outline) { open(tool) })
        }
        OpenWithMenu(vm, hz, open)
        Text(S(R.string.sig_note), style = rf(11, 14), color = cs.onSurfaceVariant)
    }
}

/**
 * Any decoder that makes sense at [hz], picked by hand (issue #42): the guess cannot tell CW or FT8 by their width.
 * A button opening a menu of the tools [com.allnetworktools.data.sdr.OpenWith] gives, those the radio cannot run left out.
 */
@Composable
private fun OpenWithMenu(vm: MainViewModel, hz: Long, open: (com.allnetworktools.model.Tool) -> Unit) {
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val tools = remember(hz, device, com.allnetworktools.data.sdr.SdrSettings.knownRange) { com.allnetworktools.data.sdr.OpenWith.tools(hz).filter { sdrCompatible(it, device) } }
    var menu by remember { androidx.compose.runtime.mutableStateOf(false) }
    Box {
        ToolButtons(ToolButton(S(R.string.sig_open_with), Sym.MoreVert, BtnKind.Outline) { menu = true })
        androidx.compose.material3.DropdownMenu(menu, { menu = false }, containerColor = cs.surfaceContainer) {
            tools.forEach { t ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(t.title, style = rf(15, 20)) },
                    onClick = { menu = false; open(t) },
                    leadingIcon = { Symbol(t.icon, size = 20.dp, tint = cs.onSurfaceVariant) },
                )
            }
        }
    }
}

/** The vertical scale: automatic, or by hand with its bottom and height (issue 33). */
@Composable
private fun ScaleSettings(c: SpectrumController) {
    Text(S(R.string.sp_scale), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AntFilterChip(S(R.string.sp_scale_auto), !c.manualScale, { c.setScale(false) })
        AntFilterChip(S(R.string.sp_scale_manual), c.manualScale, { c.setScale(true) })
        AntFilterChip(S(R.string.sp_scale_fit), false, { c.fitScaleToSignal() })
    }
    if (c.manualScale) {
        val l = java.util.Locale.getDefault()
        Text(S(R.string.sp_scale_bottom, "%.0f".format(l, c.scaleBottomDb)), style = rf(13, 18), color = cs.onSurfaceVariant)
        androidx.compose.material3.Slider(c.scaleBottomDb, { c.setScale(true, bottomDb = Math.round(it).toFloat()) }, valueRange = SpectrumController.SCALE_BOTTOM_MIN..SpectrumController.SCALE_BOTTOM_MAX)
        Text(S(R.string.sp_scale_range, "%.0f".format(l, c.scaleRangeDb)), style = rf(13, 18), color = cs.onSurfaceVariant)
        androidx.compose.material3.Slider(c.scaleRangeDb, { c.setScale(true, rangeDb = Math.round(it).toFloat()) }, valueRange = SpectrumController.SCALE_RANGE_MIN..SpectrumController.SCALE_RANGE_MAX)
    }
}

/**
 * The channel a mode takes around [hz], as a part of the view [centerHz] ± [spanHz] / 2: above the carrier in USB, below
 * in LSB, on both sides otherwise. Null when it is out of view.
 */
internal fun demodBand(mode: com.allnetworktools.data.sdr.ListenMode, hz: Long, centerHz: Double, spanHz: Double): ClosedFloatingPointRange<Float>? {
    val bw = mode.bandwidthHz.toDouble()
    val (lo, hi) = when (mode) {
        com.allnetworktools.data.sdr.ListenMode.Usb -> hz.toDouble() to hz + bw
        com.allnetworktools.data.sdr.ListenMode.Lsb -> hz - bw to hz.toDouble()
        else -> hz - bw / 2 to hz + bw / 2
    }
    val left = centerHz - spanHz / 2
    val a = ((lo - left) / spanHz).toFloat()
    val b = ((hi - left) / spanHz).toFloat()
    if (b < 0f || a > 1f) return null
    return a.coerceIn(0f, 1f)..b.coerceIn(0f, 1f)
}

/**
 * Sound in the analyser (issue 31): on or off, the band's usual mode or one picked (a pick turns the sound on), the
 * volume and squelch, and the way on to the Listen tool in the mode chosen.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SoundDialog(vm: MainViewModel, c: SpectrumController, centerHz: Long, onDismiss: () -> Unit) {
    val modes = listOf(
        com.allnetworktools.data.sdr.ListenMode.Wfm, com.allnetworktools.data.sdr.ListenMode.Nfm, com.allnetworktools.data.sdr.ListenMode.Am,
        com.allnetworktools.data.sdr.ListenMode.Usb, com.allnetworktools.data.sdr.ListenMode.Lsb, com.allnetworktools.data.sdr.ListenMode.Cw,
    )
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(S(R.string.sp_sound_title)) },
        text = {
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SoundMutedRow(c.sound)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AntFilterChip(S(if (c.demodOn) R.string.sp_sound_on else R.string.sp_sound_off), c.demodOn, { c.setDemod(!c.demodOn, centerHz) })
                    AntFilterChip(S(R.string.sp_sound_band_mode), c.demodPick == null, { c.chooseDemodMode(null, centerHz) })
                }
                Text(S(R.string.sp_sound_mode), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    modes.forEach { m -> AntFilterChip(m.label, c.demodPick == m || (c.demodPick == null && c.demodOn && c.demodMode == m), { c.chooseDemodMode(m, centerHz) }) }
                }
                Text(c.demodLabel() + " kHz" + (if (c.demodOn) " · %.0f dBFS".format(Locale.getDefault(), c.demodLevelDb) else ""), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                // In CW, the Morse decoded as it comes (issue #42).
                if (c.demodOn && c.demodMode == com.allnetworktools.data.sdr.ListenMode.Cw) Text(
                    c.cwText.takeLast(CW_LINE).ifEmpty { S(R.string.listen_cw_waiting) }, style = rf(13, 18, 600), fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    maxLines = 1, overflow = TextOverflow.StartEllipsis,
                )
                if (!c.running) Text(S(R.string.sp_sound_not_running), style = rf(12, 16), color = cs.onSurfaceVariant)
                Text(S(R.string.listen_volume), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                androidx.compose.material3.Slider(c.volume, { c.setVolumeLevel(it) }, valueRange = 0f..1f)
                Text(
                    if (c.squelch <= ListenController.SQUELCH_MIN) S(R.string.listen_squelch_off) else S(R.string.listen_squelch, "%.0f".format(Locale.getDefault(), c.squelch)),
                    style = rf(13, 18, 600), color = cs.onSurfaceVariant,
                )
                androidx.compose.material3.Slider(c.squelch, { c.setSquelchLevel(it) }, valueRange = ListenController.SQUELCH_MIN..-5f)
            }
        },
        confirmButton = {
            // On to the Listen tool, in the mode chosen here (else the band's), on the marker (else the middle).
            androidx.compose.material3.TextButton({
                val hz = c.markerHz ?: centerHz
                val mode = c.demodMode
                c.setDemod(false, centerHz)
                if (c.running || c.starting) c.stop()
                vm.tools.listen.chooseMode(mode)
                vm.tools.listen.tune(hz)
                onDismiss()
                vm.navigate { it.copy(page = com.allnetworktools.Page.ToolPage(com.allnetworktools.model.Tool.Listen)) }
            }) { Text(S(R.string.sp_sound_open_listen, S(R.string.listen_title))) }
        },
        dismissButton = { androidx.compose.material3.TextButton(onDismiss) { Text(S(R.string.close)) } },
    )
}
