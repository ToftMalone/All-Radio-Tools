package com.allnetworktools.ui.pages.sdr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.GnssRepository
import com.allnetworktools.data.sdr.Locate
import com.allnetworktools.data.sdr.LocateBearing
import com.allnetworktools.data.sdr.LocateEstimate
import com.allnetworktools.data.sdr.LocateLevel
import com.allnetworktools.data.sdr.LocateMeter
import com.allnetworktools.data.sdr.LocateSample
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.IconCircleButton
import com.allnetworktools.ui.components.LevelBar
import com.allnetworktools.ui.components.PillButton
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.PageStage
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.pages.gnss.TouchMapView
import com.allnetworktools.ui.pages.gnss.configureOsm
import com.allnetworktools.ui.pages.gnss.darkTilesFilter
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.HostInputField
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolError
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import com.allnetworktools.util.isoUtc
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Emitter localisation: the radio stays on one channel at a fixed gain while you walk; each GPS fix is paired with
 * the strongest level of the second before, the readings are drawn on the map and the transmitter's position is
 * worked out from how the level falls with distance. With a directional antenna, bearings taken by turning on the
 * spot are crossed instead.
 */
class LocateController(private val context: Context, private val gnss: GnssRepository, repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(0, 8, 16, 24, 32, 40), 16, listOf(10, 20, 30, 40), 20, amp = false, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-locate") {
    init {
        // A fixed gain: an automatic one would change the levels being compared.
        gain.auto = false
    }

    var frequencyText by mutableStateOf("433.92")
    var bandwidthHz by mutableIntStateOf(25_000)
    /** Strongest level of the last tenth of a second, dB of full scale, and the noise floor over the same width. */
    var level by mutableStateOf<LocateLevel?>(null)
        private set
    /** Recent levels over the noise, for the trace. */
    var trace by mutableStateOf<List<Float>>(emptyList())
        private set
    var best by mutableStateOf<Float?>(null)
        private set
    var samples by mutableStateOf<List<LocateSample>>(emptyList())
        private set
    var bearings by mutableStateOf<List<LocateBearing>>(emptyList())
        private set
    var estimate by mutableStateOf<LocateEstimate?>(null)
        private set
    var fix by mutableStateOf<Location?>(null)
        private set
    /** Share of the circle covered by the bearing being taken, null when none is. */
    var turning by mutableStateOf<Float?>(null)
        private set
    var bearingFailed by mutableStateOf(false)
        private set
    var tunedHz by mutableLongStateOf(0L)
        private set

    private var windowMax: Float? = null
    private var windowNoise: Float? = null
    private var gpsJob: Job? = null
    private var fitJob: Job? = null
    private val turn = ArrayList<Pair<Double, Float>>()
    private var sensors: SensorManager? = null

    fun frequencyHz(): Long? = frequencyText.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 1.0..6000.0 }?.let { (it * 1e6).toLong() }

    fun setFrequency(hz: Long) {
        if (running) stop()
        frequencyText = FreeFrequency.mhz(hz)
    }

    override val sampleRate = SAMPLE_RATE
    override fun tuneHz(): Long = (frequencyHz() ?: 433_920_000L) - OFFSET_HZ

    fun begin(device: com.allnetworktools.data.sdr.SdrDevice) {
        if (frequencyHz() == null) return
        tunedHz = frequencyHz()!!
        start(device)
        gpsJob?.cancel()
        gpsJob = scope.launch {
            gnss.positions(1000).collect { set -> (set.gnss ?: set.fused)?.let { onFix(it) } }
        }
    }

    fun end() {
        stop()
        gpsJob?.cancel(); gpsJob = null
        stopTurn()
    }

    fun clear() {
        samples = emptyList(); bearings = emptyList(); estimate = null; best = null; trace = emptyList()
    }

    private fun onFix(loc: Location) {
        fix = loc
        // The radio was taken by another tool or stopped on an error: the GPS is let go.
        if (!running && !starting) { gpsJob?.cancel(); gpsJob = null; return }
        val lvl = windowMax ?: return
        val noise = windowNoise ?: return
        windowMax = null
        if (!running || loc.accuracy > MAX_ACCURACY_M) return
        samples = (samples + LocateSample(System.currentTimeMillis(), loc.latitude, loc.longitude, loc.accuracy, lvl, noise)).takeLast(MAX_SAMPLES)
        refit()
    }

    private fun refit() {
        if (fitJob?.isActive == true) return
        val s = samples
        val b = bearings
        fitJob = scope.launch {
            val e = withContext(Dispatchers.Default) {
                Locate.triangulate(b) ?: Locate.fit(s) ?: Locate.centroid(s)
            }
            estimate = e
        }
    }

    override fun newSink(): SdrSink {
        val meter = LocateMeter(SAMPLE_RATE, OFFSET_HZ.toInt(), bandwidthHz) { l -> post { onLevel(l) } }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = meter.feed(buf, len)
        }
    }

    private fun onLevel(l: LocateLevel) {
        level = l
        // By its peak or its mean, whichever stands further over the noise (see LocateLevel.levelDb).
        val lvl = l.levelDb
        windowMax = maxOf(windowMax ?: lvl, lvl)
        // The noise on the same scale as that level, so a sample's level minus noise is its overDb.
        windowNoise = l.floorDb
        val over = l.overDb
        trace = (trace + over).takeLast(TRACE)
        if (over >= 3f) best = maxOf(best ?: lvl, lvl)
        if (turning != null) addTurn(lvl)
    }

    // ---- Bearings ----

    private var heading: Double? = null
    private val rot = FloatArray(9)
    private val ori = FloatArray(3)
    private val headingListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(rot, e.values)
            SensorManager.getOrientation(rot, ori)
            val magnetic = Math.toDegrees(ori[0].toDouble())
            val decl = fix?.let { GeomagneticField(it.latitude.toFloat(), it.longitude.toFloat(), it.altitude.toFloat(), System.currentTimeMillis()).declination.toDouble() } ?: 0.0
            heading = ((magnetic + decl) % 360 + 360) % 360
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    /** Starts a bearing: turn slowly on the spot, antenna and phone pointing the same way. */
    fun takeBearing() {
        if (!running || turning != null) return
        val sm = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        sensors = sm
        sm.registerListener(headingListener, sensor, SensorManager.SENSOR_DELAY_UI)
        turn.clear()
        bearingFailed = false
        turning = 0f
        turnStarted = System.currentTimeMillis()
    }

    private var turnStarted = 0L

    private fun addTurn(levelDb: Float) {
        val h = heading ?: return
        turn += h to levelDb
        val covered = turn.map { (it.first / 10).toInt() }.toSet().size / 36f
        turning = covered
        val done = covered >= 0.95f
        if (done || System.currentTimeMillis() - turnStarted > TURN_MAX_MS) {
            val b = Locate.bearing(turn)
            val here = fix
            stopTurn()
            if (b != null && here != null) {
                bearings = bearings + LocateBearing(here.latitude, here.longitude, b.first, b.second, System.currentTimeMillis())
                refit()
            } else bearingFailed = true
        }
    }

    fun stopTurn() {
        sensors?.unregisterListener(headingListener)
        sensors = null
        heading = null
        turning = null
    }

    fun csv(): String = buildString {
        val utc = isoUtc()
        // niveau_db and bruit_db are on one scale (LocateLevel.levelDb, floorDb): the noise floor of the channel's
        // mean and the excess over it, not the channel's peak in dBFS.
        append("heure_utc,latitude,longitude,precision_m,niveau_db,bruit_db\r\n")
        samples.forEach { s -> append("${utc.format(Date(s.timeMs))},${"%.6f".format(Locale.ROOT, s.lat)},${"%.6f".format(Locale.ROOT, s.lon)},${"%.0f".format(Locale.ROOT, s.accuracyM)},${"%.1f".format(Locale.ROOT, s.levelDb)},${"%.1f".format(Locale.ROOT, s.noiseDb)}\r\n") }
    }

    internal fun setForTest(list: List<LocateSample>, b: List<LocateBearing>, e: LocateEstimate?, l: LocateLevel?, at: Location?) {
        samples = list; bearings = b; estimate = e; level = l; fix = at
        best = list.filter { it.heard }.maxOfOrNull { it.levelDb }
        trace = list.map { it.levelDb - it.noiseDb }
        tunedHz = frequencyHz() ?: 0L
        markRunningForTest()
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
        /** The channel sits this far above the tuned frequency, clear of the radio's own spike at 0 Hz. */
        const val OFFSET_HZ = 400_000L
        const val MAX_ACCURACY_M = 30f
        const val MAX_SAMPLES = 5_000
        const val TRACE = 120
        const val TURN_MAX_MS = 40_000L
        val BANDWIDTHS = listOf(5_000, 12_500, 25_000, 200_000, 1_000_000)
    }
}

private fun bwLabel(hz: Int) = if (hz >= 1_000_000) "${hz / 1_000_000} MHz" else "%s kHz".format(Locale.getDefault(), if (hz % 1000 == 0) "${hz / 1000}" else "%.1f".format(Locale.getDefault(), hz / 1000.0))

/** Red at the strongest reading, through yellow, to blue 30 dB below it. */
private fun heat(over: Float): Int {
    val t = (over / 30f).coerceIn(0f, 1f)
    fun mix(a: Int, b: Int, f: Float) = (a + (b - a) * f).roundToInt()
    return if (t < 0.5f) {
        val f = t / 0.5f
        android.graphics.Color.rgb(mix(40, 250, f), mix(120, 200, f), mix(255, 0, f))
    } else {
        val f = (t - 0.5f) / 0.5f
        android.graphics.Color.rgb(mix(250, 230, f), mix(200, 30, f), mix(0, 30, f))
    }
}

@Composable
fun LocateTool(vm: MainViewModel, permitted: Boolean, onGrant: () -> Unit) {
    val c = vm.tools.locate
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    TakeHandoff(Tool.Locate) { c.setFrequency(it) }
    if (c.samples.isNotEmpty()) TopBarAction(Sym.Download) {
        val snapshot = c.csv()
        actions.saveFile("localisation-${Export.stamp(System.currentTimeMillis())}.csv", "text/csv") { snapshot.toByteArray() }
    }
    if (!permitted) {
        PageColumn { ToolError(Sym.Lock, S(R.string.permission_needed), S(R.string.locate_permission), S(R.string.allow), onGrant) }
        return
    }
    PageStage(left = {
        val l = c.level
        HeroCard {
            val over = l?.overDb
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (over != null && c.running) "%+.0f".format(Locale.getDefault(), over) else "—", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(S(R.string.locate_db_over_noise), Modifier.padding(bottom = 8.dp), style = rf(16, 22, 500))
            }
            val b = c.best
            Text(
                listOfNotNull(
                    c.frequencyHz()?.let { "%.4f MHz".format(Locale.getDefault(), it / 1e6) },
                    bwLabel(c.bandwidthHz),
                    if (l != null && b != null && c.running) S(R.string.locate_from_best, "%.0f".format(Locale.getDefault(), l.levelDb - b)) else null,
                ).joinToString(" · "),
                style = rf(14, 20, tnum = true),
            )
            if (c.running && c.trace.size > 1) {
                com.allnetworktools.ui.components.Sparkline(c.trace, 0f, maxOf(20f, c.trace.max()), AntTheme.accent.onContainer, Modifier.fillMaxWidth().height(36.dp).padding(top = 8.dp))
            }
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val fix = c.fix
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && l?.clipped == true -> HeroChip(S(R.string.locate_too_strong), AntTheme.net.poor, blink = true)
                    c.running && fix == null -> HeroChip(S(R.string.locate_waiting_gps), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.locate_gps, fix!!.accuracy.roundToInt()), if (fix.accuracy <= LocateController.MAX_ACCURACY_M) AntTheme.net.good else AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.end() }
        else StartButton(S(R.string.locate_start), Sym.PlayArrow, enabled = d != null && c.frequencyHz() != null) { d?.let(c::begin) }
        val tab = ToolTabRow("Locate", map = true)
        if (tab == ToolTab.Map) {
            LocateMap(c, Modifier.fillMaxWidth().height(420.dp).clip(RoundedCornerShape(24.dp)))
            EstimateCard(c)
        }
        if (tab == ToolTab.List) {
            EstimateCard(c)
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val heard = c.samples.count { it.heard }
                    Text(P(R.plurals.p_locate_readings, c.samples.size, c.samples.size) + " · " + P(R.plurals.p_locate_heard, heard, heard), style = rf(14, 20, 600))
                    Text(P(R.plurals.p_locate_bearings, c.bearings.size, c.bearings.size), style = rf(13, 18), color = cs.onSurfaceVariant)
                    c.bearings.forEach { b ->
                        Text(S(R.string.locate_bearing_line, b.azimuthDeg.roundToInt(), b.spreadDeg.roundToInt()), style = rf(13, 18, tnum = true))
                    }
                    if (c.samples.isNotEmpty() || c.bearings.isNotEmpty()) PillButton(S(R.string.locate_clear), { c.clear() }, icon = Sym.Delete, height = 40.dp, outlined = true)
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!c.running) HostInputField(c.frequencyText, { c.frequencyText = it }, S(R.string.frequency_mhz), Sym.Antenna, keyboardType = KeyboardType.Decimal)
                    else Text("%.4f MHz".format(Locale.getDefault(), c.tunedHz / 1e6), style = rf(15, 20, 600, tnum = true))
                    if (c.frequencyHz() == null) Text(S(R.string.invalid_frequency_1_to_6000_mhz), style = rf(12, 16), color = cs.error)
                    Text(S(R.string.locate_bandwidth), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocateController.BANDWIDTHS.forEach { bw -> AntFilterChip(bwLabel(bw), c.bandwidthHz == bw, { if (!c.running) c.bandwidthHz = bw }) }
                    }
                    Text(S(R.string.locate_gain_note), style = rf(12, 16), color = cs.onSurfaceVariant)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.locate_how_it_works), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }) { LocateMap(c, Modifier.fillMaxSize().clip(RoundedCornerShape(28.dp))) }
}

@Composable
private fun EstimateCard(c: LocateController) {
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val e = c.estimate
            val here = c.fix
            if (e == null) {
                Text(S(R.string.locate_no_estimate), style = rf(14, 20, 600))
                Text(S(R.string.locate_no_estimate_body), style = rf(13, 18), color = cs.onSurfaceVariant)
            } else {
                val dist = here?.let { Locate.distanceM(it.latitude, it.longitude, e.lat, e.lon) }
                val az = here?.let { Locate.azimuthDeg(it.latitude, it.longitude, e.lat, e.lon) }
                val points = S(R.string.locate_compass_points).split(',')
                Text(
                    if (dist != null && az != null) S(R.string.locate_estimate_at, "%.0f".format(Locale.getDefault(), dist), points.getOrElse(Locate.compassPoint(az)) { "" }, "%.0f".format(Locale.getDefault(), e.radiusM))
                    else S(R.string.locate_estimate_radius, "%.0f".format(Locale.getDefault(), e.radiusM)),
                    style = rf(15, 21, 600),
                )
                Text(
                    when (e.method) {
                        LocateEstimate.Method.PathLoss -> S(R.string.locate_method_fit, "%.1f".format(Locale.getDefault(), e.exponent ?: 2.0))
                        LocateEstimate.Method.Centroid -> S(R.string.locate_method_centroid)
                        LocateEstimate.Method.Bearings -> P(R.plurals.p_locate_method_bearings, c.bearings.size, c.bearings.size)
                    },
                    style = rf(12, 16), color = cs.onSurfaceVariant,
                )
                if (e.beyond) Text(S(R.string.locate_beyond), style = rf(12, 16, 600), color = AntTheme.net.fair)
            }
            val t = c.turning
            if (t != null) {
                Text(S(R.string.locate_turning), style = rf(13, 18, 600))
                LevelBar(t, AntTheme.accent.accent)
            } else if (c.running) {
                PillButton(S(R.string.locate_take_bearing), { c.takeBearing() }, icon = Sym.Explore, height = 44.dp, outlined = true)
                if (c.bearingFailed) Text(S(R.string.locate_bearing_failed), style = rf(12, 16), color = cs.error)
            }
        }
    }
}

private class LocateOverlay(private val density: Float) : Overlay() {
    var samples: List<LocateSample> = emptyList()
    var bearings: List<LocateBearing> = emptyList()
    var estimate: LocateEstimate? = null
    var accent = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val a = android.graphics.Point()
    private val b = android.graphics.Point()

    override fun draw(c: Canvas, map: MapView, shadow: Boolean) {
        if (shadow) return
        val proj = map.projection
        val top = samples.filter { it.heard }.maxOfOrNull { it.levelDb }
        paint.style = Paint.Style.FILL
        for (s in samples) {
            proj.toPixels(GeoPoint(s.lat, s.lon), a)
            paint.color = if (!s.heard || top == null) 0xFF9E9E9E.toInt() else heat(30f - (top - s.levelDb))
            c.drawCircle(a.x.toFloat(), a.y.toFloat(), 5 * density, paint)
        }
        // Bearing lines, 3 km long.
        paint.strokeWidth = 2.5f * density
        paint.color = accent
        for (br in bearings) {
            proj.toPixels(GeoPoint(br.lat, br.lon), a)
            val y = 3000 * kotlin.math.cos(Math.toRadians(br.azimuthDeg))
            val x = 3000 * kotlin.math.sin(Math.toRadians(br.azimuthDeg))
            proj.toPixels(GeoPoint(Locate.lat(br.lat, y), Locate.lon(br.lat, br.lon, x)), b)
            c.drawLine(a.x.toFloat(), a.y.toFloat(), b.x.toFloat(), b.y.toFloat(), paint)
        }
        val e = estimate ?: return
        proj.toPixels(GeoPoint(e.lat, e.lon), a)
        val r = proj.metersToPixels(e.radiusM.toFloat())
        paint.style = Paint.Style.FILL
        paint.color = (accent and 0x00FFFFFF) or 0x33000000
        c.drawCircle(a.x.toFloat(), a.y.toFloat(), r, paint)
        paint.style = Paint.Style.STROKE
        paint.color = accent
        paint.strokeWidth = 2 * density
        c.drawCircle(a.x.toFloat(), a.y.toFloat(), r, paint)
        // A cross on the estimated position.
        val k = 9 * density
        paint.strokeWidth = 3 * density
        c.drawLine(a.x - k, a.y.toFloat(), a.x + k, a.y.toFloat(), paint)
        c.drawLine(a.x.toFloat(), a.y - k, a.x.toFloat(), a.y + k, paint)
    }
}

@Composable
private fun LocateMap(c: LocateController, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dark = com.allnetworktools.ui.theme.isDarkTheme(AntTheme.settings)
    val density = LocalDensity.current.density
    val overlay = remember { LocateOverlay(density) }
    var follow by remember { mutableStateOf(true) }
    val map = remember {
        configureOsm(context)
        TouchMapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER)
            isTilesScaledToDpi = true
            minZoomLevel = 3.0
            maxZoomLevel = 19.0
            controller.setZoom(17.0)
        }
    }
    val fix = c.fix
    LaunchedEffect(fix?.time) {
        if (follow && fix != null) map.controller.setCenter(GeoPoint(fix.latitude, fix.longitude))
    }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> map.onResume()
                Lifecycle.Event.ON_PAUSE -> map.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        map.onResume()
        onDispose { lifecycle.removeObserver(obs); map.onPause(); map.onDetach() }
    }
    val accent = AntTheme.accent.accent.toArgb()
    Box(modifier) {
        AndroidView(
            factory = { map },
            modifier = Modifier.fillMaxSize(),
            update = { m ->
                overlay.samples = c.samples
                overlay.bearings = c.bearings
                overlay.estimate = c.estimate
                overlay.accent = accent
                if (overlay !in m.overlays) m.overlays += overlay
                m.overlayManager.tilesOverlay.setColorFilter(if (dark) darkTilesFilter else null)
                m.invalidate()
            },
        )
        Column(Modifier.align(Alignment.TopEnd).padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val bg = cs.surface.copy(alpha = 0.92f)
            IconCircleButton(Sym.Add, { map.controller.zoomIn() }, size = 36.dp, bg = bg, tint = cs.onSurface)
            IconCircleButton(Sym.Remove, { map.controller.zoomOut() }, size = 36.dp, bg = bg, tint = cs.onSurface)
            IconCircleButton(Sym.MyLocation, {
                follow = !follow
                fix?.let { map.controller.animateTo(GeoPoint(it.latitude, it.longitude)) }
            }, size = 36.dp, bg = bg, tint = if (follow) AntTheme.accent.accent else cs.onSurface)
            c.estimate?.let { e ->
                IconCircleButton(Sym.GpsFixed, { follow = false; map.controller.animateTo(GeoPoint(e.lat, e.lon)) }, size = 36.dp, bg = bg, tint = cs.onSurface)
            }
        }
        Text(
            S(R.string.openstreetmap_contributors),
            Modifier.align(Alignment.BottomStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(cs.surface.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 2.dp),
            style = rf(10, 12), color = cs.onSurfaceVariant,
        )
    }
}
