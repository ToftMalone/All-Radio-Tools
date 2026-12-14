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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import com.allnetworktools.data.sdr.WisunHeard
import com.allnetworktools.data.sdr.WisunReceiver

/**
 * Wi-SUN FAN: the smart meters, street lights and border routers of a 868 MHz mesh, every channel of a 1.7 MHz slice
 * at once. PAN advertisements give the network's name and size; the other frames show who talks, encrypted or not.
 * Kept for the session.
 */
class WisunController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-wisun") {
    var frames by mutableStateOf<List<Pair<Long, WisunHeard>>>(emptyList())
        private set
    var spacing by mutableIntStateOf(100_000)

    override val sampleRate = WisunReceiver.SAMPLE_RATE
    override val free = FreeFrequency(866_000_000L, 100.0, 1000.0)
    override fun tuneHz() = free.nominalHz

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    val networks: List<String> get() = frames.mapNotNull { it.second.frame.netName }.distinct()

    override fun newSink(): SdrSink {
        val got = ArrayList<WisunHeard>()
        val rx = WisunReceiver(free.effectiveHz, spacing) { synchronized(got) { got += it } }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                if (add.isNotEmpty()) post { frames = (add.reversed().map { nowMs to it } + frames).take(MAX) }
            }
        }
    }

    internal fun setForTest(list: List<WisunHeard>) { frames = list.map { 0L to it }; markRunningForTest() }

    companion object { const val MAX = 300 }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WisunTool(vm: MainViewModel) {
    val c = vm.tools.wisun
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    PageColumn {
        HeroCard {
            Text(if (c.frames.isEmpty()) "Wi-SUN" else P(R.plurals.p_messages, c.frames.size, c.frames.size), style = rf(24, 30, 600))
            Text(c.networks.joinToString(", ").ifEmpty { "${"%.1f".format(Locale.getDefault(), c.free.effectiveHz / 1e6)} MHz" }, style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.wisun_listening), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("WisunTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.frames.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Hub, S(R.string.wisun_none_yet), S(R.string.wisun_none_yet_body))
            else SectionCard {
                c.frames.forEachIndexed { i, (at, h) ->
                    if (i > 0) Hairline()
                    val f = h.frame
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(listOfNotNull(f.kind, f.netName?.let { "\"$it\"" }).joinToString(" · "), style = rf(15, 20, 600))
                        Text(
                            listOfNotNull(
                                if (f.src != 0L) "%016X".format(f.src) else null, f.panId.takeIf { it >= 0 }?.let { "PAN %04X".format(it) },
                                f.panSize.takeIf { it >= 0 }?.let { S(R.string.wisun_pan_size, it.toString()) },
                                "%.1f MHz".format(Locale.getDefault(), h.hz / 1e6), "${h.bitRate / 1000} kbit/s", time.format(Date(at)),
                            ).joinToString(" · "),
                            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                        )
                        Text(listOfNotNull(if (f.secured) S(R.string.lpwan_encrypted) else null, f.eap, f.ies.joinToString(" ").ifEmpty { null }).joinToString(" · "), style = rf(12, 16), color = cs.onSurfaceVariant)
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(864_000_000L, 866_000_000L, 868_000_000L, 870_900_000L).forEach { hz -> AntFilterChip("${"%.1f".format(Locale.getDefault(), hz / 1e6)} MHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) }) }
                    }
                    Text(S(R.string.wisun_spacing), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(100_000, 200_000).forEach { s -> AntFilterChip("${s / 1000} kHz", c.spacing == s, { if (c.spacing != s && !c.starting) { c.restartWith(device) { c.spacing = s } } }) }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            HowCard(S(R.string.wisun_how))
        }
    }
}
