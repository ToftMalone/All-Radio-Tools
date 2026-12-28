package com.allnetworktools.ui.pages.cell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.Page
import com.allnetworktools.R
import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellRepository
import com.allnetworktools.data.PermGroup
import com.allnetworktools.data.RadioTech
import com.allnetworktools.data.SimInfo
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.BlinkDot
import com.allnetworktools.ui.components.CardHeader
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.IconChip
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.LiveChart
import com.allnetworktools.ui.components.MetricTile
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SignalGauge
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.TextAction
import com.allnetworktools.ui.components.TileGrid
import com.allnetworktools.ui.components.fadeUp
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.wifi.prefixToMask
import com.allnetworktools.ui.pages.wifi.rateLabel
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.util.S
import com.allnetworktools.util.fmt
import com.allnetworktools.util.of
import com.allnetworktools.util.quality

data class QualitySpec(val key: String, val unit: String, val min: Float, val max: Float, val good: Float, val fair: Float)

val RsrpSpec = QualitySpec("RSRP", "dBm", -140f, -44f, -90f, -105f)
val RsrqSpec = QualitySpec("RSRQ", "dB", -20f, -3f, -10f, -15f)
val SinrSpec = QualitySpec("SINR", "dB", -5f, 30f, 13f, 0f)
val RssiSpec = QualitySpec("RSSI", "dBm", -110f, -50f, -70f, -85f)

@Composable
fun qualityColor(v: Int?, spec: QualitySpec): Color =
    if (v == null) cs.outline else AntTheme.net.of(quality(v.toFloat(), spec.good, spec.fair))

fun groupDigits(v: Long): String = fmt(v)

/** Gauge and chart range of the serving RSRP, dBm. */
private const val RSRP_FLOOR = -140f
private const val RSRP_CEILING = -60f

/** In words, like the Wi-Fi gauge's: excellent above −80 dBm, then the thresholds of [RsrpSpec]. */
@Composable
fun rsrpQualityLabel(rsrp: Int?): String = when {
    rsrp == null -> S(R.string.unavailable)
    rsrp >= -80 -> S(R.string.excellent)
    else -> quality(rsrp.toFloat(), RsrpSpec.good, RsrpSpec.fair).label
}

/** A modem rate estimate in Mb/s: one decimal under 10. */
private fun mbps(kbps: Int): String = (kbps / 1000.0).let { fmt(it, if (it < 10) 1 else 0) }

/** MHz with a decimal only when the frequency is not a whole number (806, 2 112,4, 3 550). */
private fun mhz(v: Double): String = fmt(v, if (kotlin.math.abs(v - Math.round(v)) < 0.05) 0 else 1)

private fun widthMhz(khz: Int): String = fmt(khz / 1000.0, if (khz % 1000 == 0) 0 else 1)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CellDashboard(vm: MainViewModel) {
    val ui by vm.cell.collectAsStateWithLifecycle()
    val link by vm.cellLink.collectAsStateWithLifecycle()
    val sims by vm.sims.collectAsStateWithLifecycle()
    val perms by vm.permissions.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val roles = AntTheme.net.cell
    val settings = AntTheme.settings
    val s = ui.state
    val serving = s?.serving
    val width = serving?.bandwidthKhz ?: s?.servingBandwidthsKhz?.firstOrNull()
    val l = link
    val hero = @Composable {
        CompositionLocalProvider(LocalContentColor provides roles.onContainer) {
            Column(Modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(roles.container).padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(s?.operator ?: S(R.string.carrier), style = gs(28, 34, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${if (s?.voiceAndData != false) S(R.string.data_calls) else S(R.string.data)} · ${if (s?.roaming == true) S(R.string.roaming) else S(R.string.not_roaming)}",
                            Modifier.graphicsLayer { alpha = 0.85f }, style = rf(14, 20),
                        )
                    }
                    Symbol(CellRepository.barsIcon(s?.signalLevel ?: 0), size = 28.dp, filled = true, tint = roles.accent)
                }
                FlowRow(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    s?.techLabel?.takeIf { it != "—" }?.let { IconChip(Sym.CellTower, it, roles.accent) }
                    serving?.band?.let { IconChip(Sym.Antenna, it, roles.accent) }
                    width?.let { IconChip(Sym.SwapCalls, "${widthMhz(it)} MHz", roles.accent) }
                    s?.simSlot?.let { IconChip(Sym.SimCard, "SIM $it", roles.accent) }
                }
                val rsrp = serving?.rsrp
                SignalGauge(
                    value = rsrp?.toFloat(), color = roles.accent, track = cs.surface,
                    label = "dBm · ${rsrpQualityLabel(rsrp)}", display = rsrp?.let { fmt(it) } ?: "—",
                    range = RSRP_FLOOR..RSRP_CEILING,
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 18.dp),
                )
            }
        }
    }
    val live = @Composable {
        SectionCard {
            CardHeader(S(R.string.live_signal)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BlinkDot(cs.error, 8.dp, 1200)
                    Text(rateLabel(settings.refreshSeconds), style = rf(12, 16), color = cs.onSurfaceVariant)
                }
            }
            // Without RSRP (2G/3G, no service) the history is empty rather than a frozen curve under an Unavailable gauge.
            LiveChart(if (serving?.rsrp == null) emptyList() else ui.history, RSRP_FLOOR, RSRP_CEILING, 20f, roles.accent, Modifier.padding(top = 10.dp), capacity = 60, morphMs = settings.refreshMillis.toInt())
        }
        TileGrid(
            listOf(
                Triple(Sym.Upload, S(R.string.tx_link), l?.upKbps?.let(::mbps) ?: "—") to "Mb/s",
                Triple(Sym.Download, S(R.string.rx_link), l?.downKbps?.let(::mbps) ?: "—") to "Mb/s",
                Triple(Sym.GraphicEq, S(R.string.frequency), serving?.downlinkMhz?.let(::mhz) ?: "—") to "MHz",
                Triple(Sym.Tag, listOfNotNull(S(R.string.channel_3), serving?.arfcnLabel).joinToString(" · "), serving?.arfcn?.toString() ?: "—") to
                    // A 6-digit NR-ARFCN leaves no room for the width in a half tile: the chip and the cell list show it.
                    (width?.takeIf { (serving?.arfcn ?: 0) < 100_000 }?.let { "· ${widthMhz(it)} MHz" } ?: ""),
            ),
        ) { (t, unit), mod -> MetricTile(t.second, t.third, unit, t.first, mod) }
    }
    val identity = @Composable {
        InfoList(
            S(R.string.cell_identity), roles.accent,
            trailing = { TextAction(S(R.string.detail), { vm.navigate { it.copy(page = Page.ToolPage(Tool.CellDetail, "serving")) } }, color = roles.accent) },
        ) {
            if (serving?.cellId == null && !perms.location) {
                Hairline()
                TextAction(S(R.string.allow_location_to_read_the_identifiers), { actions.request(PermGroup.Location) }, color = roles.accent, trailingIcon = null)
            }
            CellIdentityRows(serving)
            InfoRow(S(R.string.band), serving?.band ?: "—")
            width?.let { InfoRow(S(R.string.width), "${widthMhz(it)} MHz") }
            InfoRow(S(R.string.roaming_2), if (s?.roaming == true) S(R.string.yes) else S(R.string.no))
        }
        // The Wi-Fi dashboard's roaming card shows only when there is something to show; so does the SIM list, with two SIMs.
        if (sims.size > 1) SimsCard(sims)
    }
    val network = @Composable {
        InfoList(S(R.string.ip_network), roles.accent) {
            InfoRow("IPv4", l?.ipv4 ?: "—", l?.ipv4?.let { { actions.copy("IPv4", it) } })
            l?.prefix?.let { InfoRow(S(R.string.mask), "${prefixToMask(it)} (/$it)") }
            // A point-to-point modem link routes without a gateway address: its interface stands in for it.
            InfoRow(S(R.string.gateway), l?.gateway ?: l?.gatewayInterface ?: "—", l?.gateway?.let { { actions.copy(S(R.string.gateway), it) } })
            InfoRow("DNS", l?.dns.orEmpty().take(2).joinToString(" · ").ifEmpty { "—" })
            l?.ipv6?.let { InfoRow("IPv6", it) { actions.copy("IPv6", it) } }
        }
    }
    // Side by side, the cell's details fill the room under the gauge, as on the Wi-Fi dashboard.
    if (wideScreen) PagePanes(
        even = true,
        left = {
            hero()
            identity()
        },
        right = {
            live()
            network()
        },
    ) else PageColumn {
        hero()
        live()
        identity()
        network()
    }
}

@Composable
private fun SimsCard(sims: List<SimInfo>) {
    val roles = AntTheme.net.cell
    InfoList(S(R.string.dual_sim), roles.accent) {
        sims.forEach { sim ->
            Hairline()
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(if (sim.isDefaultData) roles.accent else cs.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) { Text(sim.slot.toString(), style = rf(14, 20, 700), color = if (sim.isDefaultData) roles.onAccent else cs.onSurface) }
                Column(Modifier.weight(1f)) {
                    Text(sim.operator, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val role = (sim.roles.ifEmpty { listOf(S(R.string.idle)) } + listOfNotNull(if (sim.embedded) "eSIM" else null)).joinToString(" · ")
                    Text(role, style = rf(12, 16), color = cs.onSurfaceVariant)
                }
                Text(sim.tech, style = rf(13, 18, 600))
                Symbol(CellRepository.barsIcon(sim.bars), size = 22.dp, filled = true, tint = roles.accent)
            }
        }
    }
}

@Composable
fun CellIdentityRows(c: CellMeasure?) {
    val nr = c?.tech == RadioTech.NR
    InfoRow(if (nr) "Cell ID (NCI)" else "Cell ID (ECI)", c?.cellId?.let(::groupDigits) ?: "—")
    InfoRow(if (nr) "gNB ID" else "eNB ID", c?.nodeId?.let(::groupDigits) ?: "—")
    InfoRow("PCI", c?.pci?.toString() ?: "—")
    InfoRow("TAC", c?.tac?.let { fmt(it) } ?: "—")
    InfoRow("MCC / MNC", if (c?.mcc != null) "${c.mcc} / ${c.mnc}" else "—")
}
