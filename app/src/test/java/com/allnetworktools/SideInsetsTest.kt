package com.allnetworktools

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.DpRect
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.allnetworktools.ui.components.sideInsets
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** In landscape a page keeps clear of the navigation bar on one side and the camera cutout on the other, once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w900dp-h400dp-land-mdpi", application = FakeApp::class)
class SideInsetsTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var view: View

    private fun show(bars: Insets, cutout: Insets) {
        compose.setContent {
            view = LocalView.current
            Box(Modifier.fillMaxSize().testTag("screen")) {
                Box(Modifier.fillMaxSize().sideInsets()) {
                    Box(Modifier.fillMaxSize().testTag("page"))
                    // A map's buttons, which pad themselves with safeDrawing.
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) { Box(Modifier.fillMaxSize().testTag("map")) }
                }
            }
        }
        compose.waitForIdle()
        compose.runOnUiThread {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), bars)
                .setInsets(WindowInsetsCompat.Type.displayCutout(), cutout)
                .build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        compose.waitForIdle()
    }

    private fun bounds(tag: String): DpRect = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    @Test fun landscapeKeepsClearOfBothSidesOnce() {
        show(bars = Insets.of(0, 0, 48, 0), cutout = Insets.of(30, 0, 0, 0))
        val screen = bounds("screen")
        for (tag in listOf("page", "map")) {
            val b = bounds(tag)
            assertEquals(tag, 30f, (b.left - screen.left).value, 0.5f)
            assertEquals(tag, 48f, (screen.right - b.right).value, 0.5f)
        }
    }

    @Test fun portraitChangesNothing() {
        show(bars = Insets.of(0, 0, 0, 48), cutout = Insets.of(0, 30, 0, 0))
        assertEquals(bounds("screen"), bounds("page"))
    }
}
