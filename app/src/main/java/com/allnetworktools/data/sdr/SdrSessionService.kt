package com.allnetworktools.data.sdr

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import com.allnetworktools.MainActivity
import com.allnetworktools.R
import com.allnetworktools.data.NotificationIds
import com.allnetworktools.data.RequestCodes
import com.allnetworktools.util.S

/**
 * What the radio is doing, for the notification: the tool that holds it, and how to stop it. The tools hub sets
 * [stopAll]; the service only shows and relays. When the USB link goes by itself with the app out of sight, a
 * notification that stays says so: without it, someone tracking a radiosonde would find out much later.
 */
object SdrSession {
    @Volatile var stopAll: (() -> Unit)? = null
    @Volatile var toolName: String? = null
        private set

    /** Samples came in this session: a radio that never started is an error in the tool, not a reception that stopped. */
    @Volatile private var received = false
    /** Why the reception stopped by itself, until [update] hears that its tool did; null when somebody stopped it. */
    @Volatile private var lost: String? = null

    /** The app is what the user is looking at: the tool's page tells enough. Tests put their own. */
    internal var inFront: (Context) -> Boolean = { appInFront(it) }

    /** The first samples of a reception. */
    internal fun receptionStarted() { received = true; lost = null }

    /** The radio stopped answering while receiving, [reason] as the tool shows it. */
    internal fun linkLost(reason: String) { if (received) lost = reason }

    /** Stop, from the notification: the tools when a screen made some, else whatever radio is still open. */
    fun stop() {
        stopAll?.let { it(); return }
        val left = SdrSettings.active ?: return
        Thread({ runCatching { left.close() } }, "sdr-close").start()
    }

    /** The tools were stopped with their screen: nothing was lost. */
    internal fun end(context: Context) {
        received = false
        lost = null
        update(context, null)
    }

    /** A tool took the radio ([name]) or the last one let it go (null): the notification follows. */
    fun update(context: Context, name: String?) {
        if (name == toolName) return
        val before = toolName
        toolName = name
        val i = Intent(context, SdrSessionService::class.java)
        runCatching {
            if (name != null) context.startForegroundService(i) else context.stopService(i)
        }.onFailure { com.allnetworktools.util.DebugLog.e("SDR", "Notification service: ${it.message}") }
        if (name == null) {
            // Some tools are stopped as soon as the radio leaves the USB bus, before its driver reports anything.
            val why = lost ?: if (received && SdrSettings.kind == null) S(R.string.usb_link_lost) else null
            received = false
            if (why != null && before != null && !inFront(context)) SdrLostNotice.show(context, before, why)
        } else SdrLostNotice.hide(context)
        lost = null
    }

    /** Screen on and one of the app's activities on top (the session's own service does not count). */
    private fun appInFront(context: Context): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND &&
            context.getSystemService(PowerManager::class.java)?.isInteractive != false
    }
}

/** "Reception stopped at 14:32", with the tool and the reason; dismissible, and gone when a tool receives again. */
internal object SdrLostNotice {
    private const val CHANNEL = "sdr_lost"

    fun show(context: Context, tool: String, reason: String) {
        // Without the notification permission Android drops it without a word.
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL, S(R.string.sdr_lost_channel), NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(
                context, RequestCodes.SDR_LOST_OPEN, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val now = System.currentTimeMillis()
            val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(now))
            nm.notify(
                NotificationIds.SDR_LOST,
                Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(S(R.string.sdr_lost_title, time))
                    .setContentText("$tool · $reason")
                    .setWhen(now)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build(),
            )
        }.onFailure { com.allnetworktools.util.DebugLog.e("SDR", "Notification: ${it.message}") }
    }

    fun hide(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NotificationIds.SDR_LOST) }
    }
}

/**
 * A notification for as long as an SDR tool receives: the radio and its processing keep drawing on the battery
 * with the app out of sight (a HackRF powered by the phone takes 2 to 3 W). It says which tool and stops it in one tap.
 */
class SdrSessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SdrSession.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val name = SdrSession.toolName
        if (name == null) { stopSelf(); return START_NOT_STICKY }
        runCatching { startForeground(NotificationIds.SDR_SESSION, notification(name), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
            .onFailure { com.allnetworktools.util.DebugLog.e("SDR", "Foreground: ${it.message}"); stopSelf() }
        return START_NOT_STICKY
    }

    /** The app was swiped away from the recent apps: nothing is left on screen to stop the radio with. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        SdrSession.stop()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    @SuppressLint("LaunchActivityFromNotification")
    private fun notification(name: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, S(R.string.sdr_session_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, RequestCodes.SDR_SESSION_OPEN, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, RequestCodes.SDR_SESSION_STOP, Intent(this, SdrSessionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(S(R.string.sdr_session_title, name))
            .setContentText(S(R.string.sdr_session_text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, S(R.string.stop), stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "sdr_session"
        const val ACTION_STOP = "com.allnetworktools.SDR_STOP"
    }
}

/**
 * The tool page on screen, with the app in sight: drawing work (spectra, waterfalls, pictures) is done for it only.
 * Decoding goes on whatever is shown.
 */
object ScreenShown {
    @Volatile var tool: com.allnetworktools.model.Tool? = null
    /** Tests render without a lifecycle: everything counts as shown. */
    @Volatile var always = false
    fun shows(t: com.allnetworktools.model.Tool) = always || tool == t
}
