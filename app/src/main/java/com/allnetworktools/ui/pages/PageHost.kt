package com.allnetworktools.ui.pages

import com.allnetworktools.ui.components.shortScreen
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.NavState
import com.allnetworktools.Page
import com.allnetworktools.data.PermGroup
import com.allnetworktools.Blocker
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.IconCircleButton
import com.allnetworktools.ui.components.PanelAction
import com.allnetworktools.ui.components.StatePanel
import com.allnetworktools.ui.components.RailSpace
import com.allnetworktools.ui.components.SideBySide
import com.allnetworktools.ui.components.sideInsets
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.home.pageBlock
import com.allnetworktools.ui.pages.bt.BleScanner
import com.allnetworktools.ui.pages.bt.BtDashboard
import com.allnetworktools.ui.pages.bt.GattTool
import com.allnetworktools.ui.pages.bt.PairedTool
import com.allnetworktools.ui.pages.bt.TrackerTool
import com.allnetworktools.ui.pages.cell.CellDashboard
import com.allnetworktools.ui.pages.cell.CellDetailTool
import com.allnetworktools.ui.pages.gnss.SkyTool
import com.allnetworktools.ui.pages.cell.NeighborCells
import com.allnetworktools.ui.pages.gnss.GnssDashboard
import com.allnetworktools.ui.pages.wifi.WifiDashboard
import com.allnetworktools.ui.pages.wifi.WifiScanner
import com.allnetworktools.ui.pages.wifi.DnsTool
import com.allnetworktools.ui.pages.wifi.LanDeviceTool
import com.allnetworktools.ui.pages.wifi.LanTool
import com.allnetworktools.ui.pages.wifi.PingTool
import com.allnetworktools.ui.pages.wifi.PortsTool
import com.allnetworktools.ui.pages.wifi.SpeedTool
import com.allnetworktools.ui.pages.wifi.TraceTool
import com.allnetworktools.data.standardLabel
import androidx.compose.runtime.getValue
import com.allnetworktools.ui.settings.SettingsScreen
import com.allnetworktools.ui.theme.Motion
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.R
import com.allnetworktools.util.S

data class TopAction(val icon: String, val onClick: () -> Unit)

val LocalTopAction = staticCompositionLocalOf<MutableState<TopAction?>> { mutableStateOf(null) }

/** Registers the top-bar action of the current page while it is composed. */
@Composable
fun TopBarAction(icon: String, onClick: () -> Unit) {
    val slot = LocalTopAction.current
    val action = TopAction(icon, onClick)
    DisposableEffect(icon, onClick) {
        slot.value = action
        onDispose { if (slot.value === action) slot.value = null }
    }
}

/**
 * Back steps a tool takes itself before the page closes: a picked device, an open detail, a sub-screen. The latest
 * registered one runs first, for the system back gesture and the top bar's arrow alike.
 */
class ToolBackStack {
    val entries = mutableStateListOf<() -> Unit>()

    /** Runs the latest step; false when the tool has none and the page itself should go back. */
    fun pop(): Boolean {
        val last = entries.lastOrNull() ?: return false
        last()
        return true
    }
}

val LocalToolBack = staticCompositionLocalOf { ToolBackStack() }

/** While [enabled], back runs [onBack] instead of leaving the tool. */
@Composable
fun ToolBack(enabled: Boolean, onBack: () -> Unit) {
    val stack = LocalToolBack.current
    val current by rememberUpdatedState(onBack)
    if (enabled) {
        DisposableEffect(stack) {
            val entry: () -> Unit = { current() }
            stack.entries += entry
            onDispose { stack.entries.remove(entry) }
        }
    }
}

private fun titles(nav: NavState): Pair<String, String> {
    val net = nav.network ?: Network.Wifi
    return when (val p = nav.page) {
        Page.Changelog -> S(R.string.changelog) to S(R.string.settings)
        Page.Settings -> S(R.string.settings) to "All Radio Tools ${com.allnetworktools.BuildConfig.VERSION_NAME}"
        Page.Dashboard -> net.label to S(R.string.dashboard)
        Page.Tools -> net.label to S(R.string.tools)
        is Page.ToolPage -> p.tool.title to S(R.string.tools_2, net.label)
        Page.Home -> "" to ""
    }
}

/** Page chrome (top bar + scrolling body) with a fade-through between pages. */
@Composable
fun PageHostContent(vm: MainViewModel, nav: NavState, onBack: () -> Unit) {
    val topAction = remember { mutableStateOf<TopAction?>(null) }
    val (title, subtitle) = titles(nav)
    val wide = wideScreen
    CompositionLocalProvider(LocalTopAction provides topAction) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().background(cs.surface).windowInsetsPadding(WindowInsets.statusBars).sideInsets()
                    .height(64.dp).padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconCircleButton(Sym.ArrowBack, onBack, tint = cs.onSurface)
                // The title fades through with the page under it, rather than switching ahead of it.
                AnimatedContent(
                    title to subtitle,
                    Modifier.weight(1f),
                    transitionSpec = {
                        (fadeIn(tween(300, 90, Motion.Emphasized)) + slideInVertically(tween(300, 90, Motion.Emphasized)) { it / 8 })
                            .togetherWith(fadeOut(tween(90)))
                    },
                    contentAlignment = Alignment.CenterStart,
                    label = "pageTitle",
                ) { (t, sub) ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(t, style = gs(22, 28, 500), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(sub, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                val a = topAction.value
                if (a != null) IconCircleButton(a.icon, a.onClick, tint = cs.onSurfaceVariant) else Spacer(Modifier.size(48.dp))
            }
            AnimatedContent(
                targetState = nav.network to nav.page,
                transitionSpec = {
                    (fadeIn(tween(400, 90, Motion.Emphasized)) + slideInVertically(tween(400, 90, Motion.Emphasized)) { it / 60 })
                        .togetherWith(fadeOut(tween(90)))
                },
                label = "fadeThrough",
                // Every page keeps clear of a side navigation bar or cutout here, once for all of them.
                modifier = Modifier.weight(1f).sideInsets(),
            ) { (net, page) ->
                // Inside a tool the dock is hidden: the page needs no room kept for it under its content.
                CompositionLocalProvider(LocalDockSpace provides if (page is Page.ToolPage || wide) 24.dp else 128.dp) {
                    // The dock stands on the left in a wide window; the settings and the tools have none.
                    val rail = wide && (page == Page.Dashboard || page == Page.Tools)
                    Box(if (rail) Modifier.padding(start = RailSpace) else Modifier) { PageBody(vm, net ?: Network.Wifi, page) }
                }
            }
        }
    }
}

/** Room kept under a page's content for the floating dock: little inside a tool, where the dock is hidden. */
val LocalDockSpace = staticCompositionLocalOf { 128.dp }
/** The tool whose page is shown, for what [PageColumn] adds to every tool page (the SDR reception advice). */
val LocalPageTool = staticCompositionLocalOf<Tool?> { null }

/** Scrollable page body with the standard 16 dp gutters and room for the dock. In a wide window it stays readable: a column in the middle. */
@Composable
fun PageColumn(content: @Composable ColumnScope.() -> Unit) {
    if (wideScreen) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { PaneColumn(Modifier.widthIn(max = 752.dp)) { PageCards(content) } }
    else PaneColumn { PageCards(content) }
}

/**
 * A page in two parts: what is acted on ([left]: summary, start button, tabs, settings), then what it gives ([right]:
 * charts, results, details). One after the other in a single column; side by side in a wide window, each scrolling on
 * its own. With [hasRight] false (nothing measured yet) the page is a single column, as [PageColumn]. [even] gives
 * both sides the same width, for a dashboard.
 */
@Composable
fun PagePanes(left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit, hasRight: Boolean = true, even: Boolean = false) {
    if (wideScreen && hasRight) SideBySide(
        even = even,
        left = { PaneColumn(end = 0.dp) { PageCards(left) } },
        right = { PaneColumn(start = 0.dp) { PageCards(right, advice = false) } },
    ) else PageColumn { left(); if (hasRight) right() }
}

/**
 * A page with one thing to look at, a map or a picture. In a wide window [stage] fills the right side over the full
 * height and never scrolls, so the buttons of [left] always stay at hand. In a single column only [left] is shown: it
 * draws the map itself then, in its Map tab (`if (!wideScreen)`), with [mapSquare].
 */
@Composable
fun PageStage(left: @Composable ColumnScope.() -> Unit, stage: @Composable BoxScope.() -> Unit) {
    if (wideScreen) SideBySide(
        left = { PaneColumn(end = 0.dp) { PageCards(left) } },
        right = {
            Box(
                Modifier.fillMaxSize().padding(end = 16.dp, top = 4.dp, bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())
                    // The bars are cleared here: a map's own buttons must not move away from them once more.
                    .consumeWindowInsets(WindowInsets.safeDrawing),
                content = stage,
            )
        },
    ) else PageColumn(left)
}

/** The left pane alone, for a page that lays out its right side itself (the spectrum analyser, Listen). */
@Composable
fun PagePane(content: @Composable ColumnScope.() -> Unit) = PaneColumn(end = 0.dp) { PageCards(content) }

@Composable
private fun PaneColumn(modifier: Modifier = Modifier, start: Dp = 16.dp, end: Dp = 16.dp, content: @Composable ColumnScope.() -> Unit) {
    val nav = WindowInsets.navigationBars.asPaddingValues()
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(PaddingValues(start = start, end = end, top = 4.dp, bottom = LocalDockSpace.current + nav.calculateBottomPadding())),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun ColumnScope.PageCards(content: @Composable ColumnScope.() -> Unit, advice: Boolean = true) {
    if (advice) LocalPageTool.current?.takeIf { it.network == Network.Sdr }?.let { com.allnetworktools.ui.pages.sdr.SdrAdviceBanner(it) }
    CompositionLocalProvider(com.allnetworktools.ui.components.LocalCardEntrance provides true) { content() }
}

@Composable
private fun PageBody(vm: MainViewModel, net: Network, page: Page) {
    if (page == Page.Settings) {
        SettingsScreen(vm)
        return
    }
    if (page == Page.Changelog) {
        com.allnetworktools.ui.settings.ChangelogScreen(vm)
        return
    }
    val blocker = vm.blockers.collectAsStateWithLifecycle().value[net]
    // Mobile data tools need no access to the phone's state: if mobile data is not there, they say so themselves.
    val mobileInternet = page is Page.ToolPage && page.tool in InternetAvailability.MobileInternet && blocker == Blocker.PhonePermission
    // Without a HackRF or a cable the dashboard and the tool list stay open; only the tools that listen with it are blocked.
    val open = blocker?.soft == true && (page !is Page.ToolPage || !page.tool.needsSdrRadio)
    if (blocker != null && !mobileInternet && !open) {
        BlockedPage(net, blocker)
        return
    }
    if (page is Page.ToolPage) {
        // The Internet tools work over Wi-Fi only, or over mobile data only: on the other network they are unavailable.
        val why = rememberInternetAvailability(vm).why(page.tool)
        if (why != null) {
            UnavailableTool(page.tool, why)
            return
        }
    }
    if (net == Network.Wifi && page is Page.ToolPage) {
        // Android 17: ask for the local network up front, otherwise the system interrupts the scans with a device picker.
        val actions = LocalActions.current
        val perms by vm.permissions.collectAsStateWithLifecycle()
        LaunchedEffect(Unit) {
            if (PermGroup.LocalNetwork !in perms && !actions.isPermanentlyDenied(PermGroup.LocalNetwork)) actions.request(PermGroup.LocalNetwork)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalPageTool provides (page as? Page.ToolPage)?.tool) { PageContent(vm, net, page) }
}

@Composable
private fun PageContent(vm: MainViewModel, net: Network, page: Page) {
    when (page) {
        Page.Dashboard -> when (net) {
            Network.Wifi -> WifiDashboard(vm)
            Network.Bluetooth -> BtDashboard(vm)
            Network.Cellular -> CellDashboard(vm)
            Network.Gnss -> GnssDashboard(vm)
            Network.Sdr -> com.allnetworktools.ui.pages.sdr.SdrDashboard(vm)
            Network.Nfc -> com.allnetworktools.ui.pages.nfc.NfcDashboard(vm)
            Network.WifiBt -> WifiBtDashboard(vm)
        }
        Page.Tools -> ToolsPage(net, vm)
        is Page.ToolPage -> { ShowingTool(page.tool); when (page.tool) {
            Tool.WifiScan -> WifiScanner(vm)
            Tool.NearbyAudit -> com.allnetworktools.ui.pages.wifi.NearbyAuditTool(vm.tools.nearbyAudit, vm.wifiScan, vm::startWifiScan, vm.wifiThrottledUntil)
            Tool.BleScan -> BleScanner(vm)
            Tool.Neighbors -> NeighborCells(vm)
            Tool.Handover -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                com.allnetworktools.ui.pages.cell.HandoverTool(PermGroup.Notifications in perms)
            }
            Tool.DriveTest -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                com.allnetworktools.ui.pages.cell.DriveTestTool(
                    permitted = perms.location && perms.phone,
                    onGrant = { actions.request(if (!perms.location) PermGroup.Location else PermGroup.Phone) },
                    notificationsGranted = PermGroup.Notifications in perms,
                )
            }
            Tool.CellCoverage -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                com.allnetworktools.ui.pages.wifi.CellCoverageTool(
                    vm.tools.cellCoverage, vm.cell.collectAsStateWithLifecycle().value.state,
                    permitted = perms.location && perms.phone,
                    onGrant = { actions.request(if (!perms.location) PermGroup.Location else PermGroup.Phone) },
                )
            }
            Tool.CellAudit -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                com.allnetworktools.ui.pages.cell.CellAuditTool(
                    vm.tools.cellAudit, vm.cell.collectAsStateWithLifecycle().value.state, permitted = perms.location && perms.phone,
                    onGrant = { actions.request(if (!perms.location) PermGroup.Location else PermGroup.Phone) },
                )
            }
            Tool.FakeCells -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                com.allnetworktools.ui.pages.cell.FakeCellsTool(
                    permitted = perms.location && perms.phone,
                    onGrant = { actions.request(if (!perms.location) PermGroup.Location else PermGroup.Phone) },
                    onNotifications = { if (PermGroup.Notifications !in perms) actions.request(PermGroup.Notifications) },
                )
            }
            Tool.Sky -> SkyTool(vm)
            Tool.PositionCompare -> com.allnetworktools.ui.pages.gnss.PositionCompareTool(vm)
            Tool.GnssIntegrity -> com.allnetworktools.ui.pages.gnss.IntegrityTool(vm)
            Tool.CompassCheck -> com.allnetworktools.ui.pages.gnss.CompassCheckTool(vm)
            Tool.GnssClock -> com.allnetworktools.ui.pages.gnss.GnssClockTool(vm)
            Tool.SkyMask -> com.allnetworktools.ui.pages.gnss.SkyMaskTool(vm)
            Tool.Altitude -> com.allnetworktools.ui.pages.gnss.AltitudeTool(vm)
            Tool.GalileoAuth -> com.allnetworktools.ui.pages.gnss.OsnmaTool(vm)
            Tool.Spectrum -> com.allnetworktools.ui.pages.sdr.SpectrumTool(vm)
            Tool.Adsb -> com.allnetworktools.ui.pages.sdr.AdsbTool(vm)
            Tool.Sonde -> com.allnetworktools.ui.pages.sdr.SondeTool(vm)
            Tool.Ais -> com.allnetworktools.ui.pages.sdr.AisTool(vm)
            Tool.Fpv -> com.allnetworktools.ui.pages.sdr.FpvTool(vm)
            Tool.Aprs -> com.allnetworktools.ui.pages.sdr.AprsTool(vm)
            Tool.Acars -> com.allnetworktools.ui.pages.sdr.AcarsTool(vm)
            Tool.Airband -> com.allnetworktools.ui.pages.sdr.AirbandTool(vm)
            Tool.Wmbus -> com.allnetworktools.ui.pages.sdr.WmbusTool(vm)
            Tool.Vdl2 -> com.allnetworktools.ui.pages.sdr.Vdl2Tool(vm)
            Tool.Tpms -> com.allnetworktools.ui.pages.sdr.TpmsTool(vm)
            Tool.Pocsag -> com.allnetworktools.ui.pages.sdr.PocsagTool(vm)
            Tool.Cubesat -> com.allnetworktools.ui.pages.sdr.CubesatTool(vm)
            Tool.Lpwan -> com.allnetworktools.ui.pages.sdr.LpwanTool(vm)
            Tool.Meshtastic -> com.allnetworktools.ui.pages.sdr.MeshtasticTool(vm)
            Tool.MeshCore -> com.allnetworktools.ui.pages.sdr.MeshCoreTool(vm)
            Tool.AntPlus -> com.allnetworktools.ui.pages.sdr.AntTool(vm)
            Tool.Zigbee -> com.allnetworktools.ui.pages.sdr.ZigbeeTool(vm)
            Tool.Sstv -> com.allnetworktools.ui.pages.sdr.SstvTool(vm)
            Tool.Hf -> com.allnetworktools.ui.pages.sdr.HfTool(vm)
            Tool.TxHunt -> com.allnetworktools.ui.pages.sdr.TxHuntTool(vm)
            Tool.Zwave -> com.allnetworktools.ui.pages.sdr.ZwaveTool(vm)
            Tool.Sarsat -> com.allnetworktools.ui.pages.sdr.SarsatTool(vm)
            Tool.LoraAprs -> com.allnetworktools.ui.pages.sdr.LoraAprsTool(vm)
            Tool.Pmr -> com.allnetworktools.ui.pages.sdr.PmrTool(vm)
            Tool.Listen -> com.allnetworktools.ui.pages.sdr.ListenTool(vm)
            Tool.Dab -> com.allnetworktools.ui.pages.sdr.DabTool(vm)
            Tool.WifiAttack -> com.allnetworktools.ui.pages.sdr.WifiAttackTool(vm)
            Tool.BleSniff -> com.allnetworktools.ui.pages.sdr.BleSniffTool(vm)
            Tool.Gamepads -> com.allnetworktools.ui.pages.sdr.GamepadTool(vm)
            Tool.Locate -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                com.allnetworktools.ui.pages.sdr.LocateTool(vm, permitted = perms.location, onGrant = { actions.request(PermGroup.Location) })
            }
            Tool.Dect -> com.allnetworktools.ui.pages.sdr.DectTool(vm)
            Tool.Tetra -> com.allnetworktools.ui.pages.sdr.TetraTool(vm)
            Tool.Wefax -> com.allnetworktools.ui.pages.sdr.WefaxTool(vm)
            Tool.Rtty -> com.allnetworktools.ui.pages.sdr.RttyTool(vm)
            Tool.Apt -> com.allnetworktools.ui.pages.sdr.AptTool(vm)
            Tool.ProtoView -> com.allnetworktools.ui.pages.sdr.ProtoViewTool(vm)
            Tool.Nrf24 -> com.allnetworktools.ui.pages.sdr.Nrf24Tool(vm)
            Tool.Glass -> com.allnetworktools.ui.pages.sdr.GlassTool(vm)
            Tool.Navtex -> com.allnetworktools.ui.pages.sdr.NavtexTool(vm)
            Tool.Hfdl -> com.allnetworktools.ui.pages.sdr.HfdlTool(vm)
            Tool.Ssdv -> com.allnetworktools.ui.pages.sdr.SsdvTool(vm)
            Tool.Sferics -> com.allnetworktools.ui.pages.sdr.SfericsTool(vm)
            Tool.Wisun -> com.allnetworktools.ui.pages.sdr.WisunTool(vm)
            Tool.Tetrapol -> com.allnetworktools.ui.pages.sdr.TetrapolTool(vm)
            Tool.Iridium -> com.allnetworktools.ui.pages.sdr.IridiumTool(vm)
            Tool.Gsmr -> com.allnetworktools.ui.pages.sdr.GsmrTool(vm)
            Tool.Propagation -> com.allnetworktools.ui.pages.sdr.PropagationTool(vm)
            Tool.HfText -> com.allnetworktools.ui.pages.sdr.HfTextTool(vm)
            Tool.Uplink -> com.allnetworktools.ui.pages.sdr.UplinkTool(vm)
            Tool.Dsc -> com.allnetworktools.ui.pages.sdr.DscTool(vm)
            Tool.Flarm -> com.allnetworktools.ui.pages.sdr.FlarmTool(vm)
            Tool.Ism -> com.allnetworktools.ui.pages.sdr.IsmTool(vm)
            Tool.Meteor -> com.allnetworktools.ui.pages.sdr.MeteorTool(vm)
            Tool.NfcRead -> com.allnetworktools.ui.pages.nfc.NfcReadTool(vm)
            Tool.NfcWrite -> com.allnetworktools.ui.pages.nfc.NfcWriteTool(vm)
            Tool.NfcCopy -> com.allnetworktools.ui.pages.nfc.NfcCopyTool(vm)
            Tool.NfcShare -> com.allnetworktools.ui.pages.nfc.NfcShareTool(vm)
            Tool.NfcErase -> com.allnetworktools.ui.pages.nfc.NfcEraseTool(vm)
            Tool.NfcBank -> com.allnetworktools.ui.pages.nfc.NfcBankTool(vm)
            Tool.NfcTransport -> com.allnetworktools.ui.pages.nfc.NfcTransportTool(vm)
            Tool.NfcDump -> com.allnetworktools.ui.pages.nfc.NfcDumpTool(vm)
            Tool.NfcAntenna -> com.allnetworktools.ui.pages.nfc.NfcAntennaTool(vm)
            Tool.Wardriving -> com.allnetworktools.ui.pages.wardrive.WardrivingTool(vm)
            Tool.WardrivingSettings -> com.allnetworktools.ui.pages.wardrive.WardrivingSettingsTool(vm)
            Tool.HiddenCam -> com.allnetworktools.ui.pages.wardrive.HiddenCamTool(vm)
            Tool.RemoteId -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val positions by vm.positions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                val loc = positions.fused ?: positions.gnss ?: positions.network
                com.allnetworktools.ui.pages.bt.RemoteIdTool(
                    permitted = perms.nearby,
                    me = loc?.let { it.latitude to it.longitude },
                    onGrant = { actions.request(PermGroup.Nearby) },
                    onNotifications = { if (PermGroup.Notifications !in perms) actions.request(PermGroup.Notifications) },
                )
            }
            Tool.WifiDirect -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                // Android 13+ gates Wi-Fi Direct behind "Appareils à proximité"; earlier versions behind precise location.
                val modern = android.os.Build.VERSION.SDK_INT >= 33
                com.allnetworktools.ui.pages.wifi.WifiDirectTool(
                    vm.wifiDirect, if (modern) perms.nearby else perms.location,
                    if (modern) S(R.string.android_needs_the_nearby_devices_permission)
                    else S(R.string.android_needs_the_location_permission_to),
                ) { actions.request(if (modern) PermGroup.Nearby else PermGroup.Location) }
            }
            Tool.WifiRtt -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                // Ranging needs precise location, and on Android 13+ "Nearby devices" too.
                val modern = android.os.Build.VERSION.SDK_INT >= 33
                com.allnetworktools.ui.pages.wifi.WifiRttTool(
                    permitted = perms.location && (!modern || perms.nearby),
                    permissionText = S(R.string.rtt_permission),
                    onFix = { actions.request(if (!perms.location) PermGroup.Location else PermGroup.Nearby) },
                )
            }
            Tool.WifiAware -> {
                val perms by vm.permissions.collectAsStateWithLifecycle()
                val actions = LocalActions.current
                // Android 13+ gates Wi-Fi Aware behind "Appareils à proximité"; earlier versions behind precise location.
                val modern = android.os.Build.VERSION.SDK_INT >= 33
                com.allnetworktools.ui.pages.wifi.WifiAwareTool(
                    permitted = if (modern) perms.nearby else perms.location,
                    permissionText = if (modern) S(R.string.android_needs_the_nearby_devices_permission) else S(R.string.android_needs_the_location_permission_to),
                    onFix = { actions.request(if (modern) PermGroup.Nearby else PermGroup.Location) },
                    located = perms.location,
                    onLocate = { actions.request(PermGroup.Location) },
                )
            }
            Tool.Gatt, Tool.Paired, Tool.Tracker, Tool.UnknownTrackers, Tool.TrackerDetail, Tool.Beacons, Tool.Earbuds, Tool.Glasses, Tool.NearbyShare, Tool.Auracast, Tool.BleAudit, Tool.BleAuditDetail, Tool.BleLeaks, Tool.BleLeakDetail, Tool.PairedAccess -> BtToolRoute(vm, page)
            Tool.CellDetail -> CellDetailTool(vm.cell.collectAsStateWithLifecycle().value.state, page.arg) {
                vm.navigate { it.copy(page = Page.ToolPage(Tool.Neighbors)) }
            }
            Tool.CellSpeed, Tool.CellPing, Tool.CellTrace, Tool.CellDns, Tool.CellWhois, Tool.CellCensor -> MobileInternetRoute(vm, page)
            Tool.Lan, Tool.LanDevice, Tool.Ping, Tool.Trace, Tool.Ports, Tool.Dns, Tool.Speed,
            Tool.Whois, Tool.WifiAudit, Tool.DeviceAudit, Tool.DeviceAuditDetail, Tool.VpnLeak, Tool.Coverage, Tool.Censor -> WifiToolRoute(vm, page)
        } }
        else -> Unit
    }
}

/** The place of a [StatePanel]: the middle of the page, above the dock; it scrolls on a phone on its side. */
@Composable
internal fun PanelPage(panel: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().padding(bottom = if (wideScreen) 24.dp else 96.dp), contentAlignment = Alignment.Center) {
        if (shortScreen) Box(Modifier.verticalScroll(rememberScrollState())) { panel() } else panel()
    }
}

@Composable
private fun UnavailableTool(tool: Tool, why: Unavailable) {
    PanelPage {
        StatePanel(icon = tool.icon, title = why.title, message = why.message, primary = null)
    }
}

/** The Internet tools of the mobile network (the same as Wi-Fi's); only reachable while mobile data is in use. */
@Composable
private fun MobileInternetRoute(vm: MainViewModel, page: Page.ToolPage) {
    val tools = vm.tools
    when (page.tool) {
        Tool.CellPing -> PingTool(tools.cellPing, page.arg)
        Tool.CellTrace -> TraceTool(tools.cellTrace)
        Tool.CellDns -> DnsTool(tools.cellDns, null)
        Tool.CellWhois -> com.allnetworktools.ui.pages.wifi.WhoisTool(tools.cellWhois)
        Tool.CellCensor -> {
            val cell = vm.cell.collectAsStateWithLifecycle().value.state
            val label = listOfNotNull(cell?.operator, cell?.techLabel).joinToString(" · ").ifEmpty { Network.Cellular.label }
            com.allnetworktools.ui.pages.wifi.CensorTool(tools.cellCensor, label, Sym.CellBars3)
        }
        Tool.CellSpeed -> {
            val cell = vm.cell.collectAsStateWithLifecycle().value.state
            val label = listOfNotNull(cell?.operator, cell?.techLabel).joinToString(" · ").ifEmpty { Network.Cellular.label }
            SpeedTool(tools.cellSpeed, label, Sym.CellBars3)
        }
        else -> Unit
    }
}

@Composable
private fun WifiToolRoute(vm: MainViewModel, page: Page.ToolPage) {
    val tools = vm.tools
    val conn = vm.wifi.collectAsStateWithLifecycle().value.connection
    val perms by vm.permissions.collectAsStateWithLifecycle()
    val locationOn by vm.locationEnabled.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    fun open(tool: Tool, arg: String? = null) = vm.navigate { it.copy(page = Page.ToolPage(tool, arg)) }
    when (page.tool) {
        Tool.Lan -> LanTool(tools.lan, conn) { ip -> open(Tool.LanDevice, ip) }
        Tool.Coverage -> com.allnetworktools.ui.pages.wifi.CoverageTool(tools.coverage, conn)
        Tool.LanDevice -> LanDeviceTool(
            tools.lanDevice, page.arg, page.arg?.let(tools.lan::device), conn?.prefix,
            onPing = { open(Tool.Ping, it) }, onPorts = { open(Tool.Ports, it) },
        )
        Tool.Ping -> PingTool(tools.ping, page.arg)
        Tool.Trace -> TraceTool(tools.trace)
        Tool.Ports -> PortsTool(tools.ports, page.arg, conn?.gateway)
        Tool.Dns -> DnsTool(tools.dns, conn?.dns?.firstOrNull { '.' in it })
        Tool.Whois -> com.allnetworktools.ui.pages.wifi.WhoisTool(tools.whois)
        Tool.Censor -> com.allnetworktools.ui.pages.wifi.CensorTool(tools.censor, conn?.ssid?.takeIf { it.isNotBlank() } ?: "Wi-Fi", Sym.Wifi)
        Tool.WifiAudit -> com.allnetworktools.ui.pages.wifi.WifiAuditTool(tools.wifiAudit, conn, vm.wifiScan, vm::startWifiScan)
        Tool.DeviceAudit -> com.allnetworktools.ui.pages.wifi.DeviceAuditTool(tools.deviceAudit, conn) { ip -> open(Tool.DeviceAuditDetail, ip) }
        Tool.DeviceAuditDetail -> com.allnetworktools.ui.pages.wifi.DeviceAuditDetail(tools.deviceAudit, page.arg)
        Tool.VpnLeak -> com.allnetworktools.ui.pages.wifi.VpnLeakTool(tools.vpnLeak)
        Tool.Speed -> {
            val cell = if (conn == null) vm.cell.collectAsStateWithLifecycle().value.state else null
            val (label, icon) = when {
                conn != null -> listOfNotNull(conn.ssid, standardLabel(conn.standard)?.first, "${conn.band.label} GHz").joinToString(" · ") to Sym.Wifi
                cell != null -> listOfNotNull(cell.operator, cell.techLabel).joinToString(" · ") to Sym.CellBars3
                else -> S(R.string.active_network) to Sym.Public
            }
            SpeedTool(tools.speed, label, icon)
        }
        else -> Unit
    }
}

@Composable
private fun BtToolRoute(vm: MainViewModel, page: Page.ToolPage) {
    val bt by vm.bluetooth.collectAsStateWithLifecycle()
    val ble by vm.ble.collectAsStateWithLifecycle()
    when (page.tool) {
        Tool.Gatt -> GattTool(
            vm.tools.gatt, page.arg, ble.firstOrNull { it.address == page.arg },
            bonded = bt.bonded.any { it.address == page.arg },
        )
        Tool.Paired -> {
            val d = bt.bonded.firstOrNull { it.address == page.arg }
            PairedTool(
                d, ble.firstOrNull { it.address == page.arg }?.rssi,
                onForget = { page.arg != null && vm.forgetBluetooth(page.arg) },
                onExplore = { vm.navigate { it.copy(page = Page.ToolPage(Tool.Gatt, page.arg)) } },
            )
        }
        Tool.Tracker -> {
            DisposableEffect(Unit) {
                vm.setBleLowLatency(true)
                onDispose { vm.setBleLowLatency(false) }
            }
            TrackerTool(vm.tools.tracker, ble)
        }
        Tool.UnknownTrackers -> com.allnetworktools.ui.pages.bt.UnknownTrackersTool(
            vm.tools.unknownTrackers, ble,
            onOpen = { key -> vm.navigate { it.copy(page = Page.ToolPage(Tool.TrackerDetail, key)) } },
        )
        Tool.Beacons -> com.allnetworktools.ui.pages.bt.BeaconsTool(ble)
        Tool.Auracast -> com.allnetworktools.ui.pages.bt.AuracastTool(ble)
        Tool.Glasses -> {
            val guard by com.allnetworktools.data.GlassesGuard.running.collectAsStateWithLifecycle()
            val perms by vm.permissions.collectAsStateWithLifecycle()
            val actions = LocalActions.current
            val context = androidx.compose.ui.platform.LocalContext.current
            com.allnetworktools.ui.pages.bt.GlassesTool(com.allnetworktools.data.GlassesGuard.watch, ble, guardRunning = guard) { on ->
                if (!on) com.allnetworktools.data.GlassesGuard.stop(context) else {
                    if (PermGroup.Notifications !in perms) actions.request(PermGroup.Notifications)
                    com.allnetworktools.data.GlassesGuard.start(context)
                }
            }
        }
        Tool.NearbyShare -> {
            val onWifi by vm.onWifi.collectAsStateWithLifecycle()
            val perms by vm.permissions.collectAsStateWithLifecycle()
            val actions = LocalActions.current
            // Android 17: without the local network permission the system would open a device picker over the tool.
            val allowed = PermGroup.LocalNetwork in perms
            LaunchedEffect(onWifi) {
                if (onWifi && !allowed && !actions.isPermanentlyDenied(PermGroup.LocalNetwork)) actions.request(PermGroup.LocalNetwork)
            }
            DisposableEffect(Unit) {
                vm.setBleLowLatency(true)
                onDispose { vm.setBleLowLatency(false) }
            }
            val lan by androidx.compose.runtime.remember(onWifi, allowed) {
                if (onWifi && allowed) vm.tools.shareLan.receivers() else kotlinx.coroutines.flow.flowOf(emptyList())
            }.collectAsStateWithLifecycle(emptyList())
            com.allnetworktools.ui.pages.bt.NearbyShareTool(ble, lan, onWifi) { d ->
                vm.tools.tracker.follow(d)
                vm.navigate { it.copy(page = Page.ToolPage(Tool.Tracker)) }
            }
        }
        Tool.Earbuds -> com.allnetworktools.ui.pages.bt.EarbudsTool(ble)
        Tool.BleAudit -> com.allnetworktools.ui.pages.bt.BleAuditTool(vm.tools.bleAudit, ble, bt) { a -> vm.navigate { it.copy(page = Page.ToolPage(Tool.BleAuditDetail, a)) } }
        Tool.BleAuditDetail -> com.allnetworktools.ui.pages.bt.BleAuditDetail(vm.tools.bleAudit, page.arg)
        Tool.BleLeaks -> {
            com.allnetworktools.ui.pages.bt.BleLeaksTool(ble, bt, vm.tools.bleLeaks) { a -> vm.navigate { it.copy(page = Page.ToolPage(Tool.BleLeakDetail, a)) } }
        }
        Tool.BleLeakDetail -> com.allnetworktools.ui.pages.bt.BleLeakDetail(ble, bt, vm.tools.bleLeaks, page.arg)
        Tool.PairedAccess -> com.allnetworktools.ui.pages.bt.PairedAccessTool(bt) { a -> vm.navigate { it.copy(page = Page.ToolPage(Tool.Paired, a)) } }
        Tool.TrackerDetail -> com.allnetworktools.ui.pages.bt.TrackerDetailTool(
            vm.tools.unknownTrackers, page.arg, ble,
            onLocate = { d -> vm.tools.tracker.follow(d); vm.navigate { it.copy(page = Page.ToolPage(Tool.Tracker)) } },
        )
        else -> Unit
    }
}

@Composable
private fun BlockedPage(net: Network, blocker: Blocker) {
    val actions = LocalActions.current
    val group = when (blocker) {
        Blocker.LocationPermission -> PermGroup.Location
        Blocker.NearbyPermission -> PermGroup.Nearby
        Blocker.PhonePermission -> PermGroup.Phone
        else -> null
    }
    val denied = group != null && actions.isPermanentlyDenied(group)
    val d = pageBlock(net, blocker, denied)
    val secondary = d.secondary?.let { label ->
        PanelAction(label) {
            when (blocker) {
                Blocker.WifiOff -> actions.openWifiSettings()
                Blocker.BluetoothOff -> actions.openBluetoothSettings()
                else -> actions.openAppSettings()
            }
        }
    }
    PanelPage {
        StatePanel(
            icon = d.icon, title = d.title, message = d.message,
            primary = d.primary?.let { PanelAction(it, d.primaryIcon) { if (denied) actions.openAppSettings() else actions.resolve(blocker) } },
            secondary = secondary,
        )
    }
}

/** Marks [tool] as on screen while its page shows and the app is in sight (see [com.allnetworktools.data.sdr.ScreenShown]). */
@androidx.compose.runtime.Composable
private fun ShowingTool(tool: Tool) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(tool, owner) {
        val shown = com.allnetworktools.data.sdr.ScreenShown
        fun set(on: Boolean) { if (on) shown.tool = tool else if (shown.tool == tool) shown.tool = null }
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) { androidx.lifecycle.Lifecycle.Event.ON_START -> set(true); androidx.lifecycle.Lifecycle.Event.ON_STOP -> set(false); else -> {} }
        }
        owner.lifecycle.addObserver(obs)
        set(owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        onDispose { owner.lifecycle.removeObserver(obs); set(false) }
    }
}
