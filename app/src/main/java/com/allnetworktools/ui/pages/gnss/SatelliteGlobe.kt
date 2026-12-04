package com.allnetworktools.ui.pages.gnss

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.allnetworktools.data.Country
import com.allnetworktools.data.SatGeo
import com.allnetworktools.ui.components.IconCircleButton
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.constellationColor
import com.allnetworktools.ui.theme.cs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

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
}

/**
 * The globe centred on the observer, with the point each satellite flies over and the circle beyond which no satellite
 * can be seen from here; the part of the Earth beyond it is shaded. Dragging turns the globe (only east-west when
 * [freeDrag] is off, so that the page around it still scrolls); the button brings it back above the observer.
 */
@Composable
fun SatelliteGlobe(
    observer: Pair<Double, Double>, sats: List<SatOverhead>, countries: List<Country>,
    modifier: Modifier = Modifier, freeDrag: Boolean = false,
) {
    var center by remember { mutableStateOf(observer) }
    var turned by remember { mutableStateOf(false) }
    if (!turned && center != observer) center = observer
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
    fun turn(dx: Float, dy: Float, radius: Float) {
        val degPerPx = 180.0 / PI / radius
        val (lat, lon) = center
        center = (lat + dy * degPerPx).coerceIn(-85.0, 85.0) to ((lon - dx * degPerPx / cos(Math.toRadians(lat)).coerceAtLeast(0.2) + 540) % 360 - 180)
        turned = true
    }
    Box(modifier.aspectRatio(1f)) {
        Canvas(
            Modifier.matchParentSize().pointerInput(freeDrag) {
                val radius = size.width.coerceAtMost(size.height) * 0.46f
                if (freeDrag) detectDragGestures { _, d -> turn(d.x, d.y, radius) }
                else detectHorizontalDragGestures { _, dx -> turn(dx, 0f, radius) }
            },
        ) {
            val r = size.minDimension * 0.46f
            val c = Offset(size.width / 2, size.height / 2)
            val proj = GlobeProjection(center.first, center.second)
            val pt = FloatArray(2)
            fun at(x: Float, y: Float) = Offset(c.x + x * r, c.y - y * r)

            // Atmosphere, sea and the graticule every 30°.
            drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = 0.22f), Color.Transparent), c, r * 1.12f), r * 1.12f, c)
            drawCircle(sea, r, c)
            for (lon in -180 until 180 step 30) polyline(proj, pt, (-90..90 step 3).map { it.toDouble() to lon.toDouble() }, ::at, grid)
            for (lat in -60..60 step 30) polyline(proj, pt, (-180..180 step 3).map { lat.toDouble() to it.toDouble() }, ::at, grid)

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
            val circle = (0..360 step 3).map { a -> SatGeo.destination(observer.first, observer.second, a.toDouble(), limit) }
            val reach = Path()
            if (closedShape(proj, pt, circle.size, reach, ::at, { circle[it].first }, { circle[it].second })) {
                clipPath(reach, ClipOp.Difference) { drawCircle(shade, r, c) }
            } else {
                drawCircle(shade, r, c)
            }
            polyline(proj, pt, circle, ::at, limitColor.copy(alpha = 0.75f), dashed = true, width = 1.5.dp.toPx())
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
                val spot = spots.map { Rect(it, androidx.compose.ui.geometry.Size(w, h)) }.firstOrNull { box ->
                    box.left >= 0 && box.right <= size.width && box.top >= 0 && box.bottom <= size.height &&
                        taken.none { it.overlaps(box.deflate(1f)) }
                } ?: return@forEach
                taken += spot
                drawText(t, topLeft = spot.topLeft)
            }
        }
        if (turned) {
            IconCircleButton(
                Sym.MyLocation, { center = observer; turned = false }, Modifier.align(Alignment.BottomEnd).padding(4.dp),
                size = 36.dp, bg = cs.surfaceContainerHigh, tint = accent,
            )
        }
    }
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

/** Draws the visible stretches of a line given as (lat, lon) points, broken where it goes behind the globe. */
private fun DrawScope.polyline(
    proj: GlobeProjection, pt: FloatArray, points: List<Pair<Double, Double>>, at: (Float, Float) -> Offset, color: Color,
    dashed: Boolean = false, width: Float = 1f,
) {
    val path = Path()
    var drawing = false
    points.forEach { (lat, lon) ->
        if (proj.project(lat, lon, pt)) {
            val o = at(pt[0], pt[1])
            if (drawing) path.lineTo(o.x, o.y) else path.moveTo(o.x, o.y)
            drawing = true
        } else {
            drawing = false
        }
    }
    drawPath(path, color, style = Stroke(width, pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null))
}
