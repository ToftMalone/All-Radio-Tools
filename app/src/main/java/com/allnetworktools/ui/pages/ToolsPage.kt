package com.allnetworktools.ui.pages

import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.components.SideBySide
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.Page
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.PillButton
import com.allnetworktools.ui.components.SectionTitle
import com.allnetworktools.ui.components.ShapeBadge
import com.allnetworktools.ui.components.TileGrid
import com.allnetworktools.ui.components.cookieShape
import com.allnetworktools.ui.components.fadeUp
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.R
import com.allnetworktools.util.S
import com.allnetworktools.util.P

private data class ToolEntry(val tool: Tool, val title: String, val subtitle: String, val icon: String = tool.icon)

private data class ToolGroup(val title: String, val items: List<ToolEntry>, val icon: String? = null)

private fun sdrGroup(title: Int, icon: String, vararg items: ToolEntry) =
    ToolGroup(S(title), items.sortedWith(compareBy(java.text.Collator.getInstance()) { it.title }), icon)

/** The category opened on each radio, for this run of the app only. */
private object CategoryMemory {
    val chosen = androidx.compose.runtime.mutableStateMapOf<Network, String>()
}

/** Every radio's tools in alphabetical order (in the phone's language) inside their categories. */
private fun groups(net: Network, connectedDevice: String?, servingLabel: String?): List<ToolGroup> {
    val byName = compareBy(java.text.Collator.getInstance()) { e: ToolEntry -> e.title }
    return themed(net, connectedDevice, servingLabel).map { g -> g.copy(items = g.items.sortedWith(byName)) }
}

private fun themed(net: Network, connectedDevice: String?, servingLabel: String?): List<ToolGroup> = when (net) {
    // The radio itself, the devices behind the box, then the Internet tools, in the same order as on mobile data.
    Network.Wifi -> listOf(
        ToolGroup(
            S(R.string.analysis),
            listOf(
                ToolEntry(Tool.Coverage, S(R.string.coverage_map), S(R.string.the_signal_room_by_room)),
                ToolEntry(Tool.WifiRtt, S(R.string.rtt_title), S(R.string.rtt_subtitle)),
                ToolEntry(Tool.WifiDirect, "Wi-Fi Direct", S(R.string.devices_connected_directly)),
                ToolEntry(Tool.WifiAware, "Wi-Fi Aware", S(R.string.wi_fi_aware_subtitle)),
            ),
        ),
        ToolGroup(
            S(R.string.local_network),
            listOf(
                ToolEntry(Tool.Lan, S(R.string.lan_devices), S(R.string.host_discovery)),
                ToolEntry(Tool.Ports, S(R.string.port_scan), S(R.string.tcp_common_ports)),
            ),
        ),
        ToolGroup(
            S(R.string.internet),
            listOf(
                ToolEntry(Tool.Speed, S(R.string.speed_test), S(R.string.ping_download_upload)),
                ToolEntry(Tool.Ping, "Ping", S(R.string.latency_jitter_loss)),
                ToolEntry(Tool.Trace, "Traceroute", S(R.string.hops_to_the_host)),
                ToolEntry(Tool.Dns, "DNS Lookup", "A, AAAA, MX, TXT, NS"),
                ToolEntry(Tool.Whois, "Whois", S(R.string.domain_or_ip_address)),
                ToolEntry(Tool.Censor, S(R.string.cen_title), S(R.string.cen_subtitle)),
            ),
        ),
        ToolGroup(
            S(R.string.security_2),
            listOf(
                ToolEntry(Tool.WifiAudit, S(R.string.wa_title), S(R.string.wa_entry)),
                ToolEntry(Tool.NearbyAudit, S(R.string.na_title), S(R.string.na_entry)),
                ToolEntry(Tool.DeviceAudit, S(R.string.da_title), S(R.string.da_entry)),
                ToolEntry(Tool.VpnLeak, S(R.string.vpn_title), S(R.string.vpn_entry)),
            ),
        ),
    )
    Network.Bluetooth -> listOf(
        ToolGroup(
            S(R.string.devices),
            listOf(
                ToolEntry(Tool.Tracker, S(R.string.hot_cold), S(R.string.find_a_device)),
                ToolEntry(Tool.UnknownTrackers, S(R.string.trackers_title), S(R.string.trackers_entry)),
                ToolEntry(Tool.Earbuds, S(R.string.earbuds_battery), S(R.string.airpods_and_beats_left_right_case)),
                ToolEntry(Tool.Beacons, S(R.string.beacons), "iBeacon, Eddystone, AltBeacon"),
                ToolEntry(Tool.Auracast, "Auracast", S(R.string.auracast_entry)),
                ToolEntry(Tool.NearbyShare, S(R.string.share_title), S(R.string.share_entry)),
                ToolEntry(Tool.Glasses, S(R.string.glasses_title), S(R.string.glasses_subtitle)),
            ),
        ),
        ToolGroup(
            S(R.string.security_2),
            listOf(
                ToolEntry(Tool.BleAudit, S(R.string.bta_title), S(R.string.bta_entry)),
                ToolEntry(Tool.BleLeaks, S(R.string.leak_title), S(R.string.leak_entry)),
                ToolEntry(Tool.PairedAccess, S(R.string.pa_title), S(R.string.pa_entry)),
            ),
        ),
    )
    Network.Cellular -> listOf(
        ToolGroup(
            S(R.string.cells),
            listOf(
                ToolEntry(Tool.Neighbors, S(R.string.neighbour_cells), S(R.string.nr_and_lte_cells_seen_by)),
                ToolEntry(Tool.Handover, S(R.string.handover_log), S(R.string.cell_changes_on_the_move_csv)),
                ToolEntry(Tool.DriveTest, S(R.string.drive_title), S(R.string.drive_subtitle)),
                ToolEntry(Tool.CellCoverage, S(R.string.cell_coverage_title), S(R.string.cell_coverage_entry)),
            ),
        ),
        ToolGroup(
            S(R.string.internet_over_mobile_data),
            listOf(
                ToolEntry(Tool.CellSpeed, S(R.string.speed_test), S(R.string.ping_download_upload)),
                ToolEntry(Tool.CellPing, "Ping", S(R.string.latency_jitter_loss)),
                ToolEntry(Tool.CellTrace, "Traceroute", S(R.string.hops_to_the_host)),
                ToolEntry(Tool.CellDns, "DNS Lookup", "A, AAAA, MX, TXT, NS"),
                ToolEntry(Tool.CellWhois, "Whois", S(R.string.domain_or_ip_address)),
                ToolEntry(Tool.CellCensor, S(R.string.cen_title), S(R.string.cen_subtitle)),
            ),
        ),
        ToolGroup(
            S(R.string.security_2),
            listOf(
                ToolEntry(Tool.CellAudit, S(R.string.ca_title), S(R.string.ca_entry)),
                ToolEntry(Tool.FakeCells, S(R.string.fake_cell_detector), S(R.string.fake_cell_subtitle)),
            ),
        ),
    )
    Network.Gnss -> listOf(
        ToolGroup(
            S(R.string.tools),
            listOf(
                ToolEntry(Tool.Altitude, S(R.string.altitude), S(R.string.alt_entry)),
                ToolEntry(Tool.PositionCompare, S(R.string.compare_positions), S(R.string.gnss_network_and_fused)),
                ToolEntry(Tool.GnssClock, S(R.string.atomic_clock), S(R.string.satellite_utc_time_phone_offset)),
                ToolEntry(Tool.CompassCheck, S(R.string.compass_and_gnss_course), S(R.string.check_the_compass_while_walking)),
                ToolEntry(Tool.SkyMask, S(R.string.sky_mask), S(R.string.where_obstacles_hide_the_sky)),
            ),
        ),
        // Jamming and spoofing protect the position, like the security tools of the other radios.
        ToolGroup(
            S(R.string.security_2),
            listOf(
                ToolEntry(Tool.GalileoAuth, S(R.string.osnma_title), S(R.string.osnma_entry)),
                ToolEntry(Tool.GnssIntegrity, S(R.string.jamming_and_spoofing), S(R.string.detect_a_jammer_or_fake_signals)),
            ),
        ),
    )
    // One category per kind of use: General first, then the others in alphabetical order (in the phone's language);
    // inside each, the tools named after the protocol, in alphabetical order too.
    Network.Sdr -> listOf(
        sdrGroup(
            R.string.sdr_cat_general, Sym.Headphones,
            ToolEntry(Tool.Listen, S(R.string.listen_title), S(R.string.listen_subtitle)),
            ToolEntry(Tool.Glass, "Looking Glass", S(R.string.glass_subtitle)),
        ),
    ) + listOf(
        // Finding where a signal comes from.
        sdrGroup(
            R.string.sdr_cat_hunt, Sym.LocationSearching,
            ToolEntry(Tool.TxHunt, S(R.string.hunt_title), S(R.string.hunt_entry)),
            ToolEntry(Tool.Locate, S(R.string.locate_title), S(R.string.locate_subtitle)),
        ),
        sdrGroup(
            R.string.sdr_cat_broadcast, Sym.Radio,
            ToolEntry(Tool.Dab, "DAB+", S(R.string.dab_subtitle)),
        ),
        // Phones and the networks they use: the emission detector now, more to come.
        sdrGroup(
            R.string.sdr_cat_mobile, Sym.Smartphone,
            ToolEntry(Tool.Uplink, S(R.string.uplink_title), S(R.string.uplink_subtitle)),
            ToolEntry(Tool.Gsmr, "GSM-R", S(R.string.gsmr_subtitle)),
        ),
        // What the phone's own Wi-Fi and Bluetooth cannot see.
        sdrGroup(
            R.string.sdr_cat_wifi_bt, Sym.Wifi,
            ToolEntry(Tool.WifiAttack, S(R.string.ws_title), S(R.string.ws_subtitle)),
            ToolEntry(Tool.BleSniff, S(R.string.bs_title), S(R.string.bs_subtitle)),
            ToolEntry(Tool.Gamepads, S(R.string.gp_title), S(R.string.gp_subtitle)),
            ToolEntry(Tool.Nrf24, S(R.string.nrf_title), S(R.string.nrf_subtitle)),
        ),
        sdrGroup(
            R.string.aviation, Sym.Flight,
            ToolEntry(Tool.Adsb, "ADS-B", S(R.string.map_of_aircraft_on_1090_mhz)),
            ToolEntry(Tool.Acars, "ACARS", S(R.string.airliner_messaging_131_mhz)),
            ToolEntry(Tool.Airband, S(R.string.airband_title), S(R.string.airband_subtitle)),
            ToolEntry(Tool.Vdl2, "VDL Mode 2", S(R.string.vdl2_subtitle)),
            ToolEntry(Tool.Hfdl, "HFDL", S(R.string.hfdl_subtitle)),
            ToolEntry(Tool.Flarm, "FLARM", S(R.string.flarm_subtitle)),
            ToolEntry(Tool.Fpv, S(R.string.drones), S(R.string.analog_fpv_dji_and_rc_links)),
        ),
        sdrGroup(
            R.string.sdr_cat_sea, Sym.Boat,
            ToolEntry(Tool.Ais, "AIS", S(R.string.map_of_ships_on_162_mhz)),
            ToolEntry(Tool.Dsc, "DSC", S(R.string.dsc_subtitle)),
            ToolEntry(Tool.Navtex, "NAVTEX", S(R.string.navtex_subtitle)),
            ToolEntry(Tool.Sarsat, S(R.string.sarsat_title), S(R.string.sarsat_subtitle)),
        ),
        sdrGroup(
            R.string.sdr_cat_mesh, Sym.Hub,
            ToolEntry(Tool.Meshtastic, "Meshtastic", S(R.string.meshtastic_subtitle)),
            ToolEntry(Tool.MeshCore, "MeshCore", S(R.string.meshcore_subtitle)),
            ToolEntry(Tool.LoraAprs, "LoRa APRS", S(R.string.lora_aprs_subtitle)),
            ToolEntry(Tool.Lpwan, "LoRaWAN / Sigfox", S(R.string.lpwan_subtitle)),
        ),
        sdrGroup(
            R.string.sdr_cat_space, Sym.SatelliteAlt,
            ToolEntry(Tool.Meteor, "Meteor-M", S(R.string.lrpt_images_on_137_mhz)),
            ToolEntry(Tool.Apt, "NOAA APT", S(R.string.apt_subtitle)),
            ToolEntry(Tool.Cubesat, "CubeSat", S(R.string.cubesat_subtitle)),
            ToolEntry(Tool.Iridium, "Iridium", S(R.string.iridium_subtitle)),
            ToolEntry(Tool.Sonde, S(R.string.radiosondes), S(R.string.rs41_m10_and_m20_sondes_around)),
            ToolEntry(Tool.Ssdv, "SSDV", S(R.string.ssdv_subtitle)),
            ToolEntry(Tool.Sferics, "Sferics", S(R.string.sferics_subtitle)),
            ToolEntry(Tool.Wefax, S(R.string.wefax_title), S(R.string.wefax_subtitle)),
        ),
        sdrGroup(
            R.string.sdr_cat_home, Sym.Thermostat,
            ToolEntry(Tool.Ism, "ISM", S(R.string.ism_subtitle)),
            ToolEntry(Tool.ProtoView, "ProtoView", S(R.string.pv_subtitle)),
            ToolEntry(Tool.Tpms, "TPMS", S(R.string.tyre_pressure_sensors_433_mhz)),
            ToolEntry(Tool.Wmbus, "Wireless M-Bus", S(R.string.wmbus_subtitle)),
            ToolEntry(Tool.Zwave, "Z-Wave", S(R.string.zwave_subtitle)),
            ToolEntry(Tool.Zigbee, S(R.string.zigbee_title), S(R.string.zigbee_subtitle)),
            ToolEntry(Tool.Wisun, "Wi-SUN", S(R.string.wisun_subtitle)),
            ToolEntry(Tool.AntPlus, "ANT+", S(R.string.ant_subtitle)),
        ),
        // Amateur radio: its digital modes, its beacons, its pictures and the bands open now.
        sdrGroup(
            R.string.sdr_cat_ham, Sym.SettingsInputAntenna,
            ToolEntry(Tool.Aprs, "APRS", S(R.string.beacons_on_144_800_mhz)),
            ToolEntry(Tool.Hf, "FT8 / JS8 / WSPR", S(R.string.hf_entry)),
            ToolEntry(Tool.HfText, "CW / PSK31 / MT63", S(R.string.hftext_subtitle)),
            ToolEntry(Tool.Propagation, S(R.string.prop_title), S(R.string.prop_subtitle)),
            ToolEntry(Tool.Rtty, "RTTY", S(R.string.rtty_subtitle)),
            ToolEntry(Tool.Sstv, "SSTV", S(R.string.sstv_subtitle)),
        ),
        sdrGroup(
            R.string.sdr_cat_voice, Sym.Forum,
            ToolEntry(Tool.Pmr, "PMR446", S(R.string.pmr_subtitle)),
            ToolEntry(Tool.Pocsag, "POCSAG / FLEX", S(R.string.pagers_e_message_dapnet)),
            ToolEntry(Tool.Dect, "DECT", S(R.string.dect_subtitle)),
            ToolEntry(Tool.Tetra, "TETRA", S(R.string.tetra_subtitle)),
            ToolEntry(Tool.Tetrapol, "TETRAPOL", S(R.string.tetrapol_subtitle)),
        ),
    ).sortedWith(compareBy(java.text.Collator.getInstance()) { it.title })
    Network.Nfc -> listOf(
        ToolGroup(
            S(R.string.nfc_g_tags),
            listOf(
                ToolEntry(Tool.NfcWrite, S(R.string.nfc_write), S(R.string.nfc_write_sub)),
                ToolEntry(Tool.NfcCopy, S(R.string.nfc_copy), S(R.string.nfc_copy_sub)),
                ToolEntry(Tool.NfcShare, S(R.string.nfc_share), S(R.string.nfc_share_sub)),
                ToolEntry(Tool.NfcErase, S(R.string.nfc_erase_lock), S(R.string.nfc_erase_sub)),
            ),
        ),
        ToolGroup(
            S(R.string.analysis),
            listOf(
                ToolEntry(Tool.NfcBank, S(R.string.nfc_bank), S(R.string.nfc_bank_sub)),
                ToolEntry(Tool.NfcTransport, S(R.string.transport_title), S(R.string.transport_entry)),
                ToolEntry(Tool.NfcDump, S(R.string.nfc_memory), S(R.string.nfc_memory_sub)),
                ToolEntry(Tool.NfcAntenna, S(R.string.nfc_antenna), S(R.string.nfc_antenna_sub)),
            ),
        ),
    )
    Network.WifiBt -> listOf(
        ToolGroup(
            S(R.string.security_2),
            listOf(
                ToolEntry(Tool.RemoteId, S(R.string.drone_detector), S(R.string.remote_id_subtitle)),
                ToolEntry(Tool.HiddenCam, S(R.string.cam_title), S(R.string.cam_subtitle)),
            ),
        ),
    )
}

private fun featuredSubtitle(net: Network, servingLabel: String?, radio: com.allnetworktools.data.sdr.SdrDevice? = null) = when (net) {
    Network.Wifi -> S(R.string.nearby_networks_and_channel_use)
    Network.Bluetooth -> S(R.string.nearby_devices_live_with_filters)
    Network.Cellular -> servingLabel ?: S(R.string.identifiers_and_measurements_of_the_connected)
    Network.Gnss -> S(R.string.sky_plot_and_world_map_of)
    Network.Sdr -> com.allnetworktools.ui.pages.sdr.spectrumSubtitle(radio)
    Network.Nfc -> S(R.string.nfc_reader_sub)
    Network.WifiBt -> S(R.string.wardriving_subtitle)
}

@Composable
private fun featuredBadge(net: Network, vm: MainViewModel): String? = when (net) {
    Network.Wifi -> vm.wifiScan.collectAsStateWithLifecycle().value?.let { "${it.size} ${P(R.plurals.p_networks, it.size)}" }
    Network.Bluetooth -> vm.ble.collectAsStateWithLifecycle().value.size.let { "$it ${P(R.plurals.p_devices, it)}" }
    Network.Cellular -> vm.cell.collectAsStateWithLifecycle().value.state?.serving?.tech?.short
    Network.Gnss -> vm.gnss.collectAsStateWithLifecycle().value.let { "${it.used.size}/${it.visible.size} satellites" }
    Network.Sdr -> vm.tools.spectrum.let { if (it.running && it.tunedHz > 0) "%.1f MHz".format(java.util.Locale.getDefault(), it.tunedHz / 1e6) else null }
    Network.Nfc -> vm.tools.nfc.history.size.takeIf { it > 0 }?.let { P(R.plurals.p_nfc_tags_read, it, it) }
    Network.WifiBt -> com.allnetworktools.data.Wardrive.state.collectAsStateWithLifecycle().value.let { if (it.running) S(R.string.wardriving_recording) else null }
}

@Composable
fun ToolsPage(net: Network, vm: MainViewModel) {
    val acc = AntTheme.accent
    val open = { tool: Tool -> vm.navigate { it.copy(page = Page.ToolPage(tool)) } }
    // Only the network being shown is read: opening Wi-Fi tools must not start Bluetooth or the modem.
    val connected = if (net == Network.Bluetooth) vm.bluetooth.collectAsStateWithLifecycle().value.connected.firstOrNull()?.name else null
    val serving = if (net == Network.Cellular) vm.cell.collectAsStateWithLifecycle().value.state?.serving else null
    val servingLabel = serving?.let { s -> listOfNotNull(s.pci?.let { "PCI $it" }, s.band).joinToString(" · ").ifEmpty { null } }
    val badge = featuredBadge(net, vm)
    // The Internet tools are greyed out on the network they do not work over.
    val internet = if (net == Network.Wifi || net == Network.Cellular) rememberInternetAvailability(vm) else null
    // With a radio plugged in, only the SDR tools it can run are listed; with none, all of them.
    val radio = if (net == Network.Sdr) vm.sdrDevice.collectAsStateWithLifecycle().value else null
    val allGroups = groups(net, connected, servingLabel)
    val shownGroups = if (radio == null) allGroups
    else allGroups.map { g -> g.copy(items = g.items.filter { com.allnetworktools.ui.pages.sdr.sdrCompatible(it.tool, radio) }) }.filter { it.items.isNotEmpty() }
    val hidden = allGroups.sumOf { it.items.size } - shownGroups.sumOf { it.items.size }
    // One card per category (when a radio has more than one); opening one lists its tools, and Back returns to the cards.
    val carded = shownGroups.size > 1
    val sdrOpen = if (carded) CategoryMemory.chosen[net]?.let { c -> shownGroups.firstOrNull { it.title == c } } else null
    // A tool as a tile, greyed out with the reason when it cannot work now.
    val tile: @Composable (ToolEntry, Modifier) -> Unit = { e, mod ->
        val note = internet?.why(e.tool)?.title
        val unavailable = note != null
        Column(
            mod.fadeUp(60).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerLow)
                .then(if (unavailable) Modifier.graphicsLayer { alpha = 0.5f } else Modifier.clickable { open(e.tool) }).padding(16.dp),
        ) {
            LeadingIcon(e.icon, cs.surfaceContainerHighest, acc.accent, shape = RoundedCornerShape(14.dp))
            Spacer(Modifier.weight(1f, fill = false).heightIn(min = 12.dp))
            Text(e.title, Modifier.padding(top = 12.dp), style = rf(15, 20, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(note ?: e.subtitle, Modifier.padding(top = 2.dp), style = rf(12, 16, if (unavailable) 600 else 400), color = if (unavailable) acc.accent else cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (wideScreen) {
        // The categories on the left, the tools of the one picked on the right.
        val shown = shownGroups.firstOrNull { it.title == CategoryMemory.chosen[net] } ?: shownGroups.first()
        val listed = if (carded) listOf(shown) else shownGroups
        SideBySide(
            left = {
                PagePane {
                    FeaturedRow(net, featuredSubtitle(net, servingLabel, radio), badge) { open(net.featured) }
                    if (radio != null && hidden > 0) HiddenTools(hidden, radio.name)
                    if (carded) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        shownGroups.forEach { g -> CategoryRow(g, g == shown) { CategoryMemory.chosen[net] = g.title } }
                    }
                }
            },
            right = {
                androidx.compose.foundation.layout.BoxWithConstraints {
                    val columns = if (maxWidth >= 560.dp) 3 else 2
                    // Each category starts at its top.
                    androidx.compose.runtime.key(if (carded) shown.title else "") {
                        Column(
                            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                .padding(end = 16.dp, top = 4.dp, bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            listed.forEach { g ->
                                SectionTitle(g.title)
                                TileGrid(g.items, columns = columns, tile = tile)
                            }
                        }
                    }
                }
            },
        )
        return
    }
    PageColumn {
        // Inside a category the featured tool's big card would push its tools down: it shows only on the overview.
        if (sdrOpen == null) Column(
            Modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(acc.container)
                .clickable { open(net.featured) }.padding(20.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                ShapeBadge(net.featured.icon, cookieShape(), 72.dp, acc.accent, acc.onAccent, 34.dp, spinMs = 30_000)
                if (badge != null) {
                    Box(Modifier.clip(RoundedCornerShape(14.dp)).background(cs.surface).padding(horizontal = 10.dp, vertical = 5.dp)) {
                        Text(badge, style = rf(12, 18, 600), color = cs.onSurface)
                    }
                }
            }
            Text(net.featured.title, Modifier.padding(top = 16.dp), style = gs(26, 32, 500), color = acc.onContainer)
            Text(featuredSubtitle(net, servingLabel, radio), Modifier.padding(top = 2.dp).graphicsLayer { alpha = 0.85f }, style = rf(14, 20), color = acc.onContainer)
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.End) {
                PillButton(S(R.string.launch), { open(net.featured) }, icon = Sym.PlayArrow, height = 48.dp)
            }
        }
        if (radio != null && hidden > 0) {
            HiddenTools(hidden, radio.name)
        }
        if (carded && sdrOpen == null) {
            SectionTitle(S(R.string.sdr_categories))
            TileGrid(shownGroups) { g, mod ->
                Column(
                    mod.fadeUp(60).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerLow)
                        .clickable { CategoryMemory.chosen[net] = g.title }.padding(16.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                        LeadingIcon(g.icon ?: g.items.first().icon, cs.surfaceContainerHighest, acc.accent, shape = RoundedCornerShape(14.dp))
                        Box(Modifier.clip(RoundedCornerShape(10.dp)).background(acc.container).padding(horizontal = 8.dp, vertical = 3.dp)) {
                            Text(g.items.size.toString(), style = rf(12, 16, 600), color = acc.onContainer)
                        }
                    }
                    Spacer(Modifier.weight(1f, fill = false).heightIn(min = 12.dp))
                    Text(g.title, Modifier.padding(top = 12.dp), style = rf(15, 20, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(g.items.joinToString(", ") { it.title }, Modifier.padding(top = 2.dp), style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            return@PageColumn
        }
        if (sdrOpen != null) {
            androidx.activity.compose.BackHandler { CategoryMemory.chosen.remove(net) }
            Row(
                Modifier.clip(RoundedCornerShape(16.dp)).clickable { CategoryMemory.chosen.remove(net) }.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                com.allnetworktools.ui.components.Symbol(Sym.ArrowBack, size = 22.dp, tint = acc.accent)
                Text(S(R.string.sdr_all_categories), style = rf(14, 20, 600), color = acc.accent)
            }
        }
        (if (sdrOpen != null) listOf(sdrOpen) else shownGroups).forEach { g ->
            SectionTitle(g.title)
            TileGrid(g.items, tile = tile)
        }
    }
}

/** How many tools the radio plugged in cannot run. */
@Composable
private fun HiddenTools(hidden: Int, radio: String) = Text(
    P(R.plurals.p_sdr_tools_hidden, hidden, radio, hidden),
    Modifier.padding(horizontal = 8.dp), style = rf(13, 18), color = cs.onSurfaceVariant,
)

/** The radio's main tool in a line, above the categories of a wide window. */
@Composable
private fun FeaturedRow(net: Network, subtitle: String, badge: String?, onClick: () -> Unit) {
    val acc = AntTheme.accent
    Row(
        Modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(acc.container).clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ShapeBadge(net.featured.icon, cookieShape(), 56.dp, acc.accent, acc.onAccent, 28.dp, spinMs = 30_000)
        Column(Modifier.weight(1f)) {
            Text(net.featured.title, style = gs(20, 26, 500), color = acc.onContainer)
            Text(subtitle, Modifier.graphicsLayer { alpha = 0.85f }, style = rf(13, 18), color = acc.onContainer, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (badge != null) Text(badge, Modifier.padding(top = 4.dp), style = rf(12, 18, 600), color = acc.onContainer)
        }
        com.allnetworktools.ui.components.Symbol(Sym.PlayArrow, size = 28.dp, filled = true, tint = acc.accent, description = S(R.string.launch))
    }
}

/** A category in the list of a wide window: its icon, its name and how many tools it holds. */
@Composable
private fun CategoryRow(g: ToolGroup, on: Boolean, onClick: () -> Unit) {
    val acc = AntTheme.accent
    val bg by androidx.compose.animation.animateColorAsState(if (on) acc.accent else cs.surfaceContainerLow, label = "category")
    val fg = if (on) acc.onAccent else cs.onSurface
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(bg)
            .selectable(on, role = androidx.compose.ui.semantics.Role.Tab, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        com.allnetworktools.ui.components.Symbol(g.icon ?: g.items.first().icon, size = 24.dp, tint = if (on) acc.onAccent else acc.accent, description = null)
        Text(g.title, Modifier.weight(1f), style = rf(15, 20, 600), color = fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(g.items.size.toString(), style = rf(13, 18, 600), color = if (on) acc.onAccent else cs.onSurfaceVariant)
    }
}

/** One tool as the search of the home screen lists it: under the radio its tools page shows it on. */
data class ToolHit(val network: Network, val tool: Tool, val title: String, val subtitle: String, val icon: String, val keywords: List<String> = emptyList()) {
    // Kept with the hit: the search reads them again at every letter typed.
    internal val titleWords by lazy { words(title) }
    internal val describedWords by lazy { titleWords + words("$subtitle ${network.label}") }
    internal val keywordWords by lazy { keywords.map { words(it) } }
}

/** Every tool of every radio, featured ones first, for the search of the home screen. */
fun allToolHits(): List<ToolHit> = Network.entries.flatMap { net ->
    val featured = ToolHit(net, net.featured, net.featured.title, featuredSubtitle(net, null), net.featured.icon, toolKeywords(net.featured))
    listOf(featured) + groups(net, null, null).flatMap { g -> g.items.map { ToolHit(net, it.tool, it.title, it.subtitle, it.icon, toolKeywords(it.tool)) } }
}.distinctBy { it.network to it.tool }

/** Accents, Arabic vowel signs and the Hindi dot below; the other marks of Hindi and Thai are vowels, part of the word. */
private val accents = Regex("[\\u0300-\\u036f\\u064b-\\u065f\\u0670\\u093c]+")

/** Letters often typed without their stroke, which Unicode does not split into a letter and an accent. */
private val plainLetters = mapOf('ł' to "l", 'đ' to "d", 'ı' to "i", 'ø' to "o", 'ß' to "ss", 'æ' to "ae", 'œ' to "oe")

private fun fold(s: String): String {
    val base = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(accents, "").lowercase()
    return buildString { base.forEach { c -> val plain = plainLetters[c]; if (plain != null) append(plain) else append(c) } }
}

private val splitter = Regex("[^\\p{L}\\p{N}\\p{M}]+")
private fun words(s: String) = fold(s).split(splitter).filter { it.isNotEmpty() }

private val unspacedScripts = setOf(
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.THAI,
)

/** Chinese, Japanese and Thai put no space between words: there, a word is looked for anywhere in the text. */
private fun matches(word: String, asked: String) =
    if (asked.any { Character.UnicodeScript.of(it.code) in unspacedScripts }) asked in word else word.startsWith(asked)

/** Keywords are in the singular: up to two letters more are let through ("voitures", "bateaux", "boats"). */
private fun matchesKeyword(word: String, asked: String) =
    matches(word, asked) || (word.length >= 3 && word.all { it.isLetter() } && asked.startsWith(word) && asked.length - word.length <= 2)

/**
 * How well [hit] answers the words [asked], lowest first; null when one of them is nowhere. The exact name first,
 * then whole words: the first keyword, which says best what the tool finds, the name, the description or radio, the
 * other keywords; then beginnings of words, in the same order: "car" is the tyres before a bank card.
 */
private fun searchRank(hit: ToolHit, asked: List<String>): Int? {
    val keywords = hit.keywordWords.flatten()
    // A plural in "s" is as good as the word itself.
    fun List<String>.whole(q: String) = any { it == q || (it.length == q.length + 1 && it.endsWith('s') && it.startsWith(q)) }
    fun List<String>.has(q: String) = any { matches(it, q) }
    val level = when {
        hit.titleWords.size <= asked.size && asked.all { hit.titleWords.whole(it) } -> 0
        asked.all { hit.keywordWords.firstOrNull().orEmpty().whole(it) } -> 1
        asked.all { hit.titleWords.whole(it) } -> 2
        asked.all { hit.describedWords.whole(it) } -> 3
        asked.all { hit.describedWords.whole(it) || keywords.whole(it) } -> 4
        asked.all { hit.titleWords.has(it) } -> 5
        asked.all { hit.describedWords.has(it) } -> 6
        asked.all { q -> hit.describedWords.has(q) || keywords.any { matchesKeyword(it, q) } } -> 7
        else -> return null
    }
    val place = when (level) {
        4 -> hit.keywordWords.indexOfFirst { k -> asked.any { k.whole(it) } }
        7 -> hit.keywordWords.indexOfFirst { k -> k.any { w -> asked.any { matchesKeyword(w, it) } } }
        else -> 0
    }.coerceIn(0, 99)
    return level * 100 + place
}

/**
 * The tools where every word of [query] starts a word of their name, description, radio or keywords, accents and case
 * aside ("av" finds "avions", not "Z-Wave"); see [searchRank] for their order.
 */
fun searchTools(all: List<ToolHit>, query: String): List<ToolHit> {
    val asked = words(query)
    if (asked.isEmpty()) return emptyList()
    return all.mapNotNull { hit -> searchRank(hit, asked)?.let { hit to it } }.sortedBy { it.second }.map { it.first }
}
