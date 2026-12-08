package com.allnetworktools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AnimatedVectorDrawable
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.window.SplashScreenView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The animated launch screen: the icon starts from the bare plum and ends on the launcher icon exactly, and its exit
 * fades the icon with the screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi", application = FakeApp::class)
class SplashScreenTest {

    /**
     * At launch Android sets every animation's start value at once, delay included: anything that comes late must start
     * invisible. The first frame is the bare background, the middle one neither that nor the icon, the last one the
     * launcher icon as it is.
     */
    @Test
    fun iconStartsBareAndEndsOnTheLauncherIcon() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val plum = context.getColor(R.color.ic_launcher_bg)
        val foreground = context.getDrawable(R.drawable.ic_launcher_foreground)!!.apply { setBounds(0, 0, SIZE, SIZE) }
        val animated = (context.getDrawable(R.drawable.splash_icon) as AnimatedVectorDrawable).apply { setBounds(0, 0, SIZE, SIZE) }

        val bare = render { it.drawColor(plum) }
        val launcherIcon = render { it.drawColor(plum); foreground.draw(it) }

        stepFrames()
        animated.start()
        // The first (software) drawing starts the animation, its start values set.
        assertSameInsideMask("first frame", bare, render { animated.draw(it) })
        idle(500)
        val middle = render { animated.draw(it) }
        assertTrue("at 500 ms the biscuit is there", differingInsideMask(bare, middle) > 1_000)
        assertTrue("at 500 ms the waves are not all out", differingInsideMask(launcherIcon, middle) > 200)
        idle(700)
        // The biscuit and the waves are drawn through their animation groups (pivots, an identity transform at the
        // end): a few edge pixels of some 140 000 round differently, nothing that shows.
        val last = differingInsideMask(launcherIcon, render { animated.draw(it) })
        assertTrue("last frame: $last pixels differ", last < 20)
    }

    /**
     * The exit waits for the icon's animation to end, then the screen fades while the icon grows. An animated icon the
     * system hands over is a SurfaceView, to which `SplashScreenView.setAlpha` passes its opacity multiplied at each call:
     * the icon must fade with the screen, neither before nor after.
     */
    @Test
    fun exitWaitsForTheIconThenFadesItWithTheScreen() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        // A hidden constructor of the public SDK: by reflection, as the fields below.
        val splash = SplashScreenView::class.java.getConstructor(Context::class.java).newInstance(activity)
        val icon = SurfaceView(activity)
        splash.addView(icon, FrameLayout.LayoutParams(400, 400, Gravity.CENTER))
        val branding = View(activity).apply { visibility = View.GONE }
        splash.addView(branding, FrameLayout.LayoutParams(0, 0, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        // As an animated icon handed over by the system (SplashScreenView.Builder).
        setField(splash, "mIconView", icon)
        setField(splash, "mSurfaceView", icon)
        setField(splash, "mBrandingImageView", branding)
        setField(splash, "mIconAnimationStart", Instant.ofEpochMilli(System.currentTimeMillis() - 400))
        setField(splash, "mIconAnimationDuration", Duration.ofMillis(1_000))
        activity.setContentView(splash)

        stepFrames()
        leaveSplashScreen(splash, activity.window.decorView)

        // The icon's animation has 600 ms left to run: nothing moves before.
        idle(560)
        assertEquals(1f, splash.alpha)
        assertEquals(1f, icon.alpha)

        var frames = 0
        var sawMiddle = false
        while (splash.visibility != View.GONE && frames < 100) {
            idle(FRAME_MS)
            frames++
            assertEquals("icon opacity, frame $frames", splash.alpha, icon.alpha, 1e-4f)
            if (splash.alpha in 0.2f..0.8f) {
                sawMiddle = true
                assertTrue("the icon grows while fading", icon.scaleX > 1f)
            }
        }
        assertTrue("a gradual fade, not a removal at once", sawMiddle && frames >= 10)
        assertEquals("screen removed", View.GONE, splash.visibility)
        assertEquals(1f + SPLASH_ICON_GROWTH, icon.scaleX, 1e-3f)
    }



    /** Frames one by one, on the test clock ([idle]): otherwise Robolectric runs a whole animation in the first step. */
    private fun stepFrames() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MS))
    }

    /** Moves the clock frame by frame: one step of 500 ms would play one frame only, the first. */
    private fun idle(millis: Long) {
        var left = millis
        while (left > 0) {
            val step = minOf(FRAME_MS, left)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            left -= step
        }
    }

    private fun render(draw: (Canvas) -> Unit): Bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }

    /** Pixels that differ in the circle the system shows (160 dp of a 240 dp icon), its edge left out. */
    private fun differingInsideMask(a: Bitmap, b: Bitmap): Int {
        val center = SIZE / 2f
        val radius = SIZE / 3f - 3f
        var count = 0
        for (y in 0 until SIZE) for (x in 0 until SIZE) {
            if (hypot(x + 0.5f - center, y + 0.5f - center) > radius) continue
            val p = a.getPixel(x, y)
            val q = b.getPixel(x, y)
            if (abs(Color.alpha(p) - Color.alpha(q)) > TOLERANCE || abs(Color.red(p) - Color.red(q)) > TOLERANCE ||
                abs(Color.green(p) - Color.green(q)) > TOLERANCE || abs(Color.blue(p) - Color.blue(q)) > TOLERANCE
            ) count++
        }
        return count
    }

    private fun assertSameInsideMask(label: String, expected: Bitmap, actual: Bitmap) =
        assertEquals("$label: pixels that differ", 0, differingInsideMask(expected, actual))

    private fun setField(target: Any, name: String, value: Any?) {
        SplashScreenView::class.java.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private companion object {
        const val SIZE = 630
        const val FRAME_MS = 16L
        /** Difference allowed per channel, out of 255. */
        const val TOLERANCE = 4
    }
}
