package com.allnetworktools.data

import com.allnetworktools.util.P
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.allnetworktools.AntApplication
import com.allnetworktools.MainActivity
import com.allnetworktools.R
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class CellWatchState(
    val running: Boolean = false,
    val serving: CellMeasure? = null,
    val neighbours: Int = 0,
    val anomalies: List<CellAnomaly> = emptyList(),
    val sinceMs: Long = 0,
    val cellsSeen: Int = 0,
)

/** Bridge between the background fake-base-station watch and its screen. */
object CellWatchHub {
    private val _state = MutableStateFlow(CellWatchState())
    val state: StateFlow<CellWatchState> = _state.asStateFlow()

    internal val watch = CellWatch()
    private val seen = HashSet<String>()

    @Volatile
    var watching = false

    internal fun update(s: CellState?, found: List<CellAnomaly>) {
        s?.serving?.let { seen += CellWatch.label(it) }
        val cur = _state.value
        _state.value = cur.copy(
            running = true,
            serving = s?.serving ?: cur.serving,
            neighbours = s?.neighbors?.size ?: cur.neighbours,
            anomalies = (found.reversed() + cur.anomalies).take(200),
            cellsSeen = seen.size,
        )
    }

    internal fun add(a: CellAnomaly) { _state.value = _state.value.copy(anomalies = (listOf(a) + _state.value.anomalies).take(200)) }
    internal fun setRunning(on: Boolean) {
        _state.value = _state.value.copy(running = on, sinceMs = if (on) System.currentTimeMillis() else _state.value.sinceMs)
    }

    fun clear() {
        watch.reset(); seen.clear()
        _state.value = _state.value.copy(anomalies = emptyList(), cellsSeen = 0, sinceMs = System.currentTimeMillis())
    }

    fun start(context: Context) {
        ContextCompat.startForegroundService(context, Intent(context, CellWatchService::class.java))
    }

    fun stop(context: Context) {
        context.startService(Intent(context, CellWatchService::class.java).setAction(CellWatchService.ACTION_STOP))
    }
}

/** Foreground service watching the serving cell for the signs of a fake base station, with the app closed too. */
@SuppressLint("MissingPermission")
class CellWatchService : Service() {
    private var scope: CoroutineScope? = null
    private val anfrCache = HashMap<String, List<TowerSite>>()

    @Volatile
    private var satellites: Pair<Long, Double>? = null
    private var sims: Set<Int>? = null
    private var simsReadAt = 0L

    @Volatile
    private var closing = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Cell identities need precise location and the phone state permission.
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) || !has(Manifest.permission.READ_PHONE_STATE)) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NotificationIds.CELL_WATCH, ongoing(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        if (scope == null) {
            val app = application as AntApplication
            val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            scope = sc
            CellWatchHub.setRunning(true)
            // The satellites' strength, to tell a jammer that hits GNSS as well.
            sc.launch {
                app.gnss.status(15_000).collect { g ->
                    val strongest = g.satellites.map { it.cn0.toDouble() }.filter { it > 0 }.sortedDescending().take(4)
                    satellites = System.currentTimeMillis() to (if (strongest.isEmpty()) 0.0 else strongest.average())
                }
            }
            sc.launch {
                combine(app.cell.cells(3_000), app.gnss.positions(REFRESH_MS)) { c, p -> c to p }.collect { (cell, all) ->
                    // A frozen position (metro, tunnel) must not pass for a phone standing still.
                    val p = all.fresh(REFRESH_MS)
                    val loc = p.fused ?: p.gnss ?: p.network
                    val pos = loc?.let { it.latitude to it.longitude }
                    val now = System.currentTimeMillis()
                    if (now - simsReadAt >= 5_000) { sims = app.cell.simIds(); simsReadAt = now }
                    val found = CellWatchHub.watch.observe(cell, pos, now, satellites, sims)
                    CellWatchHub.update(cell, found)
                    found.forEach(::alert)
                    CellWatchHub.watch.newCell?.let { n -> sc.launch { checkAnfr(app, n) } }
                    notifyOngoing()
                }
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Sites of the operator within 3 km, cached per ~1 km square; offline or on error, nothing is concluded.
     * Only the centre of that square goes to the ANFR, never the fix itself.
     */
    private suspend fun checkAnfr(app: AntApplication, n: CellWatch.NewCell) {
        val q = TowerQuery.approximate(n.operator, n.lat, n.lon, 3_000)
        val key = "${n.operator}-${q.lat}-${q.lon}"
        val sites = anfrCache[key] ?: runCatching { app.towers.fetch(q).sites }.getOrNull()?.also { anfrCache[key] = it } ?: return
        if (sites.isEmpty()) return
        if (sites.none { s -> s.emitters.any { n.generation in it.generation } }) {
            CellWatchHub.watch.anfrMissing(n, System.currentTimeMillis())?.let { CellWatchHub.add(it); alert(it) }
        }
    }

    override fun onDestroy() {
        closing = true
        scope?.cancel(); scope = null
        CellWatchHub.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(NotificationIds.CELL_WATCH)
        super.onDestroy()
    }

    private var lastCount = -1

    private fun notifyOngoing() {
        val n = CellWatchHub.state.value.anomalies.size
        if (closing || n == lastCount) return
        lastCount = n
        getSystemService(NotificationManager::class.java)?.notify(NotificationIds.CELL_WATCH, ongoing(n))
    }

    private fun openIntent() = PendingIntent.getActivity(
        this, RequestCodes.CELL_WATCH_OPEN, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_FAKE_CELLS),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @SuppressLint("LaunchActivityFromNotification")
    private fun ongoing(anomalies: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, S(R.string.fake_cell_detector), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, RequestCodes.CELL_WATCH_STOP, Intent(this, CellWatchService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(S(R.string.fake_cell_watch_running))
            .setContentText(P(R.plurals.p_fake_cell_signs, anomalies, anomalies))
            .setOngoing(true)
            .setContentIntent(openIntent())
            .addAction(Notification.Action.Builder(null, S(R.string.stop), stop).build())
            .build()
    }

    /** Only the strongest signs raise an alert; the weak ones stay in the list. */
    private fun alert(a: CellAnomaly) {
        if (closing || a.kind.severity < 2 || CellWatchHub.watching) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, S(R.string.fake_cell_alerts), NotificationManager.IMPORTANCE_HIGH))
        val body = anomalyBody(a.kind)
        // A SIM swap or a jammer is named in the title; what to do shows when the alert is expanded.
        val (title, text) = when {
            a.kind == CellAnomalyKind.SimRejected || a.kind == CellAnomalyKind.LineCut -> S(R.string.cw_sim_swap_alert) to anomalyTitle(a.kind)
            a.kind.aboutSim || a.kind == CellAnomalyKind.Jamming -> anomalyTitle(a.kind) to body
            else -> S(R.string.suspicious_cell) to anomalyTitle(a.kind) + " · " + a.cell
        }
        val n = Notification.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(if (text == body) body else "$text\n$body"))
            .setAutoCancel(true)
            .setContentIntent(openIntent())
            .build()
        nm.notify(NotificationIds.CELL_ALERTS + a.kind.ordinal, n)
    }

    companion object {
        private const val CHANNEL = "cell_watch"
        private const val ALERT_CHANNEL = "cell_watch_alerts"
        /** How often a position is asked for. */
        private const val REFRESH_MS = 15_000L
        const val ACTION_STOP = "com.allnetworktools.CELL_WATCH_STOP"
    }
}

fun anomalyTitle(k: CellAnomalyKind): String = when (k) {
    CellAnomalyKind.TestNetwork -> S(R.string.anomaly_test_network)
    CellAnomalyKind.TacMismatch -> S(R.string.anomaly_tac_mismatch)
    CellAnomalyKind.Downgrade2G -> S(R.string.anomaly_downgrade_2g)
    CellAnomalyKind.TacChangedStill -> S(R.string.anomaly_tac_changed_still)
    CellAnomalyKind.NotInAnfr -> S(R.string.anomaly_not_in_anfr)
    CellAnomalyKind.NoNeighbours -> S(R.string.anomaly_no_neighbours)
    CellAnomalyKind.StrongNewCell -> S(R.string.anomaly_strong_new_cell)
    CellAnomalyKind.UnknownOperator -> S(R.string.anomaly_unknown_operator)
    CellAnomalyKind.SimRejected -> S(R.string.anomaly_sim_rejected)
    CellAnomalyKind.LineCut -> S(R.string.anomaly_line_cut)
    CellAnomalyKind.SimRemoved -> S(R.string.anomaly_sim_removed)
    CellAnomalyKind.SimAdded -> S(R.string.anomaly_sim_added)
    CellAnomalyKind.Jamming -> S(R.string.anomaly_jamming)
    CellAnomalyKind.Femtocell -> S(R.string.anomaly_femtocell)
}

fun anomalyBody(k: CellAnomalyKind): String = when (k) {
    CellAnomalyKind.TestNetwork -> S(R.string.anomaly_test_network_body)
    CellAnomalyKind.TacMismatch -> S(R.string.anomaly_tac_mismatch_body)
    CellAnomalyKind.Downgrade2G -> S(R.string.anomaly_downgrade_2g_body)
    CellAnomalyKind.TacChangedStill -> S(R.string.anomaly_tac_changed_still_body)
    CellAnomalyKind.NotInAnfr -> S(R.string.anomaly_not_in_anfr_body)
    CellAnomalyKind.NoNeighbours -> S(R.string.anomaly_no_neighbours_body)
    CellAnomalyKind.StrongNewCell -> S(R.string.anomaly_strong_new_cell_body)
    CellAnomalyKind.UnknownOperator -> S(R.string.anomaly_unknown_operator_body)
    CellAnomalyKind.SimRejected -> S(R.string.anomaly_sim_rejected_body)
    CellAnomalyKind.LineCut -> S(R.string.anomaly_line_cut_body)
    CellAnomalyKind.SimRemoved -> S(R.string.anomaly_sim_removed_body)
    CellAnomalyKind.SimAdded -> S(R.string.anomaly_sim_added_body)
    CellAnomalyKind.Jamming -> S(R.string.anomaly_jamming_body)
    CellAnomalyKind.Femtocell -> S(R.string.anomaly_femtocell_body)
}
