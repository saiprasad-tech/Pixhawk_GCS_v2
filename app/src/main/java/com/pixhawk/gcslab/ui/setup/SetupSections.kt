package com.pixhawk.gcslab.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.components.NumberField
import com.pixhawk.gcslab.ui.components.ParamRow
import com.pixhawk.gcslab.ui.components.SectionCard
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.components.trimFloat
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.vehicle.BatteryChem
import com.pixhawk.gcslab.vehicle.ParamChange
import com.pixhawk.gcslab.vehicle.TuningPresets
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val fsActions = listOf(0 to "Disabled", 1 to "Land", 2 to "RTL", 3 to "SmartRTL or RTL", 4 to "SmartRTL or Land", 5 to "Terminate", 6 to "DO_LAND_START or RTL", 7 to "Brake or Land")
private val thrFs = listOf(0 to "Disabled", 1 to "Always RTL", 2 to "Continue mission in AUTO", 3 to "Always Land", 4 to "SmartRTL or RTL", 5 to "SmartRTL or Land", 6 to "DO_LAND_START or RTL", 7 to "Brake or Land")
private val gcsFs = listOf(0 to "Disabled", 1 to "RTL", 2 to "Continue mission in AUTO", 3 to "SmartRTL or RTL", 4 to "SmartRTL or Land", 5 to "Land", 6 to "DO_LAND_START or RTL", 7 to "Brake or Land")
private val fenceActions = listOf(0 to "Report only", 1 to "RTL or Land", 2 to "Always Land", 3 to "SmartRTL or RTL or Land", 4 to "Brake or Land", 5 to "SmartRTL or Land")

@Composable
fun FailsafeSection() {
    SectionCard("Radio failsafe") {
        ParamRow("FS_THR_ENABLE", "Action on RC loss", thrFs)
        ParamRow("FS_THR_VALUE", "Throttle PWM that means RC loss", unit = "PWM")
    }
    SectionCard("Battery failsafe") {
        ParamRow("BATT_LOW_VOLT", "Low voltage", unit = "V")
        ParamRow("BATT_LOW_MAH", "Low remaining capacity", unit = "mAh")
        ParamRow("BATT_FS_LOW_ACT", "Low action", fsActions)
        ParamRow("BATT_CRT_VOLT", "Critical voltage", unit = "V")
        ParamRow("BATT_FS_CRT_ACT", "Critical action", fsActions)
    }
    SectionCard("GCS & EKF failsafe") {
        ParamRow("FS_GCS_ENABLE", "Action on telemetry loss", gcsFs)
        ParamRow("FS_EKF_ACTION", "Action when the EKF is unhealthy", listOf(1 to "Land", 2 to "AltHold", 3 to "Land even in Stabilize"))
        ParamRow("FS_EKF_THRESH", "EKF variance threshold", unit = "")
    }
    SectionCard("Geofence & return") {
        ParamRow("FENCE_ENABLE", "Fence enabled", listOf(0 to "Off", 1 to "On"))
        ParamRow("FENCE_TYPE", "Fence types (bitmask)", listOf(1 to "Max altitude", 2 to "Circle", 3 to "Altitude + circle", 4 to "Polygon", 7 to "Altitude + circle + polygon", 15 to "All incl. min alt"))
        ParamRow("FENCE_ALT_MAX", "Maximum altitude", unit = "m")
        ParamRow("FENCE_RADIUS", "Circle radius", unit = "m")
        ParamRow("FENCE_ACTION", "Breach action", fenceActions)
        ParamRow("RTL_ALT", "RTL altitude", unit = "cm")
        ParamRow("RTL_SPEED", "RTL speed (0 = WPNAV_SPEED)", unit = "cm/s")
        ParamRow("LAND_SPEED", "Final landing speed", unit = "cm/s")
    }
}

@Composable
fun MotorTestSection() {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var throttle by remember { mutableFloatStateOf(10f) }
    var seconds by remember { mutableFloatStateOf(2f) }
    var count by remember { mutableIntStateOf(4) }
    SectionCard("Motor test", subtitle = "REMOVE ALL PROPELLERS FIRST. Motors are lettered clockwise from front-right (A, B, C, D…), as in Mission Planner.") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Throttle %", throttle, { throttle = it.coerceIn(0f, 30f) }, Modifier.width(120.dp))
            NumberField("Seconds", seconds, { seconds = it.coerceIn(0.5f, 10f) }, Modifier.width(120.dp))
            NumberField("Motors", count.toFloat(), { count = it.toInt().coerceIn(1, 12) }, Modifier.width(110.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (1..count).forEach { m ->
                OutlinedButton(enabled = s.heartbeatOk && !s.armed, onClick = {
                    Toaster.run("Motor ${'A' + (m - 1)}") { v.motorTest(m, throttle, seconds) }
                }) { Text("${'A' + (m - 1)}") }
            }
        }
        Button(
            enabled = s.heartbeatOk && !s.armed,
            colors = ButtonDefaults.buttonColors(containerColor = GcsColors.Warn),
            onClick = { Toaster.run("All motors in sequence") { v.motorTest(1, throttle, seconds, count) } },
        ) { Text("Test all in sequence") }
        Text("Check each motor spins in the right direction for your frame diagram. Swap any two ESC wires to reverse a motor.", fontSize = 13.sp, color = GcsColors.TextDim)
    }
}

@Composable
fun TuningSection() {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val params by v.params.params.collectAsStateWithLifecycle()
    var prop by remember { mutableFloatStateOf(10f) }
    var cells by remember { mutableIntStateOf(4) }
    var chem by remember { mutableStateOf(BatteryChem.LIPO) }
    var hoverFreq by remember { mutableFloatStateOf(80f) }

    SectionCard(
        "1 · Pixhawk 2.4.8 precision baseline",
        subtitle = "Board settings for the F427 + MPU6000: EKF3 only, fast IMU sampling, safe loop rate, fences and failsafes.",
    ) { ChangeTable(TuningPresets.pixhawk248Baseline(), params) }

    SectionCard("2 · Initial tune from your airframe", subtitle = "Same maths as Mission Planner's Initial Parameters. Fly AUTOTUNE afterwards.") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Prop size (in)", prop, { prop = it.coerceIn(3f, 40f) }, Modifier.width(140.dp))
            NumberField("Cells (S)", cells.toFloat(), { cells = it.toInt().coerceIn(1, 14) }, Modifier.width(110.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BatteryChem.entries.forEach { c -> FilterChip(selected = chem == c, onClick = { chem = c }, label = { Text(c.label) }) }
        }
        ChangeTable(TuningPresets.initialTune(prop, cells, chem), params)
    }

    SectionCard(
        "3 · Harmonic notch (motor-noise filter)",
        subtitle = "Hover 1–2 min with INS_LOG_BAT_MASK=1, download the log (Tools), open it in Mission Planner's FFT, and enter the main noise peak here.",
    ) {
        val hover = params["MOT_THST_HOVER"]?.value ?: 0.35f
        NumberField("Noise peak at hover (Hz)", hoverFreq, { hoverFreq = it.coerceIn(10f, 500f) }, Modifier.width(220.dp))
        Text("Hover throttle (learned): %.2f".format(hover), fontSize = 13.sp, color = GcsColors.TextDim)
        if (params["INS_HNTCH_ENABLE"]?.value != 1f) {
            val scope = rememberCoroutineScope()
            Button(enabled = s.heartbeatOk, onClick = {
                scope.launch {
                    v.params.set("INS_HNTCH_ENABLE", 1f)
                    delay(500)
                    v.params.downloadAll()
                    Toaster.show("Notch enabled — parameters reloading; then apply the values below")
                }
            }) { Text("Enable harmonic notch") }
        } else ChangeTable(TuningPresets.harmonicNotch(hoverFreq, hover), params)
    }

    SectionCard("4 · AUTOTUNE", subtitle = "Calm day, open area, LOITER-capable GPS lock. Switch into AUTOTUNE in ALT_HOLD/LOITER and let it twitch each axis (5–10 min per axis). Land and disarm WITHOUT leaving AUTOTUNE to save the gains.") {
        ParamRow("AUTOTUNE_AXES", "Axes to tune", listOf(7 to "Roll + Pitch + Yaw", 3 to "Roll + Pitch", 1 to "Roll", 2 to "Pitch", 4 to "Yaw"))
        ParamRow("AUTOTUNE_AGGR", "Aggressiveness (0.05 soft – 0.10 crisp)", unit = "")
    }

    SectionCard("5 · Altitude hold from hover throttle", subtitle = "After a few hovers MOT_THST_HOVER is learned; use it to set the vertical controller.") {
        val hover = params["MOT_THST_HOVER"]?.value ?: 0.35f
        ChangeTable(TuningPresets.altitudeFromHover(hover), params)
    }

    SectionCard("Position-hold tuning (manual)") {
        ParamRow("PSC_POSXY_P", "Horizontal position P", unit = "")
        ParamRow("PSC_VELXY_P", "Horizontal velocity P", unit = "")
        ParamRow("PSC_VELXY_I", "Horizontal velocity I", unit = "")
        ParamRow("LOIT_SPEED", "Max LOITER speed", unit = "cm/s")
        ParamRow("LOIT_BRK_ACCEL", "LOITER braking accel", unit = "cm/s²")
        ParamRow("WPNAV_SPEED", "Waypoint speed", unit = "cm/s")
        ParamRow("WPNAV_RADIUS", "Waypoint radius", unit = "cm")
    }
}

/** Proposed changes vs current values with per-row selection and a single Apply. */
@Composable
private fun ChangeTable(changes: List<ParamChange>, params: Map<String, com.pixhawk.gcslab.vehicle.Parameter>) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Presets use classic names and units; on ArduPilot 4.7+ some live under new names (ParamCompat).
    fun current(c: ParamChange) = com.pixhawk.gcslab.vehicle.ParamCompat.classicValue(c.name, params)
    val selected = remember(changes) { mutableStateOf(changes.filter { c -> current(c)?.let { kotlin.math.abs(it - c.value) > 1e-4f * maxOf(1f, kotlin.math.abs(c.value)) } ?: false }.map { it.name }.toSet()) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        changes.forEach { c ->
            val cur = current(c)
            val differs = cur != null && kotlin.math.abs(cur - c.value) > 1e-4f * maxOf(1f, kotlin.math.abs(c.value))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = c.name in selected.value, enabled = cur != null,
                    onCheckedChange = { on -> selected.value = if (on) selected.value + c.name else selected.value - c.name },
                )
                Column(Modifier.weight(1f)) {
                    Text(c.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(c.why, fontSize = 11.sp, color = GcsColors.TextDim)
                }
                Text(
                    (cur?.let { trimFloat(it) } ?: "n/a") + " → " + trimFloat(c.value), fontSize = 12.sp,
                    color = if (cur == null) GcsColors.TextDim else if (differs) GcsColors.Warn else GcsColors.Good,
                )
            }
        }
        progress?.let { (d, t) -> LinearProgressIndicator(progress = { d.toFloat() / t }, modifier = Modifier.fillMaxWidth()) }
        Button(
            enabled = s.heartbeatOk && selected.value.isNotEmpty() && progress == null,
            onClick = {
                scope.launch {
                    val values = changes.filter { it.name in selected.value }.associate { it.name to it.value }
                    val failed = v.params.setAll(values) { d, t -> progress = d to t }
                    progress = null
                    Toaster.show(if (failed.isEmpty()) "Applied ${values.size} parameters" else "Not confirmed: ${failed.joinToString()}")
                }
            },
        ) { Text("Apply ${selected.value.size} selected") }
    }
}

@Composable
fun HealthSection() {
    val app = GcsApp.instance
    val s by app.vehicle.ui.collectAsStateWithLifecycle()
    val link by app.connection.stats.collectAsStateWithLifecycle()
    SectionCard("Vibration", subtitle = "m/s/s. Below 15 is excellent, above 30 hurts position hold, above 60 is dangerous. Clipping should stay at 0.") {
        Bar("X", s.vibration.first, 60f, 30f, 60f)
        Bar("Y", s.vibration.second, 60f, 30f, 60f)
        Bar("Z", s.vibration.third, 60f, 30f, 60f)
        Text("Clipping: ${s.clipping.first} / ${s.clipping.second} / ${s.clipping.third}", fontSize = 13.sp,
            color = if (s.clipping.first + s.clipping.second + s.clipping.third > 0) GcsColors.Bad else GcsColors.Good)
    }
    SectionCard("EKF", subtitle = "Variances: below 0.5 good, 0.5–0.8 caution, above 0.8 the EKF failsafe may trigger.") {
        Bar("Velocity", s.ekfVelVar, 1f, 0.5f, 0.8f)
        Bar("Pos horiz", s.ekfPosHorizVar, 1f, 0.5f, 0.8f)
        Bar("Pos vert", s.ekfPosVertVar, 1f, 0.5f, 0.8f)
        Bar("Compass", s.ekfCompassVar, 1f, 0.5f, 0.8f)
        Bar("Terrain", s.ekfTerrainVar, 1f, 0.5f, 0.8f)
        val flags = listOf(1 to "attitude", 2 to "vel horiz", 4 to "vel vert", 8 to "pos horiz rel", 16 to "pos horiz abs", 32 to "pos vert abs", 128 to "const pos mode", 1024 to "GPS glitch")
        Text(flags.filter { s.ekfFlags and it.first != 0 }.joinToString { it.second }.ifEmpty { "no flags" }, fontSize = 12.sp, color = GcsColors.TextDim)
    }
    SectionCard("Power & link") {
        Text("Battery %.2f V · %.1f A · %d%% · %d mAh used".format(s.batteryVoltage, s.batteryCurrent, s.batteryRemaining, s.batteryConsumedMah))
        if (s.cellVoltages.size > 1) Text("Cells: " + s.cellVoltages.joinToString { "%.2f".format(it) }, fontSize = 13.sp)
        Text("CPU load ${s.cpuLoad}%", fontSize = 13.sp, color = if (s.cpuLoad > 80) GcsColors.Bad else GcsColors.TextDim)
        Text("Link: ${link.rxPackets} packets, %.1f%% loss, %d B/s, %d CRC errors".format(link.lossPercent, link.rxBytesPerSec, link.crcErrors), fontSize = 13.sp)
    }
}

@Composable
private fun Bar(label: String, value: Float, max: Float, warn: Float, bad: Float) {
    val color = when { value >= bad -> GcsColors.Bad; value >= warn -> GcsColors.Warn; else -> GcsColors.Good }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(80.dp), fontSize = 13.sp)
        Box(Modifier.weight(1f).height(12.dp).background(GcsColors.SurfaceHigh, RoundedCornerShape(4.dp))) {
            Box(Modifier.fillMaxWidth((value / max).coerceIn(0f, 1f)).height(12.dp).background(color, RoundedCornerShape(4.dp)))
        }
        Text("  %.2f".format(value), Modifier.width(64.dp), fontSize = 12.sp)
    }
}
