package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.Ft8Decode
import com.allnetworktools.data.sdr.HfBand
import com.allnetworktools.data.sdr.HfBands
import com.allnetworktools.data.sdr.HfDigitalReceiver
import com.allnetworktools.data.sdr.HfMode
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.WsprSpot
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.LiveRows
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SectionTitle
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.groupShape
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.mono
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A decode as listed: its slot (UTC, ms), FT8 or WSPR. */
data class HfLine(val slotMs: Long, val ft8: Ft8Decode? = null, val wspr: WsprSpot? = null) {
    val id: String get() = "$slotMs " + (ft8?.text ?: wspr?.text)
    val isCq: Boolean get() = ft8?.text?.startsWith("CQ ") == true
}

/** FT8 and WSPR on the amateur bands: the dial frequency in USB, decoded slot by slot like WSJT-X. */
class HfController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-hf") {
    var mode by mutableStateOf(HfMode.Ft8)
        private set
    var band by mutableStateOf(HfBands.FT8.first { it.name == "20 m" })
        private set
    var lines by mutableStateOf<List<HfLine>>(emptyList())
        private set
    var levelDb by mutableStateOf(-120.0)
        private set
    var decoding by mutableStateOf(false)
        private set
    /** Slots decoded since the start, and the last one's time. */
    var slots by mutableStateOf(0)
        private set
    var lastSlotMs by mutableLongStateOf(0L)
        private set

    override val sampleRate = HfDigitalReceiver.SAMPLE_RATE
    override fun tuneHz() = band.dialHz - sampleRate / 4

    fun choose(m: HfMode, b: HfBand, device: com.allnetworktools.data.sdr.SdrDevice?) {
        if (m == mode && b == band) return
        val wasRunning = running
        if (wasRunning) stop()
        if (m != mode) lines = emptyList()
        mode = m
        band = b
        if (wasRunning && device != null) start(device)
    }

    fun clear() { lines = emptyList() }

    /** For screenshots and tests: decodes as if heard. */
    internal fun addForTest(l: List<HfLine>) { lines = (l + lines).take(MAX) }

    override fun newSink(): SdrSink {
        val m = mode
        val rx = HfDigitalReceiver(
            m,
            onFt8 = { slot, d -> post { accept(slot, d.sortedByDescending { it.snrDb }.map { HfLine(slot, ft8 = it) }) } },
            onWspr = { slot, d -> post { accept(slot, d.sortedByDescending { it.snrDb }.map { HfLine(slot, wspr = it) }) } },
        )
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val lvl = rx.levelDb
                val busy = rx.busy
                post { levelDb = lvl; decoding = busy }
            }
            override fun close() = rx.close()
        }
    }

    private fun accept(slot: Long, l: List<HfLine>) {
        slots++
        lastSlotMs = slot
        lines = (l + lines).take(MAX)
    }

    private companion object {
        const val MAX = 400
    }
}

private val utc = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC)

@Composable
fun HfTool(vm: MainViewModel) {
    val c = vm.tools.hf
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    // Opened from the spectrum (issue #42): its decoders read a dial frequency, so the band's nearest one in this mode.
    TakeHandoff(com.allnetworktools.model.Tool.Hf) { hz -> if (!c.starting) com.allnetworktools.data.sdr.OpenWith.dialFor(c.mode, hz).let { b -> c.choose(b.mode, b, device) } }
    // The countdown to the next decode, once a second.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(c.running) { while (c.running) { now = System.currentTimeMillis(); delay(1000) } }
    PageColumn {
        HeroCard {
            Text("${c.mode.label} · ${c.band.name}", style = rf(24, 30, 600))
            Text(
                S(R.string.hf_dial, "%.3f".format(Locale.getDefault(), c.band.dialHz / 1e6)) + " · " +
                    if (c.running) {
                        val slotMs = c.mode.slotS * 1000L
                        val left = ((slotMs - now % slotMs) / 1000).toInt()
                        if (c.decoding) S(R.string.hf_decoding) else S(R.string.hf_next, left)
                    } else S(if (c.mode != HfMode.Wspr) R.string.hf_slots_ft8 else R.string.hf_slots_wspr),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.hf_listening, "%.0f".format(Locale.getDefault(), c.levelDb)), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        val reach = d?.let { SdrSettings.tunable(it.kind, it.usb?.productName) }
        val reachable = reach == null || c.band.dialHz in reach
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null && reachable) { d?.let(c::start) }
        if (!reachable) Text(S(R.string.hf_out_of_reach, hzLabel(reach.first)), style = rf(13, 18), color = AntTheme.net.poor)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HfMode.entries.forEach { m ->
                AntFilterChip(m.label, c.mode == m, {
                    if (c.mode != m) c.choose(m, HfBands.of(m).firstOrNull { it.name == c.band.name } ?: HfBands.of(m).first(), d)
                })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Only the bands this radio reaches (HF needs a HackRF, an Airspy HF+ or a converter).
            HfBands.of(c.mode).filter { reach == null || it.dialHz in reach || it == c.band }.forEach { b ->
                AntFilterChip(b.name, c.band == b, { c.choose(c.mode, b, d) })
            }
        }
        val tab = ToolTabRow("HfTool", map = false)
        if (tab == ToolTab.Main) {
            if (c.lines.isEmpty()) {
                ReceiveEmpty(c.running || c.starting, Sym.Podcasts, S(R.string.hf_none), S(when (c.mode) { HfMode.Ft8 -> R.string.hf_none_ft8; HfMode.Js8 -> R.string.hf_none_js8; HfMode.Wspr -> R.string.hf_none_wspr }))
            } else {
                val cq = c.lines.count { it.isCq && it.slotMs == c.lines.first().slotMs }
                SectionTitle(
                    if (c.mode != HfMode.Wspr) P(R.plurals.p_hf_messages, c.lines.size, c.lines.size) + (if (cq > 0) " · " + P(R.plurals.p_hf_cq, cq, cq) else "")
                    else P(R.plurals.p_hf_spots, c.lines.size, c.lines.size),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val shown = c.lines.take(150)
                    LiveRows("hf-${c.mode}", shown, { it.id }) { i, l -> HfRow(l, i, shown.size) }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard { GainSettings(c.gain) { c.applyGains() } }
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.hf_how), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun HfRow(l: HfLine, i: Int, n: Int) {
    val acc = AntTheme.accent
    Row(
        Modifier.fillMaxWidth().clip(groupShape(i, n)).background(cs.surfaceContainerLow).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.width(64.dp)) {
            Text(utc.format(Instant.ofEpochMilli(l.slotMs)), style = mono(12, 16), color = cs.onSurfaceVariant)
            val snr = l.ft8?.snrDb ?: l.wspr?.snrDb ?: 0
            Text("%+d dB".format(snr), style = mono(12, 16, 600), color = if (snr >= -10) AntTheme.net.good else if (snr >= -18) AntTheme.net.fair else cs.onSurfaceVariant)
        }
        Column(Modifier.weight(1f)) {
            val f = l.ft8
            val w = l.wspr
            if (f != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (l.isCq) Box(Modifier.clip(RoundedCornerShape(6.dp)).background(acc.accent).padding(horizontal = 6.dp, vertical = 1.dp)) {
                        Text("CQ", style = rf(11, 14, 700), color = acc.onAccent)
                    }
                    Text(if (l.isCq) f.text.removePrefix("CQ ") else f.text, style = mono(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text("%.0f Hz · Δt %.1f s".format(Locale.getDefault(), f.freqHz, f.dtS), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            } else if (w != null) {
                Text("${w.call} · ${w.grid}", style = mono(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${w.dbm} dBm (${wattsLabel(w.watts)}) · %.1f Hz".format(Locale.getDefault(), w.freqHz),
                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

private fun wattsLabel(w: Double): String = when {
    w >= 1 -> "%.0f W".format(Locale.getDefault(), w)
    w >= 0.001 -> "%.0f mW".format(Locale.getDefault(), w * 1000)
    else -> "%.1f mW".format(Locale.getDefault(), w * 1000)
}
