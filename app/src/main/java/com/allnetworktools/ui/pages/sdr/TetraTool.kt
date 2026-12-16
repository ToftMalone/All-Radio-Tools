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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.Tetra
import com.allnetworktools.data.sdr.TetraCall
import com.allnetworktools.data.sdr.TetraCallTracker
import com.allnetworktools.data.sdr.TetraEvent
import com.allnetworktools.data.sdr.TetraReceiver
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.MetricTile
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SectionTitle
import com.allnetworktools.ui.components.StatusChip
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.S
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/** The cell a TETRA carrier belongs to, as its synchronisation and broadcast blocks tell. */
data class TetraCell(
    val mcc: Int,
    val mnc: Int,
    val colour: Int,
    val locationArea: Int? = null,
    val airEncryption: Boolean? = null,
)

/**
 * TETRA, the digital radio of public safety in many countries, of transport and of industry, on one carrier: the
 * cell's identity (country, network, colour code, location area), whether its air interface is encrypted, the share of
 * signalling blocks received intact over the last 20 seconds (as OnAir's error rate), how busy it is (call set-ups,
 * short data, traffic slots), and the calls in progress as its call control announces them: group or individual,
 * speech or data, clear or encrypted, timeslot and carrier. Nobody's identity and no content: voice is never decoded
 * (issue #41), as the TETRAPOL tool shows its group calls.
 */
class TetraController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-tetra") {
    var cell by mutableStateOf<TetraCell?>(null)
        private set
    /** Signalling blocks received intact and damaged over the last 20 s. */
    var recentOk by mutableIntStateOf(0)
        private set
    var recentBad by mutableIntStateOf(0)
        private set
    /** Traffic slots seen over the last 20 s. */
    var recentTraffic by mutableIntStateOf(0)
        private set
    var calls by mutableIntStateOf(0)
        private set
    var shortData by mutableIntStateOf(0)
        private set
    var encrypted by mutableIntStateOf(0)
        private set
    /** The calls in progress, newest first: never who is in them. */
    var currentCalls by mutableStateOf<List<TetraCall>>(emptyList())
        private set
    var levelDb by mutableStateOf<Double?>(null)
        private set
    var offsetHz by mutableStateOf<Double?>(null)
        private set

    override val sampleRate = TetraReceiver.SAMPLE_RATE
    override val free = FreeFrequency(DEFAULT_HZ, 100.0, 1000.0)
    override fun tuneHz() = DEFAULT_HZ - sampleRate / 4

    /** The error rate over the last 20 s, or null with too few blocks to say. */
    val errorRate: Double? get() = (recentOk + recentBad).takeIf { it >= 10 }?.let { recentBad.toDouble() / it }

    override fun newSink(): SdrSink {
        cell = null; recentOk = 0; recentBad = 0; recentTraffic = 0; calls = 0; shortData = 0; encrypted = 0; currentCalls = emptyList(); levelDb = null; offsetHz = null
        var c: TetraCell? = null
        val window = ArrayDeque<Pair<Long, Boolean>>()
        val traffic = ArrayDeque<Long>()
        val tracker = TetraCallTracker().apply { tunedHz = free.effectiveHz }
        var nCalls = 0; var nSds = 0; var nEnc = 0
        lateinit var rx: TetraReceiver
        rx = TetraReceiver { e ->
            val now = System.currentTimeMillis()
            synchronized(tracker) {
                when (e) {
                    is TetraEvent.Cell -> {
                        val s = e.sync
                        c = if (c?.mcc == s.mcc && c?.mnc == s.mnc && c?.colour == s.colour) c else TetraCell(s.mcc, s.mnc, s.colour)
                    }
                    is TetraEvent.Block -> {
                        if (e.counted) window.addLast(now to e.ok)
                        for (m in e.macs) when (m) {
                            is Tetra.Mac.SysInfo -> { c = c?.copy(locationArea = m.locationArea, airEncryption = m.airEncryption); tracker.sysInfo(m) }
                            is Tetra.Mac.Resource -> {
                                if (m.encrypted) nEnc++
                                when (m.cmce?.type) { Tetra.CMCE_SETUP -> nCalls++; Tetra.CMCE_SDS -> nSds++ }
                                tracker.resource(m, now)
                            }
                            else -> {}
                        }
                    }
                    is TetraEvent.Traffic -> { traffic.addLast(now); tracker.traffic(e.timeslot, now) }
                }
            }
        }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val ok: Int; val bad: Int; val tr: Int; val list: List<TetraCall>
                synchronized(tracker) {
                    while (window.isNotEmpty() && nowMs - window.first().first > WINDOW_MS) window.removeFirst()
                    while (traffic.isNotEmpty() && nowMs - traffic.first() > WINDOW_MS) traffic.removeFirst()
                    ok = window.count { it.second }
                    bad = window.size - ok
                    tr = traffic.size
                    tracker.expire(nowMs)
                    list = tracker.calls(nowMs)
                }
                val cc = c; val calls2 = nCalls; val sds = nSds; val enc = nEnc
                val level = rx.takePowerDb(); val off = rx.offsetHz
                post { cell = cc; recentOk = ok; recentBad = bad; recentTraffic = tr; calls = calls2; shortData = sds; encrypted = enc; currentCalls = list; levelDb = level; offsetHz = off }
            }
        }
    }

    internal fun setForTest(cell: TetraCell?, ok: Int, bad: Int, calls: Int, sds: Int, enc: Int, level: Double, current: List<TetraCall> = emptyList(), traffic: Int = 0) {
        this.cell = cell; recentOk = ok; recentBad = bad; this.calls = calls; shortData = sds; encrypted = enc; levelDb = level; offsetHz = 120.0
        currentCalls = current; recentTraffic = traffic
        markRunningForTest()
    }

    companion object {
        const val DEFAULT_HZ = 390_012_500L
        const val WINDOW_MS = 20_000L
    }
}

@Composable
fun TetraTool(vm: MainViewModel) {
    val c = vm.tools.tetra
    TakeHandoff(com.allnetworktools.model.Tool.Tetra) { c.free.set(it) }
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val cell = c.cell
    PageColumn {
        HeroCard {
            Text(
                if (cell != null) S(R.string.tetra_cell_found) else S(R.string.tetra_title),
                style = rf(24, 30, 600),
            )
            Text(
                listOfNotNull(
                    "${FreeFrequency.mhz(c.free.effectiveHz)} MHz",
                    c.levelDb?.let { "%.0f dBFS".format(Locale.getDefault(), it) },
                    c.offsetHz?.takeIf { cell != null }?.let { "%+.0f Hz".format(Locale.getDefault(), it) },
                ).joinToString(" · "),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && cell != null -> HeroChip(S(R.string.tetra_locked), AntTheme.net.good, blink = true)
                    c.running -> HeroChip(S(R.string.tetra_searching), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("TetraTool0", map = false)
        if (tab == ToolTab.Main) {
            if (cell == null) {
                ReceiveEmpty(c.running || c.starting, Sym.CellTower, S(R.string.tetra_none_yet), S(R.string.tetra_none_yet_body))
            } else {
                SectionTitle(S(R.string.tetra_cell))
                SectionCard {
                    InfoRow(S(R.string.tetra_country_code), cell.mcc.toString())
                    InfoRow(S(R.string.tetra_network_code), cell.mnc.toString())
                    InfoRow(S(R.string.tetra_colour_code), cell.colour.toString())
                    cell.locationArea?.let { InfoRow(S(R.string.tetra_location_area), it.toString()) }
                    // SYSINFO only says the cell offers air encryption, not that a given call uses it (issue #41).
                    cell.airEncryption?.let { InfoRow(S(R.string.tetra_air_encryption), if (it) S(R.string.tetra_air_offered) else S(R.string.tetra_air_not_offered)) }
                }
                TetraCallsCard(c.currentCalls, signallingEncrypted = c.encrypted > 0 && c.calls == 0)
                SectionTitle(S(R.string.tetra_reception))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricTile(S(R.string.tetra_error_rate), c.errorRate?.let { "%.1f".format(Locale.getDefault(), 100 * it) } ?: "—", if (c.errorRate != null) "%" else "", modifier = Modifier.weight(1f))
                    MetricTile(S(R.string.tetra_blocks), "${c.recentOk + c.recentBad}", modifier = Modifier.weight(1f))
                    MetricTile(S(R.string.tetra_traffic_slots), "${c.recentTraffic}", modifier = Modifier.weight(1f))
                }
                SectionTitle(S(R.string.tetra_activity))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricTile(S(R.string.tetra_calls), "${c.calls}", modifier = Modifier.weight(1f))
                    MetricTile(S(R.string.tetra_short_data), "${c.shortData}", modifier = Modifier.weight(1f))
                    MetricTile(S(R.string.tetra_encrypted_msgs), "${c.encrypted}", modifier = Modifier.weight(1f))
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
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.tetra_how), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * The calls in progress (issue #41), in the style of the TETRAPOL tool's group calls: what kind of call, clear or
 * encrypted, where it is on the air, how long it has lasted and whether someone has the floor. Never who.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TetraCallsCard(calls: List<TetraCall>, signallingEncrypted: Boolean) {
    SectionCard {
        Text(S(R.string.tetra_current_calls), style = rf(15, 20, 600))
        if (calls.isEmpty()) {
            Text(
                S(if (signallingEncrypted) R.string.tetra_calls_hidden else R.string.tetra_calls_none),
                style = rf(13, 18), color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp),
            )
        }
        calls.forEachIndexed { i, call ->
            if (i > 0) Hairline()
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(
                    when (call.kind) { TetraCall.Kind.GROUP -> Sym.Forum; TetraCall.Kind.BROADCAST -> Sym.Campaign; else -> Sym.Call },
                    size = 22.dp, tint = AntTheme.accent.accent,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        listOfNotNull(
                            S(when (call.kind) {
                                TetraCall.Kind.GROUP -> R.string.tetra_call_group
                                TetraCall.Kind.INDIVIDUAL -> R.string.tetra_call_individual
                                TetraCall.Kind.BROADCAST -> R.string.tetra_call_broadcast
                                null -> R.string.tetra_call_unknown
                            }),
                            call.speech?.let { S(if (it) R.string.tetra_call_speech else R.string.tetra_call_data) },
                            if (call.duplex == true) S(R.string.tetra_call_duplex) else null,
                        ).joinToString(" · "),
                        style = rf(15, 20, 600),
                    )
                    val place = listOfNotNull(
                        call.timeslots.takeIf { it.isNotEmpty() }?.let { S(R.string.tetra_call_timeslots, it.joinToString("+")) },
                        call.carrier?.let { S(R.string.tetra_call_carrier, it.toString()) },
                        call.frequencyHz?.let { "${FreeFrequency.mhz(it)} MHz" },
                        if (call.onThisCarrier == true) S(R.string.tetra_call_this_carrier) else null,
                        call.priority?.let { S(R.string.tetra_call_priority, it.toString()) },
                    )
                    if (place.isNotEmpty()) Text(place.joinToString(" · "), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                    FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        when (call.cipher) {
                            TetraCall.Cipher.CLEAR -> StatusChip(S(R.string.tetra_call_clear), AntTheme.net.fair)
                            TetraCall.Cipher.END_TO_END -> StatusChip(S(R.string.tetra_call_e2e), cs.onSurfaceVariant)
                        }
                        if (call.transmitting) StatusChip(S(R.string.tetra_call_on_air), AntTheme.net.good, blink = true)
                    }
                }
                Text(callDuration(call.durationMs), style = rf(13, 18, 500, tnum = true), color = cs.onSurfaceVariant)
            }
        }
    }
}

/** m:ss, or h:mm:ss past an hour. */
private fun callDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(Locale.US, s / 60, s % 60)
}
