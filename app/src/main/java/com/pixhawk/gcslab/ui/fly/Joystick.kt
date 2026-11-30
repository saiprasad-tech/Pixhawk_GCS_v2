package com.pixhawk.gcslab.ui.fly

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * On-screen stick. Reports x,y in -1..1 (y up = +1). When [springY] is false the vertical axis
 * stays where it is released (throttle stick); otherwise both axes re-centre.
 */
@Composable
fun VirtualStick(
    modifier: Modifier = Modifier,
    size: Dp = 150.dp,
    springY: Boolean = true,
    initialY: Float = 0f,
    onChange: (x: Float, y: Float) -> Unit,
) {
    var knob by remember { mutableStateOf(Offset(0f, -initialY)) }
    Canvas(
        modifier
            .size(size)
            .pointerInput(springY) {
                val radius = this.size.width / 2f
                detectDragGestures(
                    onDragEnd = {
                        // Throttle stick: stays put, but snaps to exact centre (hold altitude) near the middle.
                        knob = if (springY) Offset.Zero else Offset(0f, if (kotlin.math.abs(knob.y) < 0.12f) 0f else knob.y)
                        onChange(knob.x, -knob.y)
                    },
                ) { change, drag ->
                    change.consume()
                    val nx = (knob.x + drag.x / radius).coerceIn(-1f, 1f)
                    val ny = (knob.y + drag.y / radius).coerceIn(-1f, 1f)
                    knob = Offset(nx, ny)
                    onChange(nx, -ny)
                }
            }
    ) {
        val r = this.size.width / 2f
        val c = Offset(r, r)
        drawCircle(Color(0x660B1220), r, c)
        drawCircle(Color.White.copy(alpha = 0.5f), r - 2, c, style = Stroke(3f))
        drawLine(Color.White.copy(alpha = 0.25f), Offset(c.x, 8f), Offset(c.x, this.size.height - 8f))
        drawLine(Color.White.copy(alpha = 0.25f), Offset(8f, c.y), Offset(this.size.width - 8f, c.y))
        drawCircle(Color(0xFF38BDF8), r * 0.28f, Offset(c.x + knob.x * r * 0.72f, c.y + knob.y * r * 0.72f))
    }
}
