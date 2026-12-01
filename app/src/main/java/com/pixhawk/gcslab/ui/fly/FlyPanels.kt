package com.pixhawk.gcslab.ui.fly

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.outlined.FlightLand
import androidx.compose.material.icons.outlined.FlightTakeoff
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.NearMe
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.Dest
import com.pixhawk.gcslab.ui.SafeInsets
import com.pixhawk.gcslab.ui.components.HSpace
import com.pixhawk.gcslab.ui.components.LabeledSwitch
import com.pixhawk.gcslab.ui.components.NavRow
import com.pixhawk.gcslab.ui.components.ParamRow
import com.pixhawk.gcslab.ui.components.RoundIconButton
import com.pixhawk.gcslab.ui.components.SlideToConfirm
import com.pixhawk.gcslab.ui.components.StatusDot
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.components.VSpace
import com.pixhawk.gcslab.ui.components.glass
import com.pixhawk.gcslab.ui.map.MapSources
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.ui.theme.GcsType
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.FlightModes
import com.pixhawk.gcslab.mission.MissionStats

@Composable
fun BoxScope.FlySheets(
    sheet: FlySheet?,
    onDismiss: () -> Unit,
    onOpen: (Dest) -> Unit,
    onSheet: (FlySheet) -> Unit,
    onGuidedTarget: (Pair<Double, Double>?) -> Unit,
) {
    val noRipple = remember { MutableInteractionSource() }
    AnimatedVisibility(sheet != null, enter = fadeIn(), exit = fadeOut()) {
        Box(Modifier.fillMaxSize().background(Color(0x8C000000)).clickable(noRipple, null, onClick = onDismiss))
    }
    val side = sheet == FlySheet.Checklist || sheet == FlySheet.Settings
    AnimatedVisibility(
        sheet != null && side, modifier = Modifier.align(Alignment.CenterEnd),
        enter = slideInHorizontally { it } + fadeIn(), exit = slideOutHorizontally { it } + fadeOut(),
    ) {
        SidePanel(if (sheet == FlySheet.Checklist) "Aircraft status" else "Quick settings", onDismiss) {
            if (sheet == FlySheet.Checklist) ChecklistContent() else QuickSettings(onOpen)
        }
    }
    AnimatedVisibility(
        sheet != null && !side, modifier = Modifier.align(Alignment.Center),
        enter = fadeIn() + scaleIn(initialScale = 0.94f), exit = fadeOut() + scaleOut(targetScale = 0.96f),
    ) {
        when (val sh = sheet) {
            FlySheet.Takeoff -> TakeoffCard(onDismiss, onArmOnly = { onSheet(FlySheet.Arm) })
            FlySheet.Land -> LandCard(onDismiss)
            FlySheet.Rth -> RthCard(onDismiss)
            FlySheet.Mission -> MissionCard(onDismiss)
            FlySheet.Arm -> ArmCard(onDismiss)
            FlySheet.Disarm -> DisarmCard(onDismiss)
            FlySheet.Modes -> ModesCard(onDismiss)
            is FlySheet.GoTo -> GoToCard(sh, onDismiss, onGuidedTarget)
            else -> Box(Modifier.size(1.dp))
        }
    }
}

// ------------------------------------------------------------------ containers

@Composable
private fun CenterCard(width: Dp = 400.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.windowInsetsPadding(SafeInsets).width(width).glass(RoundedCornerShape(24.dp), strong = true)
            .clickable(remember { MutableInteractionSource() }, null) {}.padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

@Composable
private fun SidePanel(title: String, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxHeight().width(380.dp).background(GcsColors.GlassStrong)
            .clickable(remember { MutableInteractionSource() }, null) {}
            .windowInsetsPadding(SafeInsets).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = GcsType.Title, modifier = Modifier.weight(1f))
            RoundIconButton(Icons.Filled.Close, "Close", size = 32.dp, onClick = onClose)
        }
        VSpace(10)
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun ActionHeader(icon: ImageVector, tint: Color, title: String, body: String) {
    Box(Modifier.size(56.dp).clip(CircleShape).background(tint.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(28.dp))
    }
    VSpace(10)
    Text(title, style = GcsType.Title.copy(fontSize = 19.sp))
    VSpace(4)
    Text(body, style = GcsType.Caption.copy(fontSize = 13.sp), textAlign = TextAlign.Center)
    VSpace(14)
}

@Composable
private fun AltitudeStepper(value: Float, onChange: (Float) -> Unit, min: Float = 2f, max: Float = 120f, step: Float = 5f) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RoundIconButton(Icons.Filled.Remove, "Lower", size = 38.dp) { onChange((value - step).coerceIn(min, max)) }
        Text("%.0f".format(value), style = GcsType.Number.copy(fontSize = 34.sp), modifier = Modifier.width(96.dp), textAlign = TextAlign.Center)
        RoundIconButton(Icons.Filled.Add, "Higher", size = 38.dp) { onChange((value + step).coerceIn(min, max)) }
    }
    Text("metres above home", style = GcsType.Label)
    VSpace(14)
}

// ------------------------------------------------------------------ action cards

@Composable
private fun TakeoffCard(onDismiss: () -> Unit, onArmOnly: () -> Unit) {
    val app = GcsApp.instance
    val scope = rememberCoroutineScope()
    var alt by remember { mutableFloatStateOf(app.settings.defaultTakeoffAlt) }
    val fenceMax = app.vehicle.params.value("FENCE_ALT_MAX") ?: 120f
    CenterCard {
        ActionHeader(Icons.Outlined.FlightTakeoff, GcsColors.Accent, "Take off", "Switches to GUIDED, arms the motors and climbs to the altitude below, then holds position.")
        AltitudeStepper(alt, { alt = it }, max = fenceMax.coerceAtLeast(10f))
        SlideToConfirm("Slide to take off", GcsColors.Accent) {
            app.settings.defaultTakeoffAlt = alt
            Toaster.run("Take off to %.0f m".format(alt)) { app.vehicle.takeoff(alt) }
            onDismiss()
        }
        TextButton(onClick = onArmOnly) { Text("Arm motors only (manual flight)", color = GcsColors.TextDim, fontSize = 13.sp) }
    }
}

@Composable
private fun ArmCard(onDismiss: () -> Unit) {
    val v = GcsApp.instance.vehicle
    val scope = rememberCoroutineScope()
    CenterCard {
        ActionHeader(Icons.Outlined.PowerSettingsNew, GcsColors.Good, "Arm motors", "Props will spin at idle. Make sure people and objects are clear.")
        SlideToConfirm("Slide to arm", GcsColors.Good) { Toaster.run("Arm") { v.arm() }; onDismiss() }
    }
}

@Composable
private fun DisarmCard(onDismiss: () -> Unit) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val flying = s.altRel > 1.5f
    CenterCard {
        ActionHeader(
            Icons.Outlined.PowerSettingsNew, GcsColors.Bad, "Stop motors",
            if (flying) "The aircraft reads %.1f m. Stopping the motors in the air will make it fall.".format(s.altRel) else "Disarm and stop the propellers.",
        )
        SlideToConfirm("Slide to stop motors", GcsColors.Bad) { Toaster.run("Disarm") { v.disarm(force = flying) }; onDismiss() }
    }
}

@Composable
private fun LandCard(onDismiss: () -> Unit) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    CenterCard {
        ActionHeader(Icons.Outlined.FlightLand, GcsColors.Warn, "Land", "Descends and lands at the current position (${FlightModes.land(s.firmware)}). Currently %.1f m above home.".format(s.altRel))
        SlideToConfirm("Slide to land", GcsColors.Warn) { Toaster.run("Land") { v.land() }; onDismiss() }
    }
}

@Composable
private fun RthCard(onDismiss: () -> Unit) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val rtlAlt = (v.params.classicValue("RTL_ALT") ?: 1500f) / 100f
    CenterCard {
        ActionHeader(
            Icons.Outlined.Home, GcsColors.Warn, "Return to home",
            "Climbs to %.0f m (RTL altitude), flies %s back to the home point and lands.".format(rtlAlt, Geo.formatDistance(s.distanceToHome)),
        )
        SlideToConfirm("Slide to return home", GcsColors.Warn) { Toaster.run("Return to home") { v.rtl() }; onDismiss() }
    }
}

@Composable
private fun MissionCard(onDismiss: () -> Unit) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val mission by v.missions.mission.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val dist = MissionStats.distanceMeters(mission, if (s.hasHome) s.homeLat to s.homeLon else null)
    CenterCard {
        ActionHeader(
            Icons.Outlined.Route, GcsColors.Accent, "Fly mission",
            "${mission.size} items, ${Geo.formatDistance(dist)} route." + if (!s.armed) " The aircraft will arm and take off automatically." else "",
        )
        SlideToConfirm("Slide to start mission", GcsColors.Accent) { Toaster.run("Mission start") { v.startMission() }; onDismiss() }
    }
}

@Composable
private fun GoToCard(target: FlySheet.GoTo, onDismiss: () -> Unit, onGuidedTarget: (Pair<Double, Double>?) -> Unit) {
    val app = GcsApp.instance
    val s by app.vehicle.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var alt by remember { mutableFloatStateOf(if (s.altRel > 2) s.altRel else app.settings.defaultWaypointAlt) }
    val dist = if (s.hasPosition) Geo.distanceMeters(s.lat, s.lon, target.lat, target.lon) else Double.NaN
    CenterCard {
        ActionHeader(Icons.Outlined.NearMe, GcsColors.Accent, "Fly here", "Point is ${Geo.formatDistance(dist)} away. The aircraft switches to GUIDED and flies there.")
        AltitudeStepper(alt, { alt = it })
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = onDismiss) { Text("Cancel", color = GcsColors.TextDim) }
            Button(
                enabled = s.heartbeatOk && s.armed, shape = CircleShape, modifier = Modifier.width(170.dp).height(46.dp),
                onClick = {
                    onGuidedTarget(target.lat to target.lon)
                    Toaster.run("Fly here") { app.vehicle.goTo(target.lat, target.lon, alt) }
                    onDismiss()
                },
            ) { Text(if (s.armed) "Go" else "Take off first", fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun ModesCard(onDismiss: () -> Unit) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Everyday modes first; the rest keep the autopilot's order.
    val priority = listOf("LOITER", "POSHOLD", "ALT_HOLD", "STABILIZE", "GUIDED", "AUTO", "RTL", "SMART_RTL", "LAND", "BRAKE", "HOLD", "MANUAL", "FBWA", "CRUISE", "QLOITER", "QLAND")
    val modes = FlightModes.modesFor(s.firmware).sortedBy { m -> priority.indexOf(m.name).let { if (it < 0) 100 else it } }
    // In pilot-controlled modes ArduPilot flies the throttle stick: low (or no) throttle input
    // means "descend". RC_CHANNELS already includes the virtual sticks' overrides.
    val stickModes = setOf("LOITER", "POSHOLD", "ALT_HOLD", "STABILIZE", "ACRO", "SPORT", "DRIFT", "FLOWHOLD", "ZIGZAG")
    val thrCh = (v.params.value("RCMAP_THROTTLE") ?: 3f).toInt()
    val thrPwm = s.rcChannels.getOrNull(thrCh - 1) ?: 0
    val thrMin = v.params.value("RC${thrCh}_MIN") ?: 1000f
    val lowThrottle = thrPwm == 0 || thrPwm < thrMin + 150
    var pending by remember { mutableStateOf<com.pixhawk.gcslab.vehicle.FlightMode?>(null) }
    fun apply(m: com.pixhawk.gcslab.vehicle.FlightMode) { Toaster.run("Mode ${m.name}") { v.setMode(m) }; onDismiss() }

    CenterCard(width = 560.dp) {
        Text("Flight mode", style = GcsType.Title)
        VSpace(12)
        val p = pending
        if (p != null) {
            Text(
                "Throttle input is ${if (thrPwm == 0) "missing (no RC)" else "low ($thrPwm µs)"}. In ${p.name.replace('_', ' ')} the aircraft follows the " +
                    "throttle stick, so it will descend. Centre your RC throttle or turn on the virtual sticks first.",
                style = GcsType.Body.copy(color = GcsColors.Warn), textAlign = TextAlign.Center,
            )
            VSpace(14)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = { pending = null }) { Text("Back", color = GcsColors.TextDim) }
                Button(
                    onClick = { apply(p) }, shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = GcsColors.Warn, contentColor = Color.Black),
                ) { Text("Switch anyway", fontWeight = FontWeight.SemiBold) }
            }
            return@CenterCard
        }
        LazyVerticalGrid(GridCells.Fixed(4), Modifier.heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(modes) { m ->
                val current = m.name == s.modeName
                Box(
                    Modifier.height(40.dp).clip(RoundedCornerShape(12.dp))
                        .background(if (current) GcsColors.Accent else GcsColors.SurfaceHigh)
                        .clickable {
                            if (m.name in stickModes && s.armed && s.altRel > 1f && lowThrottle) pending = m else apply(m)
                        },
                    contentAlignment = Alignment.Center,
                ) { Text(m.name.replace('_', ' '), color = if (current) Color.White else GcsColors.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
            }
        }
    }
}

// ------------------------------------------------------------------ checklist

private data class Check(val title: String, val value: String, val level: Int) // 0 ok, 1 warn, 2 bad, -1 n/a

@Composable
private fun ChecklistContent() {
    val app = GcsApp.instance
    val s by app.vehicle.ui.collectAsStateWithLifecycle()
    val stats by app.connection.stats.collectAsStateWithLifecycle()
    val cfg by app.connection.config.collectAsStateWithLifecycle()
    val params by app.vehicle.params.params.collectAsStateWithLifecycle()
    val mission by app.vehicle.missions.mission.collectAsStateWithLifecycle()
    val preArm by app.vehicle.preArm.collectAsStateWithLifecycle()
    val on = s.heartbeatOk
    val checks = listOf(
        Check("Link", if (cfg == null) "Not connected" else "${cfg!!.label} · %.1f%% loss".format(stats.lossPercent),
            if (!on) 2 else if (stats.lossPercent > 10) 1 else 0),
        Check("Flight controller", if (on) "${s.firmware.label} ${s.firmwareVersion}" else "—", if (on) 0 else 2),
        Check("Pre-arm checks", preArm?.text ?: if (on) "No failures reported" else "—", if (!on) -1 else if (preArm != null) 1 else 0),
        Check("GPS", if (on) "${s.gpsFixName} · ${s.satellites} sats · HDOP %.1f".format(s.hdop) else "—",
            if (!on) -1 else if (s.gpsFix < 3) 2 else if (s.satellites < 10 || s.hdop > 1.5f) 1 else 0),
        Check("EKF", if (!on || s.ekfFlags == 0) "—" else if (s.ekfHealthy) "Healthy" else "Variance high",
            if (!on || s.ekfFlags == 0) -1 else if (s.ekfHealthy) 0 else 1),
        Check("Compass", if (!on) "—" else if (s.sensorUnhealthy(4)) "Unhealthy — calibrate" else "OK", if (!on) -1 else if (s.sensorUnhealthy(4)) 2 else 0),
        Check("Battery", if (on) "%d%% · %.2f V".format(s.batteryRemaining, s.batteryVoltage) else "—",
            if (!on || s.batteryRemaining < 0) -1 else if (s.batteryRemaining < 25) 2 else if (s.batteryRemaining < 50) 1 else 0),
        Check("Vibration", if (on) "%.0f / %.0f / %.0f".format(s.vibration.first, s.vibration.second, s.vibration.third) else "—",
            if (!on) -1 else if (s.maxVibration > 60) 2 else if (s.maxVibration > 30) 1 else 0),
        Check("Home point", if (s.hasHome) "%.6f, %.6f".format(s.homeLat, s.homeLon) else "Not set", if (!on) -1 else if (s.hasHome) 0 else 1),
        Check("Geofence", params["FENCE_ENABLE"]?.let { if (it.value == 1f) "On · ${params["FENCE_ALT_MAX"]?.display ?: "?"} m ceiling" else "Off" } ?: "—",
            params["FENCE_ENABLE"]?.let { if (it.value == 1f) 0 else 1 } ?: -1),
        Check("Parameters", if (params.isEmpty()) "Not loaded" else "${params.size} loaded", if (!on) -1 else if (params.isEmpty()) 1 else 0),
        Check("Mission", if (mission.isEmpty()) "None on aircraft" else "${mission.size} items", if (mission.isEmpty()) -1 else 0),
    )
    checks.forEach { c ->
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(GcsColors.Surface).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusDot(when (c.level) { 0 -> GcsColors.Good; 1 -> GcsColors.Warn; 2 -> GcsColors.Bad; else -> GcsColors.TextFaint }, size = 9.dp)
            HSpace(12)
            Text(c.title, style = GcsType.Body, modifier = Modifier.width(118.dp))
            Text(c.value, style = GcsType.Caption, maxLines = 2, modifier = Modifier.weight(1f))
        }
    }
}

// ------------------------------------------------------------------ quick settings

@Composable
private fun QuickSettings(onOpen: (Dest) -> Unit) {
    val app = GcsApp.instance
    var tab by remember { mutableIntStateOf(0) }
    Row(Modifier.fillMaxWidth().clip(CircleShape).background(GcsColors.Surface).padding(3.dp)) {
        listOf("Safety", "Control", "Display", "Link").forEachIndexed { i, t ->
            Box(
                Modifier.weight(1f).height(32.dp).clip(CircleShape).background(if (tab == i) GcsColors.SurfaceTop else Color.Transparent).clickable { tab = i },
                contentAlignment = Alignment.Center,
            ) { Text(t, fontSize = 13.sp, color = if (tab == i) GcsColors.Text else GcsColors.TextDim, fontWeight = FontWeight.SemiBold) }
        }
    }
    when (tab) {
        0 -> {
            ParamRow("RTL_ALT", "Return-home altitude", unit = "cm")
            ParamRow("FENCE_ENABLE", "Geofence", listOf(0 to "Off", 1 to "On"))
            ParamRow("FENCE_ALT_MAX", "Max altitude", unit = "m")
            ParamRow("FENCE_RADIUS", "Max distance", unit = "m")
            ParamRow("BATT_FS_LOW_ACT", "Low battery action", listOf(0 to "None", 1 to "Land", 2 to "RTL", 3 to "SmartRTL/RTL"))
            ParamRow("FS_THR_ENABLE", "RC signal lost", listOf(0 to "Off", 1 to "RTL", 3 to "Land", 4 to "SmartRTL/RTL"))
        }
        1 -> {
            ParamRow("WPNAV_SPEED", "Mission speed", unit = "cm/s")
            ParamRow("LOIT_SPEED", "Max hover-mode speed", unit = "cm/s")
            ParamRow("PILOT_SPEED_UP", "Max climb (pilot)", unit = "cm/s")
            ParamRow("ANGLE_MAX", "Max tilt", unit = "cdeg")
            NavRow("Flight modes & calibration", icon = Icons.Outlined.Build) { onOpen(Dest.SETUP) }
        }
        2 -> {
            var voice by remember { mutableStateOf(app.settings.voiceEnabled) }
            var sticks by remember { mutableStateOf(app.settings.virtualJoystick) }
            Text("MAP", style = GcsType.Label)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                var src by remember { mutableStateOf(app.settings.mapSource) }
                MapSources.all.forEach { (name, _) ->
                    Box(
                        Modifier.clip(CircleShape).background(if (src == name) GcsColors.Accent else GcsColors.SurfaceHigh)
                            .clickable { src = name; app.settings.mapSource = name }.padding(horizontal = 14.dp, vertical = 7.dp)
                    ) { Text(name, fontSize = 13.sp, color = GcsColors.Text) }
                }
            }
            Text("Map type applies when you reopen the flight view.", style = GcsType.Caption)
            LabeledSwitch("Voice prompts", voice, { voice = it; app.settings.voiceEnabled = it })
            LabeledSwitch("Virtual sticks", sticks, { sticks = it; app.settings.virtualJoystick = it }, "On-screen sticks (keep your RC as backup)")
        }
        else -> {
            val st by app.connection.stats.collectAsStateWithLifecycle()
            val cfg by app.connection.config.collectAsStateWithLifecycle()
            Text(cfg?.label ?: "Not connected", style = GcsType.Body)
            Text("%d packets · %.1f%% loss · %d B/s".format(st.rxPackets, st.lossPercent, st.rxBytesPerSec), style = GcsType.Caption)
            NavRow("Connection settings") { onOpen(Dest.LINK) }
            if (cfg != null) Button(
                onClick = { app.disconnect() }, shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = GcsColors.Bad.copy(alpha = 0.85f), contentColor = Color.White),
            ) { Text("Disconnect") }
        }
    }
}
