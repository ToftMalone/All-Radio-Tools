package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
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
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import com.allnetworktools.data.sdr.SfericsReceiver
import com.allnetworktools.data.sdr.SfericsStrike
import com.allnetworktools.data.sdr.StormPhase

/**
 * Sferics: the radio crashes of lightning counted from a quiet slice of the long, medium or short waves. Strikes per
 * minute, the last hour, the storm's trend from this one station (coming, overhead, going) and each strike. Mains
 * interference (a train at 100 / 120 Hz) is left out. Kept for the session.
 */
class SfericsController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 20, amp = false), "sdr-sferics") {
    var strikes by mutableStateOf(0L); private set
    var flashes by mutableStateOf(0L); private set
    var perMinute by mutableIntStateOf(0); private set
    var hour by mutableStateOf(IntArray(60)); private set
    var recent by mutableStateOf<List<SfericsStrike>>(emptyList()); private set
    var phase by mutableStateOf(StormPhase.None); private set
    var mains by mutableStateOf(false); private set
    var measuring by mutableStateOf(true); private set
    var thresholdDb by mutableIntStateOf(10)

    override val sampleRate = SfericsReceiver.SAMPLE_RATE
    override val free = FreeFrequency(2_000_000L, 0.1, 30.0)
    override fun tuneHz() = free.nominalHz - sampleRate / 4

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        val rx = SfericsReceiver(thresholdDb.toDouble())
        val d = rx.detector
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) { d.thresholdDb = thresholdDb.toDouble(); rx.feed(buf, len) }
            override fun tick(nowMs: Long) {
                val s = d.strikes; val f = d.flashes; val pm = d.perMinuteNow(); val h = d.histogram(); val r = d.recent.toList().asReversed().take(50)
                val ph = d.storm.update(d.timeSec); val m = d.mainsActive; val meas = d.floorDb < -150
                post { strikes = s; flashes = f; perMinute = pm; hour = h; recent = r; phase = ph; mains = m; measuring = meas }
            }
        }
    }

    internal fun setForTest(list: List<SfericsStrike>, ph: StormPhase) {
        recent = list; strikes = list.size.toLong(); flashes = list.map { it.flash }.distinct().size.toLong(); perMinute = 7
        hour = IntArray(60) { (it * 7 % 11) * (it / 20 + 1) }; phase = ph; measuring = false; markRunningForTest()
    }
}

@Composable
fun stormText(p: StormPhase): String = S(
    when (p) {
        StormPhase.Distant -> R.string.sferics_distant; StormPhase.Approaching -> R.string.sferics_approaching
        StormPhase.Overhead -> R.string.sferics_overhead; StormPhase.Receding -> R.string.sferics_receding
        StormPhase.Steady -> R.string.sferics_steady; StormPhase.None -> R.string.sferics_quiet
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SfericsTool(vm: MainViewModel) {
    val c = vm.tools.sferics
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    PageColumn {
        HeroCard {
            Text(S(R.string.sferics_per_min, c.perMinute.toString()), style = rf(24, 30, 600))
            Text(listOf(P(R.plurals.p_sferics_strikes, c.strikes.toInt(), c.strikes.toInt()), P(R.plurals.p_sferics_flashes, c.flashes.toInt(), c.flashes.toInt())).joinToString(" · "), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.measuring -> HeroChip(S(R.string.sferics_measuring), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(stormText(c.phase), when (c.phase) { StormPhase.Approaching, StormPhase.Overhead -> AntTheme.net.poor; StormPhase.None -> AntTheme.net.good; else -> AntTheme.net.fair }, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
                if (c.running && c.mains) HeroChip(S(R.string.sferics_mains), AntTheme.net.fair)
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("SfericsTool0", map = false)
        if (tab == ToolTab.Main) {
            SectionCard {
                Text(S(R.string.sferics_last_hour), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                val bar = AntTheme.accent.accent
                val h = c.hour
                Canvas(Modifier.fillMaxWidth().height(96.dp).padding(top = 8.dp)) {
                    val mx = maxOf(1, h.maxOrNull() ?: 1)
                    val bw = size.width / h.size
                    h.forEachIndexed { i, v ->
                        val bh = size.height * v / mx
                        drawRect(bar, Offset(i * bw + 1, size.height - bh), Size(maxOf(1f, bw - 2), bh))
                    }
                }
            }
            if (c.recent.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Bolt, S(R.string.sferics_none_yet), S(R.string.sferics_none_yet_body))
            else SectionCard {
                c.recent.forEachIndexed { i, s ->
                    if (i > 0) Hairline()
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(time.format(Date(s.wallMs)), Modifier.weight(1f), style = rf(14, 20, tnum = true))
                        Text("+%.0f dB · %.0f µs · #%d".format(Locale.getDefault(), s.peakDb, s.widthUs, s.flash), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(500_000L, 2_000_000L, 5_000_000L).forEach { hz -> AntFilterChip("${"%.1f".format(Locale.getDefault(), hz / 1e6)} MHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) }) }
                    }
                    Text(S(R.string.sferics_threshold), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(8, 10, 14, 20).forEach { db -> AntFilterChip("$db dB", c.thresholdDb == db, { c.thresholdDb = db }) }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            HowCard(S(R.string.sferics_how))
        }
    }
}
