package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.Hfdl
import com.allnetworktools.data.sdr.HfdlDecoder
import com.allnetworktools.data.sdr.HfdlMessage
import com.allnetworktools.data.sdr.HfAudioFront
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.NoteCard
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

/** A ground station heard (its squitters or its uplinks). */
data class HfdlHeard(val gsId: Int, val khz: Int, val lastMs: Long, val count: Int)

/**
 * HFDL: the HF datalink of airliners far from land. One channel at a time: the ground stations' squitters, the
 * aircraft's logons, position reports and ACARS messages. Kept for the session.
 */
class HfdlController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-hfdl") {
    var messages by mutableStateOf<List<HfdlMessage>>(emptyList())
        private set
    var heard by mutableStateOf<List<HfdlHeard>>(emptyList())
        private set
    var bursts by mutableIntStateOf(0)
        private set
    var decoded by mutableIntStateOf(0)
        private set
    /** The station whose frequencies the settings show. */
    var stationId by mutableIntStateOf(7)

    override val sampleRate = HfAudioFront.SAMPLE_RATE
    override val free = FreeFrequency(8_942_000L, 2.0, 30.0)
    override fun tuneHz() = free.nominalHz - sampleRate / 4

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        val got = ArrayList<HfdlMessage>()
        val dec = HfdlDecoder((free.effectiveHz / 1000).toInt()) { m -> synchronized(got) { got += m } }
        val front = HfAudioFront { r, i, n -> dec.feed(r, i, n) }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = front.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                val b = dec.bursts; val g = dec.good
                post {
                    bursts = b; decoded = g
                    if (add.isNotEmpty()) add(add)
                }
            }
        }
    }

    private fun add(add: List<HfdlMessage>) {
        messages = (add.reversed() + messages).take(MAX)
        val h = heard.associateBy { it.gsId }.toMutableMap()
        for (m in add) if (m.gsId > 0 && (m.kind == HfdlMessage.Kind.Squitter || m.uplink)) {
            h[m.gsId] = HfdlHeard(m.gsId, m.freqKhz, m.timeMs, (h[m.gsId]?.count ?: 0) + 1)
        }
        heard = h.values.sortedByDescending { it.lastMs }
    }

    internal fun setForTest(list: List<HfdlMessage>) { bursts = list.size + 1; decoded = list.size; add(list); markRunningForTest() }

    fun text(): String = messages.joinToString("\n") { m ->
        listOfNotNull(
            Export.stamp(m.timeMs), "${m.freqKhz} kHz", "${m.bps} bit/s", m.kind.name, if (m.uplink) "up" else "down",
            m.station?.name ?: "GS ${m.gsId}", m.acId.takeIf { it >= 0 }?.let { "ac $it" }, m.icao.takeIf { it != 0 }?.let { "%06X".format(it) },
            m.flight, m.lat?.let { "%.4f %.4f".format(Locale.US, it, m.lon) }, m.acars?.let { "${it.registration} ${it.label} ${it.text}" },
            m.activeKhz.takeIf { it.isNotEmpty() }?.joinToString(" "),
        ).joinToString(" | ")
    }

    companion object { const val MAX = 300 }
}

@Composable
fun hfdlKind(k: HfdlMessage.Kind): String = S(
    when (k) {
        HfdlMessage.Kind.Squitter -> R.string.hfdl_k_squitter
        HfdlMessage.Kind.LogonRequest -> R.string.hfdl_k_logon
        HfdlMessage.Kind.LogonConfirm -> R.string.hfdl_k_logon_ok
        HfdlMessage.Kind.LogonDenied -> R.string.hfdl_k_logon_denied
        HfdlMessage.Kind.Logoff -> R.string.hfdl_k_logoff
        HfdlMessage.Kind.Performance -> R.string.hfdl_k_perf
        HfdlMessage.Kind.Frequency -> R.string.hfdl_k_freq
        HfdlMessage.Kind.Acars -> R.string.hfdl_k_acars
        HfdlMessage.Kind.SystemTable -> R.string.hfdl_k_systable
        HfdlMessage.Kind.Bad -> R.string.hfdl_k_bad
        HfdlMessage.Kind.Data, HfdlMessage.Kind.Other -> R.string.hfdl_k_other
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HfdlTool(vm: MainViewModel) {
    val c = vm.tools.hfdl
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    if (c.messages.isNotEmpty()) TopBarAction(Sym.Download) {
        val t = c.text()
        actions.saveFile("hfdl-${Export.stamp(System.currentTimeMillis())}.txt", "text/plain") { t.toByteArray() }
    }
    PageColumn {
        HeroCard {
            Text(if (c.messages.isEmpty()) "HFDL" else P(R.plurals.p_messages, c.messages.size, c.messages.size), style = rf(24, 30, 600))
            val names = Hfdl.stationsOn((c.free.effectiveHz / 1000).toInt()).joinToString(", ") { it.name }
            Text(listOf("${"%.0f".format(Locale.getDefault(), c.free.effectiveHz / 1e3)} kHz", names).filter { it.isNotEmpty() }.joinToString(" · "), style = rf(14, 20, tnum = true))
            if (c.bursts > 0) Text(S(R.string.hfdl_decoded, c.decoded.toString(), c.bursts.toString()), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.hfdl_waiting), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("HfdlTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.heard.isNotEmpty()) SectionCard {
                Text(S(R.string.hfdl_stations), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                c.heard.forEach { h ->
                    Text(
                        listOf(Hfdl.station(h.gsId)?.name ?: "GS ${h.gsId}", "${h.khz} kHz", time.format(Date(h.lastMs)), "×${h.count}").joinToString(" · "),
                        Modifier.padding(top = 6.dp), style = rf(14, 20, tnum = true),
                    )
                }
            }
            if (c.messages.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Flight, S(R.string.hfdl_none_yet), S(R.string.hfdl_none_yet_body))
            else SectionCard {
                c.messages.forEachIndexed { i, m ->
                    if (i > 0) Hairline()
                    HfdlRow(m, time)
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.hfdl_station), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Hfdl.STATIONS.sortedBy { it.name }.forEach { s -> AntFilterChip(s.name, c.stationId == s.id, { c.stationId = s.id }) }
                    }
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Hfdl.station(c.stationId)?.khz?.sorted()?.forEach { k ->
                            val hz = k * 1000L
                            AntFilterChip("$k kHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) })
                        }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            NoteCard(S(R.string.hfdl_how))
        }
    }
}

@Composable
private fun HfdlRow(m: HfdlMessage, time: DateFormat) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val who = m.acars?.flight ?: m.flight ?: m.acars?.registration?.takeIf { it.isNotBlank() } ?: m.icao.takeIf { it != 0 }?.let { "%06X".format(it) }
            Text(listOfNotNull(hfdlKind(m.kind), who).joinToString(" · "), Modifier.weight(1f), style = rf(15, 20, 600))
            Text(if (m.uplink) "↓" else "↑", style = rf(15, 20, 600), color = cs.onSurfaceVariant)
        }
        Text(
            listOfNotNull(m.station?.name ?: "GS ${m.gsId}", "${m.freqKhz} kHz", "${m.bps} bit/s", time.format(Date(m.timeMs)), "%.0f dB".format(Locale.getDefault(), m.snrDb)).joinToString(" · "),
            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
        )
        if (m.activeKhz.isNotEmpty()) Text(S(R.string.hfdl_in_use, m.activeKhz.joinToString(" ")), Modifier.padding(top = 4.dp), style = rf(13, 18, tnum = true))
        if (m.lat != null && m.lon != null) Text(S(R.string.hfdl_position, "%.3f, %.3f".format(Locale.getDefault(), m.lat, m.lon)), Modifier.padding(top = 4.dp), style = rf(13, 18, tnum = true))
        m.acars?.let { a ->
            SelectionContainer {
                Text(listOf(a.registration, a.label, a.text).filter { it.isNotBlank() }.joinToString(" · "), Modifier.padding(top = 4.dp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}
