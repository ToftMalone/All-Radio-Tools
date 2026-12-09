package com.allnetworktools.data.sdr

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.allnetworktools.MainActivity
import com.allnetworktools.R
import com.allnetworktools.util.S

/**
 * What the radio is doing, for the notification: the tool that holds it, and how to stop it. The tools hub sets
 * [stopAll]; the service only shows and relays.
 */
object SdrSession {
    @Volatile var stopAll: (() -> Unit)? = null
    @Volatile var toolName: String? = null
        private set

    /** A tool took the radio ([name]) or the last one let it go (null): the notification follows. */
    fun update(context: Context, name: String?) {
        if (name == toolName) return
        toolName = name
        val i = Intent(context, SdrSessionService::class.java)
        runCatching {
            if (name != null) context.startForegroundService(i) else context.stopService(i)
        }.onFailure { com.allnetworktools.util.DebugLog.e("SDR", "Notification service: ${it.message}") }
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
            SdrSession.stopAll?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        val name = SdrSession.toolName
        if (name == null) { stopSelf(); return START_NOT_STICKY }
        runCatching { startForeground(NOTIFICATION_ID, notification(name), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
            .onFailure { com.allnetworktools.util.DebugLog.e("SDR", "Foreground: ${it.message}"); stopSelf() }
        return START_NOT_STICKY
    }

    @SuppressLint("LaunchActivityFromNotification")
    private fun notification(name: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, S(R.string.sdr_session_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 20, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 21, Intent(this, SdrSessionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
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
        private const val NOTIFICATION_ID = 4710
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
