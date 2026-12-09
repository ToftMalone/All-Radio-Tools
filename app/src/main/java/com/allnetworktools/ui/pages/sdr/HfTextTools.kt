package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.HfAudioFront
import com.allnetworktools.data.sdr.Navtex
import com.allnetworktools.data.sdr.NavtexMessage
import com.allnetworktools.data.sdr.NavtexReceiver
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/**
 * NAVTEX: the maritime safety broadcasts (navigational and gale warnings, forecasts, search and rescue) on 518 kHz,
 * 490 kHz and 4209.5 kHz, message by message, with the live text as it comes. Kept for the session.
 */
class NavtexController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-navtex") {
    var messages by mutableStateOf<List<NavtexMessage>>(emptyList())
        private set
    var live by mutableStateOf("")
        private set
    var locked by mutableStateOf(false)
        private set

    override val sampleRate = HfAudioFront.SAMPLE_RATE
    override val free = FreeFrequency(NavtexReceiver.FREQUENCIES.first(), 0.1, 30.0)
    override fun tuneHz() = free.nominalHz - NavtexReceiver.AUDIO_HZ.toLong() - sampleRate / 4

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        val got = ArrayList<NavtexMessage>()
        val text = StringBuilder()
        val rx = NavtexReceiver(onChar = { c, _ -> synchronized(text) { if (c != '\r') text.append(c) } }) { m -> synchronized(got) { got += m } }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                val t = synchronized(text) { text.toString().also { text.setLength(0) } }
                val lk = rx.locked
                post {
                    if (add.isNotEmpty()) messages = (add.reversed() + messages).distinctBy { it.id + it.timeMs }.take(MAX)
                    if (t.isNotEmpty()) live = (live + t).takeLast(600)
                    locked = lk
                }
            }
            override fun close() = rx.flush()
        }
    }

    internal fun setForTest(list: List<NavtexMessage>, live: String) { messages = list; this.live = live; locked = true; markRunningForTest() }

    fun text(): String = messages.joinToString("\n\n") { "ZCZC ${it.id}\n${it.text}\nNNNN" }

    companion object { const val MAX = 200 }
}

@Composable
fun navtexSubject(b2: Char): String = S(
    when (Navtex.subject(b2)) {
        0 -> R.string.navtex_s_nav; 1 -> R.string.navtex_s_gale; 2 -> R.string.navtex_s_ice; 3 -> R.string.navtex_s_sar
        4 -> R.string.navtex_s_forecast; 5 -> R.string.navtex_s_pilot; 6 -> R.string.navtex_s_navaid; 7 -> R.string.navtex_s_none
        else -> R.string.navtex_s_other
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NavtexTool(vm: MainViewModel) {
    val c = vm.tools.navtex
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val time = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    if (c.messages.isNotEmpty()) TopBarAction(Sym.Download) {
        val t = c.text()
        actions.saveFile("navtex-${Export.stamp(System.currentTimeMillis())}.txt", "text/plain") { t.toByteArray() }
    }
    PageColumn {
        HeroCard {
            Text(if (c.messages.isEmpty()) "NAVTEX" else P(R.plurals.p_messages, c.messages.size, c.messages.size), style = rf(24, 30, 600))
            Text("${"%.1f".format(Locale.getDefault(), c.free.effectiveHz / 1e3)} kHz", style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.locked -> HeroChip(S(R.string.navtex_locked), AntTheme.net.good, blink = true)
                    c.running -> HeroChip(S(R.string.navtex_waiting), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("NavtexTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.live.isNotBlank()) SectionCard {
                Text(
                    c.live.takeLast(240), Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerLow).padding(10.dp),
                    fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp, color = cs.onSurfaceVariant, maxLines = 4,
                )
            }
            if (c.messages.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Boat, S(R.string.navtex_none_yet), S(R.string.navtex_none_yet_body))
            else SectionCard {
                c.messages.forEachIndexed { i, m ->
                    if (i > 0) Hairline()
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${m.id} · ${navtexSubject(m.subject)}", Modifier.weight(1f), style = rf(15, 20, 600))
                            if (!m.complete) Text(S(R.string.navtex_cut), style = rf(12, 16, 600), color = AntTheme.net.fair)
                        }
                        Text(
                            listOfNotNull(S(R.string.navtex_station, m.station.toString()), time.format(Date(m.timeMs)), if (m.errors > 0) P(R.plurals.p_navtex_errors, m.errors, m.errors) else null).joinToString(" · "),
                            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                        )
                        SelectionContainer { Text(m.text, Modifier.padding(top = 6.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp) }
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NavtexReceiver.FREQUENCIES.forEach { hz -> AntFilterChip("${"%.1f".format(Locale.getDefault(), hz / 1e3)} kHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) }) }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            HowCard(S(R.string.navtex_how))
        }
    }
}
