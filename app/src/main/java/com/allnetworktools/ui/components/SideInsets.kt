package com.allnetworktools.ui.components

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Keeps content clear of a navigation bar or a camera cutout on the side of the screen, in landscape; nothing in
 * portrait. After the background, which still reaches the edges. What it pads is consumed, so a map inside that pads
 * its own buttons with safeDrawing does not move them twice.
 */
@Composable
fun Modifier.sideInsets(): Modifier = windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
