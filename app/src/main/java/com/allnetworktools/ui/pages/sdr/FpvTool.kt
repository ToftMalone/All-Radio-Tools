package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.remoteid.RemoteId
import com.allnetworktools.data.sdr.AnalogDrone
import com.allnetworktools.data.sdr.DjiDrone
import com.allnetworktools.data.sdr.DjiRc
import com.allnetworktools.data.sdr.RcBands
import com.allnetworktools.data.sdr.RcLink
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.levelTrend
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.AppearSection
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SegmentedRow
import com.allnetworktools.ui.components.Sparkline
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.mapSquare
import com.allnetworktools.ui.components.pictureFit
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.ToolBack
import com.allnetworktools.ui.pages.bt.DroneMap
import com.allnetworktools.ui.pages.bt.droneDistance
import com.allnetworktools.ui.pages.bt.kmh
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.HeroTile
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private fun fmt(v: Double, decimals: Int = 0) = "%.${decimals}f".format(Locale.getDefault(), v)

/** "à l'instant", "il y a 12 s", "il y a 3 min". */
private fun ago(ms: Long, now: Long): String {
    val s = ((now - ms) / 1000).coerceAtLeast(0)
    return when {
        s < 3 -> S(R.string.just_now)
        s < 60 -> S(R.string.s_ago, s)
        else -> S(R.string.min_ago, s / 60)
    }
}

private fun trendLabel(levels: List<Double>) = when (levelTrend(levels)) {
    1 -> S(R.string.getting_closer_signal_rising)
    -1 -> S(R.string.moving_away_signal_falling)
    else -> S(R.string.steady)
}

private fun bandName(b: Int) = when (b) {
    24 -> S(R.string.n_2_4_ghz)
    51 -> S(R.string.n_5_2_ghz)
    58 -> S(R.string.n_5_8_ghz)
    0 -> S(R.string.all_2)
    else -> "$b MHz"
}

private fun filterName(f: DroneFilter) = when (f) { DroneFilter.All -> null; DroneFilter.Dji -> "DJI"; DroneFilter.Fpv -> "FPV" }

/** From how far a signal stands over the noise. */
private fun quality(db: Double) = S(if (db >= 15) R.string.good else if (db >= 7) R.string.fair else R.string.weak)

/** O4 brought subcarriers 30 kHz apart; all before had them at 15. */
private fun generation(khz: Int) = if (khz == 30) "O4" else S(R.string.dji_gen_o3)

private fun DjiRc.key() = "dji-rc-$spacingKHz"
private fun AnalogDrone.key() = "fpv-${channel.name}"
private fun AnalogDrone.place() = if (channel.band == 'G') S(R.string.mhz_2_4_ghz, channel.mhz) else S(R.string.channel_mhz, channel.name, channel.mhz)

@Composable
fun FpvTool(vm: MainViewModel) {
    val c = vm.tools.fpv
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val positions by vm.positions.collectAsStateWithLifecycle()
    val me = (positions.fused ?: positions.gnss ?: positions.network)?.let { it.latitude to it.longitude }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); now = System.currentTimeMillis() } }

    val dji = if (c.filter == DroneFilter.Fpv) emptyList() else c.dji
    val fpv = if (c.filter == DroneFilter.Dji) emptyList() else c.drones
    val djiControls = if (c.filter == DroneFilter.Fpv) emptyList() else c.djiControls
    val controls = if (c.filter == DroneFilter.Dji) emptyList() else c.rcLinks
    // A sweep of everything comes back to a band after a minute or so.
    val liveMs = if (c.filter == DroneFilter.All && c.band == 0) 90_000L else 45_000L
    fun live(ms: Long) = now - ms < liveMs
    val drones = dji.count { live(it.lastSeenMs) } + fpv.count { !it.lost && live(it.lastSeenMs) }
    val remotes = djiControls.count { live(it.lastSeenMs) } + controls.count { live(it.lastSeenMs) }
    val total = dji.size + fpv.size + djiControls.size + controls.size

    // The line opened; one alone opens by itself, until closed by hand (then empty).
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    fun open(key: String) = opened == key
    fun toggle(key: String) { opened = if (open(key)) "" else key }
    val keys = dji.map { it.key to 0 } + fpv.map { it.key() to 1 } + djiControls.map { it.key() to 2 } + controls.map { it.key to 3 }
    val before = remember { arrayOf(keys) }
    LaunchedEffect(keys) {
        val was = before[0].firstOrNull { it.first == opened }
        // A drone better known, or heard on the next channel, takes another key: its line stays open.
        if (was != null && was !in keys) opened = (keys - before[0].toSet()).singleOrNull { it.second == was.second }?.first
        if (opened == null) opened = keys.singleOrNull()?.first
        before[0] = keys
    }

    val watching = c.watching.takeIf { c.running }
    ToolBack(watching != null) { c.backToScan() }
    val wide = wideScreen
    val foot: @Composable () -> Unit = {
        ReceptionCard(c)
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                // A paragraph on DJI, one on FPV, one on both.
                val how = S(R.string.drones_how).split("\n\n").filterIndexed { i, _ -> i != if (c.filter == DroneFilter.Dji) 1 else if (c.filter == DroneFilter.Fpv) 0 else -1 }
                Text(how.joinToString("\n\n"), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    }
    PagePanes(left = {
        HeroCard {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroTile("$drones", S(R.string.drones), Modifier.weight(1f))
                HeroTile("$remotes", S(R.string.remote_controls), Modifier.weight(1f))
            }
            Text(
                c.windowMhz?.let { listOfNotNull(filterName(c.filter), S(R.string.listening_around_mhz, fmt(it))).joinToString(" · ") }
                    ?: if (c.sweeps > 0) "${c.sweeps} ${P(R.plurals.p_sweeps_done, c.sweeps)}" else filterName(c.filter)?.let { f -> "$f · " + c.filter.bands.drop(1).joinToString(" + ") { bandName(it) } } ?: S(R.string.analog_fpv_dji_and_rc_links),
                Modifier.padding(top = 10.dp), style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 10.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.active && drones > 0 -> HeroChip(if (drones == 1) S(R.string.drone_nearby) else S(R.string.drones_nearby, drones), AntTheme.net.good, blink = true)
                    c.active && remotes > 0 -> HeroChip(if (remotes == 1) S(R.string.rc_transmitter_on) else S(R.string.rc_transmitters_on, remotes), AntTheme.net.good, blink = true)
                    c.active && c.confirming && c.filter != DroneFilter.Fpv -> HeroChip(S(R.string.droneid_burst_confirming), AntTheme.net.fair, blink = true)
                    c.active -> HeroChip(S(R.string.no_drone_yet), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        if (c.active) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.search_for_drones), Sym.PlayArrow, enabled = device != null) { device?.let(c::start) }
        SegmentedRow(listOf(DroneFilter.All to S(R.string.all), DroneFilter.Dji to "DJI", DroneFilter.Fpv to "FPV"), c.filter, c::show, Modifier.fillMaxWidth(), height = 36.dp)
        if (wide) foot()
    }, right = {
        if (watching != null) VideoCard(c)
        val located = dji.mapNotNull { it.flight?.asDrone() }.filter { it.located }
        if (located.isNotEmpty()) DroneMap(located, opened, me, now, { if (it != null) opened = it }, Modifier.mapSquare().clip(RoundedCornerShape(24.dp)), liveMs)
        if (total == 0) {
            Empty(if (c.active) S(R.string.drones_nothing_yet, c.sweeps, P(R.plurals.p_sweeps, c.sweeps)) else S(R.string.drones_start_hint))
        }
        if (dji.size + fpv.size > 0) Section(S(R.string.drones)) {
            dji.forEachIndexed { i, d ->
                if (i > 0) Hairline()
                Line(
                    Sym.Drone, d.flight?.name ?: S(R.string.dji_drone),
                    listOfNotNull(S(R.string.video_link).takeIf { d.links.isNotEmpty() }, "DroneID".takeIf { d.flight != null || d.id != null }, d.bands.joinToString(" + ") { bandName(it) }).joinToString(" · "),
                    live(d.lastSeenMs), d.levels, d.lastSeenMs, now, open(d.key), { toggle(d.key) },
                ) { DjiDetails(d, me, now) }
            }
            fpv.forEachIndexed { i, d ->
                if (i > 0 || dji.isNotEmpty()) Hairline()
                Line(Sym.Videocam, S(R.string.analog_fpv_drone), d.place(), !d.lost && live(d.lastSeenMs), d.levels, d.lastSeenMs, now, open(d.key()), { toggle(d.key()) }) {
                    FpvDetails(c, d, device, now)
                }
            }
        }
        if (djiControls.size + controls.size > 0) Section(S(R.string.remote_controls)) {
            djiControls.forEachIndexed { i, r ->
                if (i > 0) Hairline()
                Line(
                    Sym.Gamepad, S(R.string.dji_remote), "${generation(r.spacingKHz)} · ${r.bands.joinToString(" + ") { bandName(it) }}",
                    live(r.lastSeenMs), r.levels, r.lastSeenMs, now, open(r.key()), { toggle(r.key()) },
                ) { DjiControlDetails(r, now) }
            }
            controls.forEachIndexed { i, l ->
                if (i > 0 || djiControls.isNotEmpty()) Hairline()
                Line(
                    Sym.Gamepad, l.protocol, "${l.variant} · ${RcBands.label(l.band)}",
                    live(l.lastSeenMs), l.levels, l.lastSeenMs, now, open(l.key), { toggle(l.key) },
                ) { ControlDetails(l, now) }
            }
        }
        if (!c.active && total > 0) ToolButtons(ToolButton(S(R.string.clear), Sym.Delete, BtnKind.OutlineOnSurface) { c.clear() })
        if (!wide) foot()
    })
}

@Composable
private fun Section(title: String, rows: @Composable () -> Unit) {
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Text(title, style = rf(14, 20, 600), color = AntTheme.accent.accent)
        rows()
    }
}

/** One thing found: what it is, where, whether it comes closer; [details] when opened. */
@Composable
private fun Line(
    icon: String, title: String, line: String, live: Boolean, levels: List<Double>, lastMs: Long, now: Long,
    open: Boolean, onClick: () -> Unit, details: @Composable () -> Unit,
) {
    val acc = AntTheme.accent
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadingIcon(icon, if (live) acc.container else cs.surfaceContainerHighest, if (live) acc.onContainer else cs.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(line, style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (live) "${ago(lastMs, now)} · ${trendLabel(levels)}" else "${S(R.string.signal_lost)} · ${ago(lastMs, now)}",
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Symbol(Sym.ChevronRight, Modifier.rotate(if (open) 90f else 0f), size = 22.dp, tint = cs.onSurfaceVariant)
    }
    AppearSection(open) { Column(Modifier.padding(bottom = 8.dp)) { details() } }
}

@Composable
private fun Seen(first: Long, last: Long, levels: List<Double>, now: Long) {
    InfoRow(S(R.string.trend), trendLabel(levels))
    InfoRow(S(R.string.first_seen), ago(first, now))
    InfoRow(S(R.string.last_seen), ago(last, now))
    if (levels.size > 1) Sparkline(
        levels.map { it.toFloat() }, (levels.min() - 3).toFloat(), (levels.max() + 3).toFloat(), AntTheme.accent.accent,
        Modifier.fillMaxWidth().padding(vertical = 8.dp).height(48.dp),
    )
}

@Composable
private fun DjiDetails(d: DjiDrone, me: Pair<Double, Double>?, now: Long) {
    val f = d.flight?.last
    fun coordinates(lat: Double, lon: Double) = "%.5f, %.5f".format(Locale.ROOT, lat, lon)
    fun fromMe(lat: Double, lon: Double) = me?.let { S(R.string.from_you, droneDistance(RemoteId.distanceM(it.first, it.second, lat, lon))) }
    fun fromDrone(lat: Double, lon: Double) = f?.lat?.let { S(R.string.from_the_drone, droneDistance(RemoteId.distanceM(it, f.lon!!, lat, lon))) }
    d.flight?.let { InfoRow(S(R.string.id_serial), it.serial) }
    if (f != null) {
        // A number no source agrees on is given as it is.
        InfoRow(S(R.string.model), f.model ?: "#${f.product}")
        InfoRow(S(R.string.status), if (f.inAir) S(R.string.status_airborne) else if (f.motorsOn) S(R.string.motors_running) else S(R.string.status_ground))
        if (f.lat != null) {
            InfoRow(S(R.string.drone_position), coordinates(f.lat, f.lon!!))
            if (me != null) InfoRow(S(R.string.distance), "${droneDistance(RemoteId.distanceM(me.first, me.second, f.lat, f.lon))} · ${RemoteId.bearingDeg(me.first, me.second, f.lat, f.lon).roundToInt()}°")
        }
        f.heightM?.let { InfoRow(S(R.string.height_above_takeoff), "${fmt(it, 1)} m") }
        f.altitudeM?.let { InfoRow(S(R.string.altitude), "${fmt(it)} m") }
        InfoRow(S(R.string.speed), kmh(f.speedMs))
        InfoRow(S(R.string.vertical_speed), "%+.1f m/s".format(Locale.getDefault(), f.upMs))
        InfoRow(S(R.string.drone_heading), "${f.headingDeg.roundToInt() % 360}°")
        if (f.pilotLat != null) InfoRow(S(R.string.drone_pilot), (listOfNotNull(fromMe(f.pilotLat, f.pilotLon!!), fromDrone(f.pilotLat, f.pilotLon)) + coordinates(f.pilotLat, f.pilotLon)).joinToString("\n"))
        if (f.homeLat != null) InfoRow(S(R.string.drone_home_point), (listOfNotNull(fromMe(f.homeLat, f.homeLon!!), fromDrone(f.homeLat, f.homeLon)) + coordinates(f.homeLat, f.homeLon)).joinToString("\n"))
    } else if (d.encrypted) InfoRow(S(R.string.identification), S(R.string.dji_id_encrypted))
    d.spacingKHz?.let { InfoRow(S(R.string.dji_generation), generation(it)) }
    InfoRow(S(R.string.signal), "${quality(d.snrDb)} · ${S(R.string.db_above_the_noise, fmt(d.snrDb))}")
    InfoRow(S(R.string.frequency), "${fmt(d.lastMhz, if (d.lastLink == null) 1 else 0)} MHz")
    d.lastLink?.last?.widthMHz?.takeIf { it > 0 }?.let { InfoRow(S(R.string.width), "≈ ${fmt(it)} MHz") }
    d.id?.frequencies?.takeIf { it.size > 1 }?.let { l -> InfoRow(S(R.string.frequencies_used), l.joinToString(" · ") { fmt(it, 1) }) }
    Seen(d.firstSeenMs, d.lastSeenMs, d.levels, now)
}

@Composable
private fun DjiControlDetails(r: DjiRc, now: Long) {
    InfoRow(S(R.string.dji_generation), generation(r.spacingKHz))
    InfoRow(S(R.string.signal), "${quality(r.snrDb)} · ${S(R.string.db_above_the_noise, fmt(r.snrDb))}")
    InfoRow(S(R.string.last_frequency), "${fmt(r.lastMhz)} MHz")
    InfoRow(S(R.string.width), "≈ ${fmt(r.widthMHz, 1)} MHz")
    InfoRow(S(R.string.frequencies_used), S(R.string.frequency_hopping, r.channels))
    Seen(r.firstSeenMs, r.lastSeenMs, r.levels, now)
}

@Composable
private fun ControlDetails(l: RcLink, now: Long) {
    InfoRow(S(R.string.signal), "${quality(l.levelDb)} · ${S(R.string.db_above_the_noise, fmt(l.levelDb))}")
    InfoRow(S(R.string.rate), S(R.string.packets_s, fmt(l.rateHz)))
    InfoRow(S(R.string.width), "${fmt(l.bandwidthKHz)} kHz")
    InfoRow(S(R.string.packet_duration), if (l.packetUs < 1000) "${fmt(l.packetUs)} µs" else "${fmt(l.packetUs / 1000, 1)} ms")
    InfoRow(S(R.string.frequencies_used), S(R.string.frequency_hopping, l.channels))
    Seen(l.firstSeenMs, l.lastSeenMs, l.levels, now)
    Text(S(R.string.signature_verified), Modifier.padding(top = 4.dp, bottom = 4.dp), style = rf(13, 18, 600), color = AntTheme.accent.accent)
    l.checks.forEach { ch ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(Sym.Check, size = 18.dp, tint = AntTheme.accent.accent)
            Text(ch, style = rf(13, 18))
        }
    }
}

@Composable
private fun FpvDetails(c: FpvController, d: AnalogDrone, device: SdrDevice?, now: Long) {
    val watched = c.running && c.watching?.let { kotlin.math.abs(it.mhz - d.channel.mhz) < 12 } == true
    if (!watched && !d.lost && device != null) Box(Modifier.padding(bottom = 10.dp)) {
        ToolButtons(ToolButton(S(R.string.watch_the_video), Sym.Videocam, BtnKind.OutlineOnSurface) { c.watch(device, d.channel) })
    }
    InfoRow(S(R.string.signal), "${fmt(d.levelDb)} dBFS")
    InfoRow(S(R.string.sync_quality), "${fmt(d.syncQuality * 100)} %")
    d.standard?.let { InfoRow(S(R.string.type), it) }
    Seen(d.firstSeenMs, d.lastSeenMs, d.levels, now)
}

/** The picture of the drone watched. */
@Composable
private fun VideoCard(c: FpvController) {
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val tick = c.frameTick // redraw with each new picture
            val img = c.frame
            Box(Modifier.pictureFit(4f / 3f).clip(RoundedCornerShape(16.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                if (img != null && tick >= 0) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawImage(img, IntOffset.Zero, IntSize(FpvController.PIC_W, FpvController.PIC_H), IntOffset.Zero, IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Medium)
                    }
                } else Text(S(R.string.looking_for_the_picture), style = rf(13, 18), color = Color.White.copy(alpha = 0.7f))
            }
            ToolButtons(ToolButton(S(R.string.close_the_video), Sym.Close, BtnKind.OutlineOnSurface) { c.backToScan() })
        }
    }
}

/** The bands and the gains, closed until asked for. */
@Composable
private fun ReceptionCard(c: FpvController) {
    var open by rememberSaveable { mutableStateOf(false) }
    SectionCard(padding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Symbol(Sym.Tune, size = 22.dp, tint = cs.onSurfaceVariant)
            Text(S(R.string.settings), Modifier.weight(1f), style = rf(14, 20, 600))
            Text(if (c.band == 0) "${S(R.string.bands)} · ${bandName(0)}" else bandName(c.band), style = rf(13, 18), color = cs.onSurfaceVariant)
            Symbol(Sym.ChevronRight, Modifier.rotate(if (open) 90f else 0f), size = 22.dp, tint = cs.onSurfaceVariant)
        }
        AppearSection(open) {
            Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    c.filter.bands.forEach { b -> AntFilterChip(bandName(b), c.band == b, { c.listenTo(b) }) }
                }
                GainSettings(c.gain) { c.applyGains() }
            }
        }
    }
}
