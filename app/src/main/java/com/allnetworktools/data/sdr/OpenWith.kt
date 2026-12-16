package com.allnetworktools.data.sdr

import com.allnetworktools.model.Tool

/**
 * The decoders a frequency marked on the spectrum can be opened with, picked by hand rather than by the automatic
 * guess (issue #42): the guess misses CW and weak signals such as FT8, which a spectrum cannot tell apart by width.
 * A tool is offered only where it can work: every tool of a known use covering the frequency, the HF text and
 * digital modes on shortwave, and Listen anywhere.
 */
object OpenWith {
    private const val M = 1_000_000L

    /** Shortwave: where the HF text decoders tune any frequency (they take the one handed over). */
    private val Hf = 1 * M..30 * M

    /**
     * FT8, JS8 and WSPR are decoded on their dial frequencies only, so that tool is offered on the amateur bands that
     * hold them, from 160 m to 6 m; it then opens on the band's dial nearest the frequency.
     */
    private val DigitalBands = listOf(
        1_800_000L..2_000_000L, 3_500_000L..3_800_000L, 5_350_000L..5_367_000L, 7_000_000L..7_200_000L,
        10_100_000L..10_150_000L, 14_000_000L..14_350_000L, 18_068_000L..18_168_000L, 21_000_000L..21_450_000L,
        24_890_000L..24_990_000L, 28_000_000L..29_700_000L, 50_000_000L..52_000_000L,
    )

    /** Kinds whose devices ProtoView (any on-off keyed remote) also reads. */
    private val PulseKinds = setOf("ism433", "tpms", "srd868", "ism915")

    /** The tools for [hz], the known uses' own decoders first, Listen last; none twice. */
    fun tools(hz: Long): List<Tool> {
        val out = LinkedHashSet<Tool>()
        val kinds = SignalId.Kinds.filter { k -> k.ranges.any { hz in it } }
        kinds.forEach { k -> k.tool?.takeIf { it != Tool.Listen }?.let(out::add) }
        if (kinds.any { it.key in PulseKinds }) out += Tool.ProtoView
        if (kinds.any { it.key == "tetra" }) out += Tool.Tetrapol
        if (hz in Hf) { out += Tool.HfText; out += Tool.Rtty }
        if (DigitalBands.any { hz in it }) out += Tool.Hf
        out += Tool.Listen
        return out.toList()
    }

    /** The FT8, JS8 or WSPR dial of [mode] nearest [hz], for the FT8 tool opened on it. */
    fun nearestDial(mode: HfMode, hz: Long): HfBand = HfBands.of(mode).minBy { kotlin.math.abs(it.dialHz - hz) }
}
