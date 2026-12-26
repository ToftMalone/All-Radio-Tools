package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.data.sdr.Acars
import com.allnetworktools.data.sdr.AcarsMessage
import com.allnetworktools.data.sdr.AcarsReceiver
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.Export
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.allnetworktools.R
import com.allnetworktools.util.S
import com.allnetworktools.util.P
import com.allnetworktools.util.csvQuote
import com.allnetworktools.util.isoUtc

/**
 * ACARS messages from airliners on the three European channels at once (131.525, 131.725 and 131.825 MHz), from one
 * 2.4 MS/s capture centred between them. Kept in memory for the session only.
 */
class AcarsController(private val repo: SdrRepository, private val scope: CoroutineScope, private val onAcquire: () -> Unit = {}) : SdrErrorHolder {
    /** One channel of the user's instead of the European three (other regions use other frequencies). */
    val free = FreeFrequency(com.allnetworktools.data.sdr.Acars.EuropeHz.first(), 100.0, 1000.0)
    private var channels = com.allnetworktools.data.sdr.Acars.EuropeHz
    private var centreHz = Acars.CenterHz
    val gain = SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true)
    var lnaGain by gain::lna
    var vgaGain by gain::vga
    var amp: Boolean
        get() = gain.ampOn
        set(v) { gain.amp = v }
    var running by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var messages by mutableStateOf<List<AcarsMessage>>(emptyList())
        private set

    override fun forgetError() { error = null }

    private var radio: SdrRadio? = null
    @Volatile private var dspRunning = false

    fun start(device: SdrDevice) {
        if (running || starting) return
        if (!free.valid) { error = S(free.invalidText); return }
        val own = if (free.on) free.hz() else null
        // A free channel sits 75 kHz above the tuning, clear of the radio's DC spike.
        channels = own?.let { listOf(it) } ?: com.allnetworktools.data.sdr.Acars.EuropeHz
        centreHz = own?.let { it - 75_000L } ?: Acars.CenterHz
        onAcquire()
        error = null
        starting = true
        val gen = ++startGen
        scope.launch {
            try {
                if (!repo.hasPermission(device) && !repo.requestPermission(device)) { error = S(R.string.usb_access_to_the_hackrf_refused); return@launch }
                // Stopped while Android asked for USB access: the radio is not even opened.
                if (gen != startGen) return@launch
                val r = withContext(Dispatchers.IO) { repo.open(device) } ?: run { error = sdrOpenError(); return@launch }
                val lna = lnaGain
                val vga = vgaGain
                val withAmp = amp
                val rate = AcarsReceiver.SAMPLE_RATE
                val ok = withContext(Dispatchers.IO) {
                    r.setSampleRate(rate, HackRf.filterFor(rate)) && r.setFrequency(centreHz) &&
                        r.setLnaGain(lna) && r.setVgaGain(vga) && r.setAmp(withAmp)
                }
                if (!ok) {
                    val why = com.allnetworktools.data.sdr.sdrFailureText(r.lastFailure)
                    withContext(Dispatchers.IO) { r.close() }
                    if (gen == startGen) error = why
                    return@launch
                }
                // Stopped (or another tool took over) while the radio was opening: this start is void.
                if (gen != startGen) { withContext(Dispatchers.IO) { r.close() }; return@launch }
                radio = r
                startPipeline(r)
                // Null when the radio refused to start: the error has already stopped the tool.
                running = radio != null
            } finally {
                starting = false
            }
        }
    }

    private fun startPipeline(r: SdrRadio) {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        val full = ArrayBlockingQueue<Pair<ByteArray, Int>>(POOL)
        repeat(POOL) { free.add(ByteArray(131072)) }
        val rx = AcarsReceiver(channels, centreHz) { m -> scope.launch { messages = (listOf(m) + messages).take(MAX) } }
        dspRunning = true
        Thread({
            while (dspRunning) dspStep {
                val item = full.poll(200, TimeUnit.MILLISECONDS) ?: continue
                rx.feed(item.first, item.second)
                free.offer(item.first)
            }
        }, "sdr-acars").start()
        gain.attach { applyGains() }
        r.startRx(
            onSamples = { data, len -> gain.feed(data, len); free.poll()?.let { b -> System.arraycopy(data, 0, b, 0, len); full.offer(b to len) } ?: com.allnetworktools.data.sdr.SdrHealth.dropped(len) },
            onError = { msg -> scope.launch { error = msg; stop() } },
        )
    }

    fun applyGains() {
        val r = radio ?: return
        val lna = lnaGain
        val vga = vgaGain
        val withAmp = amp
        scope.launch(Dispatchers.IO) { r.setLnaGain(lna); r.setVgaGain(vga); r.setAmp(withAmp) }
    }

    /** Counts starts and stops: a start still opening the radio when [stop] comes is dropped. */

    private var startGen = 0


    fun stop() {

        startGen++
        dspRunning = false
        val r = radio
        radio = null
        running = false
        if (r != null) scope.launch(Dispatchers.IO) { r.close() }
    }

    fun clear() { messages = emptyList() }

    internal fun setForTest(list: List<AcarsMessage>) { messages = list; running = true }

    fun csv(): String = buildString {
        val fmt = isoUtc()
        fun cell(v: Any?): String { val s = v?.toString() ?: ""; return csvQuote(s) }
        append("heure_utc,frequence_mhz,immatriculation,vol,label,bloc,numero,sens,texte\r\n")
        messages.reversed().forEach { m ->
            append(listOf(fmt.format(Date(m.timeMs)), m.freqMhz, m.registration, m.flight, m.label, m.blockId, m.msgNo, if (m.downlink) S(R.string.aircraftground) else S(R.string.groundaircraft), m.text).joinToString(",") { cell(it) })
            append("\r\n")
        }
    }

    companion object {
        private const val POOL = 32
        private const val MAX = 500
    }
}

private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

@Composable
fun AcarsTool(vm: MainViewModel) {
    val c = vm.tools.acars
    TakeHandoff(com.allnetworktools.model.Tool.Acars) { c.free.offer(it, SdrHandoff.near(it, 15_000, 131_525_000, 131_725_000, 131_825_000)) }
    val actions = LocalActions.current
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    if (c.messages.isNotEmpty()) TopBarAction(Sym.Download) {
        val snapshot = c.csv()
        actions.saveFile("acars-${Export.stamp(System.currentTimeMillis())}.csv", "text/csv") { snapshot.toByteArray() }
    }
    val aircraft = c.messages.map { it.registration }.filter { it.isNotBlank() }.distinct().size
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("${c.messages.size}", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_messages, c.messages.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            // With a free channel, the three European ones in the text give way to it.
            val heard = S(R.string.n_131_525_131_725_131_825, aircraft, P(R.plurals.p_aircraft, aircraft))
            val own = if (c.free.on) c.free.hz() else null
            Text(if (own == null) heard else heard.replace(Regex("131[.,]525 / 131[.,]725 / 131[.,]825"), FreeFrequency.mhz(own)), style = rf(14, 20))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.listening_on_the_3_channels), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("AcarsTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.messages.isNotEmpty()) {
                SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    com.allnetworktools.ui.components.LiveRows("acars", c.messages.take(200), { m -> m }, tapToSee = false) { i, m ->
                        if (i > 0) Hairline()
                        MessageRow(m)
                    }
                }
            } else ReceiveEmpty(c.running || c.starting, Sym.Flight, S(R.string.receive_none_yet), S(R.string.receive_none_yet_body))
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                FreeFrequencySettings(c.free, c.running || c.starting)
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(
                        S(R.string.acars_is_the_text_messaging_between) +
                            S(R.string.messages_are_short_and_spread_out) +
                            S(R.string.the_3_european_channels_are_monitored),
                        style = rf(13, 18), color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageRow(m: AcarsMessage) {
    val acc = AntTheme.accent
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(if (m.downlink) Sym.Flight else Sym.CellTower, acc.container, acc.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(
                listOfNotNull(m.flight, m.registration.ifBlank { null }).joinToString(" · ").ifEmpty { S(R.string.ground_station) },
                style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${clock.format(Date(m.timeMs))} · ${"%.3f".format(Locale.getDefault(), m.freqMhz)} · ${m.label}" + (Acars.Labels[m.label]?.let { " $it" } ?: "") +
                    if (m.downlink) S(R.string.aircraft_ground) else S(R.string.ground_aircraft),
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
            )
            if (m.text.isNotBlank()) Text(m.text, Modifier.padding(top = 4.dp), style = rf(13, 18), maxLines = 6, overflow = TextOverflow.Ellipsis)
        }
    }
}
