package com.allnetworktools.ui.pages.wifi

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.net.VpnLeak
import com.allnetworktools.data.net.VpnLeakResult
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.IndeterminateBar
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class VpnLeakController(private val context: Context, private val scope: CoroutineScope) {
    var result by mutableStateOf<VpnLeakResult?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    private var frozen = false

    fun run() {
        if (running || frozen) return
        running = true
        scope.launch {
            try {
                result = VpnLeak.run(context)
            } finally {
                running = false
            }
        }
    }

    internal fun setForTest(r: VpnLeakResult) {
        frozen = true
        result = r
    }
}

@Composable
fun VpnLeakTool(c: VpnLeakController) {
    LaunchedEffect(Unit) { if (c.result == null) c.run() }
    if (!c.running) TopBarAction(Sym.Refresh) { c.run() }
    val wide = wideScreen
    val r = c.result
    val checks = r?.let(VpnLeak::checks).orEmpty()
    val bad = checks.count { it.level == CheckLevel.Bad }
    val warn = checks.count { it.level == CheckLevel.Warn }
    PagePanes(hasRight = !wide || checks.isNotEmpty(), left = {
        HeroCard {
            Text(
                when {
                    r == null -> S(R.string.vpn_running)
                    !r.vpnActive -> S(R.string.vpn_hero_novpn)
                    r.exitIp == null -> S(R.string.wa_noinet_title)
                    bad > 0 -> S(R.string.vpn_hero_leak)
                    else -> S(R.string.vpn_hero_ok)
                },
                style = gs(28, 34, 500),
            )
            r?.exitIp?.let { Text(listOfNotNull(it, r.exitCountry?.takeIf { c -> c.isNotBlank() }).joinToString(" · "), Modifier.padding(top = 4.dp), style = rf(14, 20, tnum = true)) }
            if (r == null || c.running) IndeterminateBar(Modifier.padding(top = 16.dp))
            if (r != null) {
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroChip(if (r.vpnActive) (r.vpnInterface ?: "VPN") else S(R.string.vpn_chip_off), if (r.vpnActive) AntTheme.net.good else AntTheme.net.fair)
                    if (bad > 0) HeroChip(S(R.string.vpn_chip_leaks, bad), cs.error)
                    else if (warn > 0) HeroChip(S(R.string.to_improve_2, warn), AntTheme.net.fair)
                }
            }
        }
        if (wide) NoteCard(S(R.string.vpn_note))
    }, right = {
        if (checks.isNotEmpty()) CheckList(S(R.string.vpn_checked), checks)
        if (!wide) NoteCard(S(R.string.vpn_note))
    })
}
