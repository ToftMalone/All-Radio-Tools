package com.allnetworktools.ui.pages.sdr

import com.allnetworktools.data.sdr.AutoGain
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import android.os.Looper
import android.os.Handler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.allnetworktools.ui.components.SegmentedRow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.Page
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.PillButton
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.ShapeBadge
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.TechChip
import com.allnetworktools.ui.components.cookieShape
import com.allnetworktools.ui.components.fadeUp
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import java.util.Locale
import com.allnetworktools.R
import com.allnetworktools.util.S

internal fun snr(db: Double) = "%+.1f dB".format(Locale.getDefault(), db)

@Composable
fun SdrDashboard(vm: MainViewModel) {
    val roles = AntTheme.net.sdr
    val c = vm.tools.spectrum
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val open = { t: Tool -> vm.navigate { it.copy(page = Page.ToolPage(t)) } }
    PagePanes(even = true, left = {
        Column(
            Modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(roles.container)
                .clickable { open(Tool.Spectrum) }.padding(20.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                ShapeBadge(Sym.BarChart, cookieShape(), 64.dp, roles.accent, roles.onAccent, 30.dp, spinMs = 20_000)
                if (c.running) TechChip(S(R.string.listening_3), roles.accent, roles.onAccent)
            }
            Text(S(R.string.spectrum_analyser), Modifier.padding(top = 16.dp), style = gs(24, 30, 500), color = roles.onContainer)
            Text(
                spectrumSubtitle(device),
                Modifier.padding(top = 4.dp).graphicsLayer { alpha = 0.85f }, style = rf(14, 20), color = roles.onContainer,
            )
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.End) {
                PillButton(S(R.string.open_2), { open(Tool.Spectrum) }, icon = Sym.PlayArrow, height = 48.dp)
            }
        }
    }, right = {
        InfoList(S(R.string.receiver)) {
            InfoRow(S(R.string.hardware), device?.name ?: "—")
            InfoRow(S(R.string.listen_mode), S(R.string.receive_only_3))
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(
                    S(R.string.the_hackrf_only_receives_while_a) +
                        S(R.string.the_app_never_transmits_decoding_is),
                    style = rf(13, 18), color = cs.onSurfaceVariant,
                )
            }
        }
    })
}

/** "Just now", "12 s ago" or "3 min ago". */
internal fun agoText(now: Long, t: Long): String {
    val s = ((now - t) / 1000).coerceAtLeast(0)
    return if (s <= 2) S(R.string.just_now) else if (s < 60) S(R.string.s_ago, s.toString()) else S(R.string.min_ago, (s / 60).toString())
}

@Composable
internal fun Empty(text: String) {
    SectionCard { Text(text, style = rf(13, 18), color = cs.onSurfaceVariant) }
}

/**
 * The HackRF's gains for one tool: the LNA and VGA values it offers by hand, the +14 dB amplifier when it has one, and
 * the automatic mode, on by default, which moves over the radio's whole range ([AutoGain]) for the tool's [profile].
 */
class SdrGain(
    lnaSteps: List<Int>, lna: Int, vgaSteps: List<Int>, vga: Int, amp: Boolean? = null,
    profile: com.allnetworktools.data.sdr.GainProfile = com.allnetworktools.data.sdr.GainProfile.Narrow,
) {
    /** What the tool's signals ask of the automatic gain; a tool whose mode changes (Listen) sets it again. */
    var profile = profile
        set(v) { field = v; session?.profile = v; advisor.profile = v }
    var auto by mutableStateOf(true)
    /** The tool sets the LNA and VGA itself in Auto (one gain for each channel it hops to); the amplifier is still tested here. */
    var steered = false
        set(v) { field = v; session?.steered = v }
    /** The amplifier's test has the radio: it must stay where it is, at the test's gains. */
    val testing: Boolean get() = session?.testing == true
    var lna by mutableIntStateOf(lna)
    var vga by mutableIntStateOf(vga)
    /** Null when the tool does not offer the amplifier. */
    var amp by mutableStateOf(amp)

    /**
     * What the radio's amplifier must be: the user's choice, unless found dead, briefly off for a check, or set by the
     * amplifier's test while it runs.
     */
    val ampOn: Boolean get() = session?.takeIf { attachedTo != null && attachedTo === com.allnetworktools.data.sdr.SdrSettings.active }
        ?.ampOn(amp, auto) ?: (amp == true && !com.allnetworktools.data.sdr.AmpHealth.dead)

    private val main = Handler(Looper.getMainLooper())
    /** The gain on the radio's thread, made for the radio opened at [attach]. */
    @Volatile private var session: com.allnetworktools.data.sdr.GainSession? = null
    /**
     * The radio [session] was made for: once it is closed (the tool stopped), the session's test or probe no longer
     * says what the amplifier is, so a tool opening the radio again starts from the user's choice.
     */
    @Volatile private var attachedTo: com.allnetworktools.data.sdr.SdrRadio? = null
    private var onAdjust: () -> Unit = {}
    private val advisor = com.allnetworktools.data.sdr.GainAdvisor(profile)
    /** With the gain set by hand: too strong, too weak or right, from the samples (null until known, and in Auto). */
    var advice by mutableStateOf<com.allnetworktools.data.sdr.GainAdvice?>(null)
        private set

    /** Called when reception starts: from then on, in automatic mode, [onAdjust] pushes each new step to the radio. */
    fun attach(onAdjust: () -> Unit) {
        this.onAdjust = onAdjust
        val kind = com.allnetworktools.data.sdr.SdrSettings.kind
        val radio = com.allnetworktools.data.sdr.SdrSettings.active
        attachedTo = radio
        session = com.allnetworktools.data.sdr.GainSession(
            profile,
            hasAmp = kind == null || kind == com.allnetworktools.data.sdr.SdrKind.HackRf,
            scale = kind?.dbPerUnit ?: 1.0,
            pipelineBytes = radio?.pipelineBytes ?: 0L,
            confirmed = radio is com.allnetworktools.data.sdr.ManagedRadio,
        ).also {
            it.log = { line -> com.allnetworktools.util.DebugLog.i("SDR", line) }
            it.steered = steered
            it.start(lna, vga)
        }
        advisor.reset()
        advice = null
    }

    /** Back from a transmission: a mishap there is a classic way to kill the amplifier, so it is tested again. */
    fun retest() { session?.retest() }

    /** Samples as they arrive from the radio, on its thread. */
    fun feed(buf: ByteArray, len: Int) {
        val s = session ?: return
        val now = System.nanoTime()
        val radio = com.allnetworktools.data.sdr.SdrSettings.active as? com.allnetworktools.data.sdr.ManagedRadio
        val auto = auto
        val step = s.feed(buf, len, now, auto, amp, lna, vga, radio?.gainAppliedNs ?: 0L, radio?.tunedHz ?: 0L)
        if (step != null) {
            main.post {
                // Moved to manual meanwhile: the gains are the user's now.
                if (step.gains && this.auto) { lna = step.lna; vga = step.vga }
                onAdjust()
            }
        }
        if (!auto && advisor.feed(buf, len, now)) { val a = advisor.advice; main.post { if (!this.auto) advice = a } }
    }

    fun setAuto() {
        auto = true
        advice = null
        advisor.reset()
        session?.start(lna, vga)
    }
}

/**
 * The gains as sliders over the radio's whole range, with one Auto switch for all of them. While Auto runs, the sliders
 * follow the values it picks, in its own colour; moving one goes back to manual.
 */
@Composable
internal fun GainSettings(g: SdrGain, onChange: () -> Unit) {
    val kind = com.allnetworktools.data.sdr.SdrSettings.kind
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val steps = kind?.gainSteps
        if (steps != null) {
            // A radio with its own gain scale: one slider in its own steps instead of the HackRF's LNA / VGA / amplifier.
            NativeGainLine(kind, steps, g, onChange)
        } else {
            AntFilterChip(S(R.string.auto_gain), g.auto, { if (g.auto) g.auto = false else g.setAuto(); onChange() })
            GainSlider(S(R.string.lna_gain_db), g.lna, 0, 40, 8, g.auto, onChange) { g.auto = false; g.lna = it }
            GainSlider(S(R.string.vga_gain_db), g.vga, 0, 62, 2, g.auto, onChange) { g.auto = false; g.vga = it }
            g.amp?.let { on ->
                Text(S(R.string.preamplifier), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                if (com.allnetworktools.data.sdr.AmpHealth.dead) {
                    // Found dead this session: kept off, and the user may try it again.
                    Text(S(R.string.sdr_amp_dead), style = rf(12, 16), color = cs.error)
                    androidx.compose.material3.TextButton({ com.allnetworktools.data.sdr.AmpHealth.reset(); onChange() }) { Text(S(R.string.sdr_amp_retry)) }
                } else {
                    AntFilterChip(S(R.string.amp_14_db), on, { g.amp = !on; onChange() })
                }
            }
        }
        val advice = g.advice?.takeIf { !g.auto }
        val shownAdvice = androidx.compose.runtime.remember { arrayOfNulls<com.allnetworktools.data.sdr.GainAdvice>(1) }
        if (advice != null) shownAdvice[0] = advice
        com.allnetworktools.ui.components.AppearSection(advice != null) { shownAdvice[0]?.let { GainAdviceLine(it) } }
        if (kind?.biasTee == true) BiasTeeLine()
        ConverterLine()
    }
}

/** What the samples say of a gain set by hand. */
@Composable
private fun GainAdviceLine(a: com.allnetworktools.data.sdr.GainAdvice) {
    val (sym, color, text) = when (a) {
        com.allnetworktools.data.sdr.GainAdvice.TooStrong -> Triple(Sym.Warning, com.allnetworktools.ui.theme.AntTheme.net.poor, S(R.string.gain_advice_strong))
        com.allnetworktools.data.sdr.GainAdvice.TooWeak -> Triple(Sym.Info, com.allnetworktools.ui.theme.AntTheme.net.fair, S(R.string.gain_advice_weak))
        com.allnetworktools.data.sdr.GainAdvice.Good -> Triple(Sym.CheckCircle, com.allnetworktools.ui.theme.AntTheme.net.good, S(R.string.gain_advice_good))
    }
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        com.allnetworktools.ui.components.Symbol(sym, size = 18.dp, tint = color)
        Text(text, style = rf(12, 16, 500), color = color)
    }
}

/** An up- or down-converter in front of the radio: what it adds to the frequency, in MHz. */
@Composable
private fun ConverterLine() {
    val st = com.allnetworktools.data.sdr.SdrSettings
    var text by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(converterText(st.converterHz)) }
    Text(S(R.string.sdr_converter), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AntFilterChip(S(R.string.sdr_converter_none), st.converterHz == 0L, { st.converterHz = 0L; text = "0" })
        AntFilterChip("Ham It Up +125 MHz", st.converterHz == 125_000_000L, { st.converterHz = 125_000_000L; text = "125" })
        AntFilterChip("SpyVerter +120 MHz", st.converterHz == 120_000_000L, { st.converterHz = 120_000_000L; text = "120" })
    }
    com.allnetworktools.ui.tools.HostInputField(
        text,
        { v ->
            text = v
            v.trim().replace(',', '.').toDoubleOrNull()?.takeIf { kotlin.math.abs(it) < 100_000.0 }?.let { st.converterHz = Math.round(it * 1e6) }
        },
        S(R.string.sdr_converter_mhz), Sym.Antenna, keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
    )
    Text(S(R.string.sdr_converter_hint), style = rf(12, 16), color = cs.onSurfaceVariant)
}

private fun converterText(hz: Long): String =
    java.math.BigDecimal(hz).divide(java.math.BigDecimal(1_000_000)).stripTrailingZeros().toPlainString()

@Composable
private fun NativeGainLine(kind: com.allnetworktools.data.sdr.SdrKind, steps: List<Int>, g: SdrGain, onChange: () -> Unit) {
    val st = com.allnetworktools.data.sdr.SdrSettings
    AntFilterChip(S(R.string.auto_gain), st.nativeAuto, {
        if (!st.nativeAuto) { st.nativeAuto = true; g.setAuto(); onChange() } else { st.nativeAuto = false; g.auto = false; onChange() }
    })
    val index = steps.indexOf(st.nativeGain).takeIf { it >= 0 } ?: steps.indices.minBy { kotlin.math.abs(steps[it] - st.nativeGain) }
    val label = S(R.string.sdr_gain_of, kind.label)
    GainSliderRow(label, if (st.nativeAuto) S(R.string.auto_gain) else "${steps[index]}" + if (kind.gainUnit.isNotEmpty()) " ${kind.gainUnit}" else "", st.nativeAuto)
    androidx.compose.material3.Slider(
        value = index.toFloat(),
        onValueChange = { v -> st.nativeAuto = false; g.auto = false; st.nativeGain = steps[Math.round(v).coerceIn(0, steps.size - 1)] },
        onValueChangeFinished = onChange,
        valueRange = 0f..(steps.size - 1).toFloat(),
        steps = (steps.size - 2).coerceAtLeast(0),
        colors = sliderColors(st.nativeAuto, ticks = steps.size <= 11),
    )
}

/** Power on the antenna port, for an active antenna or a preamplifier. */
@Composable
private fun BiasTeeLine() {
    val st = com.allnetworktools.data.sdr.SdrSettings
    Text(S(R.string.sdr_bias_tee), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
    AntFilterChip(S(R.string.sdr_bias_tee_chip), st.biasTee, {
        st.biasTee = !st.biasTee
        Thread { st.applyBiasTee() }.start()
    })
    if (st.biasTee) Text(S(R.string.sdr_bias_tee_warning), style = rf(12, 16), color = cs.error)
}

/** A gain's name, and its value on the right (in the automatic colour while Auto picks it). */
@Composable
private fun GainSliderRow(label: String, value: String, auto: Boolean) {
    androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, androidx.compose.ui.Modifier.weight(1f), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
        Text(value, style = rf(14, 18, 700, tnum = true), color = if (auto) cs.tertiary else cs.onSurface)
    }
}

/** Slider colours: the automatic colour while Auto picks the value; no tick marks when there are too many to read. */
@Composable
internal fun sliderColors(auto: Boolean, ticks: Boolean = true): androidx.compose.material3.SliderColors {
    val none = androidx.compose.ui.graphics.Color.Transparent
    return if (auto) androidx.compose.material3.SliderDefaults.colors(
        thumbColor = cs.tertiary, activeTrackColor = cs.tertiary, inactiveTrackColor = cs.tertiaryContainer,
        activeTickColor = if (ticks) cs.onTertiary else none, inactiveTickColor = if (ticks) cs.tertiary else none,
    ) else if (ticks) androidx.compose.material3.SliderDefaults.colors()
    else androidx.compose.material3.SliderDefaults.colors(activeTickColor = none, inactiveTickColor = none)
}

/** One gain stage as a slider from [min] to [max] in steps of [step] dB; the radio is set when the finger lifts. */
@Composable
private fun GainSlider(label: String, value: Int, min: Int, max: Int, step: Int, auto: Boolean, onChange: () -> Unit, onPick: (Int) -> Unit) {
    GainSliderRow(label, "$value dB", auto)
    androidx.compose.material3.Slider(
        value = value.toFloat().coerceIn(min.toFloat(), max.toFloat()),
        onValueChange = { v -> val snapped = min + Math.round((v - min) / step) * step; if (snapped != value || auto) onPick(snapped.coerceIn(min, max)) },
        onValueChangeFinished = onChange,
        valueRange = min.toFloat()..max.toFloat(),
        steps = ((max - min) / step - 1).coerceAtLeast(0),
        colors = sliderColors(auto, ticks = (max - min) / step <= 10),
    )
}

/** The tabs of an SDR tool: its map (when it has one), what it receives, and its settings. */
enum class ToolTab { Map, List, Main, Settings }

/** The tab picked in each tool, kept for the session so coming back to a tool shows the same tab. */
internal object ToolTabMemory {
    val chosen = androidx.compose.runtime.mutableStateMapOf<String, ToolTab>()
}

/**
 * The tab row under a tool's start button, as in the mesh tools: Map, List and Settings for a tool with a map; what it
 * receives and Settings otherwise. Settings holds the frequency, the gains, the bias tee and the explanation.
 */
@Composable
internal fun ToolTabRow(key: String, map: Boolean, mainLabel: String? = null): ToolTab {
    // In a wide window the map is always there, beside the tabs ([com.allnetworktools.ui.pages.PageStage]).
    val mapTab = map && !wideScreen
    val tabs = buildList {
        if (mapTab) add(ToolTab.Map to S(R.string.mesh_tab_map))
        // A tool with Reception / Transmission above names its main tab otherwise, so "Reception" is not there twice.
        add((if (map) ToolTab.List else ToolTab.Main) to (mainLabel ?: S(if (map) R.string.tool_tab_list else R.string.tool_tab_reception)))
        add(ToolTab.Settings to S(R.string.tool_tab_settings))
    }
    val current = ToolTabMemory.chosen[key]?.takeIf { t -> tabs.any { it.first == t } } ?: tabs.first().first
    SegmentedRow(tabs, current, { ToolTabMemory.chosen[key] = it }, Modifier.fillMaxWidth())
    return current
}

/**
 * The page of a tool without a map: [top] (summary, start button), then what it receives ([main]) and its [settings].
 * In a single column a tab row switches between the two. A wide window has room for both, so it has no tabs: the
 * settings under the start button, what is received on the right.
 */
@Composable
internal fun ToolPage(
    key: String, top: @Composable ColumnScope.() -> Unit, main: @Composable ColumnScope.() -> Unit,
    settings: @Composable ColumnScope.() -> Unit, mainLabel: String? = null,
) {
    if (wideScreen) PagePanes(left = { top(); settings() }, right = { main() })
    else PageColumn {
        top()
        if (ToolTabRow(key, map = false, mainLabel) == ToolTab.Main) main() else settings()
    }
}

/** The two sides of a tool that can transmit, chosen at the top of its page. */
enum class RxTx { Rx, Tx }

/** The side picked in each tool, for the session. */
internal object RxTxMemory {
    val chosen = androidx.compose.runtime.mutableStateMapOf<String, RxTx>()
}

/** Reception or transmission, at the very top of a tool that can do both: each side is its own page. */
@Composable
internal fun RxTxRow(key: String): RxTx {
    val current = RxTxMemory.chosen[key] ?: RxTx.Rx
    SegmentedRow(listOf(RxTx.Rx to S(R.string.tool_tab_reception), RxTx.Tx to S(R.string.tx_title)), current, { RxTxMemory.chosen[key] = it }, Modifier.fillMaxWidth())
    return current
}

/** "Spectrum and waterfall, 24 MHz to 1.766 GHz" for the radio plugged in (through its converter); no range without one. */
internal fun spectrumSubtitle(device: com.allnetworktools.data.sdr.SdrDevice?): String =
    device?.let {
        val r = com.allnetworktools.data.sdr.SdrSettings.tunable(it.kind, it.usb?.productName)
        S(R.string.spectrum_and_waterfall_range, hzLabel(r.first), hzLabel(r.last))
    } ?: S(R.string.spectrum_and_waterfall)

/** A frequency in the unit that reads best, without useless decimals: "500 kHz", "24 MHz", "1.766 GHz". */
internal fun hzLabel(hz: Long): String {
    val (div, unit) = when {
        hz >= 1_000_000_000L -> 1_000_000_000L to "GHz"
        hz >= 1_000_000L -> 1_000_000L to "MHz"
        else -> 1_000L to "kHz"
    }
    val n = java.math.BigDecimal(hz).divide(java.math.BigDecimal(div)).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    val sep = java.text.DecimalFormatSymbols.getInstance(java.util.Locale.getDefault()).decimalSeparator
    return "${if (sep == ',') n.replace('.', ',') else n} $unit"
}

/**
 * Where a receiving tool lists what it heard, while there is nothing: before the start, what will show up here; once
 * receiving, the tool's own "nothing yet" ([title], [body]).
 */
@Composable
internal fun ReceiveEmpty(running: Boolean, icon: String, title: String, body: String) {
    if (running) com.allnetworktools.ui.tools.ToolEmpty(icon, title, body, null)
    else com.allnetworktools.ui.tools.ToolEmpty(icon, S(R.string.ready_to_listen), S(R.string.ready_to_listen_body), null)
}
