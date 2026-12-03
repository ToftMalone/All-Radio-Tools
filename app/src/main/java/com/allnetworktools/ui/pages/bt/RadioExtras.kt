package com.allnetworktools.ui.pages.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.Auracast
import com.allnetworktools.data.AuracastBroadcast
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleSensors
import com.allnetworktools.data.SensorReading
import com.allnetworktools.data.SkimmerReason
import com.allnetworktools.data.SkimmerRisk
import com.allnetworktools.data.SkimmerVerdict
import com.allnetworktools.data.Skimmers
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import com.allnetworktools.util.fmt
import java.util.Locale

/** Rows stay in the order they were first heard, so they do not jump while their signal changes. */
private class FirstHeard {
    private val at = HashMap<String, Long>()
    fun <T> order(items: List<T>, key: (T) -> String): List<T> {
        val now = System.currentTimeMillis()
        // Only what is listed now is remembered: tags that change address every few minutes (or a spammer that makes
        // thousands up) would otherwise fill this map for as long as the tool stays open.
        val keys = items.mapTo(HashSet()) { key(it) }
        at.keys.retainAll(keys)
        items.forEach { at.getOrPut(key(it)) { now } }
        return items.sortedWith(compareBy<T>({ at[key(it)] }, { key(it) }))
    }
}

@Composable
private fun InfoCard(text: String) {
    SectionCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
            Text(text, style = rf(13, 18), color = cs.onSurfaceVariant)
        }
    }
}

// ---- #5 BLE sensors -------------------------------------------------------------------------------------------

@Composable
fun SensorsTool(devices: List<BleDevice>) {
    val order = remember { FirstHeard() }
    val found = order.order(devices.mapNotNull { d -> BleSensors.parse(d.ads, d.name)?.let { d to it } }) { it.first.address }
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText(found.size.toString(), style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_sensors_heard, found.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text(S(R.string.sensors_subtitle), style = rf(14, 20))
            Row(Modifier.padding(top = 12.dp)) { HeroChip(S(R.string.bluetooth_listening_in_progress), AntTheme.net.good, blink = true) }
        }
        if (found.isEmpty()) ToolEmpty(Sym.Thermostat, S(R.string.sensors_none), S(R.string.sensors_none_body), null)
        else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
            com.allnetworktools.ui.components.LiveRows("ble-sensors", found, { it.first.address }) { i, (d, r) ->
                if (i > 0) Hairline()
                SensorRow(d, r)
            }
        }
        InfoCard(S(R.string.sensors_info))
    }
}

@Composable
private fun SensorRow(d: BleDevice, r: SensorReading) {
    val acc = AntTheme.accent
    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(if (r.encrypted) Sym.Lock else Sym.Thermostat, acc.container, acc.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(r.model, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(
                    d.name?.takeIf { it.isNotBlank() && it != r.model },
                    r.batteryPct?.let { S(R.string.sensors_battery, it) } ?: r.batteryMv?.let { "%.2f V".format(Locale.getDefault(), it / 1000.0) },
                    "${d.rssi} dBm",
                ).joinToString(" · "),
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (r.encrypted) Text(S(R.string.sensors_encrypted), style = rf(12, 16), color = cs.onSurfaceVariant)
            val more = listOfNotNull(r.pressureHpa?.let { "%.1f hPa".format(Locale.getDefault(), it) }) + r.extra.map { (k, v) -> "${measureName(k)} $v" }
            if (more.isNotEmpty()) Text(more.joinToString(" · "), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
        }
        Column(horizontalAlignment = Alignment.End) {
            r.tempC?.let { Text("%.1f °C".format(Locale.getDefault(), it), style = gs(20, 24, 500, tnum = true)) }
            r.humidity?.let { Text("%.0f %%".format(Locale.getDefault(), it), style = rf(13, 18, 600, tnum = true), color = cs.onSurfaceVariant) }
        }
    }
}

/** The parser's measure ids in words; CO₂, PM2.5, UV and lux read the same everywhere. */
private fun measureName(id: String) = when (id) {
    "dew" -> S(R.string.sensors_dew)
    "moisture" -> S(R.string.sensors_moisture)
    "acc" -> S(R.string.sensors_acceleration)
    else -> id
}

// ---- #6 Skimmers ----------------------------------------------------------------------------------------------

/** A Bluetooth Classic device found by discovery (BLE devices come from the shared scan). */
data class ClassicDevice(val address: String, val name: String?, val deviceClass: Int?, val rssi: Int, val lastMs: Long)

/**
 * Bluetooth Classic discovery, which the BLE scan does not do (the HC-05 / HC-06 of skimmers are Classic only): run in
 * rounds of about 12 s while the tool is open, the devices kept for the session.
 */
class SkimmerController(private val context: Context) {
    var devices by mutableStateOf<List<ClassicDevice>>(emptyList())
        private set
    var discovering by mutableStateOf(false)
        private set
    private val found = LinkedHashMap<String, ClassicDevice>()
    private var receiver: BroadcastReceiver? = null

    private val adapter: BluetoothAdapter? get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @SuppressLint("MissingPermission")
    fun start() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val dev: BluetoothDevice = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return
                        val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt().takeIf { it != Short.MIN_VALUE.toInt() } ?: -100
                        val name = runCatching { i.getStringExtra(BluetoothDevice.EXTRA_NAME) ?: dev.name }.getOrNull()
                        val cls = runCatching { dev.bluetoothClass?.deviceClass }.getOrNull()
                        // Classic (or dual mode) only: BLE-only devices are listed from the BLE scan.
                        if (runCatching { dev.type }.getOrDefault(0) == BluetoothDevice.DEVICE_TYPE_LE) return
                        found[dev.address] = ClassicDevice(dev.address, name ?: found[dev.address]?.name, cls, rssi, System.currentTimeMillis())
                        devices = found.values.toList()
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_STARTED -> discovering = true
                    // A round lasts about 12 s: the next one starts right away while the tool is open.
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> { discovering = false; if (receiver != null) runCatching { adapter?.startDiscovery() } }
                }
            }
        }
        receiver = r
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        // Not exported: the system's Bluetooth broadcasts still come in, while another app cannot send fake devices.
        androidx.core.content.ContextCompat.registerReceiver(context, r, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        runCatching { adapter?.startDiscovery() }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val r = receiver ?: return
        receiver = null
        runCatching { adapter?.cancelDiscovery() }
        runCatching { context.unregisterReceiver(r) }
        discovering = false
    }

    internal fun setForTest(list: List<ClassicDevice>) { devices = list; discovering = true }
}

private data class Suspect(val address: String, val name: String?, val rssi: Int, val ble: Boolean, val verdict: SkimmerVerdict)

@Composable
fun SkimmerTool(c: SkimmerController, ble: List<BleDevice>) {
    DisposableEffect(c) { c.start(); onDispose { c.stop() } }
    val suspects = (c.devices.mapNotNull { d -> Skimmers.assess(d.name, d.address, d.deviceClass, ble = false)?.let { Suspect(d.address, d.name, d.rssi, false, it) } } +
        ble.mapNotNull { d -> Skimmers.assess(d.name, d.address, null, ble = true)?.let { Suspect(d.address, d.name, d.rssi, true, it) } })
        .sortedWith(compareBy<Suspect>({ it.verdict.risk.ordinal }, { -it.rssi }))
    val high = suspects.count { it.verdict.risk == SkimmerRisk.High }
    val net = AntTheme.net
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText(suspects.size.toString(), style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_skimmer_suspects, suspects.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text((c.devices.size + ble.size).let { P(R.plurals.p_skimmer_checked, it, it) }, style = rf(14, 20))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    high > 0 -> HeroChip(S(R.string.skimmer_high_chip), net.poor)
                    c.discovering -> HeroChip(S(R.string.skimmer_searching), net.good, blink = true)
                    else -> HeroChip(S(R.string.bluetooth_listening_in_progress), net.good, blink = true)
                }
            }
        }
        if (suspects.isEmpty()) ToolEmpty(Sym.VerifiedUser, S(R.string.skimmer_none), S(R.string.skimmer_none_body), null)
        else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
            com.allnetworktools.ui.components.LiveRows("skimmers", suspects, { it.address }) { i, s ->
                if (i > 0) Hairline()
                SuspectLine(s)
            }
        }
        InfoCard(S(R.string.skimmer_info))
    }
}

@Composable
private fun SuspectLine(s: Suspect) {
    val net = AntTheme.net
    val color = when (s.verdict.risk) { SkimmerRisk.High -> net.poor; SkimmerRisk.Medium -> net.fair; SkimmerRisk.Low -> cs.onSurfaceVariant }
    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(Sym.CreditCard, color.copy(alpha = 0.18f), color, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(s.name?.takeIf { it.isNotBlank() } ?: S(R.string.skimmer_no_name), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${s.address} · ${if (s.ble) "BLE" else "Classic"} · ${s.rssi} dBm", style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(s.verdict.reasons.joinToString(" · ") { reasonText(it) }, style = rf(12, 16), color = cs.onSurfaceVariant)
        }
        Text(
            S(when (s.verdict.risk) { SkimmerRisk.High -> R.string.skimmer_risk_high; SkimmerRisk.Medium -> R.string.skimmer_risk_medium; SkimmerRisk.Low -> R.string.skimmer_risk_low }),
            style = rf(13, 18, 600), color = color,
        )
    }
}

private fun reasonText(r: SkimmerReason) = S(
    when (r) {
        SkimmerReason.ModuleName -> R.string.skimmer_reason_name
        SkimmerReason.ModuleMaker -> R.string.skimmer_reason_maker
        SkimmerReason.NoClass -> R.string.skimmer_reason_class
        SkimmerReason.BleModule -> R.string.skimmer_reason_ble
    },
)

// ---- #7 Auracast ----------------------------------------------------------------------------------------------

@Composable
fun AuracastTool(devices: List<BleDevice>) {
    val order = remember { FirstHeard() }
    val found = order.order(devices.mapNotNull { d -> Auracast.parse(d.ads)?.let { d to it } }) { it.first.address }
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText(found.size.toString(), style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_auracast_heard, found.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text(S(R.string.auracast_subtitle), style = rf(14, 20))
            Row(Modifier.padding(top = 12.dp)) { HeroChip(S(R.string.bluetooth_listening_in_progress), AntTheme.net.good, blink = true) }
        }
        if (found.isEmpty()) ToolEmpty(Sym.Podcasts, S(R.string.auracast_none), S(R.string.auracast_none_body), null)
        else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
            com.allnetworktools.ui.components.LiveRows("auracast", found, { it.first.address }) { i, (d, b) ->
                if (i > 0) Hairline()
                BroadcastRow(d, b)
            }
        }
        InfoCard(S(R.string.auracast_info))
    }
}

@Composable
private fun BroadcastRow(d: BleDevice, b: AuracastBroadcast) {
    val acc = AntTheme.accent
    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(if (b.encrypted) Sym.Lock else Sym.Podcasts, acc.container, acc.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(b.name ?: S(R.string.auracast_unnamed, b.idHex), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            b.program?.let { Text(it, style = rf(13, 18), maxLines = 2, overflow = TextOverflow.Ellipsis) }
            Text(
                listOfNotNull(
                    "ID ${b.idHex}",
                    b.language?.let { languageName(it) },
                    when { b.highQuality -> S(R.string.auracast_high); b.standardQuality -> S(R.string.auracast_standard); else -> null },
                    if (b.encrypted) S(R.string.auracast_password) else S(R.string.auracast_open),
                    if (!b.auracast) "LE Audio" else null,
                    "${d.rssi} dBm",
                ).joinToString(" · "),
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
            )
        }
    }
}

/** "fra" in the reader's language ("français"), else the code. */
private fun languageName(iso3: String): String =
    Locale.getAvailableLocales().firstOrNull { runCatching { it.isO3Language }.getOrNull() == iso3 }?.getDisplayLanguage(Locale.getDefault())?.takeIf { it.isNotBlank() } ?: iso3
