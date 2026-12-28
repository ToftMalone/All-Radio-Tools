package com.allnetworktools.ui.home

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Column
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.allnetworktools.Page
import com.allnetworktools.model.Network
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.pop
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Motion
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.rf
import kotlinx.coroutines.launch
import com.allnetworktools.R
import com.allnetworktools.util.S

enum class DockTab { Dashboard, Tools }

fun activeTab(page: Page): DockTab? = when (page) {
    Page.Dashboard -> DockTab.Dashboard
    Page.Tools -> DockTab.Tools
    is Page.ToolPage -> DockTab.Tools
    else -> null
}

/**
 * Floating toolbar: a leading home button (back to the network grid, or deselect the card when already on
 * it), then the network's tabs: its dashboard and its tools (the main tool is the first card of the tools). Colors come
 * from LocalAccent.
 */
@Composable
fun FloatingDock(
    network: Network,
    page: Page,
    onTab: (DockTab) -> Unit,
    onHome: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val acc = AntTheme.accent
    val squash = remember { Animatable(0f) }
    LaunchedEffect(network) {
        squash.snapTo(1f)
        launch { squash.animateTo(0f, spring(0.5f, 500f)) }
    }
    Row(
        modifier
            .graphicsLayer {
                scaleX = 1f + 0.06f * squash.value
                scaleY = 1f - 0.1f * squash.value
            }
            .shadow(14.dp, RoundedCornerShape(32.dp), ambientColor = AntTheme.net.shadow, spotColor = AntTheme.net.shadow)
            .clip(RoundedCornerShape(32.dp))
            .background(acc.container)
            .height(64.dp)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onHome),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.pop(key = page == Page.Home)) {
                Symbol(if (page == Page.Home) Sym.Close else Sym.GridView, size = 24.dp, tint = acc.onContainer)
            }
        }
        val active = activeTab(page)
        DockTab.entries.forEach { tab ->
            val (icon, label) = when (tab) {
                DockTab.Dashboard -> Sym.SpaceDashboard to S(R.string.dashboard)
                DockTab.Tools -> Sym.Handyman to S(R.string.tools)
            }
            TabButton(icon, label, tab == active) { onTab(tab) }
        }
    }
}

/** The dock standing on the left edge of a wide window: the height is what is scarce there. Icons only, named for TalkBack. */
@Composable
fun StandingDock(page: Page, onTab: (DockTab) -> Unit, onHome: () -> Unit, modifier: Modifier = Modifier) {
    val acc = AntTheme.accent
    Column(
        modifier
            .shadow(14.dp, RoundedCornerShape(32.dp), ambientColor = AntTheme.net.shadow, spotColor = AntTheme.net.shadow)
            .clip(RoundedCornerShape(32.dp)).background(acc.container).width(64.dp).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val active = activeTab(page)
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onHome), contentAlignment = Alignment.Center) {
            Box(Modifier.pop(key = page == Page.Home)) {
                Symbol(if (page == Page.Home) Sym.Close else Sym.GridView, size = 24.dp, tint = acc.onContainer)
            }
        }
        DockTab.entries.forEach { tab ->
            val (icon, label) = when (tab) {
                DockTab.Dashboard -> Sym.SpaceDashboard to S(R.string.dashboard)
                DockTab.Tools -> Sym.Handyman to S(R.string.tools)
            }
            val on by animateFloatAsState(if (tab == active) 1f else 0f, tween(250, easing = Motion.Emphasized), label = "railTab")
            Box(
                Modifier.size(48.dp, 48.dp + 16.dp * on).clip(RoundedCornerShape(24.dp)).background(acc.accent.copy(alpha = acc.accent.alpha * on))
                    .clickable(role = androidx.compose.ui.semantics.Role.Tab) { onTab(tab) }
                    .semantics { contentDescription = label; selected = tab == active },
                contentAlignment = Alignment.Center,
            ) { Symbol(icon, size = 24.dp, filled = tab == active, tint = lerp(acc.onContainer, acc.onAccent, on)) }
        }
    }
}

/**
 * A tab of the dock: its icon alone, or opened into a pill with its label. Opening and closing, the pill's own colour
 * fades in and out (never through a transparent black, which greyed both tabs halfway), the icon fills, and the icon
 * and label slide with the pill's width, clipped by it rather than squeezed into an ellipsis.
 */
@Composable
private fun TabButton(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    val acc = AntTheme.accent
    val style = rf(14, 20, 600)
    // Open, the tab is as wide as its label needs (longer in some languages), never under 128 dp.
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val labelW = remember(label) { with(density) { measurer.measure(label, style).size.width.toDp() } }
    val open = maxOf(128.dp, TabIcon + TabGap + labelW + 32.dp)
    val width by animateDpAsState(if (active) open else TabClosed, Motion.standard(), label = "tabW")
    val shown by animateFloatAsState(if (active) 1f else 0f, tween(250, easing = Motion.Emphasized), label = "tabOn")
    // How far open the pill is: the content (icon, then the label at its full width) stays centred as it grows.
    val opened = ((width - TabClosed) / (open - TabClosed)).coerceIn(0f, 1f)
    val fg = lerp(acc.onContainer, acc.onAccent, shown)
    Box(
        Modifier
            .width(width)
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(acc.accent.copy(alpha = acc.accent.alpha * shown))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier
                .offset { IntOffset(((width - TabIcon - (TabGap + labelW) * opened) / 2).roundToPx(), 0) }
                .wrapContentWidth(Alignment.Start, unbounded = true),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Symbol(icon, Modifier.graphicsLayer { alpha = 1f - shown }, size = TabIcon, tint = fg)
                Symbol(icon, Modifier.graphicsLayer { alpha = shown }, size = TabIcon, filled = true, tint = fg, description = null)
            }
            if (shown > 0.01f) {
                Text(
                    label, Modifier.padding(start = TabGap).graphicsLayer { alpha = shown },
                    style = style, color = fg, maxLines = 1, softWrap = false,
                )
            }
        }
    }
}

private val TabClosed = 48.dp
private val TabIcon = 24.dp
private val TabGap = 6.dp
