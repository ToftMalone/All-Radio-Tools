package com.allnetworktools.ui.pages.sdr

import android.content.Context
import android.net.wifi.WifiManager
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.DsssReceiver
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.Wifi80211
import com.allnetworktools.data.sdr.WifiAlert
import com.allnetworktools.data.sdr.WifiNet
import com.allnetworktools.data.sdr.WifiSec
import com.allnetworktools.data.sdr.WifiWatch
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SegmentedRow
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.util.Cue
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import com.allnetworktools.util.SoundCues
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/**
 * Wi-Fi attack detector: the radio decodes the 802.11b management frames of one 2.4 GHz channel at a time, which
 * Android hides from apps, and [WifiWatch] looks through them for attacks.
 */
class WifiAttackController(private val context: Context, repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-wifi") {
    enum class Plan { Auto, Main, All }

    var plan by mutableStateOf(Plan.Auto)
    /** A channel chosen by hand, null to follow [plan]. */
    var fixed by mutableStateOf<Int?>(null)
    var channel by mutableIntStateOf(6)
        private set
    var alerts by mutableStateOf<List<WifiAlert>>(emptyList())
        private set
    var networks by mutableStateOf<List<WifiNet>>(emptyList())
        private set
    var frames by mutableIntStateOf(0)
        private set
    var showNetworks by mutableStateOf(false)

    private val watch = WifiWatch()

    /** The channel the phone's own Wi-Fi is on, when connected at 2.4 GHz. */
    private fun myChannel(): Int? = runCatching {
        @Suppress("DEPRECATION")
        val f = context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.frequency ?: return null
        when (f) {
            2484 -> 14
            in 2412..2472 -> (f - 2407) / 5
            else -> null
        }
    }.getOrNull()

    fun channels(): List<Int> = fixed?.let { listOf(it) } ?: when (plan) {
        Plan.Auto -> myChannel()?.let { listOf(it) } ?: MAIN
        Plan.Main -> MAIN
        Plan.All -> (1..13).toList()
    }

    override val sampleRate: Int get() = if (SdrSettings.kind == SdrKind.Pluto) 5_000_000 else 10_000_000
    override fun tuneHz() = Wifi80211.channelHz(channels().first())

    fun clear() {
        synchronized(watch) { watch.clear() }
        alerts = emptyList(); networks = emptyList(); frames = 0
    }

    override fun newSink(): SdrSink {
        val list = channels()
        var idx = 0
        channel = list.first()
        var dwellStart = 0L
        var known = alerts.size
        // Set from the radio's thread once it has moved: the samples still buffered are the old channel's.
        val moved = java.util.concurrent.atomic.AtomicBoolean(false)
        val rx = DsssReceiver(sampleRate) { f ->
            if (!f.fcsOk) return@DsssReceiver
            val frame = Wifi80211.parse(f.mpdu) ?: return@DsssReceiver
            synchronized(watch) { watch.frame(frame, f.levelDb, f.atUs, System.currentTimeMillis()) }
        }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (moved.getAndSet(false)) rx.reset()
                rx.feed(buf, len)
            }
            override fun tick(nowMs: Long) {
                if (list.size > 1) {
                    if (dwellStart == 0L) dwellStart = nowMs
                    // 1, 6 and 11 a second and a half each (beacons come ten times a second); all channels a second each.
                    if (nowMs - dwellStart >= if (list.size <= 3) 1_500 else 1_000) {
                        dwellStart = nowMs
                        idx = (idx + 1) % list.size
                        val ch = list[idx]
                        retune(Wifi80211.channelHz(ch)) { moved.set(true) }
                        post { channel = ch }
                    }
                }
                val (a, n, count) = synchronized(watch) { Triple(watch.alerts(), watch.networks(), watch.frames) }
                val attacks = a.count { it.kind != WifiAlert.Kind.HiddenRevealed }
                if (attacks > known) SoundCues.play(Cue.Found)
                known = attacks
                post {
                    alerts = a
                    networks = n.sortedByDescending { it.levelDb }
                    frames = count
                }
            }
        }
    }

    internal fun setForTest(a: List<WifiAlert>, n: List<WifiNet>, count: Int, ch: Int) {
        alerts = a; networks = n; frames = count; channel = ch
        markRunningForTest()
    }

    companion object {
        val MAIN = listOf(1, 6, 11)
    }
}

private fun agoText(now: Long, t: Long): String {
    val s = ((now - t) / 1000).coerceAtLeast(0)
    return if (s <= 2) S(R.string.just_now) else if (s < 60) S(R.string.s_ago, s.toString()) else S(R.string.min_ago, (s / 60).toString())
}

private fun secName(s: WifiSec) = when (s) {
    WifiSec.Open -> S(R.string.ws_open)
    WifiSec.Wep -> "WEP"
    WifiSec.Wpa -> "WPA"
    WifiSec.Wpa2 -> "WPA2"
    WifiSec.Wpa3 -> "WPA3"
    WifiSec.Owe -> "OWE"
}

private fun netName(nets: List<WifiNet>, bssid: Long?, fallback: String?): String {
    val n = nets.firstOrNull { it.bssid == bssid }
    val name = fallback ?: n?.ssid ?: n?.revealed
    val mac = bssid?.let { Wifi80211.macText(it) } ?: ""
    return if (name != null) "$name ($mac)" else mac
}

@Composable
fun WifiAttackTool(vm: MainViewModel) {
    val c = vm.tools.wifiAttack
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val attacks = c.alerts.filter { it.kind != WifiAlert.Kind.HiddenRevealed }
    PageColumn {
        HeroCard {
            if (attacks.isEmpty()) {
                Text(S(R.string.ws_none), style = gs(30, 36, 500))
            } else {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    com.allnetworktools.ui.components.RollingText("${attacks.size}", style = gs(56, 60, 500, -1.5f, tnum = true))
                    Text(P(R.plurals.p_ws_alerts, attacks.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
                }
            }
            Text(P(R.plurals.p_ws_frames, c.frames, c.frames) + " · " + P(R.plurals.p_ws_networks, c.networks.size, c.networks.size), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && attacks.isNotEmpty() && System.currentTimeMillis() - attacks.maxOf { it.lastMs } < 30_000 -> HeroChip(S(R.string.ws_under_attack), AntTheme.net.poor, blink = true)
                    c.running -> HeroChip(S(R.string.ws_listening, c.channel), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("WifiAttack", map = false)
        val now = System.currentTimeMillis()
        if (tab == ToolTab.Main) {
            SegmentedRow(listOf(false to S(R.string.ws_alerts_tab), true to S(R.string.ws_networks_tab)), c.showNetworks, { c.showNetworks = it }, Modifier.fillMaxWidth())
            if (!c.showNetworks) {
                if (c.alerts.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Shield, S(R.string.ws_none), S(R.string.ws_none_body))
                else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    c.alerts.forEachIndexed { i, a ->
                        if (i > 0) Hairline()
                        AlertRow(a, c.networks, now)
                    }
                }
            } else {
                if (c.networks.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Wifi, S(R.string.ws_no_networks), S(R.string.ws_none_body))
                else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    c.networks.forEachIndexed { i, n ->
                        if (i > 0) Hairline()
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            val open = n.security == WifiSec.Open
                            LeadingIcon(
                                if (open) Sym.LockOpen else Sym.Lock,
                                if (open) AntTheme.net.fair.copy(alpha = 0.18f) else AntTheme.accent.container,
                                if (open) AntTheme.net.fair else AntTheme.accent.onContainer, 36.dp, RoundedCornerShape(12.dp), 20.dp,
                            )
                            Column(Modifier.weight(1f)) {
                                val title = n.ssid ?: n.revealed?.let { "$it (${S(R.string.ws_hidden_net)})" } ?: S(R.string.ws_hidden_net)
                                Text(title, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    listOfNotNull(Wifi80211.macText(n.bssid), n.channel?.let { S(R.string.zigbee_channel_n, it) }, secName(n.security), if (n.pmfRequired || n.pmfCapable) "PMF" else null).joinToString(" · "),
                                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                                )
                                Text(
                                    listOf(P(R.plurals.p_ws_beacons, n.beacons, n.beacons), "%.0f dB".format(Locale.getDefault(), n.levelDb), agoText(now, n.lastMs)).joinToString(" · "),
                                    style = rf(11, 16, tnum = true), color = cs.onSurfaceVariant,
                                )
                                if (n.security != WifiSec.Open && !n.pmfRequired) Text(S(R.string.ws_no_pmf), style = rf(11, 16), color = AntTheme.net.fair)
                            }
                        }
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.ws_channels), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        fun pick(p: WifiAttackController.Plan?, ch: Int?) { if (!c.starting) { c.restartWith(device) { c.fixed = ch; if (p != null) c.plan = p } } }
                        AntFilterChip(S(R.string.ws_auto), c.fixed == null && c.plan == WifiAttackController.Plan.Auto, { pick(WifiAttackController.Plan.Auto, null) })
                        AntFilterChip("1 · 6 · 11", c.fixed == null && c.plan == WifiAttackController.Plan.Main, { pick(WifiAttackController.Plan.Main, null) })
                        AntFilterChip(S(R.string.zigbee_all_channels), c.fixed == null && c.plan == WifiAttackController.Plan.All, { pick(WifiAttackController.Plan.All, null) })
                        (1..13).forEach { ch -> AntFilterChip("$ch", c.fixed == ch, { pick(null, ch) }) }
                    }
                    Text(S(R.string.ws_channel_note), style = rf(12, 16), color = cs.onSurfaceVariant)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.ws_how_it_works), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AlertRow(a: WifiAlert, nets: List<WifiNet>, now: Long) {
    val (icon, title, body) = when (a.kind) {
        WifiAlert.Kind.Deauth -> Triple(Sym.WifiOff, S(R.string.ws_deauth), P(R.plurals.p_ws_deauth_body, a.count, netName(nets, a.bssid, a.ssid), a.count))
        WifiAlert.Kind.EvilTwin -> Triple(Sym.GppMaybe, S(R.string.ws_twin), S(R.string.ws_twin_body, a.ssid ?: "", Wifi80211.macText(a.bssid ?: 0), Wifi80211.macText(a.other ?: 0)))
        WifiAlert.Kind.ClonedBssid -> Triple(Sym.ContentCopy, S(R.string.ws_clone), S(R.string.ws_clone_body, Wifi80211.macText(a.bssid ?: 0), a.ssid ?: "?"))
        WifiAlert.Kind.Karma -> Triple(Sym.WifiTetheringError, S(R.string.ws_karma), S(R.string.ws_karma_body, Wifi80211.macText(a.bssid ?: 0), a.names.joinToString(", ")))
        WifiAlert.Kind.BeaconFlood -> Triple(Sym.Warning, S(R.string.ws_flood), P(R.plurals.p_ws_flood_body, a.count, a.count))
        WifiAlert.Kind.AuthFlood -> Triple(Sym.Warning, S(R.string.ws_auth), P(R.plurals.p_ws_auth_body, a.count, netName(nets, a.bssid, a.ssid), a.count))
        WifiAlert.Kind.HiddenRevealed -> Triple(Sym.Visibility, S(R.string.ws_hidden), S(R.string.ws_hidden_body, Wifi80211.macText(a.bssid ?: 0), a.ssid ?: ""))
    }
    val danger = a.kind != WifiAlert.Kind.HiddenRevealed
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(icon, if (danger) AntTheme.net.poor.copy(alpha = 0.18f) else AntTheme.accent.container, if (danger) AntTheme.net.poor else AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = rf(15, 20, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(agoText(now, a.lastMs), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            }
            Text(body, style = rf(13, 18))
            if (a.kind == WifiAlert.Kind.Deauth) {
                val to = a.other
                Text(
                    listOfNotNull(
                        when (to) { null -> null; Wifi80211.BROADCAST -> S(R.string.ws_to_all); else -> S(R.string.ws_to_one, Wifi80211.macText(to)) },
                        if (a.forged) S(R.string.ws_forged) else null,
                    ).joinToString(" · "),
                    style = rf(12, 16), color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

/** For the screenshot tests: what a deauthentication attack and a Karma device look like. */
internal fun wifiAttackDemo(now: Long): Pair<List<WifiAlert>, List<WifiNet>> {
    val ap = 0x00_11_22_33_44_55L
    val nets = listOf(
        WifiNet(ap, "Maison", false, null, 6, WifiSec.Wpa2, false, false, 412, -38f, now - 1_000),
        WifiNet(0x02_DE_AD_BE_EF_01L, "Maison", false, null, 6, WifiSec.Open, false, false, 85, -45f, now - 2_000),
        WifiNet(0x00_AA_00_00_00_02L, null, true, "Labo", 6, WifiSec.Wpa3, true, true, 120, -62f, now - 4_000),
    )
    val alerts = listOf(
        WifiAlert(WifiAlert.Kind.Deauth, now - 20_000, now - 3_000, ap, "Maison", Wifi80211.BROADCAST, 64, forged = true),
        WifiAlert(WifiAlert.Kind.EvilTwin, now - 60_000, now - 2_000, ap, "Maison", 0x02_DE_AD_BE_EF_01L, 1),
        WifiAlert(WifiAlert.Kind.Karma, now - 90_000, now - 10_000, 0x00_C0_CA_00_00_01L, null, null, 4, names = listOf("Livebox-1234", "FreeWifi", "SNCF_WIFI_INOUI", "Starbucks")),
        WifiAlert(WifiAlert.Kind.HiddenRevealed, now - 120_000, now - 120_000, 0x00_AA_00_00_00_02L, "Labo", null, 1),
    )
    return alerts to nets
}
