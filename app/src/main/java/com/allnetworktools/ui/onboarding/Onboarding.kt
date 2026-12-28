package com.allnetworktools.ui.onboarding

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.data.PermGroup
import com.allnetworktools.model.Network
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.ShapeBadge
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.cookieShape
import com.allnetworktools.ui.components.groupShape
import com.allnetworktools.ui.components.pop
import com.allnetworktools.ui.components.rise
import com.allnetworktools.ui.components.shortScreen
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Motion
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import kotlinx.coroutines.launch
import com.allnetworktools.R
import com.allnetworktools.util.S

private data class ObPerm(val group: PermGroup, val icon: String, val title: String, val subtitle: String, val network: Network, val doneIcon: String)

private val ObPerms = listOf(
    ObPerm(PermGroup.Location, Sym.LocationOn, S(R.string.precise_location), S(R.string.wi_fi_ssid_scans_and_gnss), Network.Wifi, Sym.Wifi),
    ObPerm(PermGroup.Nearby, Sym.BluetoothSearching, S(R.string.nearby_devices), S(R.string.bluetooth_scan_and_connection), Network.Bluetooth, Sym.Bluetooth),
    ObPerm(PermGroup.Phone, Sym.SimCard, S(R.string.phone), S(R.string.carrier_cells_dual_sim), Network.Cellular, Sym.CellBars3),
)

@Composable
fun Onboarding(vm: MainViewModel, onDone: () -> Unit) {
    val pager = rememberPagerState { 3 }
    val scope = rememberCoroutineScope()
    val step = pager.currentPage
    val wide = wideScreen
    val short = shortScreen
    val navGap = gapOverNav()
    val skip: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().height(40.dp), horizontalArrangement = Arrangement.End) {
            if (step < 2) {
                Box(Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClick = onDone).padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(S(R.string.skip), style = rf(15, 20, 600), color = cs.primary)
                }
            }
        }
    }
    val pages: @Composable (Modifier) -> Unit = { modifier ->
        HorizontalPager(pager, modifier, beyondViewportPageCount = 0) { page ->
            when (page) {
                0 -> Welcome(wide)
                1 -> Permissions(vm, wide)
                else -> Done(vm, wide)
            }
        }
    }
    val nav: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(top = navGap), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                repeat(3) { i ->
                    val w by animateDpAsState(if (i == step) 28.dp else 8.dp, spring(0.7f, 450f), label = "dot")
                    val c by animateColorAsState(if (i == step) cs.primary else cs.outlineVariant, tween(250, easing = Motion.Emphasized), label = "dotColor")
                    Box(Modifier.width(w).height(8.dp).clip(RoundedCornerShape(4.dp)).background(c))
                }
            }
            Row(
                Modifier.height(56.dp).clip(RoundedCornerShape(28.dp)).background(cs.primary)
                    .clickable { if (step < 2) scope.launch { pager.animateScrollToPage(step + 1) } else onDone() }
                    .padding(horizontal = 28.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(listOf(S(R.string.start), S(R.string.continue_text), S(R.string.open_the_app))[step], style = rf(16, 20, 600), color = cs.onPrimary)
                Symbol(Sym.ArrowForward, size = 22.dp, tint = cs.onPrimary)
            }
        }
    }
    val screen = Modifier.fillMaxSize().background(cs.surface).windowInsetsPadding(WindowInsets.safeDrawing)
        .padding(start = 24.dp, end = 24.dp, top = if (short) 8.dp else 16.dp, bottom = if (short) 12.dp else 24.dp)
    if (wide) Box(screen) {
        // The pages take the whole window, so that a swipe works over the drawing too; the buttons stand over their right half.
        pages(Modifier.fillMaxSize())
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f))
            Box(Modifier.width(WideGap))
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
                skip()
                nav()
            }
        }
    } else Column(screen) {
        skip()
        pages(Modifier.weight(1f).fillMaxWidth())
        nav()
    }
}

/** Between the two halves of a page in a wide window. */
private val WideGap = 32.dp

/** Over the row of the dots and the button. */
@Composable
private fun gapOverNav(): Dp = if (shortScreen) 12.dp else 28.dp

/** A page in a wide window: its [drawing] on the left; its [text] on the right, between the skip and next buttons, scrolling if it is longer. */
@Composable
private fun WidePage(drawing: @Composable () -> Unit, text: @Composable ColumnScope.() -> Unit) {
    Row(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { drawing() }
        Box(Modifier.width(WideGap))
        Box(Modifier.weight(1f).fillMaxHeight().padding(top = 40.dp, bottom = 56.dp + gapOverNav()), contentAlignment = Alignment.CenterStart) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), content = text)
        }
    }
}

/**
 * The six radios, three to a row, over the title. On a small screen or with a large font the page scrolls instead of
 * squeezing its text; with room to spare the text sits at the bottom.
 */
@Composable
private fun Welcome(wide: Boolean) {
    val gap = 12.dp
    if (wide) {
        WidePage(
            drawing = {
                BoxWithConstraints { RadioBadges(minOf((maxWidth - gap * 2) / 3, (maxHeight - gap) / 2, 136.dp), gap) }
            },
        ) { WelcomeText() }
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val badge = min((maxWidth - gap * 2) / 3, 112.dp)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            RadioBadges(badge, gap, Modifier.padding(top = 24.dp, bottom = 24.dp).align(Alignment.CenterHorizontally))
            Column { WelcomeText() }
        }
    }
}

@Composable
private fun RadioBadges(badge: Dp, gap: Dp, modifier: Modifier = Modifier) {
    val net = AntTheme.net
    val shapes = listOf(
        MaterialShapes.Cookie9Sided, MaterialShapes.Clover4Leaf, MaterialShapes.Cookie12Sided,
        MaterialShapes.Cookie7Sided, MaterialShapes.Cookie6Sided, MaterialShapes.Cookie4Sided,
    )
    val nets = Network.entries.filter { it.inGrid }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        nets.chunked(3).forEachIndexed { row, trio ->
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                trio.forEachIndexed { col, n ->
                    val i = row * 3 + col
                    val roles = net[n]
                    ShapeBadge(
                        n.icon, shapes[i % shapes.size].toShape(), badge, roles.accent, roles.onAccent, badge * 0.38f,
                        Modifier.pop(i * 90), spinMs = 24_000 + i * 6_000, reverse = i % 2 == 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeText() {
    Text(S(R.string.all_your_networks_measured_live), style = if (shortScreen) gs(28, 34, 500, -0.5f) else gs(36, 44, 500, -0.5f))
    Text(
        S(R.string.wi_fi_bluetooth_mobile_network_and),
        Modifier.padding(top = 12.dp), style = rf(16, 24), color = cs.onSurfaceVariant,
    )
}

/** The accesses to give; in a wide window, beside the radios they open. */
@Composable
private fun Permissions(vm: MainViewModel, wide: Boolean) {
    if (wide) WidePage(
        drawing = {
            BoxWithConstraints {
                val badge = min((maxWidth - 24.dp) / 3, 112.dp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ObPerms.forEachIndexed { i, p ->
                        val roles = AntTheme.net[p.network]
                        ShapeBadge(p.doneIcon, cookieShape(), badge, roles.accent, roles.onAccent, badge * 0.38f, Modifier.pop(i * 90), spinMs = 24_000 + i * 6_000, reverse = i % 2 == 1)
                    }
                }
            }
        },
    ) { PermissionList(vm) }
    else Column(Modifier.fillMaxSize()) { PermissionList(vm) }
}

@Composable
private fun PermissionList(vm: MainViewModel) {
    val perms by vm.permissions.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val haptics = AntTheme.haptics
    Text(S(R.string.permissions), Modifier.padding(top = 8.dp), style = gs(32, 40, 500))
    Text(
        S(R.string.each_network_needs_a_specific_access),
        Modifier.padding(top = 8.dp), style = rf(15, 22), color = cs.onSurfaceVariant,
    )
    Column(Modifier.padding(top = 22.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ObPerms.forEachIndexed { i, p ->
            val roles = AntTheme.net[p.network]
            val granted = p.group in perms
            Row(
                Modifier.rise(i, 60).fillMaxWidth().clip(groupShape(i, ObPerms.size)).background(cs.surfaceContainerLow)
                    .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(roles.container), contentAlignment = Alignment.Center) {
                    Symbol(p.icon, size = 24.dp, filled = true, tint = roles.onContainer)
                }
                Column(Modifier.weight(1f)) {
                    Text(p.title, style = rf(15, 20, 600))
                    Text(p.subtitle, style = rf(12, 17), color = cs.onSurfaceVariant)
                }
                val bg by animateColorAsState(if (granted) Color.Transparent else roles.accent, tween(250, easing = Motion.Emphasized), label = "permBg")
                Row(
                    Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(bg)
                        .then(if (granted) Modifier.border(1.dp, cs.outlineVariant, RoundedCornerShape(18.dp)) else Modifier)
                        .clickable(enabled = !granted) { haptics.confirm(); actions.request(p.group) }
                        .padding(start = if (granted) 8.dp else 14.dp, end = if (granted) 12.dp else 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (granted) Box(Modifier.pop(key = true)) { Symbol(Sym.Check, size = 18.dp, tint = AntTheme.net.good) }
                    Text(if (granted) S(R.string.granted) else S(R.string.allow), style = rf(13, 18, 700), color = if (granted) AntTheme.net.good else roles.onAccent)
                }
            }
        }
    }
}

/** The last page's sentence: ready once all [total] permissions are granted, else how many are. */
internal fun permissionsSummary(granted: Int, total: Int): String =
    if (granted >= total) S(R.string.onboarding_ready) else S(R.string.onboarding_some_left, granted, total)

@Composable
private fun Done(vm: MainViewModel, wide: Boolean) {
    val badge: @Composable () -> Unit = { ShapeBadge(Sym.Check, cookieShape(), 160.dp, cs.primary, cs.onPrimary, 72.dp, Modifier.pop(), spinMs = 30_000) }
    if (wide) WidePage(drawing = badge) { DoneText(vm, TextAlign.Start) }
    else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        badge()
        Box(Modifier.height(28.dp))
        DoneText(vm, TextAlign.Center)
    }
}

@Composable
private fun DoneText(vm: MainViewModel, align: TextAlign) {
    val perms by vm.permissions.collectAsStateWithLifecycle()
    val granted = ObPerms.count { it.group in perms }
    Text(S(R.string.all_set), style = gs(32, 40, 500))
    Text(
        permissionsSummary(granted, ObPerms.size),
        Modifier.padding(top = 8.dp).widthIn(max = 320.dp), style = rf(15, 22), color = cs.onSurfaceVariant, textAlign = align,
    )
    Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ObPerms.forEach { p ->
            val ok = p.group in perms
            val roles = AntTheme.net[p.network]
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(if (ok) roles.container else cs.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) { Symbol(if (ok) p.doneIcon else Sym.Block, size = 22.dp, filled = true, tint = if (ok) roles.onContainer else cs.onSurfaceVariant) }
        }
    }
}
