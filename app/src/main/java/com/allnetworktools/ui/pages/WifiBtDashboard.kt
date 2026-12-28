package com.allnetworktools.ui.pages

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.AdvChannel
import com.allnetworktools.data.BandAnalyzer
import com.allnetworktools.data.BandMap
import com.allnetworktools.data.ChannelLoad
import com.allnetworktools.data.CoexFactor
import com.allnetworktools.data.CoexLevel
import com.allnetworktools.data.CoexScore
import com.allnetworktools.data.DualDevice
import com.allnetworktools.data.DualRadio
import com.allnetworktools.data.Wardrive
import com.allnetworktools.data.bandOf
import com.allnetworktools.ui.components.CardHeader
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.IconChip
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SignalGauge
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.fadeUp
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Motion
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import com.allnetworktools.util.fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The dashboard of the Wi-Fi + Bluetooth pair: how well Bluetooth gets on with the Wi-Fi around (a score out of 100 and
 * what lowers it), the 2.4 GHz band they share as a map, and the devices heard on both radios.
 */
@Composable
fun WifiBtDashboard(vm: MainViewModel) {
    val wifi by vm.wifi.collectAsStateWithLifecycle()
    val scan by vm.wifiScan.collectAsStateWithLifecycle()
    val bt by vm.bluetooth.collectAsStateWithLifecycle()
    val ble by vm.ble.collectAsStateWithLifecycle()
    // Fresh scans while the page is open, as often as Android allows (4 every 2 minutes).
    LaunchedEffect(Unit) {
        while (true) {
            val ok = vm.startWifiScan()
            delay(if (ok) 30_000 else (vm.wifiThrottledUntil.value - SystemClock.elapsedRealtime()).coerceAtLeast(5_000))
        }
    }
    val conn = wifi.connection
    val map = remember(scan, conn?.frequency, conn?.bssid) { BandAnalyzer.map(scan.orEmpty(), conn?.frequency, conn?.bssid) }
    val score = remember(map, bt.connected) { BandAnalyzer.score(map, bt.connected) }
    val context = LocalContext.current
    val dual by produceState(emptyList<DualDevice>(), scan, bt.bonded, ble) {
        value = withContext(Dispatchers.Default) {
            val oui = Wardrive.oui(context)
            DualRadio.find(scan.orEmpty(), bt.bonded, ble) { runCatching { oui.vendor(it) }.getOrNull() }
        }
    }
    PagePanes(
        even = true,
        left = {
            CoexHero(score, map, conn?.frequency, bt.connected.size)
            CoexFactors(score, map)
        },
        right = {
            BandMapCard(map)
            DualCard(dual)
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CoexHero(score: CoexScore, map: BandMap, phoneFreq: Int?, links: Int) {
    val roles = AntTheme.net.wifiBt
    val net = AntTheme.net
    val tint = when (score.level) {
        CoexLevel.Good -> net.good
        CoexLevel.Fair -> net.fair
        CoexLevel.Poor -> net.poor
    }
    CompositionLocalProvider(LocalContentColor provides roles.onContainer) {
        Column(Modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(roles.container).padding(20.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(S(R.string.wb_hero_title), style = gs(26, 32, 500))
                    Text(S(R.string.wb_hero_subtitle), style = rf(14, 20))
                }
                Symbol(Sym.DirectionsCar, size = 28.dp, filled = true, tint = roles.accent)
            }
            FlowRow(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IconChip(
                    Sym.Wifi,
                    if (phoneFreq == null || phoneFreq <= 0) S(R.string.wb_chip_no_wifi) else S(R.string.wb_chip_wifi, bandOf(phoneFreq).label),
                    roles.accent,
                )
                IconChip(Sym.WifiChannel, P(R.plurals.p_wb_networks24, map.blocks.size, map.blocks.size), roles.accent)
                IconChip(Sym.Bluetooth, P(R.plurals.p_wb_links, links, links), roles.accent)
            }
            SignalGauge(
                value = score.score.toFloat(), color = tint, track = cs.surface,
                label = S(
                    when (score.level) {
                        CoexLevel.Good -> R.string.wb_level_good
                        CoexLevel.Fair -> R.string.wb_level_fair
                        CoexLevel.Poor -> R.string.wb_level_poor
                    },
                ),
                display = score.score.toString(), range = 0f..100f,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 18.dp),
            )
        }
    }
}

@Composable
private fun CoexFactors(score: CoexScore, map: BandMap) {
    val net = AntTheme.net
    SectionCard {
        CardHeader(S(R.string.wb_factors_title))
        Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (score.factors.isEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Symbol(Sym.Check, size = 22.dp, tint = net.good)
                    Text(S(R.string.wb_no_factor), Modifier.weight(1f), style = rf(14, 20), color = cs.onSurfaceVariant)
                }
            }
            score.factors.forEach { f ->
                val (icon, text) = when (f) {
                    is CoexFactor.PhoneOn24 -> Sym.Wifi to S(if (f.audio) R.string.wb_f_phone_audio else R.string.wb_f_phone)
                    is CoexFactor.LoudNetworks -> Sym.WifiChannel to S(R.string.wb_f_loud, P(R.plurals.p_loud_networks, f.count, f.count))
                    is CoexFactor.BusyAdvertising -> Sym.Bluetooth to S(R.string.wb_f_adv, f.channels.joinToString(", "))
                    is CoexFactor.ManyLinks -> Sym.Headphones to P(R.plurals.p_wb_f_links, f.count, f.count)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                    Symbol(icon, Modifier.padding(top = 1.dp), size = 22.dp, tint = if (f.points >= 20) net.poor else net.fair)
                    Text(text, Modifier.weight(1f), style = rf(14, 20))
                    Text("−${f.points}", style = rf(14, 20, 600, tnum = true), color = if (f.points >= 20) net.poor else net.fair)
                }
            }
            val tip = when {
                map.phoneOn24 -> R.string.wb_tip_5g
                score.factors.isNotEmpty() -> R.string.wb_tip_close
                else -> null
            }
            tip?.let {
                Hairline()
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                    Symbol(Sym.Lightbulb, Modifier.padding(top = 1.dp), size = 22.dp, tint = AntTheme.net.wifiBt.accent)
                    Text(S(it), Modifier.weight(1f), style = rf(14, 20, 500))
                }
            }
        }
    }
}

private fun loadName(l: ChannelLoad) = S(
    when (l) {
        ChannelLoad.Free -> R.string.wifi_load_free
        ChannelLoad.Calm -> R.string.wifi_load_calm
        ChannelLoad.Busy -> R.string.wifi_load_busy
        ChannelLoad.Saturated -> R.string.wifi_load_saturated
    },
)

@Composable
private fun loadColor(l: ChannelLoad): Color {
    val net = AntTheme.net
    return when (l) {
        ChannelLoad.Free, ChannelLoad.Calm -> net.good
        ChannelLoad.Busy -> net.fair
        ChannelLoad.Saturated -> net.poor
    }
}

/** The 2.4 GHz band drawn from 2400 to 2483.5 MHz: the Wi-Fi networks as humps, the three advertising channels as columns. */
@Composable
private fun BandMapCard(map: BandMap) {
    val net = AntTheme.net
    val wifiColor = net.wifi.accent
    val btColor = net.bt.accent
    val own = net.wifiBt.accent
    val outline = cs.outline
    val muted = cs.onSurfaceVariant
    val grow = remember { Animatable(0f) }
    LaunchedEffect(Unit) { grow.animateTo(1f, tween(800, easing = Motion.Emphasized)) }
    val advColors = map.adv.map { loadColor(it.load) }
    SectionCard {
        CardHeader(S(R.string.wb_map_title))
        BoxWithConstraints(Modifier.padding(top = 12.dp).fillMaxWidth().height(190.dp)) {
            val density = LocalDensity.current
            val w = with(density) { maxWidth.toPx() }
            fun xOf(mhz: Double) = (w * (mhz - BandAnalyzer.BAND_LO) / (BandAnalyzer.BAND_HI - BandAnalyzer.BAND_LO)).toFloat()
            Canvas(Modifier.fillMaxWidth().height(170.dp)) {
                val base = 140.dp.toPx()
                val top = 18.dp.toPx()
                fun yOf(rssi: Int) = base - ((rssi.coerceIn(-95, -30) + 95) / 65f) * (base - top)
                // Bluetooth classic hops over 2402-2480 MHz: a band under the axis.
                drawRect(btColor.copy(alpha = 0.25f), Offset(xOf(2401.5), base + 4.dp.toPx()), Size(xOf(2480.5) - xOf(2401.5), 6.dp.toPx()))
                // The advertising channels, 2 MHz wide, coloured by how busy they are.
                map.adv.forEachIndexed { i, a ->
                    val x0 = xOf(a.mhz - 1.0)
                    val x1 = xOf(a.mhz + 1.0)
                    drawRect(advColors[i].copy(alpha = 0.22f), Offset(x0 - 3.dp.toPx(), top), Size(x1 - x0 + 6.dp.toPx(), base - top))
                    drawLine(btColor, Offset((x0 + x1) / 2, top), Offset((x0 + x1) / 2, base), 2.dp.toPx())
                }
                val g = grow.value
                map.blocks.forEach { b ->
                    val py = base + (yOf(b.rssi) - base) * g
                    val path = Path().apply {
                        moveTo(xOf(b.loMhz), base)
                        quadraticTo(xOf((b.loMhz + b.hiMhz) / 2), 2 * py - base, xOf(b.hiMhz), base)
                    }
                    val c = if (b.own) own else wifiColor
                    drawPath(path, c.copy(alpha = if (b.own) 0.22f else 0.08f))
                    drawPath(path, c.copy(alpha = if (b.own) 1f else 0.7f), style = Stroke((if (b.own) 3f else 1.5f).dp.toPx()))
                }
                drawLine(outline, Offset(0f, base), Offset(size.width, base), 1.dp.toPx())
            }
            map.adv.forEach { a ->
                Text(
                    a.number.toString(),
                    Modifier.width(28.dp).offset(x = with(density) { xOf(a.mhz.toDouble()).toDp() } - 14.dp, y = 0.dp),
                    style = rf(11, 14, 700), color = btColor, textAlign = TextAlign.Center,
                )
            }
            listOf(1, 6, 11, 13).forEach { ch ->
                Text(
                    "ch $ch",
                    Modifier.width(40.dp).offset(x = with(density) { xOf(2407.0 + 5 * ch).toDp() } - 20.dp, y = 156.dp),
                    style = rf(10, 14), color = muted, textAlign = TextAlign.Center,
                )
            }
            Text(S(R.string.wb_classic), Modifier.offset(y = 174.dp).fillMaxWidth(), style = rf(10, 14), color = btColor, textAlign = TextAlign.Center)
        }
        Text(S(R.string.wb_map_caption), Modifier.padding(top = 6.dp), style = rf(12, 16), color = muted)
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            map.adv.forEach { a -> AdvRow(a) }
        }
    }
}

@Composable
private fun AdvRow(a: AdvChannel) {
    val c = loadColor(a.load)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(Sym.Bluetooth, AntTheme.net.bt.container, AntTheme.net.bt.onContainer, 40.dp, CircleShape, 20.dp)
        Column(Modifier.weight(1f)) {
            Text(S(R.string.wb_adv_channel, a.number, a.mhz.toString()), style = rf(14, 20, 600))
            Text(
                S(R.string.wb_adv_under, a.wifiChannels.joinToString(", ")) + " · " + P(R.plurals.p_wb_over, a.networks, a.networks),
                style = rf(12, 16), color = cs.onSurfaceVariant,
            )
        }
        Text(loadName(a.load), Modifier.clip(RoundedCornerShape(8.dp)).background(c.copy(alpha = 0.16f)).padding(horizontal = 8.dp, vertical = 2.dp), style = rf(12, 16, 600), color = c)
    }
}

@Composable
private fun DualCard(list: List<DualDevice>) {
    val roles = AntTheme.net.wifiBt
    SectionCard {
        CardHeader(S(R.string.wb_dual_title)) {
            if (list.isNotEmpty()) Text(list.size.toString(), style = rf(14, 20, 600, tnum = true), color = roles.accent)
        }
        if (list.isEmpty()) {
            Text(S(R.string.wb_dual_none), Modifier.padding(top = 8.dp), style = rf(14, 20), color = cs.onSurfaceVariant)
            return@SectionCard
        }
        Text(S(R.string.wb_dual_note), Modifier.padding(top = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant)
        list.forEachIndexed { i, d ->
            if (i > 0) Hairline(Modifier.padding(top = 10.dp))
            Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LeadingIcon(Sym.Devices, roles.container, roles.onContainer, 44.dp, CircleShape, 22.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(d.btName ?: d.maker ?: d.wifiSsid, Modifier.weight(1f, fill = false), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (d.paired) {
                            Text(S(R.string.wb_paired), Modifier.clip(RoundedCornerShape(8.dp)).background(roles.container).padding(horizontal = 8.dp, vertical = 1.dp), style = rf(11, 14, 600), color = roles.onContainer)
                        }
                    }
                    d.maker?.takeIf { it != d.btName }?.let { Text(it, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    Text(S(R.string.wb_dual_wifi, d.wifiSsid, fmt(d.wifiRssi)), style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(d.wifiAddress.uppercase(), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                    Text(
                        S(R.string.wb_dual_bt, d.btAddress.uppercase()) + (d.btRssi?.let { " · ${fmt(it)} dBm" } ?: ""),
                        style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
