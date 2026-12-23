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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.Tetrapol
import com.allnetworktools.data.sdr.TetrapolEvent
import com.allnetworktools.data.sdr.TetrapolReceiver
import com.allnetworktools.ui.components.AntFilterChip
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
import kotlinx.coroutines.CoroutineScope

/** A group call a control channel announced, with how often and when it was last heard. */
data class TetrapolGroup(val event: TetrapolEvent.Group, val heard: Int, val lastMs: Long)

/**
 * TETRAPOL on one channel: the cell from its D_SYSTEM_INFO, the group calls the control channel announces (clear or
 * encrypted by their key reference), the other signalling messages by name, and voice frames counted on a traffic
 * channel. Nothing is decrypted and no voice is decoded.
 */
class TetrapolController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-tetrapol") {
    var lock by mutableStateOf<TetrapolEvent.Locked?>(null)
        private set
    var cell by mutableStateOf<Tetrapol.SysInfo?>(null)
        private set
    var groups by mutableStateOf<List<TetrapolGroup>>(emptyList())
        private set
    var messages by mutableStateOf<List<Pair<String, Int>>>(emptyList())
        private set
    var voiceFrames by mutableIntStateOf(0)
        private set
    var levelDb by mutableStateOf<Double?>(null)
        private set

    override val sampleRate = TetrapolReceiver.SAMPLE_RATE
    override val free = FreeFrequency(DEFAULT_HZ, 60.0, 520.0)
    override fun tuneHz() = free.nominalHz - sampleRate / 4

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        lock = null; cell = null; groups = emptyList(); messages = emptyList(); voiceFrames = 0; levelDb = null
        val got = ArrayList<TetrapolEvent>()
        val rx = TetrapolReceiver { synchronized(got) { got += it } }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                val level = rx.takePowerDb()
                post {
                    levelDb = level
                    add.forEach { apply(it, nowMs) }
                }
            }
        }
    }

    private fun apply(e: TetrapolEvent, nowMs: Long) {
        when (e) {
            is TetrapolEvent.Locked -> lock = e
            TetrapolEvent.Lost -> lock = null
            is TetrapolEvent.Cell -> cell = if (e.info.disconnected && cell != null) cell else e.info
            is TetrapolEvent.Group -> {
                val old = groups.firstOrNull { it.event.groupId == e.groupId && it.event.channelId == e.channelId }
                groups = listOf(TetrapolGroup(e, (old?.heard ?: 0) + 1, nowMs)) + groups.filter { it !== old }.take(MAX - 1)
            }
            is TetrapolEvent.Message -> {
                val old = messages.firstOrNull { it.first == e.name }
                messages = listOf(e.name to ((old?.second ?: 0) + 1)) + messages.filter { it !== old }.take(MAX - 1)
            }
            is TetrapolEvent.Voice -> voiceFrames += e.frames
        }
    }

    internal fun setForTest(events: List<TetrapolEvent>) { events.forEach { apply(it, 0L) }; levelDb = -42.0; markRunningForTest() }

    companion object {
        const val DEFAULT_HZ = 392_000_000L
        const val MAX = 60
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TetrapolTool(vm: MainViewModel) {
    val c = vm.tools.tetrapol
    TakeHandoff(com.allnetworktools.model.Tool.Tetrapol) { c.free.set(it) }
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    val cell = c.cell
    PageColumn {
        HeroCard {
            Text(if (cell != null && !cell.disconnected) S(R.string.tetrapol_cell_line, cell.country.toString(), cell.systemId.toString(), cell.bsId.toString()) else "TETRAPOL", style = rf(24, 30, 600))
            Text("${"%.4f".format(Locale.getDefault(), c.free.effectiveHz / 1e6)} MHz" + (c.levelDb?.let { " · %.0f dBFS".format(Locale.getDefault(), it) } ?: ""), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.lock != null -> HeroChip(S(R.string.tetrapol_locked), AntTheme.net.good)
                    c.running -> HeroChip(S(R.string.tetrapol_searching), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("TetrapolTool0", map = false)
        if (tab == ToolTab.Main) {
            val lock = c.lock
            if (lock == null && cell == null && c.groups.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.CellTower, S(R.string.tetrapol_none_yet), S(R.string.tetrapol_none_yet_body))
            else {
                SectionCard {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(S(R.string.tetra_cell), style = rf(15, 20, 600))
                        if (cell != null && !cell.disconnected) {
                            Text(S(R.string.tetrapol_cell_detail, cell.locArea.toString(), cell.bnId.toString(), "${cell.bsId}/${cell.rswId}"), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                        }
                        if (lock != null) Text(S(R.string.tetrapol_coding, if (lock.band == Tetrapol.UHF) "UHF" else "VHF", lock.scramble.toString()), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                        if (c.voiceFrames > 0) Text(S(R.string.tetrapol_voice, c.voiceFrames.toString()), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                    }
                }
                if (c.groups.isNotEmpty()) SectionCard {
                    Text(S(R.string.tetrapol_groups), style = rf(15, 20, 600))
                    c.groups.forEachIndexed { i, g ->
                        if (i > 0) Hairline()
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Text(S(R.string.tetrapol_group, g.event.groupId.toString(), g.event.channelId.toString()), style = rf(15, 20, 600))
                            Text(
                                listOf(
                                    S(if (g.event.clear) R.string.tetra_encrypted_no else R.string.tetra_encrypted_yes),
                                    "×${g.heard}", time.format(Date(g.lastMs)),
                                ).joinToString(" · "),
                                style = rf(12, 16, tnum = true), color = if (g.event.clear) AntTheme.net.fair else cs.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (c.messages.isNotEmpty()) SectionCard {
                    Text(S(R.string.tetrapol_messages), style = rf(15, 20, 600))
                    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        c.messages.forEach { (name, n) -> Text("$name ×$n", style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant) }
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(380_000_000L, 385_000_000L, 390_000_000L, 392_000_000L, 395_000_000L).forEach { hz ->
                            AntFilterChip("${"%.0f".format(Locale.getDefault(), hz / 1e6)} MHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) })
                        }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            NoteCard(S(R.string.tetrapol_how))
        }
    }
}

