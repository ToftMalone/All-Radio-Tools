package com.allnetworktools.ui.components

import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Whether a window of [width] x [height] dp has room for two panes side by side: a tablet or a phone on its side, a
 * large window, an unfolded phone (nearly square). Upright, a phone and a tablet keep a single column.
 */
internal fun isWide(width: Int, height: Int): Boolean = width >= 600 && width > height * 0.85f

/** The window is wide: what is acted on goes to the left, what is looked at to the right. */
val wideScreen: Boolean
    @Composable get() = LocalConfiguration.current.let { isWide(it.screenWidthDp, it.screenHeightDp) }

/** Wide but low, as a phone on its side: cards are drawn tighter. */
val shortScreen: Boolean
    @Composable get() = LocalConfiguration.current.let { isWide(it.screenWidthDp, it.screenHeightDp) && it.screenHeightDp < 480 }

/** Width of the pane on the left, in a page [page] wide. */
internal fun leftPane(page: Dp, even: Boolean): Dp = if (even) (page - PaneGap) / 2 else minOf(400.dp, (page - PaneGap) * 0.42f)

internal val PaneGap = 16.dp

/** Room the standing dock takes on the left of a page, in a wide window. */
val RailSpace = 84.dp

/** [left] and [right] beside each other, each over the full height and scrolling on its own if it scrolls. */
@Composable
fun SideBySide(modifier: Modifier = Modifier, even: Boolean = false, left: @Composable BoxScope.() -> Unit, right: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val w = leftPane(maxWidth, even)
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(w).fillMaxHeight(), content = left)
            Box(Modifier.width(PaneGap))
            Box(Modifier.weight(1f).fillMaxHeight(), content = right)
        }
    }
}

/**
 * A map in a page of a single column: a square as wide as the page, but never so high that no place is left to scroll
 * the page with a finger (a map keeps the finger to itself).
 */
@Composable
fun Modifier.mapSquare(): Modifier {
    val cap = LocalConfiguration.current.screenHeightDp * 0.65f
    return layout { m, c ->
        val h = minOf(c.maxWidth, (cap * density).roundToInt())
        val p = m.measure(c.copy(minWidth = c.maxWidth, minHeight = h, maxHeight = h))
        layout(p.width, p.height) { p.place(0, 0) }
    }
}

/**
 * A picture [ratio] times wider than high, as wide as its card. In a wide window it is centred and never higher than what
 * the window shows of the page (the title bar and the line under the picture taken off).
 */
@Composable
fun Modifier.pictureFit(ratio: Float): Modifier {
    if (!wideScreen) return fillMaxWidth().aspectRatio(ratio)
    val height = (LocalConfiguration.current.screenHeightDp - 190).coerceAtLeast(160)
    // The first lines of a picture are thousands of times wider than high: more than Compose can measure.
    return fillMaxWidth().wrapContentWidth().widthIn(max = (height * ratio).coerceAtMost(4000f).dp).fillMaxWidth().aspectRatio(ratio)
}
