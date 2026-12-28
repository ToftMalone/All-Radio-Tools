package com.allnetworktools.ui.pages.gnss

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.altitude.AltitudeConverter
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.AltitudeCheck
import com.allnetworktools.data.AltitudeSample
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.MetricTile
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.TileGrid
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.components.shortScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.util.S
import com.allnetworktools.util.fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor

/** Where the height above sea level comes from. */
enum class SeaLevelSource { Chip, Android, Ellipsoid }

class AltitudeController {
    val check = AltitudeCheck()
    var version by mutableIntStateOf(0)
    var hasBarometer by mutableStateOf<Boolean?>(null)
    /** Height above the WGS 84 ellipsoid of the last fix, and where its height above sea level came from. */
    var ellipsoidM by mutableStateOf<Double?>(null)
    var seaLevelM by mutableStateOf<Double?>(null)
    var source by mutableStateOf<SeaLevelSource?>(null)
    var verticalAccuracyM by mutableStateOf<Double?>(null)
    var lastFixNanos = 0L
    var lastShownMs = 0L
    // Android's geoid model (API 34+), loaded once.
    private var converter: Any? = null

    fun reset() {
        check.reset(); lastFixNanos = 0L; seaLevelM = null; ellipsoidM = null; verticalAccuracyM = null; version++
    }

    /** Height above sea level of [loc]: the chip's own, else Android's geoid model, else the chip's NMEA geoid height. */
    suspend fun seaLevel(context: Context, loc: Location, geoidSeparation: Float?): Pair<Double, SeaLevelSource> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (loc.hasMslAltitude()) return loc.mslAltitudeMeters to SeaLevelSource.Chip
            val copy = Location(loc)
            val done = withContext(Dispatchers.IO) {
                runCatching {
                    val conv = (converter as? AltitudeConverter) ?: AltitudeConverter().also { converter = it }
                    conv.addMslAltitudeToLocation(context.applicationContext, copy)
                }.isSuccess
            }
            if (done && copy.hasMslAltitude()) return copy.mslAltitudeMeters to SeaLevelSource.Android
        }
        if (geoidSeparation != null) return loc.altitude - geoidSeparation to SeaLevelSource.Chip
        return loc.altitude to SeaLevelSource.Ellipsoid
    }
}

@Composable
fun AltitudeTool(vm: MainViewModel) {
    val c = vm.tools.altitude
    val context = LocalContext.current
    val gnss by vm.gnss.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        val sm = context.getSystemService(SensorManager::class.java)
        val baro = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        c.hasBarometer = baro != null
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val now = SystemClock.elapsedRealtime()
                c.check.pressure(now, e.values[0].toDouble())
                // The screen follows the barometer twice a second, not at the sensor's pace.
                if (now - c.lastShownMs >= 500) { c.lastShownMs = now; c.version++ }
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit
        }
        baro?.let { sm.registerListener(l, it, SensorManager.SENSOR_DELAY_NORMAL) }
        onDispose { sm?.unregisterListener(l) }
    }
    val loc = gnss.location
    LaunchedEffect(loc) {
        // A fresh fix only: the first location shown can be the last known one, minutes old.
        if (loc == null || !loc.hasAltitude() || loc.elapsedRealtimeNanos == c.lastFixNanos) return@LaunchedEffect
        if (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos > 5_000_000_000L) return@LaunchedEffect
        c.lastFixNanos = loc.elapsedRealtimeNanos
        val (msl, source) = c.seaLevel(context, loc, gnss.geoidSeparation)
        val vAcc = if (loc.hasVerticalAccuracy()) loc.verticalAccuracyMeters.toDouble() else null
        c.ellipsoidM = loc.altitude
        c.seaLevelM = msl
        c.source = source
        c.verticalAccuracyM = vAcc
        c.check.fix(loc.elapsedRealtimeNanos / 1_000_000, msl, vAcc)
        c.version++
    }
    TopBarAction(Sym.RestartAlt) { c.reset() }
    AltitudeContent(c, c.version)
}

@Composable
private fun AltitudeContent(c: AltitudeController, version: Int) {
    val k = c.check
    val baroAlt = remember(version) { k.baroAltitude() }
    val gap = remember(version) { k.gap() }
    val history = remember(version) { k.history }
    val gnssAlt = c.seaLevelM
    val noBaro = c.hasBarometer == false
    val measures = @Composable {
        val tiles = buildList {
            add(Triple(Sym.SatelliteAlt, "GNSS", gnssAlt?.let { fmt(it, 1) } ?: "—") to "m")
            if (!noBaro) {
                add(Triple(Sym.Height, S(R.string.alt_baro), baroAlt?.let { fmt(it, 1) } ?: "—") to "m")
                add(Triple(Sym.SwapVert, S(R.string.alt_gap), gap?.let { signed(it.first) } ?: "—") to "m")
                add(Triple(Sym.GraphicEq, S(R.string.alt_noise), gap?.let { "±" + fmt(it.second, 1) } ?: "—") to "m")
                add(Triple(Sym.Speed, S(R.string.pressure), k.pressureHpa?.let { fmt(it, 1) } ?: "—") to "hPa")
                add(Triple(Sym.Cloud, S(R.string.alt_sea_level_pressure), k.seaLevelHpa?.let { fmt(it, 1) } ?: "—") to "hPa")
                add(Triple(Sym.TrendingUp, S(R.string.alt_ascent), if (k.pressureHpa != null) fmt(k.ascentM, 0) else "—") to "m")
                add(Triple(Sym.TrendingDown, S(R.string.alt_descent), if (k.pressureHpa != null) fmt(k.descentM, 0) else "—") to "m")
            } else {
                add(Triple(Sym.GpsFixed, S(R.string.alt_vertical_accuracy), c.verticalAccuracyM?.let { "±" + fmt(it, 0) } ?: "—") to "m")
            }
        }
        TileGrid(tiles) { (t, u), mod -> MetricTile(t.second, t.third, u, t.first, mod) }
    }
    val wide = wideScreen
    // Room for a taller chart on a tablet; a phone on its side shows it whole.
    val chartHeight = if (wide && !shortScreen) 280.dp else 180.dp
    PagePanes(left = {
        HeroCard {
            Text(S(R.string.altitude), style = rf(14, 20, 600))
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText((baroAlt ?: gnssAlt)?.let { fmt(it, 0) } ?: "—", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text("m", Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text(
                when {
                    noBaro && gnssAlt == null -> S(R.string.waiting_for_satellites_2)
                    noBaro -> S(R.string.alt_gnss_only)
                    baroAlt != null -> S(R.string.alt_baro_pinned)
                    k.pressureHpa != null -> S(R.string.alt_baro_waiting)
                    else -> S(R.string.waiting_for_satellites_2)
                },
                style = rf(14, 20),
            )
            c.verticalAccuracyM?.let { v ->
                Row(Modifier.padding(top = 12.dp)) {
                    HeroChip(S(R.string.alt_gnss_accuracy, fmt(v, 0)), if (v <= 10) AntTheme.net.good else if (v <= 25) AntTheme.net.fair else cs.error)
                }
            }
        }
        if (wide) measures()
    }, right = {
        if (history.size >= 2) {
            SectionCard {
                Text(S(R.string.alt_last_minutes), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                AltitudeChart(history, k, version, Modifier.fillMaxWidth().height(chartHeight).padding(top = 8.dp))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ChartLegend(AntTheme.net.gnss.accent, "GNSS")
                    if (!noBaro) ChartLegend(AntTheme.net.wifi.accent, S(R.string.alt_baro))
                }
            }
        }
        if (!wide) measures()
        InfoList(S(R.string.alt_reference)) {
            InfoRow(S(R.string.alt_ellipsoid), c.ellipsoidM?.let { fmt(it, 1) + " m" } ?: "—")
            val geoid = c.ellipsoidM?.let { e -> c.seaLevelM?.let { e - it } }?.takeIf { c.source != SeaLevelSource.Ellipsoid }
            InfoRow(S(R.string.alt_geoid), geoid?.let { signed(it) + " m" } ?: "—")
            InfoRow(
                S(R.string.alt_source),
                when (c.source) {
                    SeaLevelSource.Chip -> S(R.string.alt_source_chip)
                    SeaLevelSource.Android -> S(R.string.alt_source_android)
                    SeaLevelSource.Ellipsoid -> S(R.string.alt_source_none)
                    null -> "—"
                },
            )
            if (!noBaro) InfoRow(S(R.string.alt_standard), k.pressureHpa?.let { fmt(AltitudeCheck.altitude(AltitudeCheck.StandardHpa, it), 0) + " m" } ?: "—")
        }
        Text(
            S(if (noBaro) R.string.alt_note_no_baro else R.string.alt_note),
            Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant,
        )
    })
}

private fun signed(v: Double) = (if (v > 0.05) "+" else "") + fmt(v, 1)

@Composable
private fun ChartLegend(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(14.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Text(text, style = rf(12, 16, 600), color = cs.onSurfaceVariant)
    }
}

/** GNSS altitudes as dots, the barometer as a line, over the last minutes. */
@Composable
private fun AltitudeChart(history: List<AltitudeSample>, check: AltitudeCheck, version: Int, modifier: Modifier) {
    val gnssColor = AntTheme.net.gnss.accent
    val baroColor = AntTheme.net.wifi.accent
    val grid = cs.outlineVariant
    val labelColor = cs.onSurfaceVariant
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val labelStyle = rf(10, 14)
    Canvas(modifier) {
        if (version < 0 || history.size < 2) return@Canvas
        val baro = history.map { s -> s.pressureHpa?.let { check.baroAltitude(it) } }
        val all = history.map { it.gnssM } + baro.filterNotNull()
        var lo = all.min()
        var hi = all.max()
        if (hi - lo < 10) { val mid = (hi + lo) / 2; lo = mid - 5; hi = mid + 5 }
        val step = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0).first { (hi - lo) / it <= 5 }
        lo = floor(lo / step) * step
        hi = ceil(hi / step) * step
        val left = 40.dp.toPx()
        val top = 6.dp.toPx()
        val h = size.height - top - 6.dp.toPx()
        val w = size.width - left
        val t1 = history.last().tMs
        val t0 = t1 - 10 * 60_000L
        fun x(t: Long) = left + (t - t0).toFloat() / (t1 - t0) * w
        fun y(v: Double) = top + h - ((v - lo) / (hi - lo)).toFloat() * h
        var g = lo
        while (g <= hi + 1e-6) {
            drawLine(grid, Offset(left, y(g)), Offset(size.width, y(g)), 1.dp.toPx())
            val t = measurer.measure(fmt(g, 0), labelStyle.copy(color = labelColor))
            drawText(t, topLeft = Offset(left - 6.dp.toPx() - t.size.width, y(g) - t.size.height / 2f))
            g += step
        }
        // GNSS: faint line through the dots, to show how it jumps.
        val gp = Path()
        history.forEachIndexed { i, s -> if (i == 0) gp.moveTo(x(s.tMs), y(s.gnssM)) else gp.lineTo(x(s.tMs), y(s.gnssM)) }
        drawPath(gp, gnssColor.copy(alpha = 0.35f), style = Stroke(1.dp.toPx(), join = StrokeJoin.Round))
        history.forEach { s -> drawCircle(gnssColor, 2.2.dp.toPx(), Offset(x(s.tMs), y(s.gnssM))) }
        val bp = Path()
        var started = false
        history.forEachIndexed { i, s ->
            val b = baro[i] ?: run { started = false; return@forEachIndexed }
            if (started) bp.lineTo(x(s.tMs), y(b)) else bp.moveTo(x(s.tMs), y(b))
            started = true
        }
        drawPath(bp, baroColor, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
