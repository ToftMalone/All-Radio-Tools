package com.allnetworktools.ui.pages.gnss

import androidx.compose.animation.core.animate
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.allnetworktools.data.Country
import com.allnetworktools.data.SatGeo
import com.allnetworktools.ui.components.IconCircleButton
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Motion
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.constellationColor
import com.allnetworktools.ui.theme.cs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Earth seen from space straight above [lat0], [lon0] (orthographic projection): x points east, y north, on the
 * unit disc; the far side of the globe is hidden.
 */
class GlobeProjection(lat0: Double, lon0: Double) {
    private val l0 = Math.toRadians(lon0)
    private val sp0 = sin(Math.toRadians(lat0))
    private val cp0 = cos(Math.toRadians(lat0))

    /** Writes x, y into [out]; false for a point on the far side (its x, y are those of its mirror image). */
    fun project(lat: Double, lon: Double, out: FloatArray): Boolean {
        val p = Math.toRadians(lat)
        val dl = Math.toRadians(lon) - l0
        val cp = cos(p)
        val sp = sin(p)
        val cdl = cos(dl)
        out[0] = (cp * sin(dl)).toFloat()
        out[1] = (cp0 * sp - sp0 * cp * cdl).toFloat()
        return sp0 * sp + cp0 * cp * cdl >= 0
    }

    /** The place seen at [x], [y] on the unit disc (lat, lon in degrees), or null off the globe. */
    fun unproject(x: Double, y: Double): Pair<Double, Double>? {
        val rho2 = x * x + y * y
        if (rho2 > 1) return null
        // The place is c away from the middle, where sin c = rho: cos c is the depth of the point.
        val cc = sqrt(1 - rho2)
        val lat = asin((cc * sp0 + y * cp0).coerceIn(-1.0, 1.0))
        val lon = l0 + atan2(x, cc * cp0 - y * sp0)
        return Math.toDegrees(lat) to wrapLon(Math.toDegrees(lon))
    }

    companion object {
        /**
         * The centres of a north-up globe that show the place [lat], [lon] at [x], [y] on the unit disc: none for a place
         * this near a pole (it never stands that far east or west), else one or two (seen over the pole or not).
         */
        fun centresShowing(lat: Double, lon: Double, x: Double, y: Double): List<Pair<Double, Double>> {
            val p = Math.toRadians(lat)
            val cp = cos(p)
            if (cp < 1e-9 || abs(x) > cp) return emptyList()
            val z = sqrt((1 - x * x - y * y).coerceAtLeast(0.0))
            val d = asin(x / cp)
            return listOf(d, PI - d).mapNotNull { dl ->
                // y = cos φ0 sin φ - sin φ0 cos φ cos Δλ and z = sin φ0 sin φ + cos φ0 cos φ cos Δλ: φ0 is an angle off atan2(z, y).
                val lat0 = Math.toDegrees(atan2(z, y) - atan2(cp * cos(dl), sin(p))).let { ((it + 540) % 360) - 180 }
                if (abs(lat0) > 90 + 1e-9) null else lat0.coerceIn(-90.0, 90.0) to wrapLon(lon - Math.toDegrees(dl))
            }
        }

        /** How far the globe turns, in radians, from the north-up view centred on [a] to the one centred on [b]. */
        fun viewTurn(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
            val dp = Math.toRadians(a.first - b.first)
            val dl = Math.toRadians(a.second - b.second)
            // The trace of the rotation from one view to the other: their east, north and up axes dotted together.
            val trace = cos(dl) * (1 + cos(dp)) + cos(dp)
            return acos(((trace - 1) / 2).coerceIn(-1.0, 1.0))
        }
    }
}

/** A longitude brought back between -180° and 180°. */
fun wrapLon(lon: Double): Double = ((lon % 360) + 540) % 360 - 180

/**
 * Where the globe is seen from: the place in the middle and how close. [moved] once the user turned or zoomed it: it
 * then stops following the observer.
 */
@Stable
class GlobeCamera(observer: Pair<Double, Double>) {
    var center by mutableStateOf(observer)
    var zoom by mutableFloatStateOf(1f)
    var moved by mutableStateOf(false)
    private var motion: Job? = null

    /** Turns the globe as if dragged by [dx], [dy] px when its radius is [radius] px (zoom included). */
    fun turn(dx: Float, dy: Float, radius: Float) {
        center = dragged(center, dx / radius.toDouble(), dy / radius.toDouble())
        moved = true
    }

    /**
     * Zooms by [factor] about the point [qx], [qy] of the view (from its middle, in radii of the whole globe, y up),
     * keeping the place under it right there. With north kept up, that is not always within reach: far out towards
     * the edge, or round a pole, it would swing the globe round; the globe then just slides as under a finger, the
     * place drifting a little.
     */
    fun zoomAt(qx: Double, qy: Double, factor: Float) {
        val z1 = zoom
        val z2 = (z1 * factor).coerceIn(1f, MaxZoom)
        if (z2 == z1) return
        zoom = z2
        moved = true
        if (hypot(qx, qy) < 1e-9) return
        // As a drag would: the place under the fingers, pushed out by the zoom, slid back under them (y down).
        val grow = z2.toDouble() / z1 - 1
        val slid = dragged(center, -qx * grow / z2, qy * grow / z2)
        // Fingers off the globe zoom towards its edge nearest to them.
        fun inDisc(x: Double, y: Double): Pair<Double, Double> {
            val r = hypot(x, y)
            return if (r <= Edge) x to y else x * Edge / r to y * Edge / r
        }
        val (x1, y1) = inDisc(qx / z1, qy / z1)
        val place = GlobeProjection(center.first, center.second).unproject(x1, y1)
        val (x2, y2) = inDisc(qx / z2, qy / z2)
        val exact = place?.let { (lat, lon) ->
            GlobeProjection.centresShowing(lat, lon, x2, y2).minByOrNull { GlobeProjection.viewTurn(center, it) }
        }
        center = if (exact != null && GlobeProjection.viewTurn(center, exact) <= 2 * GlobeProjection.viewTurn(center, slid) + 1e-9) {
            exact.first.coerceIn(-MaxLat, MaxLat) to exact.second
        } else {
            slid
        }
    }

    /** [c] after a drag of [dx], [dy] (y down) on a globe of radius 1. */
    private fun dragged(c: Pair<Double, Double>, dx: Double, dy: Double): Pair<Double, Double> {
        val deg = 180 / PI
        val (lat, lon) = c
        return (lat + dy * deg).coerceIn(-MaxLat, MaxLat) to wrapLon(lon - dx * deg / cos(Math.toRadians(lat)).coerceAtLeast(0.2))
    }

    /** Stops the animation running, as soon as a finger touches the globe. */
    fun stop() {
        motion?.cancel()
        motion = null
    }

    /** Runs [block], an animation of the view, in place of the one running. */
    fun glide(scope: CoroutineScope, block: suspend () -> Unit) {
        stop()
        motion = scope.launch { block() }
    }

    companion object {
        const val MaxZoom = 8f
        const val MaxLat = 89.5
        /** How near the edge of the disc a zoom can aim: right at it, the smallest move of the fingers spins the globe. */
        private const val Edge = 0.97
    }
}

/** The radius of the whole globe at zoom 1, in px, in a view of [size]. */
private fun baseRadius(size: IntSize) = size.width.coerceAtMost(size.height) * 0.46f
private fun baseRadius(size: Size) = size.minDimension * 0.46f

/**
 * The globe centred on the observer, with the point each satellite flies over and the circle beyond which no satellite
 * can be seen from here; the part of the Earth beyond it is shaded. Dragging turns the globe, pinching or a double tap
 * zooms in (a double tap at the closest zoom shows the whole globe again); the button brings it back above the
 * observer, whole. [fullscreen]: the button keeps clear of the system bars. [freeDrag]: one finger turns the globe every
 * way (in a page that scrolls, only east-west, so that the page still scrolls).
 */
@Composable
fun SatelliteGlobe(
    observer: Pair<Double, Double>, sats: List<SatOverhead>, countries: List<Country>,
    modifier: Modifier = Modifier, fullscreen: Boolean = false, freeDrag: Boolean = fullscreen,
) {
    val cam = remember { GlobeCamera(observer) }
    if (!cam.moved && cam.center != observer) cam.center = observer
    val scope = rememberCoroutineScope()
    val dark = cs.surface.luminance() < 0.5f
    val sea = cs.surfaceContainerLowest
    val land = AntTheme.accent.container
    val accent = AntTheme.accent.accent
    val border = accent.copy(alpha = if (dark) 0.45f else 0.30f)
    val grid = accent.copy(alpha = 0.14f)
    val shade = Color.Black.copy(alpha = if (dark) 0.45f else 0.13f)
    val ring = cs.surface
    val limitColor = cs.onSurfaceVariant
    val colors = sats.associate { it.sat.constellation to constellationColor(it.sat.constellation) }
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val label = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, shadow = Shadow(ring, Offset.Zero, 6f))
    // Beyond this angle from the observer, even the highest of these satellites is under the horizon.
    val limit = SatGeo.horizonAngle(sats.maxOfOrNull { SatGeo.altitudeKm(it.sat.constellation, it.sat.svid) } ?: 20_180.0)
    Box(modifier) {
        Canvas(
            Modifier.matchParentSize().clip(if (fullscreen) RectangleShape else RoundedCornerShape(24.dp)).testTag("globe")
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { p ->
                        val r1 = baseRadius(size)
                        val zoomIn = cam.zoom < GlobeCamera.MaxZoom - 0.01f
                        val qx = if (zoomIn) (p.x - size.width / 2f) / r1.toDouble() else 0.0
                        val qy = if (zoomIn) -(p.y - size.height / 2f) / r1.toDouble() else 0.0
                        val target = if (zoomIn) (cam.zoom * 2).coerceAtMost(GlobeCamera.MaxZoom) else 1f
                        cam.glide(scope) {
                            animate(cam.zoom, target, animationSpec = Motion.emphasized(350)) { v, _ -> cam.zoomAt(qx, qy, v / cam.zoom) }
                        }
                    })
                }
                .pointerInput(freeDrag) {
                    globeGestures(
                        freeDrag = freeDrag,
                        onStart = cam::stop,
                        onDrag = { d -> cam.turn(d.x, d.y, baseRadius(size) * cam.zoom) },
                        onPinch = { centroid, pan, k ->
                            val r1 = baseRadius(size)
                            cam.turn(pan.x, pan.y, r1 * cam.zoom)
                            cam.zoomAt((centroid.x - size.width / 2f) / r1.toDouble(), -(centroid.y - size.height / 2f) / r1.toDouble(), k)
                        },
                    )
                },
        ) {
            val center = cam.center
            val zoom = cam.zoom
            val r = baseRadius(size) * zoom
            val c = Offset(size.width / 2, size.height / 2)
            val proj = GlobeProjection(center.first, center.second)
            val pt = FloatArray(2)
            fun at(x: Float, y: Float) = Offset(c.x + x * r, c.y - y * r)
            // How far from the middle the view reaches, in degrees of arc: lines further away are not drawn.
            val seen = (hypot(size.width / 2, size.height / 2) / r).let { if (it >= 1) 90.0 else Math.toDegrees(asin(it.toDouble())) + 2 }
            val close = zoom >= 2.5f

            // Atmosphere, sea and the graticule: every 30°, closer in every 10° then 5°.
            drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = 0.22f), Color.Transparent), c, r * 1.12f), r * 1.12f, c)
            drawCircle(sea, r, c)
            val step = when { !close -> 30; zoom < 6f -> 10; else -> 5 }
            val res = if (close) 1 else 3
            val fromLat = ((center.first - seen).coerceAtLeast(-90.0) / res).toInt() * res
            val toLat = ((center.first + seen).coerceAtMost(90.0) / res).toInt() * res
            for (lon in -180 until 180 step step) {
                if (arcToMeridian(center, lon.toDouble()) > seen) continue
                val n = (toLat - fromLat) / res + 1
                polyline(proj, pt, n, ::at, grid, lat = { (fromLat + it * res).toDouble() }, lon = { lon.toDouble() })
            }
            for (lat in (-90 + step)..(90 - step) step step) {
                if (abs(lat - center.first) > seen) continue
                polyline(proj, pt, 360 / res + 1, ::at, grid, lat = { lat.toDouble() }, lon = { (-180 + it * res).toDouble() })
            }

            // Land: the hidden part of a coast is laid on the rim of the globe so that the shape stays closed.
            countries.forEach { country ->
                country.rings.forEach { ringPts ->
                    val path = Path()
                    if (closedShape(proj, pt, ringPts.size / 2, path, ::at, { ringPts[it * 2 + 1].toDouble() }, { ringPts[it * 2].toDouble() })) {
                        drawPath(path, land, style = Fill)
                        drawPath(path, border, style = Stroke(0.8.dp.toPx()))
                    }
                }
            }

            // Where satellites can be seen from: a circle of that angle around the observer; beyond it, shaded.
            val arcStep = if (close) 1 else 3
            val circle = (0..360 step arcStep).map { a -> SatGeo.destination(observer.first, observer.second, a.toDouble(), limit) }
            val reach = Path()
            if (closedShape(proj, pt, circle.size, reach, ::at, { circle[it].first }, { circle[it].second })) {
                clipPath(reach, ClipOp.Difference) { drawCircle(shade, r, c) }
            } else {
                drawCircle(shade, r, c)
            }
            polyline(
                proj, pt, circle.size, ::at, limitColor.copy(alpha = 0.75f), dashed = true, width = 1.5.dp.toPx(),
                lat = { circle[it].first }, lon = { circle[it].second },
            )
            drawCircle(border, r, c, style = Stroke(1.dp.toPx()))

            // Lines from the observer to the satellites in the fix, then the satellites.
            val here = FloatArray(2)
            val me = if (proj.project(observer.first, observer.second, here)) at(here[0], here[1]) else null
            sats.filter { it.sat.used }.forEach { o ->
                if (me != null && proj.project(o.lat, o.lon, pt)) {
                    drawLine((colors[o.sat.constellation] ?: accent).copy(alpha = 0.35f), me, at(pt[0], pt[1]), 1.2.dp.toPx())
                }
            }
            val dot = 5.5.dp.toPx()
            val halo = dot + 2.dp.toPx()
            val shown = sats.mapNotNull { o -> if (proj.project(o.lat, o.lon, pt)) o to at(pt[0], pt[1]) else null }
            shown.forEach { (o, p) ->
                val col = colors[o.sat.constellation] ?: accent
                drawCircle(ring, halo, p)
                if (o.sat.used) drawCircle(col, dot, p) else drawCircle(col, dot - 1.dp.toPx(), p, style = Stroke(2.2.dp.toPx()))
            }
            if (me != null) {
                drawCircle(accent.copy(alpha = 0.25f), 15.dp.toPx(), me)
                drawCircle(ring, 7.dp.toPx(), me)
                drawCircle(accent, 5.dp.toPx(), me)
            }

            // Names, each beside its dot where it overlaps no other dot or name (the list below names them all).
            val taken = shown.map { (_, p) -> Rect(p, halo) }.toMutableList()
            if (me != null) taken += Rect(me, 7.dp.toPx())
            val gap = 2.dp.toPx()
            shown.sortedByDescending { it.first.sat.used }.forEach { (o, p) ->
                val t = measurer.measure(o.sat.id, label.copy(color = colors[o.sat.constellation] ?: accent))
                val w = t.size.width.toFloat()
                val h = t.size.height.toFloat()
                val spots = listOf(
                    Offset(p.x + halo + gap, p.y - h / 2), Offset(p.x - halo - gap - w, p.y - h / 2),
                    Offset(p.x - w / 2, p.y - halo - h), Offset(p.x - w / 2, p.y + halo),
                )
                val spot = spots.map { Rect(it, Size(w, h)) }.firstOrNull { box ->
                    box.left >= 0 && box.right <= size.width && box.top >= 0 && box.bottom <= size.height &&
                        taken.none { it.overlaps(box.deflate(1f)) }
                } ?: return@forEach
                taken += spot
                drawText(t, topLeft = spot.topLeft)
            }
        }
        if (cam.moved) {
            IconCircleButton(
                Sym.MyLocation,
                {
                    cam.glide(scope) {
                        val from = cam.center
                        val z0 = cam.zoom
                        val dLat = observer.first - from.first
                        val dLon = wrapLon(observer.second - from.second)
                        animate(0f, 1f, animationSpec = Motion.emphasized(450)) { t, _ ->
                            cam.center = from.first + dLat * t to wrapLon(from.second + dLon * t)
                            cam.zoom = z0 * (1f / z0).pow(t)
                        }
                        cam.moved = false
                    }
                },
                Modifier.align(Alignment.BottomEnd).then(if (fullscreen) Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp) else Modifier.padding(4.dp)),
                size = if (fullscreen) 44.dp else 36.dp, bg = cs.surfaceContainerHigh, tint = accent,
            )
        }
    }
}

/**
 * One finger turns the globe: every way when [freeDrag], else only once it moves more across than up or down, the page
 * scrolling otherwise. Two fingers zoom and turn it, every way; the finger left after a pinch goes on turning it.
 */
private suspend fun PointerInputScope.globeGestures(
    freeDrag: Boolean, onStart: () -> Unit, onDrag: (Offset) -> Unit, onPinch: (centroid: Offset, pan: Offset, zoom: Float) -> Unit,
) = awaitEachGesture {
    awaitFirstDown(requireUnconsumed = false)
    onStart()
    val slop = viewConfiguration.touchSlop
    var travel = Offset.Zero
    var dragging = false
    var yielded = false
    var pinched = false
    while (true) {
        val event = awaitPointerEvent()
        val pressed = event.changes.filter { it.pressed }
        if (pressed.isEmpty()) break
        if (pressed.size >= 2) {
            pinched = true
            val zoom = event.calculateZoom()
            val pan = event.calculatePan()
            if (zoom != 1f || pan != Offset.Zero) onPinch(event.calculateCentroid(), pan, zoom)
            event.changes.forEach { if (it.positionChanged()) it.consume() }
            continue
        }
        if (yielded) continue
        val change = pressed[0]
        val delta = change.positionChange()
        if (!dragging) {
            travel += delta
            when {
                pinched -> dragging = true
                freeDrag -> dragging = travel.getDistance() > slop
                abs(travel.y) > slop && abs(travel.y) >= abs(travel.x) -> yielded = true
                abs(travel.x) > slop -> dragging = true
            }
        }
        if (dragging && delta != Offset.Zero) {
            onDrag(if (freeDrag) delta else Offset(delta.x, 0f))
            change.consume()
        }
    }
}

/** How far the meridian of [lon] passes from [center], in degrees of arc. */
private fun arcToMeridian(center: Pair<Double, Double>, lon: Double): Double {
    val dl = Math.toRadians(lon - center.second)
    return if (cos(dl) >= 0) Math.toDegrees(asin((cos(Math.toRadians(center.first)) * abs(sin(dl))).coerceAtMost(1.0)))
    else 90 - abs(center.first)
}

/**
 * Builds into [path] the visible part of a closed shape of [n] points: its hidden stretches are laid on the rim of the
 * globe. False when none of it faces us.
 */
private inline fun closedShape(
    proj: GlobeProjection, pt: FloatArray, n: Int, path: Path, at: (Float, Float) -> Offset, lat: (Int) -> Double, lon: (Int) -> Double,
): Boolean {
    var any = false
    for (i in 0 until n) {
        if (proj.project(lat(i), lon(i), pt)) any = true else {
            val norm = hypot(pt[0], pt[1]).coerceAtLeast(1e-6f)
            pt[0] /= norm; pt[1] /= norm
        }
        val o = at(pt[0], pt[1])
        if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
    }
    if (any) path.close() else path.reset()
    return any
}

/** Draws the visible stretches of a line of [n] points, broken where it goes behind the globe. */
private inline fun DrawScope.polyline(
    proj: GlobeProjection, pt: FloatArray, n: Int, at: (Float, Float) -> Offset, color: Color,
    dashed: Boolean = false, width: Float = 1f, lat: (Int) -> Double, lon: (Int) -> Double,
) {
    val path = Path()
    var drawing = false
    for (i in 0 until n) {
        if (proj.project(lat(i), lon(i), pt)) {
            val o = at(pt[0], pt[1])
            if (drawing) path.lineTo(o.x, o.y) else path.moveTo(o.x, o.y)
            drawing = true
        } else {
            drawing = false
        }
    }
    drawPath(path, color, style = Stroke(width, pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null))
}
