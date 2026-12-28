package com.allnetworktools.ui.pages.bt

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.ShareDevice
import com.allnetworktools.data.ShareLanDevice
import com.allnetworktools.data.ShareSystem
import com.allnetworktools.data.ShareWatch
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.RollingText
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.util.S
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The devices around that share with AirDrop or Quick Share, or are ready to receive: heard over Bluetooth, and for Quick
 * Share found on the Wi-Fi network too. Listening only. [onLocate] opens the hot/cold search on one heard over Bluetooth.
 */
@Composable
fun NearbyShareTool(devices: List<BleDevice>, lan: List<ShareLanDevice>, onWifi: Boolean, onLocate: (BleDevice) -> Unit) {
    val watch = remember { ShareWatch() }
    val heard by rememberUpdatedState(devices)
    val found by rememberUpdatedState(lan)
    var list by remember { mutableStateOf(watch.update(devices, lan, SystemClock.elapsedRealtime())) }
    // Every second, for those that stopped too: the scan says nothing more once nobody is left.
    LaunchedEffect(Unit) { while (true) { list = watch.update(heard, found, SystemClock.elapsedRealtime()); delay(1000) } }
    val sending = list.filter { it.sending }
    val ready = list.filter { !it.sending }
    val wide = wideScreen
    val notes = @Composable {
        if (!onWifi) NoteCard(S(R.string.share_wifi_hint))
        NoteCard(S(R.string.share_note))
    }
    PagePanes(left = {
        HeroCard {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                listOf(sending.size to R.string.share_sending, ready.size to R.string.share_ready).forEach { (n, label) ->
                    Column(Modifier.weight(1f)) {
                        RollingText(n.toString(), style = gs(56, 60, 500, -1.5f, tnum = true))
                        Text(S(label), style = rf(15, 20, 600))
                    }
                }
            }
            Row(Modifier.padding(top = 12.dp)) { HeroChip(S(R.string.bluetooth_listening_in_progress), AntTheme.net.good, blink = true) }
        }
        if (wide) notes()
    }, right = {
        if (sending.isNotEmpty()) ShareSection(S(R.string.share_sending), sending, onLocate)
        if (ready.isNotEmpty()) ShareSection(S(R.string.share_ready), ready, onLocate)
        if (list.isEmpty()) ToolEmpty(Sym.Share, S(R.string.share_none_title), S(R.string.share_none_body), null)
        if (!wide) notes()
    })
}

@Composable
private fun ShareSection(title: String, list: List<ShareDevice>, onLocate: (BleDevice) -> Unit) {
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Text(title, Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        list.forEach { d -> key(d.key) { Hairline(); ShareRow(d, onLocate) } }
    }
}

@Composable
private fun ShareRow(d: ShareDevice, onLocate: (BleDevice) -> Unit) {
    val ble = d.ble
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).let { m -> if (ble != null) m.clickable { onLocate(ble) } else m }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadingIcon(d.icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(d.title, style = rf(15, 20, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(d.system.label.takeIf { it != d.title }, if (d.sending && d.receiving) S(R.string.share_one_ready) else null).joinToString(" · ")
                    .ifEmpty { S(if (d.sending) R.string.share_one_sending else R.string.share_one_ready) },
                style = rf(12, 16, 600), color = if (d.system == ShareSystem.AirDrop) cs.primary else AntTheme.net.good,
            )
            val who = when (d.endpoint?.everyone) { true -> S(R.string.share_everyone); false -> S(R.string.share_contacts); null -> null }
            val more = listOfNotNull(who.takeIf { d.receiving }, d.ip?.let { S(R.string.share_on_wifi, it) })
            if (more.isNotEmpty()) Text(more.joinToString(" · "), style = rf(12, 16), color = cs.onSurfaceVariant)
        }
        if (ble != null) {
            Column(horizontalAlignment = Alignment.End) {
                Text("${ble.rssi} dBm", style = gs(14, 18, 700, tnum = true))
                Text("≈ %.0f m".format(Locale.getDefault(), ble.distanceM.coerceAtLeast(1.0)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            }
            Symbol(Sym.ChevronRight, size = 22.dp, tint = cs.onSurfaceVariant)
        }
    }
}
