package com.allnetworktools.ui.pages.gnss

import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.SystemClock
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.data.CompassCheck
import com.allnetworktools.data.GnssIntegrity
import com.allnetworktools.data.GnssRaw
import com.allnetworktools.data.IntegrityReport
import com.allnetworktools.data.IntegritySample
import com.allnetworktools.data.RawEpoch
import com.allnetworktools.data.Satellite
import com.allnetworktools.data.SignalLoss
import com.allnetworktools.data.SkyMask
import com.allnetworktools.data.Verdict
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.LiveChart
import com.allnetworktools.ui.components.MetricTile
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.TileGrid
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PageStage
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.util.fmt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import com.allnetworktools.R
import com.allnetworktools.util.S

@Composable
private fun verdictColor(v: Verdict) = when (v) {
    Verdict.Ok -> AntTheme.net.good
    Verdict.Warn -> AntTheme.net.fair
    Verdict.Alert -> cs.error
    Verdict.Unknown -> cs.outline
}

/** Phone clock minus GNSS UTC is the negative of this: GNSS time of the fix minus the phone's time at that instant. */
private fun gnssMinusPhoneMs(l: Location): Double {
    val ageMs = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1e6
    return l.time - (System.currentTimeMillis() - ageMs)
}

// ---- 1. Jamming and spoofing ---------------------------------------------------------------------

class IntegrityController {
    val engine = GnssIntegrity()
    var report by mutableStateOf<IntegrityReport?>(null)
    val cn0 = mutableStateListOf<Float>()
    var agc = emptyList<com.allnetworktools.data.RawAgc>()
        private set
    private var agcAtNanos = 0L

    /** Keeps the last gain values with their time: an epoch without any does not erase them, their age does. */
    fun gain(e: RawEpoch) {
        if (e.agc.isEmpty()) return
        agc = e.agc
        agcAtNanos = e.receivedAtElapsedNanos
    }

    fun agcAgeMs(): Long = (SystemClock.elapsedRealtimeNanos() - agcAtNanos) / 1_000_000

    fun reset() { engine.reset(); report = null; cn0.clear() }

    fun feed(s: IntegritySample) {
        val r = engine.feed(s)
        report = r
        cn0 += (r.cn0 ?: 0.0).toFloat()
        while (cn0.size > 120) cn0.removeAt(0)
    }
}

@Composable
fun IntegrityTool(vm: MainViewModel) {
    val c = vm.tools.integrity
    val gnss by vm.gnss.collectAsStateWithLifecycle()
    val positions by vm.positions.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.gnssRaw.collect { c.gain(it) } }
    LaunchedEffect(gnss) {
        val l = gnss.location
        c.feed(
            IntegritySample(
                System.currentTimeMillis(), gnss.satellites.filter { it.elevation > 0f }, c.agc,
                l?.latitude, l?.longitude, l?.altitude, l?.let { it.elapsedRealtimeNanos / 1_000_000 }, l?.isMock == true,
                l?.let(::gnssMinusPhoneMs), positions.network?.latitude, positions.network?.longitude, positions.network?.accuracy,
                c.agcAgeMs(),
            ),
        )
    }
    TopBarAction(Sym.RestartAlt) { c.reset() }
    val r = c.report
    val note = @Composable {
        Text(
            S(R.string.jamming_a_transmitter_drowns_the_satellites) +
                S(R.string.spoofing_fake_signals_fake_another_position) +
                S(R.string.an_impossible_jump_or_a_disagreement),
            Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant,
        )
    }
    val wide = wideScreen
    PagePanes(left = {
        HeroCard {
            val jam = r?.jamming ?: Verdict.Unknown
            val spoof = r?.spoofing ?: Verdict.Unknown
            val worst = maxOf(jam, spoof)
            val loss = r?.loss ?: SignalLoss.None
            Text(
                when {
                    r == null -> S(R.string.analysing)
                    worst == Verdict.Alert && jam == Verdict.Alert -> S(R.string.jamming_likely)
                    worst == Verdict.Alert -> S(R.string.spoofing_possible)
                    loss == SignalLoss.SkyBlocked -> S(R.string.integrity_sky_blocked)
                    loss == SignalLoss.Unclear -> S(R.string.integrity_unclear)
                    worst == Verdict.Warn -> S(R.string.anomaly_to_watch)
                    jam == Verdict.Ok -> S(R.string.no_anomaly)
                    else -> S(R.string.waiting_for_satellites)
                },
                style = gs(30, 36, 500),
            )
            Text(
                when {
                    worst == Verdict.Alert -> S(R.string.the_gnss_receiver_is_watched_continuously)
                    loss == SignalLoss.SkyBlocked -> S(R.string.integrity_sky_blocked_body)
                    loss == SignalLoss.Unclear -> S(R.string.integrity_unclear_body)
                    else -> S(R.string.the_gnss_receiver_is_watched_continuously)
                },
                Modifier.padding(top = 4.dp), style = rf(14, 20),
            )
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroChip(S(R.string.jamming) + label(jam), verdictColor(jam))
                HeroChip(S(R.string.spoofing) + label(spoof), verdictColor(spoof))
            }
        }
        if (wide) note()
    }, right = {
        com.allnetworktools.ui.components.AppearSection(c.cn0.size > 1) {
            SectionCard {
                Text(S(R.string.strength_of_the_4_best_satellites), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                LiveChart(c.cn0.toList(), 0f, 55f, 10f, AntTheme.accent.accent, Modifier.padding(top = 8.dp), capacity = 120, height = 120.dp)
                Text(S(R.string.db_hz_over_the_last_2), style = rf(12, 16), color = cs.onSurfaceVariant)
            }
        }
        InfoList(S(R.string.clues)) {
            (r?.checks ?: emptyList()).forEach { k ->
                HorizontalDivider(color = cs.outlineVariant, thickness = 1.dp)
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(verdictColor(k.verdict)))
                    Column(Modifier.weight(1f)) {
                        Text(k.title, style = rf(14, 20, 600))
                        Text(k.detail, style = rf(12, 16), color = cs.onSurfaceVariant)
                    }
                }
            }
        }
        if (!wide) note()
    })
}

private fun label(v: Verdict) = when (v) {
    Verdict.Ok -> S(R.string.no)
    Verdict.Warn -> S(R.string.integrity_possible)
    Verdict.Alert -> S(R.string.integrity_likely)
    Verdict.Unknown -> "—"
}

// ---- 4. Compass against GNSS course ----------------------------------------------------------------

class CompassController {
    val check = CompassCheck()
    var heading by mutableFloatStateOf(Float.NaN)
    var count by mutableIntStateOf(0)
}

@Composable
fun CompassCheckTool(vm: MainViewModel) {
    val c = vm.tools.compassCheck
    val context = LocalContext.current
    val gnss by vm.gnss.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        val sm = context.getSystemService(SensorManager::class.java)
        val rot = FloatArray(9)
        val o = FloatArray(3)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rot, e.values)
                SensorManager.getOrientation(rot, o)
                c.heading = ((Math.toDegrees(o[0].toDouble()) + 360) % 360).toFloat()
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit
        }
        sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.registerListener(l, it, SensorManager.SENSOR_DELAY_UI) }
        onDispose { sm?.unregisterListener(l) }
    }
    val loc = gnss.location
    val declination = loc?.let { GeomagneticField(it.latitude.toFloat(), it.longitude.toFloat(), it.altitude.toFloat(), System.currentTimeMillis()).declination }
    val compassTrue = if (c.heading.isNaN()) null else (c.heading + (declination ?: 0f) + 360) % 360
    val moving = loc != null && loc.hasBearing() && loc.hasSpeed() && loc.speed >= 1.2f
    LaunchedEffect(loc) {
        if (loc != null && moving && compassTrue != null) {
            if (c.check.feed(loc.bearing, loc.speed, if (loc.hasBearingAccuracy()) loc.bearingAccuracyDegrees else null, compassTrue) != null) c.count++
        }
    }
    TopBarAction(Sym.RestartAlt) { c.check.reset(); c.count = 0 }
    val off = remember(c.count) { c.check.offset() }
    val dial = @Composable {
        PlotCard(plot = { CompassDial(compassTrue, if (moving) loc.bearing else null, it.padding(16.dp)) }) {
            Legend(AntTheme.net.wifi.accent, S(R.string.compass))
            Legend(AntTheme.net.gnss.accent, S(R.string.gnss_course))
        }
    }
    val wide = wideScreen
    PageStage(left = {
        HeroCard {
            Text(
                when {
                    off == null -> S(R.string.walk_straight_ahead)
                    abs(off.first) <= 5 -> S(R.string.compass_reliable)
                    abs(off.first) <= 15 -> S(R.string.compass_fair)
                    else -> S(R.string.compass_needs_recalibrating)
                },
                style = gs(30, 36, 500),
            )
            Text(
                if (off == null) S(R.string.phone_pointing_in_the_walking_direction)
                else S(R.string.mean_offset_spread_over_measurements, fmt(off.first, 1), fmt(off.second, 0), c.count) +
                    if (abs(off.first) > 15) S(R.string.draw_figure_eights_in_the_air) else "",
                Modifier.padding(top = 4.dp), style = rf(14, 20),
            )
        }
        if (!wide) dial()
        TileGrid(
            listOf(
                Triple(Sym.Explore, S(R.string.compass_true), compassTrue?.let { fmt(it, 0) } ?: "—") to "°",
                Triple(Sym.Navigation, S(R.string.gnss_course), if (moving) fmt(loc.bearing, 0) else "—") to "°",
                Triple(Sym.Speed, S(R.string.speed), loc?.takeIf { it.hasSpeed() }?.let { fmt(it.speed * 3.6f, 1) } ?: "—") to "km/h",
                Triple(Sym.SwapHoriz, S(R.string.declination), declination?.let { fmt(it, 1) } ?: "—") to "°",
            ),
        ) { (t, u), mod -> MetricTile(t.second, t.third, u, t.first, mod) }
        Text(
            S(R.string.the_compass_shows_magnetic_north_the) +
                S(R.string.which_is_true_and_depends_on),
            Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant,
        )
    }) { dial() }
}

/**
 * The card of a round [plot], with its legend under it: a square as wide as the page or, on the right of a wide window,
 * the largest one that fits in the height.
 */
@Composable
private fun PlotCard(plot: @Composable (Modifier) -> Unit, legendTop: Dp = 0.dp, legend: @Composable RowScope.() -> Unit) {
    val under = @Composable { Row(Modifier.fillMaxWidth().padding(top = legendTop), horizontalArrangement = Arrangement.SpaceEvenly, content = legend) }
    if (wideScreen) Column(Modifier.fillMaxSize().clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerLow).padding(16.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { plot(Modifier.aspectRatio(1f)) }
        under()
    } else SectionCard {
        plot(Modifier.fillMaxWidth().aspectRatio(1f))
        under()
    }
}

@Composable
private fun Legend(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text(text, style = rf(12, 16, 600), color = cs.onSurfaceVariant)
    }
}

@Composable
private fun CompassDial(compass: Float?, gnss: Float?, modifier: Modifier) {
    val ring = cs.outlineVariant
    val ink = cs.onSurfaceVariant
    val a = AntTheme.net.wifi.accent
    val g = AntTheme.net.gnss.accent
    val hub = cs.surface
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            val ctr = Offset(size.width / 2, size.height / 2)
            drawCircle(ring, r, ctr, style = Stroke(2.dp.toPx()))
            for (d in 0 until 360 step 10) {
                val rad = Math.toRadians(d - 90.0)
                val len = if (d % 90 == 0) 16.dp.toPx() else if (d % 30 == 0) 10.dp.toPx() else 5.dp.toPx()
                drawLine(ink, Offset(ctr.x + (r - len) * cos(rad).toFloat(), ctr.y + (r - len) * sin(rad).toFloat()), Offset(ctr.x + r * cos(rad).toFloat(), ctr.y + r * sin(rad).toFloat()), 1.5f.dp.toPx())
            }
            fun needle(deg: Float, color: Color, w: Float) = rotate(deg, ctr) {
                val p = Path().apply {
                    moveTo(ctr.x, ctr.y - r * 0.82f); lineTo(ctr.x - w, ctr.y); lineTo(ctr.x, ctr.y + r * 0.2f); lineTo(ctr.x + w, ctr.y); close()
                }
                drawPath(p, color)
            }
            gnss?.let { needle(it, g, 10.dp.toPx()) }
            compass?.let { needle(it, a, 6.dp.toPx()) }
            drawCircle(hub, 6.dp.toPx(), ctr)
        }
        listOf("N" to Alignment.TopCenter, "E" to Alignment.CenterEnd, "S" to Alignment.BottomCenter, "O" to Alignment.CenterStart).forEach { (t, al) ->
            Text(t, Modifier.align(al).padding(22.dp), style = rf(14, 18, 700), color = if (t == "N") cs.error else ink)
        }
    }
}

// ---- 5. Atomic clock -------------------------------------------------------------------------------

@Composable
fun GnssClockTool(vm: MainViewModel) {
    val gnss by vm.gnss.collectAsStateWithLifecycle()
    var raw by remember { mutableStateOf<RawEpoch?>(null) }
    LaunchedEffect(Unit) { vm.gnssRaw.collect { raw = it } }
    var nowElapsed by remember { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
    LaunchedEffect(Unit) { while (true) withFrameMillis { nowElapsed = SystemClock.elapsedRealtimeNanos() } }
    // Reference: the chip's own clock when it gives its bias, else the last fix's time.
    val rawUtc = raw?.let { e -> GnssRaw.utcMillis(e.clock)?.let { it to (e.clock.elapsedRealtimeNanos ?: e.receivedAtElapsedNanos) } }
    val fix = gnss.location
    val ref = rawUtc ?: fix?.let { it.time.toDouble() to it.elapsedRealtimeNanos }
    val utcNow = ref?.let { (t, el) -> t + (nowElapsed - el) / 1e6 }
    val phoneOffset = utcNow?.let { System.currentTimeMillis() - it }
    val note = @Composable {
        Text(
            S(R.string.every_satellite_carries_atomic_clocks_the) +
                S(R.string.the_display_depends_on_the_screen),
            Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant,
        )
    }
    val wide = wideScreen
    PagePanes(left = {
        HeroCard {
            Text(if (rawUtc != null) S(R.string.satellite_clock) else if (fix != null) S(R.string.time_of_the_last_fix) else S(R.string.waiting_for_satellites_2), style = rf(14, 20, 600))
            val utcFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val local = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            Text(utcNow?.let { utcFmt.format(Date(it.toLong())) } ?: "--:--:--.---", Modifier.padding(top = 4.dp), style = gs(46, 52, 500, -1f, tnum = true))
            Text(utcNow?.let { S(R.string.utc_local_time, local.format(Date(it.toLong()))) } ?: "UTC", style = rf(14, 20))
            if (phoneOffset != null) {
                Row(Modifier.padding(top = 12.dp)) {
                    HeroChip(
                        when {
                            abs(phoneOffset) < 50 -> S(R.string.phone_on_time_ms, fmt(phoneOffset.toFloat(), 0))
                            phoneOffset > 0 -> S(R.string.phone_ahead_by, offsetText(phoneOffset))
                            else -> S(R.string.phone_behind_by, offsetText(-phoneOffset))
                        },
                        if (abs(phoneOffset) < 500) AntTheme.net.good else AntTheme.net.fair,
                    )
                }
            }
        }
        if (wide) note()
    }, right = {
        val e = raw
        InfoList(S(R.string.gps_time)) {
            val gpsNs = e?.let { GnssRaw.gpsNanos(it.clock) }
            InfoRow(S(R.string.gps_week), gpsNs?.let { (it / GnssRaw.WEEK_NS).toString() } ?: "—")
            InfoRow(S(R.string.second_of_the_week), gpsNs?.let { fmt(((it % GnssRaw.WEEK_NS) / 1e9).toFloat(), 3) } ?: "—")
            InfoRow(S(R.string.leap_seconds), e?.let { "${GnssRaw.leap(it.clock)} s" + if (it.clock.leapSecond == null) S(R.string.default_value) else "" } ?: "18 s")
            InfoRow(S(R.string.label_source), if (rawUtc != null) S(R.string.gnss_clock_raw_measurements) else if (fix != null) S(R.string.fix_time_a_few_ms) else "—")
        }
        if (e != null) {
            InfoList(S(R.string.phone_oscillator)) {
                InfoRow(S(R.string.time_uncertainty), e.clock.biasUncertaintyNanos?.let { "${fmt(it.toFloat(), 0)} ns" } ?: "—")
                InfoRow(S(R.string.crystal_drift), e.clock.driftNanosPerSecond?.let { "${fmt((it / 1000).toFloat(), 3)} ppm (${fmt(it.toFloat(), 0)} ns/s)" } ?: "—")
                InfoRow(S(R.string.hardware_discontinuities), e.clock.hardwareDiscontinuityCount.toString())
            }
        }
        if (!wide) note()
    })
}

private fun offsetText(ms: Double) = if (ms >= 1000) "${fmt((ms / 1000).toFloat(), 2)} s" else "${fmt(ms.toFloat(), 0)} ms"

// ---- 6. Sky mask -----------------------------------------------------------------------------------

class SkyMaskController {
    val mask = SkyMask()
    var version by mutableIntStateOf(0)
    var lastFeedMs = 0L
}

@Composable
fun SkyMaskTool(vm: MainViewModel) {
    val c = vm.tools.skyMask
    val gnss by vm.gnss.collectAsStateWithLifecycle()
    LaunchedEffect(gnss.satellites) {
        val now = System.currentTimeMillis()
        if (now - c.lastFeedMs >= 4000 && gnss.satellites.isNotEmpty()) {
            c.lastFeedMs = now
            c.mask.feed(gnss.satellites.filter { it.elevation > 0f })
            c.version++
        }
    }
    TopBarAction(Sym.RestartAlt) { c.mask.reset(); c.version++ }
    val open = remember(c.version) { c.mask.openSky() }
    val clear = remember(c.version) { c.mask.clearDirections() }
    val plot = @Composable {
        PlotCard(plot = { MaskPlot(c.mask, c.version, gnss.satellites.filter { s -> s.elevation > 0f }, it.padding(8.dp)) }, legendTop = 8.dp) {
            Legend(AntTheme.net.good, S(R.string.open_3))
            Legend(AntTheme.net.fair, S(R.string.partial))
            Legend(cs.error, S(R.string.blocked))
            Legend(cs.surfaceContainerHighest, S(R.string.not_seen_yet))
        }
    }
    val wide = wideScreen
    PageStage(left = {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText(open?.let { fmt(it * 100, 0) } ?: "—", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(S(R.string.open_sky), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            val dirs = listOf("N", "NNE", "ENE", "E", "ESE", "SSE", "S", "SSO", "OSO", "O", "ONO", "NNO")
            Text(
                if (clear.isEmpty()) S(R.string.stay_still_outside_for_a_few)
                else S(R.string.open_sky_towards, clear.joinToString(", ") { dirs[it] }),
                Modifier.padding(top = 4.dp), style = rf(14, 20),
            )
        }
        if (!wide) plot()
        InfoList(S(R.string.label_observations)) {
            InfoRow(S(R.string.satellite_measurements), c.mask.observations.toString())
            InfoRow(S(R.string.visible_satellites), gnss.satellites.count { it.elevation > 0f }.toString())
            InfoRow(S(R.string.received), gnss.satellites.count { it.cn0 > 0f }.toString())
        }
        Text(
            S(R.string.android_knows_where_every_satellite_is) +
                S(R.string.building_tree_roof_in_its_direction),
            Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant,
        )
    }) { plot() }
}

@Composable
private fun MaskPlot(mask: SkyMask, version: Int, sats: List<Satellite>, modifier: Modifier) {
    val good = AntTheme.net.good
    val fair = AntTheme.net.fair
    val bad = cs.error
    val none = cs.surfaceContainerHighest
    val line = cs.outlineVariant
    val ink = cs.onSurface
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            if (version < 0) return@Canvas // redraw when the mask changes
            val r = size.minDimension / 2
            val ctr = Offset(size.width / 2, size.height / 2)
            // Rings: 10–30°, 30–60°, 60–90° elevation, outer to inner.
            val bounds = floatArrayOf(10f, 30f, 60f, 90f)
            fun rad(el: Float) = r * (90f - el) / 80f
            for (ring in 0..2) {
                for (s in 0 until 12) {
                    val share = mask.blockedShare(ring, s)
                    val color = when {
                        share == null -> none
                        share < 0.34f -> good
                        share < 0.67f -> fair
                        else -> bad
                    }
                    val outer = rad(bounds[ring])
                    drawArc(color.copy(alpha = if (share == null) 1f else 0.75f), s * 30f - 90f, 30f, true, Offset(ctr.x - outer, ctr.y - outer), Size(outer * 2, outer * 2))
                }
            }
            for (k in bounds) drawCircle(line, rad(k), ctr, style = Stroke(1.dp.toPx()))
            for (s in 0 until 12) {
                val a = Math.toRadians(s * 30.0 - 90)
                drawLine(line, ctr, Offset(ctr.x + r * cos(a).toFloat(), ctr.y + r * sin(a).toFloat()), 1.dp.toPx())
            }
            sats.forEach { s ->
                val a = Math.toRadians(s.azimuth - 90.0)
                val d = rad(s.elevation.coerceAtLeast(0f)).coerceAtMost(r)
                val p = Offset(ctr.x + d * cos(a).toFloat(), ctr.y + d * sin(a).toFloat())
                drawCircle(Color.White, 5.dp.toPx(), p)
                drawCircle(if (s.cn0 > 0) ink else line, 3.5f.dp.toPx(), p)
            }
        }
        listOf("N" to Alignment.TopCenter, "E" to Alignment.CenterEnd, "S" to Alignment.BottomCenter, "O" to Alignment.CenterStart).forEach { (t, al) ->
            Text(t, Modifier.align(al), style = rf(12, 16, 700), color = ink, textAlign = TextAlign.Center)
        }
    }
}

