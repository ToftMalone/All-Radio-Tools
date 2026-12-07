package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.GainProfile
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.Uplink
import com.allnetworktools.data.sdr.UplinkBand
import com.allnetworktools.data.sdr.UplinkBandStat
import com.allnetworktools.data.sdr.UplinkSweep
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.S
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope

/** The frequencies each kind of radio reaches, for the band list before it is opened. */
internal fun uplinkReach(kind: SdrKind?): LongRange = when (kind) {
    SdrKind.RtlSdr -> 24_000_000L..1_766_000_000L
    SdrKind.Airspy -> 24_000_000L..1_750_000_000L
    SdrKind.Pluto -> 70_000_000L..6_000_000_000L
    else -> 1_000_000L..6_000_000_000L
}

/**
 * Phones, trackers with a SIM card and GSM bugs transmitting nearby: the uplink bands swept a step at a time, each step's
 * bursts counted against its quiet floor ([UplinkSweep], after OnAir's uplink activity meter). Energy only: nothing is
 * decoded. Kept in memory for the session only.
 */
class UplinkController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = GainProfile.Pulsed), "sdr-uplink") {
    /** The bands to sweep, by name: the ones of the Americas only there. */
    var chosen by mutableStateOf(
        Uplink.bands.map { it.name }.filter { Locale.getDefault().country in AMERICAS || it !in Uplink.americasOnly }.toSet(),
    )
    var stats by mutableStateOf<List<UplinkBandStat>>(emptyList())
        private set
    var scanningBand by mutableStateOf<String?>(null)
        private set
    var scanningHz by mutableLongStateOf(0L)
        private set

    private var kind: SdrKind? = null
    private var pending: UplinkSweep? = null

    /** A wider span sweeps faster: 10 MS/s on a HackRF, 5 on a PlutoSDR, 2.4 on the others. */
    override val sampleRate: Int get() = when (kind) { SdrKind.HackRf -> 10_000_000; SdrKind.Pluto -> 5_000_000; else -> 2_400_000 }

    override fun tuneHz(): Long {
        val reach = uplinkReach(kind)
        val sweep = UplinkSweep(sampleRate, Uplink.bands.filter { it.name in chosen }, reach.first, reach.last)
        pending = sweep
        return sweep.firstHz ?: 900_000_000L
    }

    fun startOn(device: SdrDevice) {
        kind = device.kind
        start(device)
    }

    override fun newSink(): SdrSink {
        val sweep = pending ?: UplinkSweep(sampleRate, Uplink.bands.filter { it.name in chosen }, uplinkReach(kind).first, uplinkReach(kind).last)
        pending = null
        // After a retune, what the radio still hands over is from the step before: dropped until the new one has settled.
        val retunedAt = AtomicLong(1)
        var awaiting = false
        var lastGain = gainKey()
        post { stats = sweep.snapshot(); scanningBand = sweep.currentBand?.name; scanningHz = sweep.currentHz ?: 0L }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (awaiting) {
                    val t = retunedAt.get()
                    if (t == 0L || System.nanoTime() - t < SETTLE_NS) return
                    awaiting = false
                }
                // The floors learned at another gain no longer hold.
                val g = gainKey()
                if (g != lastGain) { lastGain = g; sweep.resetFloors() }
                val next = sweep.feed(buf, len) ?: return
                awaiting = true
                retunedAt.set(0)
                retune(next) { retunedAt.set(System.nanoTime()) }
            }

            override fun tick(nowMs: Long) {
                val list = sweep.snapshot()
                val band = sweep.currentBand?.name
                val hz = sweep.currentHz ?: 0L
                post { stats = list; scanningBand = band; scanningHz = hz }
            }
        }
    }

    private fun gainKey() = gain.lna * 10_000 + gain.vga * 10 + (if (gain.ampOn) 1 else 0)

    internal fun setForTest(list: List<UplinkBandStat>, band: String, hz: Long) { stats = list; scanningBand = band; scanningHz = hz; markRunningForTest() }

    companion object {
        private const val SETTLE_NS = 80_000_000L
        private val AMERICAS = setOf("US", "CA", "MX", "BR", "AR", "CL", "CO", "PE", "VE", "EC", "BO", "PY", "UY", "GT", "CR", "PA", "DO", "PR", "HN", "SV", "NI", "CU", "JM")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UplinkTool(vm: MainViewModel) {
    val c = vm.tools.uplink
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val airplane by vm.airplane.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val reach = uplinkReach(device?.kind)
    fun reachable(b: UplinkBand) = minOf(b.hiHz, reach.last) - maxOf(b.loHz, reach.first) > 0
    val shown = c.stats.ifEmpty {
        Uplink.bands.filter { it.name in c.chosen && reachable(it) }.map { UplinkBandStat(it, 0.0, 0.0, null, null, emptyList(), 0) }
    }
    val busy = shown.count { it.peakOverFloorDb != null }
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("$busy", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text("/ ${shown.size} " + S(R.string.uplink_bands_busy), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            val band = c.scanningBand
            Text(
                if (c.running && band != null) S(R.string.uplink_scanning, band, mhz(c.scanningHz)) else S(R.string.uplink_subtitle),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.uplink_sweeping), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        if (!airplane) {
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Airplane, size = 22.dp, tint = AntTheme.net.fair)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(S(R.string.uplink_airplane), style = rf(13, 18))
                        AntFilterChip(S(R.string.uplink_airplane_button), false, { actions.openAirplaneSettings() })
                    }
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null && c.chosen.isNotEmpty()) { d?.let(c::startOn) }
        val tab = ToolTabRow("UplinkTool0", map = false)
        if (tab == ToolTab.Main) {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                shown.forEachIndexed { i, st ->
                    if (i > 0) Hairline()
                    BandRow(st, c.running || c.starting)
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.uplink_bands), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Uplink.bands.forEach { b ->
                            val on = b.name in c.chosen
                            AntFilterChip(b.name, on && reachable(b), {
                                if (reachable(b) && !c.running && !c.starting) c.chosen = if (on) c.chosen - b.name else c.chosen + b.name
                            }, trailing = if (reachable(b)) null else "—")
                        }
                    }
                    if (Uplink.bands.any { !reachable(it) }) Text(S(R.string.uplink_out_of_reach), style = rf(12, 16), color = cs.onSurfaceVariant)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.uplink_how) + " " + S(R.string.receive_only), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

private fun mhz(hz: Long) = "%.1f".format(Locale.getDefault(), hz / 1e6)

/** One band: what its busiest step showed on the last pass, and the busy share of the passes before. */
@Composable
private fun BandRow(st: UplinkBandStat, running: Boolean) {
    val over = st.peakOverFloorDb
    val strength = over?.let { if (it >= 30) AntTheme.net.poor else if (it >= 15) AntTheme.net.fair else AntTheme.net.good }
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Symbol(Sym.CellTower, size = 20.dp, tint = strength ?: AntTheme.accent.accent)
            Text(st.band.name, Modifier.weight(1f), style = rf(15, 20, 600))
            Text("${st.band.loHz / 1_000_000}–${st.band.hiHz / 1_000_000} MHz", style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
        }
        Text(
            when {
                over != null -> S(R.string.uplink_activity, "%.0f".format(Locale.getDefault(), st.burstsPerSec), "%.0f".format(Locale.getDefault(), st.dutyPct), "%.0f".format(Locale.getDefault(), over)) +
                    " · " + S(if (over >= 30) R.string.uplink_strong else if (over >= 15) R.string.uplink_medium else R.string.uplink_weak) +
                    (st.peakHz?.let { " · ≈\u00A0${mhz(it)}\u00A0MHz" } ?: "")
                st.passes > 0 -> S(R.string.uplink_quiet)
                running -> S(R.string.uplink_waiting)
                else -> S(R.string.uplink_not_yet)
            },
            style = rf(13, 18, tnum = true), color = if (over != null) cs.onSurface else cs.onSurfaceVariant,
        )
        if (st.history.isNotEmpty()) {
            val bar = strength ?: AntTheme.accent.accent
            val track = cs.surfaceContainerHighest
            Canvas(Modifier.fillMaxWidth().height(18.dp)) {
                val n = 60
                val w = size.width / n
                for (k in 0 until n) {
                    val v = st.history.getOrNull(st.history.size - n + k)
                    val h = if (v == null) 0f else (v / 25f).coerceIn(0.08f, 1f) * size.height
                    drawRoundRect(if (v != null && v > 0f) bar else track, Offset(k * w + 1, size.height - h), Size(w - 2, h), CornerRadius(2f))
                }
            }
        }
    }
}
