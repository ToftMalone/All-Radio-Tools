package com.allnetworktools

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.AntApp

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A language change (phone or per-app setting) only recreates the activity, while many labels were
        // built once in the old language: start a fresh process so every text follows the new one.
        val started = (application as? AntApplication)?.startLocale
        if (started != null && started != resources.configuration.locales[0]) {
            startActivity(Intent.makeRestartActivityTask(componentName))
            Runtime.getRuntime().exit(0)
            return
        }
        // The animated launch screen (themes.xml): the icon ends its animation, then the screen fades onto the app.
        runCatching { splashScreen.setOnExitAnimationListener { leaveSplashScreen(it, window.decorView) } }
            .onFailure { com.allnetworktools.util.DebugLog.w("Launch", "Launch screen exit not set", it) }
        enableEdgeToEdge()
        setContent { AntApp(vm) }
        if (savedInstanceState == null) open(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        open(intent)
    }

    /** While the Buttons page shows, a controller's presses go to its drawing instead of moving about the app. */
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        com.allnetworktools.data.Gamepads.key(event) || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean =
        com.allnetworktools.data.Gamepads.motion(event) || super.dispatchGenericMotionEvent(event)

    /** A notification can ask for a tool directly. */
    private fun open(intent: Intent?) {
        val tool = when (intent?.getStringExtra(EXTRA_OPEN)) {
            OPEN_FAKE_CELLS -> Tool.FakeCells
            OPEN_WARDRIVING -> Tool.Wardriving
            OPEN_REMOTE_ID -> Tool.RemoteId
            OPEN_GLASSES -> Tool.Glasses
            OPEN_DRIVE_TEST -> Tool.DriveTest
            else -> return
        }
        vm.navigate { it.copy(network = tool.network, page = Page.ToolPage(tool)) }
    }

    companion object {
        const val EXTRA_OPEN = "open"
        const val OPEN_FAKE_CELLS = "fakecells"
        const val OPEN_WARDRIVING = "wardriving"
        const val OPEN_REMOTE_ID = "remoteid"
        const val OPEN_GLASSES = "glasses"
        const val OPEN_DRIVE_TEST = "drivetest"
    }

    override fun onResume() {
        super.onResume()
        vm.refreshPermissions()
        (application as AntApplication).nfc.attach(this)
    }

    override fun onPause() {
        (application as AntApplication).nfc.detach(this)
        super.onPause()
    }
}

/**
 * How the launch screen leaves: the animated icon plays to its end (the app is often ready before, and the system would
 * cut it short), then the icon grows a little while the screen fades onto the app. Once its exit is listened to, the
 * system no longer removes the screen by itself: `remove()` is certain, errors included, and the wait is capped.
 * `iconAnimationStart` comes from `Instant.now()` on the system's side: the same clock as `System.currentTimeMillis()`.
 * [host] carries the wait (a view attached to the window). `SplashScreenTest` holds it.
 */
internal fun leaveSplashScreen(splash: android.window.SplashScreenView, host: android.view.View) {
    val start = splash.iconAnimationStart
    val duration = splash.iconAnimationDuration
    val remaining = if (start != null && duration != null) {
        (start.toEpochMilli() + duration.toMillis() - System.currentTimeMillis()).coerceIn(0L, SPLASH_MAX_WAIT_MS)
    } else 0L
    val icon = splash.iconView
    val exit = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
        this.duration = SPLASH_EXIT_MS
        interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        addUpdateListener { anim ->
            val f = anim.animatedValue as Float
            runCatching {
                // Through View.setAlpha, never animate(), which goes round it: that is where SplashScreenView hands its
                // opacity to the animated icon, a SurfaceView (a surface does not follow its parents' opacity by itself)...
                splash.alpha = 1f - f
                // ... but multiplying it at each call (the icon's opacity times the new one, in Android 14's code): the
                // icon would fade long before the background. It is given the right one back. An ordinary icon follows
                // the screen's opacity without help.
                if (icon is android.view.SurfaceView) icon.alpha = 1f - f
                icon?.scaleX = 1f + SPLASH_ICON_GROWTH * f
                icon?.scaleY = 1f + SPLASH_ICON_GROWTH * f
            }.onFailure {
                com.allnetworktools.util.DebugLog.w("Launch", "Launch screen exit cut short", it)
                anim.cancel()
            }
        }
        // Called after a cancel too.
        addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                splash.remove()
            }
        })
    }
    host.postDelayed({
        runCatching { exit.start() }.onFailure {
            com.allnetworktools.util.DebugLog.w("Launch", "Launch screen exit not played", it)
            splash.remove()
        }
    }, remaining)
}

/** The longest wait for the icon's animation to end (1 000 ms, and some margin). */
private const val SPLASH_MAX_WAIT_MS = 1_200L

/** How long the launch screen takes to fade. */
internal const val SPLASH_EXIT_MS = 280L

/** The icon grows 15 % while the screen fades. */
internal const val SPLASH_ICON_GROWTH = 0.15f
