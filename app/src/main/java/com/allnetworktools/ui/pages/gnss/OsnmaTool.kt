package com.allnetworktools.ui.pages.gnss

import android.location.GnssNavigationMessage
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.unit.dp
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.osnma.ChainStatus
import com.allnetworktools.data.osnma.NmaStatus
import com.allnetworktools.data.osnma.Osnma
import com.allnetworktools.data.osnma.OsnmaReport
import com.allnetworktools.data.osnma.OsnmaSat
import com.allnetworktools.data.osnma.OsnmaVerdict
import com.allnetworktools.ui.components.EmptyStateCard
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.pages.wifi.levelColor
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import com.allnetworktools.util.fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

class OsnmaController {
    private var engine = Osnma()
    var report by mutableStateOf(OsnmaReport())
    /** When listening began (steady clock), to tell after a while that no Galileo page comes. */
    var startedMs by mutableLongStateOf(0L)

    @Synchronized
    fun reset() {
        engine = Osnma()
        report = OsnmaReport()
        startedMs = SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun feed(svid: Int, data: ByteArray, atMs: Long, utcMs: Long): OsnmaReport {
        engine.androidPage(svid, data, atMs, utcMs)
        return engine.report()
    }
}

@Composable
fun OsnmaTool(vm: MainViewModel) {
    val c = vm.tools.osnma
    val supported = remember { vm.gnssCapabilities()?.navigationMessages }
    LaunchedEffect(Unit) {
        if (c.startedMs == 0L) c.startedMs = SystemClock.elapsedRealtime()
        vm.gnssNav.collect { p ->
            if (p.type != GnssNavigationMessage.TYPE_GAL_I) return@collect
            c.report = withContext(Dispatchers.Default) { c.feed(p.svid, p.data, p.atMs, p.utcMs) }
        }
    }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { delay(5_000); now = SystemClock.elapsedRealtime() } }
    TopBarAction(Sym.RestartAlt) { c.reset() }
    OsnmaContent(c.report, supported, quiet = !c.report.started && now - c.startedMs > 60_000)
}

/** The verdict, the trust chain step by step, each satellite, the details. [quiet]: nothing came for a minute. */
@Composable
fun OsnmaContent(r: OsnmaReport, supported: Boolean?, quiet: Boolean) {
    PageColumn {
        if (supported == false) {
            EmptyStateCard(Sym.GppMaybe, S(R.string.osnma_unsupported_title), S(R.string.osnma_unsupported_body))
            Note(S(R.string.osnma_note))
            return@PageColumn
        }
        Verdict(r, quiet)
        TrustChain(r)
        if (r.satellites.isNotEmpty()) Satellites(r.satellites)
        if (r.started) Details(r)
        Note(S(R.string.osnma_note))
    }
}

@Composable
private fun Verdict(r: OsnmaReport, quiet: Boolean) {
    val authentic = r.satellites.count { it.navOk + it.timeOk > 0 }
    val (level, title, detail) = when (r.verdict) {
        OsnmaVerdict.Alert -> Triple(CheckLevel.Bad, S(R.string.osnma_alert), S(R.string.osnma_alert_detail))
        OsnmaVerdict.Suspect -> Triple(CheckLevel.Bad, S(R.string.osnma_suspect), P(R.plurals.p_osnma_suspect_detail, r.tagsFailed, r.tagsFailed))
        OsnmaVerdict.Unverified -> Triple(CheckLevel.Warn, S(R.string.osnma_unverified), S(R.string.osnma_unverified_detail))
        OsnmaVerdict.Authentic -> Triple(CheckLevel.Good, S(R.string.osnma_authentic), P(R.plurals.p_osnma_authentic_detail, authentic, authentic))
        OsnmaVerdict.KeyOk -> Triple(CheckLevel.Info, S(R.string.osnma_key_ok), S(R.string.osnma_key_ok_detail))
        OsnmaVerdict.Collecting -> Triple(CheckLevel.Info, S(R.string.osnma_collecting), S(R.string.osnma_collecting_detail))
        OsnmaVerdict.Waiting -> Triple(CheckLevel.Info, S(R.string.osnma_waiting), S(if (quiet) R.string.osnma_quiet_detail else R.string.osnma_waiting_detail))
    }
    HeroCard {
        Text(title, style = gs(28, 34, 500), color = if (level == CheckLevel.Bad) cs.error else androidx.compose.ui.graphics.Color.Unspecified)
        Text(detail, Modifier.padding(top = 6.dp), style = rf(14, 20))
        if (r.started) {
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroChip("Galileo OSNMA", if (level == CheckLevel.Info) AntTheme.net.fair else levelColor(level), blink = level == CheckLevel.Info)
                r.nmaStatus?.let { HeroChip(statusText(it), if (it == NmaStatus.Operational) AntTheme.net.good else AntTheme.net.fair) }
            }
        }
    }
    val offset = r.clockOffsetS
    if (offset != null && abs(offset) > Osnma.ClockToleranceS) {
        StepCard(listOf(Step(CheckLevel.Warn, S(R.string.osnma_clock), S(R.string.osnma_clock_bad, signedSeconds(offset)))))
    }
}

private class Step(val level: CheckLevel?, val title: String, val detail: String)

@Composable
private fun TrustChain(r: OsnmaReport) {
    val satellites = r.satellites.size
    val pk = r.publicKeyId
    StepCard(
        listOf(
            Step(
                if (r.started) CheckLevel.Good else null, S(R.string.osnma_step_pages),
                if (r.started) P(R.plurals.p_osnma_pages, r.pages, r.pages) + " · " + P(R.plurals.p_osnma_sats, satellites, satellites) else S(R.string.pending),
            ),
            when {
                r.publicKeyMissing != null -> Step(CheckLevel.Bad, S(R.string.osnma_step_pk), S(R.string.osnma_step_pk_missing, r.publicKeyMissing))
                pk != null -> Step(CheckLevel.Good, S(R.string.osnma_step_pk), S(if (r.publicKeyFromSignal) R.string.osnma_step_pk_signal else R.string.osnma_step_pk_builtin, pk))
                else -> Step(null, S(R.string.osnma_step_pk), S(R.string.pending))
            },
            when {
                r.krootVerified -> Step(CheckLevel.Good, S(R.string.osnma_step_kroot), S(R.string.osnma_step_kroot_ok))
                r.krootFailed > 0 -> Step(CheckLevel.Bad, S(R.string.osnma_step_kroot), S(R.string.osnma_step_kroot_bad))
                r.krootBlocks > 0 -> Step(null, S(R.string.osnma_step_kroot), S(R.string.osnma_step_kroot_blocks, r.krootBlocks, r.krootTotal?.toString() ?: "?"))
                else -> Step(null, S(R.string.osnma_step_kroot), S(R.string.pending))
            },
            when {
                r.keysFailed > 0 && !r.alert -> Step(
                    CheckLevel.Bad, S(R.string.osnma_step_keys),
                    P(R.plurals.p_osnma_keys_ok, r.keysOk, r.keysOk) + " · " + P(R.plurals.p_osnma_keys_failed, r.keysFailed, r.keysFailed),
                )
                r.keysOk > 0 -> Step(CheckLevel.Good, S(R.string.osnma_step_keys), P(R.plurals.p_osnma_keys_ok, r.keysOk, r.keysOk))
                else -> Step(null, S(R.string.osnma_step_keys), S(R.string.pending))
            },
            when {
                r.tagsFailed > 0 -> Step(
                    CheckLevel.Bad, S(R.string.osnma_step_tags),
                    P(R.plurals.p_osnma_tags_ok, r.tagsOk, r.tagsOk) + " · " + P(R.plurals.p_osnma_fails, r.tagsFailed, r.tagsFailed),
                )
                r.tagsOk > 0 -> Step(CheckLevel.Good, S(R.string.osnma_step_tags), P(R.plurals.p_osnma_tags_ok, r.tagsOk, r.tagsOk))
                else -> Step(null, S(R.string.osnma_step_tags), S(R.string.pending))
            },
        ),
        S(R.string.osnma_chain_title),
    )
}

@Composable
private fun StepCard(steps: List<Step>, title: String? = null) {
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        title?.let { Text(it, Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent) }
        steps.forEachIndexed { i, s ->
            if (title != null || i > 0) Hairline()
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val col = s.level?.let { levelColor(it) } ?: cs.outline
                Box(Modifier.padding(top = 2.dp).size(22.dp).clip(CircleShape).background(col.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                    Symbol(
                        when (s.level) {
                            CheckLevel.Bad -> Sym.Error
                            CheckLevel.Warn -> Sym.Warning
                            CheckLevel.Good -> Sym.Check
                            CheckLevel.Info -> Sym.Info
                            null -> Sym.HourglassEmpty
                        },
                        size = 16.dp, filled = true, tint = col,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(s.title, style = rf(15, 20, 600))
                    Text(s.detail, Modifier.padding(top = 2.dp), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Satellites(sats: List<OsnmaSat>) {
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Text(S(R.string.osnma_satellites), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        sats.forEach { s ->
            Hairline()
            val level = when {
                s.fails > 0 -> CheckLevel.Bad
                s.navOk + s.timeOk > 0 -> CheckLevel.Good
                else -> null
            }
            val col = level?.let { levelColor(it) } ?: cs.outline
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(col.copy(alpha = if (level == null) 0.12f else 0.2f)), contentAlignment = Alignment.Center) {
                    Text("E${s.svid}", style = rf(12, 16, 700), color = if (level == null) cs.onSurfaceVariant else col)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        buildList {
                            if (s.navOk > 0) add(S(R.string.osnma_sat_nav))
                            if (s.timeOk > 0) add(S(R.string.osnma_sat_time))
                        }.joinToString(" · ").ifEmpty { if (s.fails > 0) P(R.plurals.p_osnma_fails, s.fails, s.fails) else S(R.string.osnma_sat_pending) },
                        style = rf(15, 20, 600),
                    )
                    val others = (s.vouchedBy - s.svid).sorted()
                    Text(
                        listOfNotNull(
                            if (s.sendsOsnma == false) S(R.string.osnma_sat_none) else null,
                            if (s.fails > 0 && s.navOk + s.timeOk > 0) P(R.plurals.p_osnma_fails, s.fails, s.fails) else null,
                            if (others.isNotEmpty()) S(R.string.osnma_sat_vouched, others.joinToString(", ") { "E$it" }) else null,
                        ).joinToString(" · ").ifEmpty { "Galileo" },
                        style = rf(12, 16), color = cs.onSurfaceVariant,
                    )
                }
                level?.let {
                    Symbol(if (it == CheckLevel.Good) Sym.Verified else Sym.GppMaybe, size = 22.dp, filled = true, tint = col)
                }
            }
        }
    }
}

@Composable
private fun Details(r: OsnmaReport) {
    InfoList(S(R.string.osnma_details)) {
        r.nmaStatus?.let { InfoRow(S(R.string.status), statusText(it)) }
        if (r.chainId != null && r.chainStatus != null) InfoRow(S(R.string.osnma_chain), S(R.string.osnma_chain_value, r.chainId, chainText(r.chainStatus)))
        if (r.keySize != null && r.tagSize != null) InfoRow(S(R.string.osnma_sizes), "${r.keySize} / ${r.tagSize} bits")
        r.maclt?.let { InfoRow(S(R.string.osnma_maclt), it.toString()) }
        r.gst?.let { g ->
            val t = g.tow % 86_400
            InfoRow(S(R.string.osnma_gst), S(R.string.osnma_gst_value, g.wn, String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", t / 3600, t % 3600 / 60, t % 60)))
        }
        r.clockOffsetS?.let { InfoRow(S(R.string.osnma_clock), signedSeconds(it)) }
    }
}

@Composable
private fun Note(text: String) {
    SectionCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
            Text(text, style = rf(13, 18), color = cs.onSurfaceVariant)
        }
    }
}

private fun signedSeconds(s: Double) = (if (s > 0.05) "+" else "") + fmt(s, 1) + " s"

private fun statusText(s: NmaStatus) = when (s) {
    NmaStatus.Operational -> S(R.string.osnma_status_operational)
    NmaStatus.Test -> S(R.string.osnma_status_test)
    NmaStatus.DontUse -> S(R.string.osnma_status_dont_use)
    NmaStatus.Reserved -> "—"
}

private fun chainText(s: ChainStatus) = when (s) {
    ChainStatus.Nominal -> S(R.string.osnma_cpks_nominal)
    ChainStatus.EndOfChain -> S(R.string.osnma_cpks_eoc)
    ChainStatus.ChainRevoked -> S(R.string.osnma_cpks_crev)
    ChainStatus.NewPublicKey -> S(R.string.osnma_cpks_npk)
    ChainStatus.PublicKeyRevoked -> S(R.string.osnma_cpks_pkrev)
    ChainStatus.NewMerkleTree -> S(R.string.osnma_cpks_nmt)
    ChainStatus.AlertMessage -> S(R.string.osnma_cpks_am)
    ChainStatus.Reserved -> "—"
}
