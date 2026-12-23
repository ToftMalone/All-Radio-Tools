package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.IridiumHeard
import com.allnetworktools.data.sdr.IridiumReceiver
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.S
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope

/** A satellite as its last ring alert told it. */
data class IridiumSat(val id: Int, val beam: Int, val lat: Double, val lon: Double, val altKm: Double, val lastMs: Long, val alerts: Int)

/**
 * Iridium at 1.6 GHz: the satellites overhead from their ring alerts (number, spot beam, position), the network's own
 * time from the broadcast frames, and pager messages. Voice and data slots are only counted.
 */
class IridiumController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(24, 32, 40), 40, listOf(30, 40, 50), 40, amp = true), "sdr-iridium") {
    var sats by mutableStateOf<List<IridiumSat>>(emptyList())
        private set
    var counts by mutableStateOf<Map<String, Int>>(emptyMap())
        private set
    var iridiumTime by mutableStateOf<Double?>(null)
        private set
    var messages by mutableStateOf<List<Pair<Long, String>>>(emptyList())
        private set

    override val sampleRate = IridiumReceiver.SAMPLE_RATE
    override val free = FreeFrequency(IridiumReceiver.CENTER_HZ)
    override fun tuneHz() = free.nominalHz

    override fun newSink(): SdrSink {
        sats = emptyList(); counts = emptyMap(); iridiumTime = null; messages = emptyList()
        val got = ArrayList<IridiumHeard>()
        val rx = IridiumReceiver(free.effectiveHz) { synchronized(got) { got += it } }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                if (add.isNotEmpty()) post { add.forEach { apply(it, nowMs) } }
            }
        }
    }

    private fun apply(h: IridiumHeard, nowMs: Long) {
        val f = h.frame
        counts = counts + (f.type to (counts[f.type] ?: 0) + 1)
        if (f.type == "IRA" && f.lat != null && f.lon != null && f.altKm != null) {
            val old = sats.firstOrNull { it.id == f.satId }
            val s = IridiumSat(f.satId, f.beamId, f.lat, f.lon, f.altKm, nowMs, (old?.alerts ?: 0) + 1)
            sats = (listOf(s) + sats.filter { it.id != f.satId }).sortedByDescending { it.lastMs }.take(MAX)
        }
        f.unixTime?.let { iridiumTime = it }
        h.message?.let { m -> messages = (listOf(nowMs to m.text) + messages).take(MAX) }
    }

    internal fun setForTest(list: List<IridiumHeard>) { list.forEachIndexed { i, h -> apply(h, 1_781_000_000_000L + i * 4_000L) }; markRunningForTest() }

    companion object { const val MAX = 60 }
}

private fun deg(v: Double, pos: String, neg: String) = "%.1f° %s".format(Locale.getDefault(), abs(v), if (v >= 0) pos else neg)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IridiumTool(vm: MainViewModel) {
    val c = vm.tools.iridium
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    val dateTime = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    PageColumn {
        HeroCard {
            Text(if (c.sats.isEmpty()) "Iridium" else S(R.string.iridium_sat_count, c.sats.size.toString()), style = rf(24, 30, 600))
            Text("${"%.2f".format(Locale.getDefault(), c.free.effectiveHz / 1e6)} MHz" + (c.iridiumTime?.let { " · " + dateTime.format(Date((it * 1000).toLong())) } ?: ""), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.iridium_listening), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("IridiumTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.counts.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.SatelliteAlt, S(R.string.iridium_none_yet), S(R.string.iridium_none_yet_body))
            else {
                if (c.sats.isNotEmpty()) SectionCard {
                    c.sats.forEachIndexed { i, s ->
                        if (i > 0) Hairline()
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Text(S(R.string.iridium_sat, s.id.toString(), s.beam.toString()), style = rf(15, 20, 600))
                            Text(
                                listOf(deg(s.lat, "N", "S"), deg(s.lon, "E", "W"), "%.0f km".format(Locale.getDefault(), s.altKm), "×${s.alerts}", time.format(Date(s.lastMs))).joinToString(" · "),
                                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (c.messages.isNotEmpty()) SectionCard {
                    Text(S(R.string.iridium_pagers), style = rf(15, 20, 600))
                    c.messages.forEach { (at, t) ->
                        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Text(t, style = rf(14, 20))
                            Text(time.format(Date(at)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                        }
                    }
                }
                SectionCard {
                    Text(S(R.string.iridium_frames), style = rf(15, 20, 600))
                    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        c.counts.entries.sortedByDescending { it.value }.forEach { (k, v) -> Text("$k ×$v", style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant) }
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            NoteCard(S(R.string.iridium_how))
        }
    }
}
