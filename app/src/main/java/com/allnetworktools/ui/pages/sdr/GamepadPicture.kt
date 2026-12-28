package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import com.allnetworktools.data.PadFamily
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadState
import com.allnetworktools.ui.components.pictureFit
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.cs

/** The sign a button bears on a controller of this family. */
internal fun PadFamily.sign(b: PadButton): String = when (b) {
    PadButton.South -> when (this) { PadFamily.PlayStation -> "✕"; PadFamily.Nintendo -> "B"; else -> "A" }
    PadButton.East -> when (this) { PadFamily.PlayStation -> "○"; PadFamily.Nintendo -> "A"; else -> "B" }
    PadButton.West -> when (this) { PadFamily.PlayStation -> "□"; PadFamily.Nintendo -> "Y"; else -> "X" }
    PadButton.North -> when (this) { PadFamily.PlayStation -> "△"; PadFamily.Nintendo -> "X"; else -> "Y" }
    PadButton.Up -> "↑"
    PadButton.Down -> "↓"
    PadButton.Left -> "←"
    PadButton.Right -> "→"
    PadButton.L1 -> when (this) { PadFamily.Xbox -> "LB"; PadFamily.Nintendo -> "L"; else -> "L1" }
    PadButton.R1 -> when (this) { PadFamily.Xbox -> "RB"; PadFamily.Nintendo -> "R"; else -> "R1" }
    PadButton.L2 -> when (this) { PadFamily.Xbox -> "LT"; PadFamily.Nintendo -> "ZL"; else -> "L2" }
    PadButton.R2 -> when (this) { PadFamily.Xbox -> "RT"; PadFamily.Nintendo -> "ZR"; else -> "R2" }
    PadButton.L3 -> if (this == PadFamily.Xbox) "LS" else "L3"
    PadButton.R3 -> if (this == PadFamily.Xbox) "RS" else "R3"
    PadButton.Select -> when (this) { PadFamily.PlayStation -> "Share"; PadFamily.Xbox -> "View"; PadFamily.Nintendo -> "−"; PadFamily.Other -> "Select" }
    PadButton.Start -> when (this) { PadFamily.PlayStation -> "Options"; PadFamily.Xbox -> "Menu"; PadFamily.Nintendo -> "+"; PadFamily.Other -> "Start" }
    PadButton.Home -> when (this) { PadFamily.PlayStation -> "PS"; PadFamily.Xbox -> "Xbox"; else -> "Home" }
    PadButton.Share -> "Share"
}

/** What is held down, in the controller's own signs: "✕ L1 ↑". */
internal fun PadFamily.held(s: PadState): String = PadButton.entries.filter { it in s.buttons }.joinToString("  ") { sign(it) }

/** Where things are in the drawing, 300 wide and 200 high. */
private class PadPlan(val left: Offset, val right: Offset, val cross: Offset, val face: Offset, val select: Offset, val start: Offset, val home: Offset)

private val SONY_PLAN = PadPlan(Offset(113f, 122f), Offset(187f, 122f), Offset(73f, 84f), Offset(227f, 84f), Offset(100f, 58f), Offset(200f, 58f), Offset(150f, 118f))
private val XBOX_PLAN = PadPlan(Offset(75f, 82f), Offset(186f, 122f), Offset(114f, 122f), Offset(226f, 82f), Offset(132f, 82f), Offset(168f, 82f), Offset(150f, 58f))

/** A controller seen from the front, what is held down in the accent colour, the sticks leaning as they are held. */
@Composable
internal fun GamepadPicture(family: PadFamily, s: PadState, modifier: Modifier = Modifier) {
    val text = rememberTextMeasurer()
    val body = cs.surfaceContainerHighest
    val line = cs.outlineVariant
    val idle = cs.onSurfaceVariant
    val on = AntTheme.accent.accent
    val onSign = cs.surface
    val plan = if (family == PadFamily.PlayStation) SONY_PLAN else XBOX_PLAN
    val held = family.held(s)
    Canvas(modifier.pictureFit(1.5f).semantics { contentDescription = held }) {
        val u = size.width / 300f
        fun at(o: Offset) = Offset(o.x * u, o.y * u)
        // Triggers fill up as they are pressed; the shoulder buttons are under them.
        for ((x, b, v) in listOf(Triple(48f, PadButton.L2, s.leftTrigger), Triple(202f, PadButton.R2, s.rightTrigger))) {
            val box = Size(50 * u, 17 * u)
            val p = Offset(x * u, 2 * u)
            drawRoundRect(body, p, box, CornerRadius(7 * u))
            if (v > 0f) drawRoundRect(if (v > 0.9f) on else on.copy(alpha = 0.45f), p, Size(box.width * v.coerceIn(0.14f, 1f), box.height), CornerRadius(7 * u))
            drawRoundRect(line, p, box, CornerRadius(7 * u), Stroke(u))
            sign(text, family.sign(b), Offset(x + 25, 10.5f), 10f, if (v > 0.9f) onSign else idle)
        }
        for ((x, b) in listOf(48f to PadButton.L1, 202f to PadButton.R1)) {
            val p = Offset(x * u, 22 * u)
            drawRoundRect(if (b in s.buttons) on else body, p, Size(50 * u, 13 * u), CornerRadius(6 * u))
            drawRoundRect(line, p, Size(50 * u, 13 * u), CornerRadius(6 * u), Stroke(u))
            sign(text, family.sign(b), Offset(x + 25, 28.5f), 9f, if (b in s.buttons) onSign else idle)
        }
        val shell = Path().apply {
            fun m(x: Float, y: Float) = moveTo(x * u, y * u)
            fun c(a: Float, b: Float, e: Float, f: Float, g: Float, h: Float) = cubicTo(a * u, b * u, e * u, f * u, g * u, h * u)
            m(70f, 40f)
            lineTo(230 * u, 40 * u)
            c(272f, 40f, 280f, 66f, 288f, 112f); c(294f, 148f, 298f, 192f, 268f, 196f); c(244f, 198f, 236f, 156f, 212f, 154f)
            lineTo(88 * u, 154 * u)
            c(64f, 156f, 56f, 198f, 32f, 196f); c(2f, 192f, 6f, 148f, 12f, 112f); c(20f, 66f, 28f, 40f, 70f, 40f)
            close()
        }
        drawPath(shell, body)
        drawPath(shell, line, style = Stroke(1.5f * u))
        if (family == PadFamily.PlayStation) drawRoundRect(line, Offset(114 * u, 48 * u), Size(72 * u, 46 * u), CornerRadius(8 * u), Stroke(1.5f * u))

        // Sticks: a ring, and the head where it leans.
        for ((o, x, y, b) in listOf(Stick(plan.left, s.leftX, s.leftY, PadButton.L3), Stick(plan.right, s.rightX, s.rightY, PadButton.R3))) {
            val moved = x != 0f || y != 0f
            drawCircle(line, 21 * u, at(o), style = Stroke(2 * u))
            val head = at(o + Offset(x * 9, y * 9))
            drawCircle(if (b in s.buttons) on else idle.copy(alpha = 0.35f), 13 * u, head)
            drawCircle(if (moved || b in s.buttons) on else idle, 13 * u, head, style = Stroke(2 * u))
        }

        // The cross, four arms.
        for ((b, dx, dy) in listOf(Triple(PadButton.Up, 0f, -1f), Triple(PadButton.Down, 0f, 1f), Triple(PadButton.Left, -1f, 0f), Triple(PadButton.Right, 1f, 0f))) {
            val c = plan.cross + Offset(dx * 13, dy * 13)
            val p = at(c - Offset(6.5f, 6.5f))
            val box = Size(13 * u, 13 * u)
            drawRoundRect(if (b in s.buttons) on else idle.copy(alpha = 0.25f), p, box, CornerRadius(3 * u))
            drawRoundRect(if (b in s.buttons) on else idle, p, box, CornerRadius(3 * u), Stroke(1.2f * u))
        }

        for ((b, dx, dy) in listOf(Triple(PadButton.South, 0f, 1f), Triple(PadButton.East, 1f, 0f), Triple(PadButton.West, -1f, 0f), Triple(PadButton.North, 0f, -1f))) {
            val c = plan.face + Offset(dx * 18, dy * 18)
            val pressed = b in s.buttons
            drawCircle(if (pressed) on else body, 9.5f * u, at(c))
            drawCircle(if (pressed) on else idle, 9.5f * u, at(c), style = Stroke(1.5f * u))
            val ink = if (pressed) onSign else idle
            if (family == PadFamily.PlayStation) shape(b, at(c), 4.2f * u, ink, 1.6f * u) else sign(text, family.sign(b), c, 11f, ink)
        }

        for ((b, o) in listOf(PadButton.Select to plan.select, PadButton.Start to plan.start)) {
            val p = at(o - Offset(5f, 3f))
            drawRoundRect(if (b in s.buttons) on else idle.copy(alpha = 0.25f), p, Size(10 * u, 6 * u), CornerRadius(3 * u))
            drawRoundRect(if (b in s.buttons) on else idle, p, Size(10 * u, 6 * u), CornerRadius(3 * u), Stroke(1.2f * u))
        }
        drawCircle(if (PadButton.Home in s.buttons) on else idle.copy(alpha = 0.25f), 7 * u, at(plan.home))
        drawCircle(if (PadButton.Home in s.buttons) on else idle, 7 * u, at(plan.home), style = Stroke(1.2f * u))
        if (family != PadFamily.PlayStation) {
            val p = at(Offset(145f, 93f))
            drawRoundRect(if (PadButton.Share in s.buttons) on else idle.copy(alpha = 0.25f), p, Size(10 * u, 6 * u), CornerRadius(3 * u))
            drawRoundRect(if (PadButton.Share in s.buttons) on else idle, p, Size(10 * u, 6 * u), CornerRadius(3 * u), Stroke(1.2f * u))
        }
    }
}

private data class Stick(val at: Offset, val x: Float, val y: Float, val button: PadButton)

/** [t] centred on [o], in the drawing's units. */
private fun DrawScope.sign(m: TextMeasurer, t: String, o: Offset, high: Float, color: Color) {
    val u = size.width / 300f
    val r = m.measure(t, TextStyle(color, TextUnit((high * u / density / fontScale), TextUnitType.Sp), FontWeight.SemiBold))
    drawText(r, topLeft = Offset(o.x * u - r.size.width / 2f, o.y * u - r.size.height / 2f))
}

/** The four signs of a PlayStation controller, drawn: a font's own are too uneven. */
private fun DrawScope.shape(b: PadButton, c: Offset, r: Float, ink: Color, w: Float) {
    when (b) {
        PadButton.South -> { drawLine(ink, c - Offset(r, r), c + Offset(r, r), w); drawLine(ink, c + Offset(-r, r), c + Offset(r, -r), w) }
        PadButton.East -> drawCircle(ink, r * 1.1f, c, style = Stroke(w))
        PadButton.West -> drawRect(ink, c - Offset(r, r), Size(2 * r, 2 * r), style = Stroke(w))
        else -> drawPath(Path().apply { moveTo(c.x, c.y - r * 1.2f); lineTo(c.x + r * 1.15f, c.y + r * 0.8f); lineTo(c.x - r * 1.15f, c.y + r * 0.8f); close() }, ink, style = Stroke(w))
    }
}
