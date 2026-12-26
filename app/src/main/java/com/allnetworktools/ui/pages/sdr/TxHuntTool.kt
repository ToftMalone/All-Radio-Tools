package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.CarrierHunter
import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.HuntEmitter
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.SweepPlan
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.LevelBar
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
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** A part of the spectrum to sweep. */
data class HuntRange(val label: Int, val startHz: Long, val stopHz: Long)

val HuntRanges = listOf(
    HuntRange(R.string.hunt_all, 1_000_000L, 6_000_000_000L),
    HuntRange(R.string.hunt_vhf_uhf, 30_000_000L, 1_000_000_000L),
    HuntRange(R.string.hunt_bugs, 380_000_000L, 470_000_000L),
    HuntRange(R.string.hunt_cellular, 700_000_000L, 2_700_000_000L),
    HuntRange(R.string.hunt_wifi, 2_400_000_000L, 2_500_000_000L),
    HuntRange(R.string.hunt_58, 5_650_000_000L, 5_950_000_000L),
)

/**
 * Transmitter hunt: the radio sweeps a range again and again, learns what is on the air in the first sweeps, and then
 * points out any transmitter that appears: a continuous carrier (a bug, a tracker, a hidden camera's link) or bursts (a
 * remote, a walkie-talkie). The fastest rate the radio has, 75 % of it used per step, 40 ms on each.
 */
class TxHuntController(private val repo: SdrRepository, private val scope: CoroutineScope, private val onAcquire: () -> Unit = {}) : SdrErrorHolder {
    val gain = SdrGain(listOf(0, 8, 16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 24, amp = false, profile = com.allnetworktools.data.sdr.GainProfile.Wideband)
    var range by mutableStateOf(HuntRanges[1])
    var running by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var emitters by mutableStateOf<List<HuntEmitter>>(emptyList())
        private set
    var sweeps by mutableIntStateOf(0)
        private set
    var learning by mutableStateOf(true)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var sweepSeconds by mutableFloatStateOf(0f)
        private set
    /** The part of the range this radio really sweeps. */
    var swept by mutableStateOf<LongRange?>(null)
        private set
    /** What steady carriers were proven to be (DMR, TETRA), by their frequency. */
    var kinds by mutableStateOf<Map<Long, com.allnetworktools.data.sdr.HuntKind>>(emptyMap())
        private set

    /** The proven kind of a carrier: proven within 25 kHz of it. */
    fun kindOf(hz: Long): com.allnetworktools.data.sdr.HuntKind? = kinds.entries.firstOrNull { kotlin.math.abs(it.key - hz) <= PROOF_NEAR }?.value

    override fun forgetError() { error = null }

    private var radio: SdrRadio? = null
    @Volatile private var dspRunning = false
    @Volatile private var relearnWanted = false
    private var startGen = 0

    val active: Boolean get() = running || starting

    fun relearn() { relearnWanted = true; kinds = emptyMap(); if (!running) { emitters = emptyList(); sweeps = 0; learning = true } }

    /** For screenshots. */
    internal fun setForTest(list: List<HuntEmitter>, sweeps: Int, running: Boolean, progress: Float, kinds: Map<Long, com.allnetworktools.data.sdr.HuntKind> = emptyMap()) {
        this.kinds = kinds
        emitters = list; this.sweeps = sweeps; learning = sweeps < 3; this.running = running; this.progress = progress
    }

    private fun rateFor(kind: SdrKind, product: String?): Int =
        listOf(20_000_000, 10_000_000, 6_000_000, 2_400_000, 2_000_000).first { kind.canRate(it, product) || it == 2_000_000 }

    /** With the radio's limits when they are known. */
    private fun outOfReach() = com.allnetworktools.data.sdr.sdrRangeText() ?: S(R.string.hunt_out_of_reach)

    fun start(device: SdrDevice) {
        if (running || starting) return
        val reach = SdrSettings.tunable(device.kind, device.usb?.productName)
        val lo = maxOf(range.startHz, reach.first)
        val hi = minOf(range.stopHz, reach.last)
        if (lo >= hi) { error = outOfReach(); return }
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
                // Open, the radio tells its real range: an RTL-SDR's FC0012 tuner covers less than was thought.
                val real = SdrSettings.tunable(device.kind, device.usb?.productName)
                val from = maxOf(lo, real.first)
                val to = minOf(hi, real.last)
                if (from >= to) {
                    withContext(Dispatchers.IO) { r.close() }
                    if (gen == startGen) error = outOfReach()
                    return@launch
                }
                val rate = rateFor(device.kind, device.usb?.productName)
                val ok = withContext(Dispatchers.IO) {
                    r.setSampleRate(rate, HackRf.filterFor(rate)) && r.setLnaGain(gain.lna) && r.setVgaGain(gain.vga) && r.setAmp(gain.ampOn)
                }
                if (!ok) {
                    val why = com.allnetworktools.data.sdr.sdrFailureText(r.lastFailure)
                    withContext(Dispatchers.IO) { r.close() }
                    if (gen == startGen) error = why
                    return@launch
                }
                if (gen != startGen) { withContext(Dispatchers.IO) { r.close() }; return@launch }
                radio = r
                swept = from..to
                emitters = emptyList(); sweeps = 0; learning = true; progress = 0f; kinds = emptyMap()
                // Slow tuners (RTL-SDR's R820T) need longer to settle than a HackRF.
                pipeline(r, SweepPlan(from, to, rate), CarrierHunter(from, to), if (device.kind == SdrKind.HackRf) 12L else 40L)
                // Null when the radio refused to start: the error has already stopped the tool.
                running = radio != null
            } finally {
                starting = false
            }
        }
    }

    private fun pipeline(r: SdrRadio, plan: SweepPlan, hunter: CarrierHunter, settleMs: Long) {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        val full = ArrayBlockingQueue<Pair<ByteArray, Int>>(POOL)
        repeat(POOL) { free.add(ByteArray(BUF)) }
        dspRunning = true
        Thread({
            val fft = Fft(FFT)
            val power = FloatArray(FFT)
            val peak = FloatArray(FFT)
            val burst = FloatArray(FFT)
            val usable = plan.stepHz
            val binHz = plan.rate.toDouble() / FFT
            // Each step listens for DWELL_MS, long enough to catch a burst (a remote, a walkie-talkie keyed up), and
            // takes at most MAX_FRAMES FFTs spread over it.
            val take = ByteArray(2 * (plan.rate.toLong() * DWELL_MS / 1000).toInt())
            val stride = maxOf(2 * FFT, take.size / MAX_FRAMES / 2 * 2)
            // Steady carriers to prove (DMR, TETRA): what each was, and the sweep it was last tried in.
            var known = emptyList<HuntEmitter>()
            val proven = java.util.concurrent.ConcurrentHashMap<Long, com.allnetworktools.data.sdr.HuntKind>()
            val tried = HashMap<Long, Int>()
            while (dspRunning) dspStep {
                val t0 = System.currentTimeMillis()
                if (relearnWanted) { relearnWanted = false; hunter.relearn(); proven.clear(); tried.clear(); known = emptyList() }
                plan.centers.forEachIndexed { i, c ->
                    if (!dspRunning) return@Thread
                    r.setFrequency(c)
                    // What came in while the tuner moved is thrown away.
                    val until = System.currentTimeMillis() + settleMs
                    while (System.currentTimeMillis() < until) full.poll(5, TimeUnit.MILLISECONDS)?.let { free.offer(it.first) }
                    var got = 0
                    while (got < take.size && dspRunning) {
                        val (b, n) = full.poll(200, TimeUnit.MILLISECONDS) ?: break
                        val m = minOf(n, take.size - got)
                        System.arraycopy(b, 0, take, got, m)
                        got += m
                        free.offer(b)
                    }
                    if (CarrierHunter.spectra(take, got, fft, power, peak, stride, burst) > 0) hunter.step(c, binHz, power, usable, peak, burst)
                    // One steady carrier of this step not proven yet (tried again every 5 sweeps): 150 ms more of it.
                    val sweep = hunter.sweepsDone
                    val e = known.firstOrNull { e ->
                        !e.gone && !e.bursty && kotlin.math.abs(e.hz - c) < usable / 2 - PROOF_NEAR &&
                            proven.keys.none { kotlin.math.abs(it - e.hz) <= PROOF_NEAR } && sweep - (tried[e.hz] ?: -PROOF_EVERY) >= PROOF_EVERY
                    }
                    if (e != null) {
                        tried[e.hz] = sweep
                        val ch = com.allnetworktools.data.sdr.HuntChannel(plan.rate, (e.hz - c).toDouble(), com.allnetworktools.data.sdr.HuntProof.SAMPLES)
                        val until2 = System.currentTimeMillis() + 600
                        while (!ch.full && dspRunning && System.currentTimeMillis() < until2) {
                            val (b, n) = full.poll(200, TimeUnit.MILLISECONDS) ?: break
                            free.lend(b) { ch.feed(b, n) }
                        }
                        com.allnetworktools.data.sdr.HuntProof.prove(ch.re, ch.im, ch.size)?.let { k ->
                            proven[e.hz] = k
                            val snap = HashMap(proven)
                            scope.launch { kinds = snap }
                        }
                    }
                    if (i % 8 == 0) { val p = (i + 1f) / plan.centers.size; scope.launch { progress = p } }
                }
                val list = hunter.endSweep()
                known = list
                val done = hunter.sweepsDone
                val learn = hunter.learning
                val secs = (System.currentTimeMillis() - t0) / 1000f
                scope.launch { emitters = list; sweeps = done; learning = learn; progress = 0f; sweepSeconds = secs }
            }
        }, "sdr-hunt").start()
        gain.attach { applyGains() }
        r.startRx(
            onSamples = { data, len ->
                gain.feed(data, len)
                free.poll()?.let { b -> val n = minOf(len, b.size); System.arraycopy(data, 0, b, 0, n); full.offer(b to n) }
            },
            onError = { msg -> scope.launch { error = msg; stop() } },
        )
    }

    fun applyGains() {
        val r = radio ?: return
        val lna = gain.lna; val vga = gain.vga; val amp = gain.ampOn
        scope.launch(Dispatchers.IO) { r.setLnaGain(lna); r.setVgaGain(vga); r.setAmp(amp) }
    }

    fun stop() {
        startGen++
        dspRunning = false
        val r = radio
        radio = null
        running = false
        progress = 0f
        if (r != null) scope.launch(Dispatchers.IO) { r.close() }
    }

    private companion object {
        const val POOL = 32
        const val BUF = 262_144
        const val FFT = 1024
        const val DWELL_MS = 40L
        const val MAX_FRAMES = 128
        /** A proof holds for the carrier within this (Hz): the hunt's cells are 25 kHz. */
        const val PROOF_NEAR = 25_000L
        const val PROOF_EVERY = 5
    }
}

@Composable
fun TxHuntTool(vm: MainViewModel) {
    val c = vm.tools.hunt
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val timeFmt = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    PageColumn {
        val live = c.emitters.filter { !it.gone }
        HeroCard {
            Text(
                when {
                    !c.active -> S(R.string.hunt_title)
                    c.learning -> S(R.string.hunt_learning, minOf(c.sweeps + 1, 3), 3)
                    live.isEmpty() -> S(R.string.hunt_quiet)
                    else -> P(R.plurals.p_hunt_new, live.size, live.size)
                },
                style = rf(24, 30, 600),
            )
            Text(
                listOfNotNull(
                    "${hzLabel((c.swept ?: c.range.startHz..c.range.stopHz).first)} – ${hzLabel((c.swept ?: c.range.startHz..c.range.stopHz).last)}",
                    if (c.sweeps > 0) P(R.plurals.p_hunt_sweeps, c.sweeps, c.sweeps) else null,
                    if (c.sweepSeconds > 0) S(R.string.hunt_sweep_time, "%.0f".format(Locale.getDefault(), c.sweepSeconds)) else null,
                ).joinToString(" · "),
                style = rf(14, 20, tnum = true),
            )
            if (c.running) LevelBar(c.progress, AntTheme.accent.accent, Modifier.padding(top = 10.dp))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && live.isNotEmpty() -> HeroChip(S(R.string.hunt_alert), AntTheme.net.poor, blink = true)
                    c.running -> HeroChip(S(R.string.hunt_sweeping), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.active) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.hunt_start), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        if (!c.active) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HuntRanges.forEach { r -> AntFilterChip(S(r.label), c.range == r, { c.range = r }) }
            }
        }
        val tab = ToolTabRow("TxHunt", map = false)
        if (tab == ToolTab.Main) {
            if (c.emitters.isEmpty()) {
                if (c.running) com.allnetworktools.ui.tools.ToolEmpty(Sym.Sensors, if (c.learning) S(R.string.hunt_learning_title) else S(R.string.hunt_none), if (c.learning) S(R.string.hunt_learning_body) else S(R.string.hunt_none_body), null)
                else ReceiveEmpty(false, Sym.Sensors, "", "")
            } else {
                SectionTitle(S(R.string.hunt_found))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    LiveRows("hunt", c.emitters, { it.hz }, tapToSee = true) { i, e ->
                        Row(
                            Modifier.fillMaxWidth().clip(groupShape(i, c.emitters.size)).background(cs.surfaceContainerLow)
                                .clickable {
                                    // The radio goes to Listen, on this carrier.
                                    c.stop()
                                    vm.tools.listen.listenAt(e.hz)
                                    vm.navigate { it.copy(page = com.allnetworktools.Page.ToolPage(com.allnetworktools.model.Tool.Listen)) }
                                }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(Modifier.size(36.dp).clip(CircleShape).background(if (e.gone) cs.surfaceContainerHighest else AntTheme.net.poor.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                                Symbol(if (e.bursty) Sym.Bolt else Sym.Antenna, size = 20.dp, tint = if (e.gone) cs.onSurfaceVariant else AntTheme.net.poor)
                            }
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(hzLabel(e.hz), style = rf(16, 22, 600, tnum = true))
                                    // Proven by its sync patterns or training sequences.
                                    c.kindOf(e.hz)?.let { k ->
                                        Text(
                                            k.label, Modifier.clip(RoundedCornerShape(6.dp)).background(AntTheme.accent.container).padding(horizontal = 6.dp, vertical = 1.dp),
                                            style = rf(11, 14, 700), color = AntTheme.accent.onContainer,
                                        )
                                    }
                                }
                                Text(
                                    if (e.bursty) listOf(
                                        S(R.string.hunt_rise, "%+.0f".format(Locale.getDefault(), e.riseDb)),
                                        P(R.plurals.p_hunt_bursts, e.bursts, e.bursts),
                                        S(R.string.hunt_last_burst, timeFmt.format(Date(e.lastSeenMs))),
                                    ).joinToString(" · ") else listOf(
                                        S(R.string.hunt_rise, "%+.0f".format(Locale.getDefault(), e.riseDb)),
                                        S(R.string.hunt_since, timeFmt.format(Date(e.firstSeenMs))),
                                        if (e.gone) S(R.string.hunt_gone) else S(R.string.hunt_on_air),
                                    ).joinToString(" · "),
                                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                                )
                            }
                            // Walk to it: the localisation tool takes the radio on this carrier.
                            com.allnetworktools.ui.components.IconCircleButton(Sym.LocationSearching, {
                                c.stop()
                                SdrHandoff.offer(com.allnetworktools.model.Tool.Locate, e.hz)
                                vm.navigate { it.copy(page = com.allnetworktools.Page.ToolPage(com.allnetworktools.model.Tool.Locate)) }
                            }, size = 40.dp, tint = AntTheme.accent.accent, label = S(R.string.hunt_locate))
                            Symbol(Sym.Headphones, size = 20.dp, tint = cs.onSurfaceVariant)
                        }
                    }
                }
                if (c.running) com.allnetworktools.ui.tools.ToolButtons(com.allnetworktools.ui.tools.ToolButton(S(R.string.hunt_relearn), Sym.Refresh, com.allnetworktools.ui.tools.BtnKind.Outline) { c.relearn() })
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard { GainSettings(c.gain) { c.applyGains() } }
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.hunt_how), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}
