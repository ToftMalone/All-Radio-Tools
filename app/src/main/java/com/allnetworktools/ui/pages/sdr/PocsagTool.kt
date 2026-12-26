package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.PocsagMessage
import com.allnetworktools.data.sdr.PocsagNetwork
import com.allnetworktools.data.sdr.PocsagNetworks
import com.allnetworktools.data.sdr.PocsagReceiver
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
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
import com.allnetworktools.ui.tools.HostInputField
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.Export
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong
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
 * POCSAG pagers: every channel of a paging network heard at once from one 2 MS/s capture, at the three bit rates.
 * Messages stay in memory for the session only.
 */
class PocsagController(private val repo: SdrRepository, private val scope: CoroutineScope, private val onAcquire: () -> Unit = {}) : SdrErrorHolder {
    /** A network from [PocsagNetworks], or null for the single frequency in [customMhz]. */
    var network by mutableStateOf<PocsagNetwork?>(PocsagNetworks.France)
    var customMhz by mutableStateOf("466.075")
    /** Scan mode: the whole capture around [customMhz] is searched for pagers instead of a known network. */
    var scan by mutableStateOf(false)
    /** The carriers the scan found, with the pages each bit rate decoded on them. */
    var carriers by mutableStateOf<List<com.allnetworktools.data.sdr.PagerCarrier>>(emptyList())
        private set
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
    var messages by mutableStateOf<List<PocsagMessage>>(emptyList())
        private set
    var listening by mutableStateOf<List<Long>>(emptyList())
        private set

    override fun forgetError() { error = null }

    private var radio: SdrRadio? = null
    @Volatile private var dspRunning = false

    fun parsedCustomHz(): Long? = customMhz.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 100.0..1000.0 }?.let { (it * 1e6).roundToLong() }

    fun channels(): List<Long>? = if (scan) parsedCustomHz()?.let { listOf(it) } else network?.channelsHz ?: parsedCustomHz()?.let { listOf(it) }

    /** Picks a carrier found by the scan: the tool then listens to it alone. */
    fun listenTo(hz: Long) {
        if (running) stop()
        scan = false
        network = null
        customMhz = "%.5f".format(Locale.US, hz / 1e6).trimEnd('0').trimEnd('.')
    }

    fun start(device: SdrDevice) {
        if (running || starting) return
        val chans = channels() ?: run { error = S(R.string.invalid_frequency_100_to_1000_mhz); return }
        onAcquire()
        error = null
        starting = true
        val gen = ++startGen
        scope.launch {
            try {
                if (!repo.hasPermission(device) && !repo.requestPermission(device)) { error = S(R.string.usb_access_to_the_hackrf_refused); return@launch }
                // Stopped while Android asked for USB access: the radio is not even opened.
                if (gen != startGen) return@launch
                // a restart: the radio this tool just let go must be closed before it is opened again
                closing?.join()
                val r = withContext(Dispatchers.IO) { repo.open(device) } ?: run { error = sdrOpenError(); return@launch }
                val lna = lnaGain
                val vga = vgaGain
                val withAmp = amp
                val rate = PocsagReceiver.SAMPLE_RATE
                // Scanning: tuned 100 kHz above the frequency given, so the DC spike is not on it.
                val centre = if (scan) chans.first() + 100_000 else PocsagReceiver.centre(chans)
                val ok = withContext(Dispatchers.IO) {
                    r.setSampleRate(rate, HackRf.filterFor(rate)) && r.setFrequency(centre) &&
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
                listening = chans
                carriers = emptyList()
                startPipeline(r, chans, if (scan) centre else null)
                // Null when the radio refused to start: the error has already stopped the tool.
                running = radio != null
            } finally {
                starting = false
            }
        }
    }

    private fun startPipeline(r: SdrRadio, chans: List<Long>, scanCentre: Long?) {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        val full = ArrayBlockingQueue<Pair<ByteArray, Int>>(POOL)
        repeat(POOL) { free.add(ByteArray(131072)) }
        val onMessage: (PocsagMessage) -> Unit = { m -> scope.launch { messages = (listOf(m.copy(timeMs = System.currentTimeMillis())) + messages).take(MAX) } }
        val rx: (ByteArray, Int) -> Unit = if (scanCentre != null) {
            val sc = com.allnetworktools.data.sdr.PocsagScanner(scanCentre, onMessage, { list -> scope.launch { carriers = list } })
            sc::feed
        } else PocsagReceiver(chans, onMessage = onMessage)::feed
        dspRunning = true
        Thread({
            while (dspRunning) dspStep {
                val item = full.poll(200, TimeUnit.MILLISECONDS) ?: continue
                rx(item.first, item.second)
                free.offer(item.first)
            }
        }, "sdr-pocsag").start()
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
        listening = emptyList()
        if (r != null) closing = scope.launch(Dispatchers.IO) { r.close() }
    }

    /** The close of the radio stopped last, which a new start waits for. */
    private var closing: kotlinx.coroutines.Job? = null

    /** Applies a setting that needs the radio opened again; when it was receiving, it starts again by itself (GitHub issue 32). */
    fun restartWith(device: SdrDevice?, change: () -> Unit) {
        if (starting) return
        val was = running
        if (was) stop()
        change()
        if (was && device != null) start(device)
    }

    internal fun setForTest(list: List<PocsagMessage>) { messages = list; listening = PocsagNetworks.France.channelsHz; running = true }

    fun csv(): String = buildString {
        val fmt = isoUtc()
        fun cell(v: Any?): String { val s = v?.toString() ?: ""; return csvQuote(s) }
        append("heure_utc,frequence_mhz,bauds,ric,fonction,type,texte\r\n")
        messages.reversed().forEach { m ->
            append(listOf(fmt.format(Date(m.timeMs)), m.freqMhz, m.baud, m.ric, m.functionLetter, m.kind.name.lowercase(), m.text).joinToString(",") { cell(it) })
            append("\r\n")
        }
    }

    companion object {
        private const val POOL = 32
        private const val MAX = 500
    }
}

private fun mhzList(hz: List<Long>) = hz.joinToString(" · ") { "%.4f".format(Locale.getDefault(), it / 1e6).trimEnd('0').trimEnd(',', '.') }

@Composable
fun PocsagTool(vm: MainViewModel) {
    val c = vm.tools.pocsag
    TakeHandoff(com.allnetworktools.model.Tool.Pocsag) { hz -> if (c.network?.channelsHz?.any { kotlin.math.abs(it - hz) <= 6_000 } != true) { c.network = null; c.customMhz = FreeFrequency.mhz(hz) } }
    val actions = LocalActions.current
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    if (c.messages.isNotEmpty()) TopBarAction(Sym.Download) {
        val snapshot = c.csv()
        actions.saveFile("pocsag-${Export.stamp(System.currentTimeMillis())}.csv", "text/csv") { snapshot.toByteArray() }
    }
    val chans = c.listening.ifEmpty { c.channels().orEmpty() }
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("${c.messages.size}", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_messages, c.messages.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text(listOfNotNull(c.network?.name, mhzList(chans).takeIf { chans.isNotEmpty() }?.let { "$it MHz" }).joinToString("\n"), style = rf(14, 20))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(P(R.plurals.p_listening_channels, c.listening.size, c.listening.size), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null && c.channels() != null) { d?.let(c::start) }
        val tab = ToolTabRow("PocsagTool0", map = false)
        com.allnetworktools.ui.components.AppearSection(tab == ToolTab.Main && c.scan && (c.running || c.carriers.isNotEmpty())) {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
                Text(S(R.string.pocsag_scan_carriers), style = rf(14, 20, 600))
                if (c.carriers.isEmpty()) Text(S(R.string.pocsag_scan_none), Modifier.padding(vertical = 10.dp), style = rf(13, 18), color = cs.onSurfaceVariant)
                com.allnetworktools.ui.components.LiveRows("pocsag-carriers", c.carriers, { k -> k.hz }, tapToSee = true) { i, k ->
                    if (i > 0) Hairline()
                    Row(
                        Modifier.fillMaxWidth().clickable { c.listenTo(k.hz) }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(mhzList(listOf(k.hz)) + " MHz", style = rf(15, 20, 600, tnum = true))
                            Text(
                                listOfNotNull(
                                    "%.0f dBFS".format(Locale.getDefault(), k.peakDb),
                                    k.bestBaud?.let { S(R.string.pocsag_scan_best, it) } ?: S(R.string.pocsag_scan_no_page),
                                ).joinToString(" · "),
                                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                            )
                        }
                        Text(P(R.plurals.p_messages, k.pages).let { "${k.pages} $it" }, style = rf(13, 18, 600, tnum = true))
                    }
                }
            }
        }
        if (tab == ToolTab.Main) {
            if (c.messages.isEmpty()) {
                ReceiveEmpty(c.running || c.starting, Sym.Sms, S(R.string.pocsag_none_yet), S(R.string.pocsag_none_yet_body))
            } else {
                SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    com.allnetworktools.ui.components.LiveRows("pocsag", c.messages.take(200), { m -> m }, tapToSee = false) { i, m ->
                        if (i > 0) Hairline()
                        PageRow(m)
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.pocsag_network), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        (PocsagNetworks.all + listOf(null)).forEach { net ->
                            AntFilterChip(net?.name ?: S(R.string.pocsag_custom), !c.scan && c.network == net, {
                                if ((c.scan || c.network != net) && !c.starting) { c.restartWith(device) { c.scan = false; c.network = net } }
                            })
                        }
                        AntFilterChip(S(R.string.pocsag_scan), c.scan, {
                            if (!c.scan && !c.starting) { c.restartWith(device) { c.scan = true; c.network = null } }
                        })
                    }
                    if (c.scan) Text(S(R.string.pocsag_scan_hint), style = rf(12, 16), color = cs.onSurfaceVariant)
                    if ((c.network == null || c.scan) && !c.running) HostInputField(c.customMhz, { c.customMhz = it }, S(if (c.scan) R.string.pocsag_scan_centre else R.string.frequency_mhz), Sym.Antenna, keyboardType = KeyboardType.Decimal)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.pocsag_how_it_works) + "\n\n" + S(R.string.pocsag_flex_how), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

@Composable
private fun PageRow(m: PocsagMessage) {
    val acc = AntTheme.accent
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(if (m.kind == PocsagMessage.Kind.Tone) Sym.Notifications else Sym.Sms, acc.container, acc.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(if (m.flex) "FLEX ${m.ric.toLong() and 0xFFFFFFFFL}" else "RIC ${m.ric} · ${m.functionLetter}", style = rf(15, 20, 600, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${clock.format(Date(m.timeMs))} · ${mhzList(listOf((m.freqMhz * 1e6).roundToLong()))} MHz · ${m.baud} ${if (m.flex) "bit/s" else "bauds"}",
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
            )
            Text(
                if (m.kind == PocsagMessage.Kind.Tone) S(R.string.pocsag_tone_only) else m.text,
                Modifier.padding(top = 4.dp), style = rf(13, 18), maxLines = 8, overflow = TextOverflow.Ellipsis,
                color = if (m.kind == PocsagMessage.Kind.Tone) cs.onSurfaceVariant else cs.onSurface,
            )
        }
    }
}
