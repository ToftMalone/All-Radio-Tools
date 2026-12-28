package com.allnetworktools.ui.pages.wifi

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.data.Country
import com.allnetworktools.data.WorldMap
import com.allnetworktools.data.net.NoSpeedServerException
import com.allnetworktools.data.net.SpeedClient
import com.allnetworktools.data.net.SpeedCsv
import com.allnetworktools.data.net.SpeedEngine
import com.allnetworktools.data.net.SpeedExperience
import com.allnetworktools.data.net.SpeedHttp
import com.allnetworktools.data.net.SpeedMath
import com.allnetworktools.data.net.SpeedSample
import com.allnetworktools.data.net.SpeedServer
import com.allnetworktools.data.net.SpeedServers
import com.allnetworktools.data.net.SpeedSnapshot
import com.allnetworktools.data.net.SpeedStage
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.LevelBar
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SectionTitle
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.TextAction
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.Phase
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.ToolError
import com.allnetworktools.util.fmt
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.allnetworktools.R
import com.allnetworktools.util.S

fun mbps(v: Float) = if (v >= 100) fmt(v) else fmt(v, 1)

private fun mbpsOf(bps: Double?) = bps?.let { mbps((it / 1e6).toFloat()) } ?: "—"
private fun msOf(v: Double?) = v?.let { if (it >= 100) fmt(it.toFloat()) else fmt(it.toFloat(), 1) } ?: "—"

val levelNames = listOf(S(R.string.bad), S(R.string.poor), S(R.string.fair), S(R.string.good), S(R.string.excellent))

class SpeedController(private val scope: CoroutineScope) {
    var phase by mutableStateOf(Phase.Idle)
    var snap by mutableStateOf(SpeedSnapshot.Empty)
    /** Where Speedtest.net places the phone; fetched when a test starts (not before: that shares the address), kept while the app runs only. */
    var client by mutableStateOf<SpeedClient?>(null)
    var measuredAt by mutableLongStateOf(0L)
    /** No server answered, rather than a connection lost mid-test. */
    var noServer by mutableStateOf(false)
    private var job: Job? = null

    fun load() {
        if (client == null) scope.launch { client = SpeedServers.client() }
    }

    /** Picks the fastest of Speedtest.net's nearest servers, then measures latency, download and upload at full speed. */
    fun start() {
        job?.cancel()
        snap = SpeedSnapshot.Empty
        measuredAt = 0L
        noServer = false
        phase = Phase.Running
        load()
        job = scope.launch {
            try {
                SpeedEngine({ SpeedServers.nearest() }, ::SpeedHttp).run { snap = it }
                measuredAt = System.currentTimeMillis()
                phase = Phase.Results
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                noServer = e is NoSpeedServerException || snap.server == null
                phase = Phase.Error
            }
        }
    }

    fun cancel() {
        job?.cancel()
        phase = Phase.Idle
        snap = SpeedSnapshot.Empty
    }

    fun csv(): String = SpeedCsv.format(snap)
}

@Composable
fun SpeedTool(c: SpeedController, networkLabel: String, networkIcon: String) {
    val actions = LocalActions.current
    val haptics = AntTheme.haptics
    val s = c.snap
    LaunchedEffect(c.phase) { if (c.phase == Phase.Results) haptics.confirm() }
    val export = {
        val name = "speed-results-${c.measuredAt / 1000}.csv"
        actions.saveFile(name, "text/csv") { c.csv().toByteArray() }
    }
    if (c.phase == Phase.Results) TopBarAction(Sym.Download, export)
    val start = { haptics.confirm(); c.start() }
    val figures = @Composable {
        SectionTitle(S(R.string.your_internet_speed))
        SpeedCards(s)
        LatencyCards(s)
    }
    val control = @Composable {
        if (c.phase == Phase.Error) {
            ToolError(
                Sym.SignalDisconnected, S(R.string.test_interrupted),
                if (c.noServer) S(R.string.speed_no_server) else S(R.string.speed_server_lost, s.server?.label ?: "Speedtest.net"),
                S(R.string.retry),
            ) { c.start() }
        }
        ProgressCard(c, start)
    }
    val measurements = @Composable {
        if (s.latencyPoints.isNotEmpty()) {
            SectionTitle(S(R.string.measurements))
            LatencyMeasurements(s)
        }
    }
    val footer = @Composable {
        if (c.phase == Phase.Results) {
            val at = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, Locale.getDefault()).format(Date(c.measuredAt))
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(S(R.string.measured_on_s, at, s.durationMs / 1000), Modifier.weight(1f), style = rf(12, 16), color = cs.onSurfaceVariant)
                TextAction(S(R.string.export_to_csv), export, trailingIcon = Sym.Download)
            }
        }
    }
    // Side by side the start button comes first on the left, always in sight; in a single column it follows the figures.
    if (wideScreen) PagePanes(
        left = {
            control()
            ServerCard(c.client, s.server, networkLabel)
            footer()
        },
        right = {
            figures()
            AimCard(s)
            measurements()
        },
    ) else PageColumn {
        figures()
        control()
        AimCard(s)
        ServerCard(c.client, s.server, networkLabel)
        measurements()
        footer()
    }
}

/** Download and upload: live while they run, then the result; the speed every 100 ms, with the result drawn across. */
@Composable
private fun SpeedCards(s: SpeedSnapshot) {
    val down = AntTheme.accent.accent
    val up = AntTheme.net.galileo
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(Triple(S(R.string.download), Sym.Download, down) to (s.download to s.downSamples), Triple(S(R.string.upload), Sym.Upload, up) to (s.upload to s.upSamples))
            .forEach { (head, data) ->
                val (label, icon, color) = head
                val (bps, points) = data
                SectionCard(Modifier.weight(1f), padding = PaddingValues(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Symbol(icon, size = 18.dp, filled = true, tint = color)
                        Text(label, style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    }
                    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.Bottom) {
                        Text(mbpsOf(bps), style = gs(36, 40, 500, -1f, tnum = true))
                        Text(S(R.string.mbps), Modifier.padding(bottom = 4.dp), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    }
                    OverTime(points, bps, color, Modifier.fillMaxWidth().height(48.dp).padding(top = 8.dp))
                }
            }
    }
}

@Composable
private fun OverTime(points: List<SpeedSample>, p90: Double?, color: Color, modifier: Modifier) {
    val track = cs.outlineVariant
    Canvas(modifier) {
        drawLine(track, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        if (points.size < 2) return@Canvas
        val t1 = maxOf(com.allnetworktools.data.net.SpeedConfig.TRANSFER_MS, points.last().atMs)
        val top = maxOf(points.maxOf { it.bps }, p90 ?: 0.0) * 1.1
        if (top <= 0) return@Canvas
        fun xy(p: SpeedSample) = Offset(p.atMs.toFloat() / t1 * size.width, (size.height - (p.bps / top) * size.height).toFloat())
        val path = Path()
        points.forEachIndexed { i, p -> val o = xy(p); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
        drawPath(path, color.copy(alpha = 0.7f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        if (p90 != null && p90 > 0) {
            val y = (size.height - (p90 / top) * size.height).toFloat()
            drawLine(color, Offset(0f, y), Offset(size.width, y), 1.5f.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        }
    }
}

/** Latency and jitter idle, with their values under download and upload load. */
@Composable
private fun LatencyCards(s: SpeedSnapshot) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LoadedMetric(S(R.string.latency), Sym.NetworkPing, s.latency, s.downLoadedLatency, s.upLoadedLatency, Modifier.weight(1f))
        LoadedMetric(S(R.string.jitter), Sym.SwapVert, s.jitter, s.downLoadedJitter, s.upLoadedJitter, Modifier.weight(1f))
    }
}

@Composable
private fun MetricHead(label: String, icon: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Symbol(icon, size = 16.dp, filled = true, tint = AntTheme.accent.accent)
        Text(label, style = rf(12, 16, 600), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LoadedMetric(label: String, icon: String, idle: Double?, down: Double?, up: Double?, modifier: Modifier) {
    SectionCard(modifier, padding = PaddingValues(14.dp)) {
        MetricHead(label, icon)
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.Bottom) {
            Text(msOf(idle), style = gs(26, 32, 500, -0.5f, tnum = true))
            Text(" ms", Modifier.padding(bottom = 3.dp), style = rf(12, 16, 600), color = cs.onSurfaceVariant)
        }
        listOf(Sym.ArrowDownward to down, Sym.ArrowUpward to up).forEach { (arrow, v) ->
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Symbol(arrow, size = 14.dp, tint = cs.onSurfaceVariant)
                Text(" ${msOf(v)} ms", style = rf(12, 16, 600, tnum = true), color = cs.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ProgressCard(c: SpeedController, start: () -> Unit) {
    val s = c.snap
    if (c.phase == Phase.Running) {
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (s.stage) {
                        SpeedStage.Ping -> S(R.string.speed_stage_ping)
                        SpeedStage.Download -> S(R.string.speed_stage_download)
                        SpeedStage.Upload -> S(R.string.speed_stage_upload)
                        else -> S(R.string.speed_stage_server)
                    },
                    Modifier.weight(1f), style = rf(14, 20, 600), color = AntTheme.accent.accent,
                )
                Text(fmt(s.progress * 100, 0) + " %", style = rf(13, 18, 600, tnum = true), color = cs.onSurfaceVariant)
            }
            s.server?.let { Text(listOfNotNull(it.label, it.country).joinToString(", "), Modifier.padding(top = 2.dp), style = rf(13, 18), color = cs.onSurfaceVariant) }
            Box(Modifier.padding(top = 10.dp)) { LevelBar(s.progress, AntTheme.accent.accent) }
        }
    }
    when (c.phase) {
        Phase.Running -> ToolButtons(ToolButton(S(R.string.cancel), Sym.Close, BtnKind.OutlineOnSurface) { c.cancel() })
        Phase.Results -> ToolButtons(ToolButton(S(R.string.run_the_test_again), Sym.Refresh, BtnKind.Big, start))
        Phase.Idle -> {
            ToolButtons(ToolButton(S(R.string.start_2), Sym.PlayArrow, BtnKind.Big, start))
            Text(
                S(R.string.speed_privacy_auto).trimEnd() + " " + S(R.string.speed_data_note),
                Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant,
            )
        }
        else -> Unit
    }
}

/** Network quality score: streaming, gaming and video calls, one to five stars as on the site. */
@Composable
private fun AimCard(s: SpeedSnapshot) {
    InfoList(S(R.string.network_quality_score)) {
        listOf(
            Triple(SpeedExperience.Streaming, S(R.string.video_streaming), Sym.Tv),
            Triple(SpeedExperience.Gaming, S(R.string.online_gaming), Sym.Gamepad),
            Triple(SpeedExperience.Rtc, S(R.string.video_calls), Sym.Videocam),
        ).forEach { (e, label, icon) ->
            val score = s.scores?.get(e)
            val bad = score?.level == 0
            val color = if (bad) cs.error else AntTheme.accent.accent
            androidx.compose.material3.HorizontalDivider(color = cs.outlineVariant, thickness = 1.dp)
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(icon, size = 22.dp, filled = true, tint = cs.onSurfaceVariant)
                Column(Modifier.weight(1f)) {
                    Text(label, style = rf(14, 20, 600))
                    Text(
                        when {
                            score != null -> levelNames[score.level]
                            s.scores != null -> S(R.string.unavailable)
                            else -> S(R.string.pending)
                        },
                        style = rf(12, 16), color = if (score != null) color else cs.onSurfaceVariant,
                    )
                }
                Stars(score?.let { it.level + 1 } ?: 0, color)
            }
        }
    }
}

@Composable
private fun Stars(filled: Int, color: Color) {
    val off = cs.surfaceContainerHighest
    Canvas(Modifier.size(width = 92.dp, height = 16.dp)) {
        val r = size.height / 2
        repeat(5) { i ->
            val cx = r + i * (size.width - 2 * r) / 4
            val path = Path()
            for (k in 0 until 10) {
                val a = Math.toRadians(-90.0 + k * 36)
                val rr = if (k % 2 == 0) r else r * 0.45f
                val p = Offset(cx + (rr * cos(a)).toFloat(), r + (rr * sin(a)).toFloat())
                if (k == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            path.close()
            drawPath(path, if (i < filled) color else off)
        }
    }
}

/** Server location: the server the test runs against, and where Speedtest.net places the phone. */
@Composable
private fun ServerCard(client: SpeedClient?, server: SpeedServer?, networkLabel: String) {
    val actions = LocalActions.current
    val context = LocalContext.current
    val countries by produceState<List<Country>>(emptyList()) { value = WorldMap.load(context) }
    InfoList(S(R.string.server_location)) {
        val at = server?.lat?.let { la -> server.lon?.let { la to it } }
        if (at != null) MiniMap(countries, at, client?.lat?.let { la -> client.lon?.let { la to it } })
        InfoRow(S(R.string.server), server?.let { listOfNotNull(it.label, it.country).joinToString(", ") } ?: S(R.string.speed_server_auto))
        InfoRow(S(R.string.your_network_4), client?.isp ?: networkLabel)
        client?.ip?.let { ip -> InfoRow(S(R.string.your_ip_address), ip) { actions.copy(S(R.string.ip_address), ip) } }
        client?.country?.let { InfoRow(S(R.string.your_estimated_location), it) }
    }
}

@Composable
private fun MiniMap(countries: List<Country>, server: Pair<Double, Double>, client: Pair<Double, Double>?) {
    val land = cs.surfaceContainerHighest
    val acc = AntTheme.accent.accent
    val other = AntTheme.net.galileo
    val bg = cs.surfaceContainer
    val pts = listOfNotNull(server, client)
    // Equirectangular window around both points, at least 40° × 20°, with a 2:1 aspect.
    val cLat = (pts.minOf { it.first } + pts.maxOf { it.first }) / 2
    val cLon = (pts.minOf { it.second } + pts.maxOf { it.second }) / 2
    val spanLon = maxOf(40.0, (pts.maxOf { it.second } - pts.minOf { it.second }) * 1.6, (pts.maxOf { it.first } - pts.minOf { it.first }) * 3.2)
    val spanLat = spanLon / 2
    Canvas(Modifier.padding(bottom = 10.dp).fillMaxWidth().aspectRatio(2f).clip(RoundedCornerShape(16.dp)).background(bg)) {
        fun xy(lat: Double, lon: Double) = Offset(
            ((lon - cLon) / spanLon + 0.5).toFloat() * size.width,
            ((cLat - lat) / spanLat + 0.5).toFloat() * size.height,
        )
        countries.forEach { country ->
            country.rings.forEach { r ->
                val n = r.size / 2
                var visible = false
                for (i in 0 until n) if (abs(r[i * 2 + 1] - cLat) < spanLat && abs(r[i * 2] - cLon) < spanLon) { visible = true; break }
                if (!visible) return@forEach
                val path = Path()
                for (i in 0 until n) {
                    val p = xy(r[i * 2 + 1].toDouble(), r[i * 2].toDouble())
                    if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
                }
                path.close()
                drawPath(path, land)
            }
        }
        val sp = xy(server.first, server.second)
        client?.let {
            val cp = xy(it.first, it.second)
            drawLine(acc.copy(alpha = 0.6f), cp, sp, 2.dp.toPx(), cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
            drawCircle(other, 5.dp.toPx(), cp)
        }
        drawCircle(acc.copy(alpha = 0.25f), 12.dp.toPx(), sp)
        drawCircle(acc, 6.dp.toPx(), sp)
    }
}

@Composable
private fun BoxPlot(values: List<Double>, lo: Double, hi: Double, color: Color, modifier: Modifier) {
    val track = cs.surfaceContainerHighest
    Canvas(modifier) {
        val span = (hi - lo).takeIf { it > 0 } ?: 1.0
        fun x(v: Double) = ((v - lo) / span).toFloat().coerceIn(0f, 1f) * size.width
        val mid = size.height / 2
        drawLine(track, Offset(0f, mid), Offset(size.width, mid), 2.dp.toPx(), cap = StrokeCap.Round)
        val q1 = x(SpeedMath.percentile(values, 0.25))
        val q3 = x(SpeedMath.percentile(values, 0.75))
        val med = x(SpeedMath.percentile(values, 0.5))
        drawLine(color, Offset(x(values.min()), mid), Offset(x(values.max()), mid), 2.dp.toPx(), cap = StrokeCap.Round)
        drawRoundRect(color.copy(alpha = 0.35f), Offset(q1, 0f), androidx.compose.ui.geometry.Size(maxOf(q3 - q1, 2f), size.height), androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()))
        drawLine(color, Offset(med, 0f), Offset(med, size.height), 3.dp.toPx(), cap = StrokeCap.Round)
        values.forEach { drawCircle(color, 2.dp.toPx(), Offset(x(it), mid)) }
    }
}

@Composable
private fun LatencyMeasurements(s: SpeedSnapshot) {
    val rows = listOf(S(R.string.idle_2) to s.latencyPoints, S(R.string.during_download) to s.downLoadedPoints, S(R.string.during_upload) to s.upLoadedPoints).filter { it.second.isNotEmpty() }
    if (rows.isEmpty()) return
    val all = rows.flatMap { it.second }
    val hi = all.max() * 1.05 + 1
    InfoList(S(R.string.latency_measurements)) {
        rows.forEach { (label, v) ->
            androidx.compose.material3.HorizontalDivider(color = cs.outlineVariant, thickness = 1.dp)
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), style = rf(13, 18, 600))
                    Text(S(R.string.median_ms, msOf(SpeedMath.percentile(v, 0.5))), style = rf(12, 16, 600, tnum = true), color = cs.onSurfaceVariant)
                }
                BoxPlot(v, 0.0, hi, AntTheme.accent.accent, Modifier.padding(top = 6.dp).fillMaxWidth().height(18.dp))
                Text(
                    S(R.string.measurements_min_max_ms_jitter_ms, v.size, msOf(v.min()), msOf(v.max()), msOf(SpeedMath.jitter(v))),
                    Modifier.padding(top = 4.dp), style = rf(11, 14, tnum = true), color = cs.onSurfaceVariant,
                )
            }
        }
    }
}
