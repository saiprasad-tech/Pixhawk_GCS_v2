package com.pixhawk.gcslab.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pixhawk.gcslab.ui.theme.GcsColors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Top-down quadcopter illustration for the home screen. Props spin when [spinning] (armed).
 * Drawn entirely in code — an original, generic X-frame design.
 */
@Composable
fun DroneIllustration(modifier: Modifier = Modifier, spinning: Boolean = false, accent: Color = GcsColors.Accent) {
    val t = rememberInfiniteTransition(label = "props")
    val angle by t.animateFloat(
        0f, 360f, infiniteRepeatable(tween(if (spinning) 260 else 9000, easing = LinearEasing), RepeatMode.Restart), label = "angle",
    )
    Canvas(modifier) {
        val c = center
        val s = min(size.width, size.height)
        // soft glow
        drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = 0.28f), Color.Transparent), c, s * 0.62f), s * 0.62f, c)
        val armLen = s * 0.34f
        val motors = listOf(-45f, 45f, 135f, -135f).map { a ->
            val r = Math.toRadians((a - 90).toDouble())
            Offset(c.x + (armLen * cos(r)).toFloat(), c.y + (armLen * sin(r)).toFloat())
        }
        // arms
        motors.forEach { m ->
            drawLine(Color(0xFF2B2E36), c, m, strokeWidth = s * 0.055f, cap = StrokeCap.Round)
            drawLine(Color(0xFF3C404B), c, m, strokeWidth = s * 0.022f, cap = StrokeCap.Round)
        }
        // rotor discs + blades
        motors.forEachIndexed { i, m ->
            val rr = s * 0.17f
            drawCircle(Color.White.copy(alpha = 0.05f), rr, m)
            drawCircle(Color.White.copy(alpha = 0.14f), rr, m, style = Stroke(1.2f))
            val dir = if (i % 2 == 0) 1f else -1f
            rotate(angle * dir + i * 40f, m) {
                for (b in 0 until 2) rotate(b * 180f, m) {
                    drawRoundRect(
                        Color.White.copy(alpha = if (spinning) 0.25f else 0.75f),
                        topLeft = Offset(m.x - rr * 0.92f, m.y - s * 0.012f), size = Size(rr * 0.92f, s * 0.024f),
                        cornerRadius = CornerRadius(s * 0.012f),
                    )
                }
            }
            drawCircle(Color(0xFF15171C), s * 0.035f, m)
            drawCircle(Color(0xFF9AA0AC), s * 0.014f, m)
            // nav LEDs: front green/red, rear white
            val led = when (i) { 0 -> GcsColors.Bad; 1 -> GcsColors.Good; else -> Color.White }
            val dirOut = Offset(m.x - c.x, m.y - c.y)
            drawCircle(led.copy(alpha = 0.9f), s * 0.011f, Offset(c.x + dirOut.x * 0.72f, c.y + dirOut.y * 0.72f))
        }
        // body
        val bw = s * 0.20f; val bh = s * 0.30f
        drawRoundRect(
            Brush.verticalGradient(listOf(Color(0xFF3A3E48), Color(0xFF1C1E24)), startY = c.y - bh / 2, endY = c.y + bh / 2),
            topLeft = Offset(c.x - bw / 2, c.y - bh / 2), size = Size(bw, bh), cornerRadius = CornerRadius(bw * 0.42f),
        )
        drawRoundRect(Color.White.copy(alpha = 0.10f), topLeft = Offset(c.x - bw / 2, c.y - bh / 2), size = Size(bw, bh), cornerRadius = CornerRadius(bw * 0.42f), style = Stroke(1.5f))
        // GPS puck + front camera
        drawCircle(Color(0xFF0F1115), bw * 0.26f, Offset(c.x, c.y + bh * 0.12f))
        drawCircle(accent.copy(alpha = 0.85f), bw * 0.10f, Offset(c.x, c.y + bh * 0.12f))
        drawRoundRect(Color(0xFF0A0B0E), topLeft = Offset(c.x - bw * 0.22f, c.y - bh * 0.56f), size = Size(bw * 0.44f, bh * 0.18f), cornerRadius = CornerRadius(bw * 0.1f))
        drawCircle(Color(0xFF4A90E2).copy(alpha = 0.7f), bw * 0.07f, Offset(c.x, c.y - bh * 0.47f))
    }
}

/**
 * Combined attitude + heading ball: horizon tilts with roll and moves with pitch, the outer ring
 * is a compass that rotates with heading, the green dot points home.
 */
@Composable
fun AttitudeBall(rollRad: Float, pitchRad: Float, headingDeg: Float, homeBearingDeg: Float?, size: Dp = 76.dp, modifier: Modifier = Modifier) {
    val rollDeg = Math.toDegrees(rollRad.toDouble()).toFloat()
    val pitchDeg = Math.toDegrees(pitchRad.toDouble()).toFloat().coerceIn(-45f, 45f)
    Canvas(modifier.size(size)) {
        val c = center
        val r = this.size.minDimension / 2
        val inner = r * 0.74f
        drawCircle(Color(0x99000000), r, c)
        // horizon inside the inner disc
        val clip = Path().apply { addOval(Rect(c.x - inner, c.y - inner, c.x + inner, c.y + inner)) }
        clipPath(clip) {
            rotate(-rollDeg, c) {
                translate(top = pitchDeg / 45f * inner) {
                    drawRect(GcsColors.Sky.copy(alpha = 0.75f), Offset(c.x - r * 2, c.y - r * 3), Size(r * 4, r * 3))
                    drawRect(GcsColors.Ground.copy(alpha = 0.75f), Offset(c.x - r * 2, c.y), Size(r * 4, r * 3))
                    drawLine(Color.White, Offset(c.x - r * 2, c.y), Offset(c.x + r * 2, c.y), 1.5f)
                }
            }
        }
        drawCircle(Color.White.copy(alpha = 0.25f), inner, c, style = Stroke(1f))
        // aircraft reference
        drawLine(GcsColors.Warn, Offset(c.x - inner * 0.55f, c.y), Offset(c.x - inner * 0.18f, c.y), 3f, StrokeCap.Round)
        drawLine(GcsColors.Warn, Offset(c.x + inner * 0.18f, c.y), Offset(c.x + inner * 0.55f, c.y), 3f, StrokeCap.Round)
        drawCircle(GcsColors.Warn, 2.5f, c)
        // compass ring rotating with heading
        rotate(-headingDeg, c) {
            for (d in 0 until 360 step 30) {
                val a = Math.toRadians((d - 90).toDouble())
                val len = if (d % 90 == 0) r * 0.14f else r * 0.07f
                drawLine(
                    if (d == 0) GcsColors.Bad else Color.White.copy(alpha = 0.7f),
                    Offset(c.x + ((r - 2) * cos(a)).toFloat(), c.y + ((r - 2) * sin(a)).toFloat()),
                    Offset(c.x + ((r - 2 - len) * cos(a)).toFloat(), c.y + ((r - 2 - len) * sin(a)).toFloat()),
                    if (d % 90 == 0) 2.5f else 1.2f,
                )
            }
            if (homeBearingDeg != null) {
                val a = Math.toRadians((homeBearingDeg - 90).toDouble())
                drawCircle(GcsColors.Good, r * 0.07f, Offset(c.x + ((r * 0.87f) * cos(a)).toFloat(), c.y + ((r * 0.87f) * sin(a)).toFloat()))
            }
        }
        // heading caret at top
        drawPath(Path().apply {
            moveTo(c.x, c.y - r - 1); lineTo(c.x - r * 0.08f, c.y - r * 0.82f); lineTo(c.x + r * 0.08f, c.y - r * 0.82f); close()
        }, Color.White)
    }
}
