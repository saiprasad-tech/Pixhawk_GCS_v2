package com.pixhawk.gcslab.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.components.ConfirmDialog
import com.pixhawk.gcslab.ui.components.ParamRow
import com.pixhawk.gcslab.ui.components.SectionCard
import com.pixhawk.gcslab.ui.components.StatusDot
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.vehicle.CalKind
import com.pixhawk.gcslab.vehicle.Firmware
import com.pixhawk.gcslab.vehicle.FlightModes
import kotlinx.coroutines.launch

private val tabs = listOf("Summary", "Calibration", "Radio", "Flight modes", "Failsafe", "Motors", "Tuning", "Health")

@Composable
fun SetupScreen() {
    var tab by remember { mutableIntStateOf(0) }
    val s by GcsApp.instance.vehicle.ui.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        com.pixhawk.gcslab.ui.components.PillTabs(tabs, tab, onSelect = { tab = it }, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        if (!s.heartbeatOk) {
            Text(
                "Connect to a vehicle to use setup.", color = GcsColors.Warn,
                modifier = Modifier.fillMaxWidth().background(GcsColors.SurfaceHigh).padding(10.dp),
            )
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (tab) {
                0 -> SummarySection()
                1 -> CalibrationSection()
                2 -> RadioSection()
                3 -> FlightModesSection()
                4 -> FailsafeSection()
                5 -> MotorTestSection()
                6 -> TuningSection()
                7 -> HealthSection()
            }
        }
    }
}

private val sensorBits = listOf(
    1L to "Gyroscope", 2L to "Accelerometer", 4L to "Compass", 8L to "Barometer", 32L to "GPS",
    65536L to "RC receiver", 131072L to "Gyro 2", 262144L to "Accel 2", 524288L to "Compass 2",
    (1L shl 21) to "AHRS / EKF", (1L shl 24) to "Logging", (1L shl 25) to "Battery", (1L shl 28) to "Pre-arm checks",
)

@Composable
private fun SummarySection() {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val dl by v.params.download.collectAsStateWithLifecycle()
    val params by v.params.params.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirmReboot by remember { mutableStateOf(false) }

    SectionCard("Vehicle") {
        Text("${s.firmware.label} ${s.firmwareVersion}".trim())
        Text("System ID ${s.systemId} · MAV_TYPE ${s.mavType} · frame class ${params["FRAME_CLASS"]?.display ?: "?"} type ${params["FRAME_TYPE"]?.display ?: "?"}", color = GcsColors.TextDim, fontSize = 13.sp)
        if (dl.inProgress) {
            Text("Downloading parameters ${dl.received}/${dl.total}", fontSize = 13.sp)
            LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
        } else Text(
            if (dl.complete) "${params.size} parameters loaded" else dl.error ?: "Parameters not loaded",
            fontSize = 13.sp, color = if (dl.complete) GcsColors.Good else GcsColors.TextDim,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { v.params.downloadAll() }, enabled = s.heartbeatOk) { Text("Reload parameters") }
            OutlinedButton(onClick = { confirmReboot = true }, enabled = s.heartbeatOk && !s.armed) { Text("Reboot autopilot") }
        }
    }
    SectionCard("Sensors", subtitle = "From SYS_STATUS. Red = present and enabled but unhealthy.") {
        sensorBits.filter { (bit, _) -> s.sensorsPresent and bit != 0L }.forEach { (bit, name) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(when {
                    s.sensorsEnabled and bit == 0L -> GcsColors.TextDim
                    s.sensorsHealth and bit != 0L -> GcsColors.Good
                    else -> GcsColors.Bad
                })
                Text("  $name", fontSize = 14.sp)
            }
        }
        if (s.sensorsPresent == 0L) Text("No sensor report yet", color = GcsColors.TextDim)
    }
    SectionCard("GPS") {
        Text("${s.gpsFixName} · ${s.satellites} satellites · HDOP %.2f".format(s.hdop))
        Text(
            when {
                s.gpsFix >= 6 -> "RTK fixed: centimetre-level position."
                s.gpsFix == 5 -> "RTK float: decimetre-level, waiting for fixed solution."
                s.gpsFix >= 3 && s.hdop <= 1.2f -> "Good 3D fix for precise hover."
                s.gpsFix >= 3 -> "3D fix but HDOP is high — wait for more satellites before flying precision missions."
                else -> "No usable fix."
            }, fontSize = 13.sp, color = GcsColors.TextDim,
        )
    }
    if (confirmReboot) ConfirmDialog("Reboot autopilot", "The link will drop for a few seconds.", "Reboot", danger = true,
        onConfirm = { Toaster.run("Reboot") { v.reboot() } }, onDismiss = { confirmReboot = false })
}

@Composable
private fun CalibrationSection() {
    val v = GcsApp.instance.vehicle
    val cal by v.calibration.state.collectAsStateWithLifecycle()
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val busy = cal.running

    SectionCard("Sensor calibration", subtitle = "Disarm and keep the vehicle still. Reboot after accelerometer or compass calibration.") {
        CalKind.entries.forEach { k ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(k.label, Modifier.weight(1f))
                Button(onClick = { v.calibration.start(k) }, enabled = s.heartbeatOk && !s.armed && !busy) { Text("Start") }
            }
        }
    }
    if (cal.kind != null) SectionCard(cal.kind!!.label) {
        if (cal.kind == CalKind.ACCEL && cal.running) {
            Text("Place the vehicle ${cal.accelPositionName}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GcsColors.Accent)
            Text("Hold it still, then press the button.", color = GcsColors.TextDim)
            Button(onClick = { v.calibration.confirmAccelPosition() }, enabled = cal.accelPosition in 1..6) { Text("Vehicle is in position") }
        }
        if (cal.kind == CalKind.COMPASS) {
            Text("Rotate the vehicle so each side points down in turn (like Mission Planner's 'dance').", color = GcsColors.TextDim, fontSize = 13.sp)
            cal.compassProgress.toSortedMap().forEach { (id, pct) ->
                Text("Compass ${id + 1}: $pct%")
                LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
            }
            cal.compassReports.values.forEach { r ->
                Text("Compass ${r.compassId + 1}: ${r.statusText}, fitness %.1f, offsets %.0f/%.0f/%.0f".format(r.fitness, r.offsets.first, r.offsets.second, r.offsets.third), fontSize = 13.sp)
            }
            if (!cal.running && cal.success == true) OutlinedButton(onClick = { v.calibration.acceptCompass() }) { Text("Accept (if not auto-saved)") }
        }
        if (cal.running && cal.kind !in setOf(CalKind.ACCEL, CalKind.COMPASS)) Text("Calibrating…")
        cal.result?.let { Text(it, color = if (cal.success == true) GcsColors.Good else GcsColors.Bad, fontWeight = FontWeight.SemiBold) }
        if (cal.log.isNotEmpty()) Text(cal.log.takeLast(6).joinToString("\n"), fontSize = 12.sp, color = GcsColors.TextDim)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (cal.running) OutlinedButton(onClick = { v.calibration.cancel() }) { Text("Cancel") }
            else OutlinedButton(onClick = { v.calibration.dismiss() }) { Text("Close") }
            if (!cal.running && cal.success == true && cal.kind in setOf(CalKind.ACCEL, CalKind.COMPASS)) {
                Button(onClick = { Toaster.run("Reboot") { v.reboot() } }) { Text("Reboot now") }
            }
        }
    }
    SectionCard("Large-vehicle compass calibration", subtitle = "Point the vehicle's nose at a known heading (with GPS lock) instead of rotating it.") {
        var heading by remember { mutableStateOf(0f) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.pixhawk.gcslab.ui.components.NumberField("Heading (°)", heading, { heading = it }, Modifier.width(140.dp))
            Button(onClick = { v.calibration.fixedYawCompassCal(heading) }, enabled = s.heartbeatOk && s.gpsFix >= 3 && !busy) { Text("Calibrate") }
        }
    }
}

@Composable
private fun RadioSection() {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var calibrating by remember { mutableStateOf(false) }
    val mins = remember { mutableStateMapOf<Int, Int>() }
    val maxs = remember { mutableStateMapOf<Int, Int>() }
    androidx.compose.runtime.LaunchedEffect(s.rcChannels, calibrating) {
        if (calibrating) s.rcChannels.forEachIndexed { i, pwm ->
            if (pwm in 800..2200) {
                mins[i] = minOf(mins[i] ?: pwm, pwm); maxs[i] = maxOf(maxs[i] ?: pwm, pwm)
            }
        }
    }
    SectionCard("RC channels", subtitle = "Live PWM from RC_CHANNELS. Move every stick and switch to see them respond.") {
        if (s.rcChannels.isEmpty()) Text("No RC data", color = GcsColors.TextDim)
        s.rcChannels.forEachIndexed { i, pwm ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("CH${i + 1}", Modifier.width(48.dp), fontSize = 13.sp)
                Box(Modifier.weight(1f).height(14.dp).background(GcsColors.SurfaceHigh, RoundedCornerShape(4.dp))) {
                    val frac = ((pwm - 900f) / 1200f).coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth(frac).height(14.dp).background(GcsColors.Accent, RoundedCornerShape(4.dp)))
                }
                Text(" $pwm" + if (calibrating && mins[i] != null) "  [${mins[i]}–${maxs[i]}]" else "", Modifier.width(140.dp), fontSize = 12.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!calibrating) Button(onClick = { mins.clear(); maxs.clear(); calibrating = true }, enabled = s.heartbeatOk && s.rcChannels.isNotEmpty()) { Text("Calibrate radio") }
            else {
                Button(onClick = {
                    calibrating = false
                    scope.launch {
                        val values = LinkedHashMap<String, Float>()
                        for (i in 0 until minOf(8, s.rcChannels.size)) {
                            val lo = mins[i] ?: continue; val hi = maxs[i] ?: continue
                            if (hi - lo < 300) continue
                            val ch = i + 1
                            values["RC${ch}_MIN"] = lo.toFloat(); values["RC${ch}_MAX"] = hi.toFloat()
                            val thrCh = v.params.value("RCMAP_THROTTLE")?.toInt() ?: 3
                            values["RC${ch}_TRIM"] = if (ch == thrCh) lo.toFloat() else s.rcChannels[i].coerceIn(lo, hi).toFloat()
                        }
                        val failed = v.params.setAll(values)
                        Toaster.show(if (failed.isEmpty()) "Radio calibration saved (${values.size} params)" else "Not confirmed: ${failed.joinToString()}")
                    }
                }) { Text("Finish & save") }
                OutlinedButton(onClick = { calibrating = false }) { Text("Cancel") }
            }
        }
        if (calibrating) Text("Move all sticks to their extremes, centre roll/pitch/yaw, throttle down, then press Finish.", fontSize = 13.sp, color = GcsColors.Warn)
    }
}

@Composable
private fun FlightModesSection() {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val params by v.params.params.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val rover = s.firmware == Firmware.ARDUROVER
    val prefix = if (rover) "MODE" else "FLTMODE"
    val chParam = if (rover) "MODE_CH" else "FLTMODE_CH"
    val ch = params[chParam]?.value?.toInt() ?: if (s.firmware == Firmware.ARDUPLANE) 8 else 5
    val pwm = s.rcChannels.getOrNull(ch - 1) ?: 0
    val activeSlot = when {
        pwm == 0 -> 0; pwm <= 1230 -> 1; pwm <= 1360 -> 2; pwm <= 1490 -> 3; pwm <= 1620 -> 4; pwm <= 1749 -> 5; else -> 6
    }
    val modes = FlightModes.modesFor(s.firmware)
    SectionCard("Flight mode switch", subtitle = "Channel $ch · PWM $pwm · active slot $activeSlot") {
        ParamRow(chParam, "Mode switch channel", (1..16).map { it to "Channel $it" })
        for (slot in 1..6) {
            val name = "$prefix$slot"
            val current = params[name]
            var menu by remember { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth().background(if (slot == activeSlot) GcsColors.SurfaceHigh else Color.Transparent, RoundedCornerShape(8.dp)).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Mode $slot", Modifier.weight(1f), fontWeight = if (slot == activeSlot) FontWeight.Bold else FontWeight.Normal)
                Box {
                    OutlinedButton(onClick = { menu = true }, enabled = current != null) {
                        Text(current?.let { FlightModes.name(s.firmware, it.value.toLong()) } ?: "—")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        modes.forEach { m ->
                            DropdownMenuItem(text = { Text(m.name) }, onClick = {
                                menu = false
                                scope.launch { if (v.params.set(name, m.customMode.toFloat()) == null) Toaster.show("$name not confirmed") }
                            })
                        }
                    }
                }
            }
        }
    }
    SectionCard("Precision tip") {
        Text(
            "For precise, stable flight keep LOITER or POSHOLD on an easy switch position, put ALT_HOLD next to it as a GPS-free fallback, " +
                "and RTL on its own switch. Assign AUTOTUNE to a slot while tuning, then remove it.",
            fontSize = 13.sp, color = GcsColors.TextDim,
        )
    }
}
