package com.pixhawk.gcslab.ui.fly

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.FlightLand
import androidx.compose.material.icons.outlined.FlightTakeoff
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Navigation
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.SatelliteAlt
import androidx.compose.material.icons.outlined.SettingsInputAntenna
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.mavlink.ConnState
import com.pixhawk.gcslab.ui.Dest
import com.pixhawk.gcslab.ui.SafeInsets
import com.pixhawk.gcslab.ui.components.AttitudeBall
import com.pixhawk.gcslab.ui.components.BatteryGlyph
import com.pixhawk.gcslab.ui.components.HSpace
import com.pixhawk.gcslab.ui.components.MjpegVideo
import com.pixhawk.gcslab.ui.components.RoundIconButton
import com.pixhawk.gcslab.ui.components.SignalBars
import com.pixhawk.gcslab.ui.components.StatusPill
import com.pixhawk.gcslab.ui.components.TelemetryValue
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.components.glass
import com.pixhawk.gcslab.ui.home.linkLevel
import com.pixhawk.gcslab.ui.map.MapOverlays
import com.pixhawk.gcslab.ui.map.MapSources
import com.pixhawk.gcslab.ui.map.OsmMap
import com.pixhawk.gcslab.ui.map.VehicleMarkerState
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.ui.theme.GcsType
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.VehicleState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Overlays that can be open on top of the flight view. */
sealed interface FlySheet {
    data object Takeoff : FlySheet
    data object Land : FlySheet
    data object Rth : FlySheet
    data object Mission : FlySheet
    data object Arm : FlySheet
    data object Disarm : FlySheet
    data object Modes : FlySheet
    data object Checklist : FlySheet
    data object Settings : FlySheet
    data class GoTo(val lat: Double, val lon: Double) : FlySheet
}

// Blurred text shadows cost ~10 ms/frame of GPU time at 1440p; the edge scrims give contrast instead.
private val textShadow = Shadow.None

@Composable
fun FlyScreen(onBack: () -> Unit, onOpen: (Dest) -> Unit) {
    val app = GcsApp.instance
    var sheet by remember { mutableStateOf<FlySheet?>(null) }
    var videoOn by remember { mutableStateOf(app.settings.videoEnabled) }
    var videoMain by remember { mutableStateOf(app.settings.videoEnabled) }
    var follow by remember { mutableStateOf(false) }
    var centerToken by remember { mutableIntStateOf(0) }
    var mapSource by remember { mutableStateOf(app.settings.mapSource) }
    var guidedTarget by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var joystick by remember { mutableStateOf(false) }

    BackHandler { if (sheet != null) sheet = null else onBack() }

    val map: @Composable (Modifier, Boolean) -> Unit = { m, interactive ->
        FlyMap(m, mapSource, follow, centerToken, guidedTarget, onLongPress = if (interactive) { lat, lon -> sheet = FlySheet.GoTo(lat, lon) } else null)
    }
    val video: @Composable (Modifier) -> Unit = { m -> MjpegVideo(app.settings.piStreamUrl, m, showStats = false) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Main view
        if (videoOn && videoMain) video(Modifier.fillMaxSize()) else map(Modifier.fillMaxSize(), true)

        // Edge scrims keep the chrome readable over bright imagery
        Box(Modifier.fillMaxWidth().height(86.dp).align(Alignment.TopCenter).background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))))
        Box(Modifier.fillMaxWidth().height(110.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xB3000000)))))

        Box(Modifier.fillMaxSize().windowInsetsPadding(SafeInsets)) {
            TopBar(Modifier.align(Alignment.TopCenter), onBack, onStatus = { sheet = FlySheet.Checklist }, onMode = { sheet = FlySheet.Modes }, onMore = { sheet = FlySheet.Settings })
            Banners(Modifier.align(Alignment.TopCenter).padding(top = 52.dp))
            FlightControls(Modifier.align(Alignment.CenterStart).padding(start = 14.dp)) { sheet = it }
            Column(Modifier.align(Alignment.CenterEnd).padding(end = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!(videoOn && videoMain)) {
                    RoundIconButton(Icons.Outlined.MyLocation, "Center on aircraft", size = 40.dp) { centerToken++ }
                    RoundIconButton(Icons.Outlined.Navigation, "Follow aircraft", size = 40.dp, active = follow) { follow = !follow }
                    MapLayerButton(mapSource) { mapSource = it; app.settings.mapSource = it }
                }
                RoundIconButton(if (videoOn) Icons.Outlined.Videocam else Icons.Outlined.VideocamOff, "Companion video", size = 40.dp, active = videoOn) {
                    videoOn = !videoOn; videoMain = videoOn; app.settings.videoEnabled = videoOn
                }
                if (app.settings.virtualJoystick) RoundIconButton(Icons.Outlined.SportsEsports, "Virtual sticks", size = 40.dp, active = joystick) { joystick = !joystick }
            }
            BottomTelemetry(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
            if (videoOn) {
                Box(
                    Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 10.dp).size(176.dp, 99.dp)
                        .clip(RoundedCornerShape(12.dp)).border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(12.dp))
                        .clickable { videoMain = !videoMain }
                ) {
                    if (videoMain) map(Modifier.fillMaxSize(), false) else video(Modifier.fillMaxSize())
                }
            }
            if (joystick) Joysticks()
        }

        FlySheets(sheet, onDismiss = { sheet = null }, onOpen = onOpen, onSheet = { sheet = it }, onGuidedTarget = { guidedTarget = it })
    }
}

// ------------------------------------------------------------------------ map

@Composable
private fun FlyMap(
    modifier: Modifier, source: String, follow: Boolean, centerToken: Int,
    guidedTarget: Pair<Double, Double>?, onLongPress: ((Double, Double) -> Unit)?,
) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val trail by v.trail.collectAsStateWithLifecycle()
    val mission by v.missions.mission.collectAsStateWithLifecycle()
    val fence by v.missions.fence.collectAsStateWithLifecycle()
    val rally by v.missions.rally.collectAsStateWithLifecycle()
    OsmMap(
        MapOverlays(
            vehicle = if (s.hasPosition) VehicleMarkerState(s.lat, s.lon, s.headingDeg, s.armed) else null,
            home = if (s.hasHome) s.homeLat to s.homeLon else null,
            trail = trail, mission = mission,
            currentMissionIndex = if (s.firmware.isArduPilot) s.missionSeq - 1 else s.missionSeq,
            fence = fence, rally = rally, guidedTarget = guidedTarget,
        ),
        modifier, mapSource = source, followVehicle = follow, centerToken = centerToken,
        showPilot = true, onLongPress = onLongPress,
    )
}

@Composable
private fun MapLayerButton(current: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        RoundIconButton(Icons.Outlined.Layers, "Map type", size = 40.dp) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }, containerColor = GcsColors.GlassStrong) {
            MapSources.all.forEach { (name, _) ->
                DropdownMenuItem(
                    text = { Text(name, color = if (name == current) GcsColors.Accent else GcsColors.Text) },
                    onClick = { open = false; onPick(name) },
                )
            }
        }
    }
}

// ------------------------------------------------------------------------ top bar

data class FlightStatus(val text: String, val color: Color)

fun flightStatus(s: VehicleState, conn: ConnState, preArm: String?): FlightStatus = when {
    conn == ConnState.DISCONNECTED -> FlightStatus("Not connected", GcsColors.Bad)
    s.systemId != 0 && !s.heartbeatOk -> FlightStatus("Signal lost", GcsColors.Bad)
    !s.heartbeatOk -> FlightStatus(if (conn == ConnState.CONNECTED) "Waiting for vehicle" else "Connecting…", GcsColors.Warn)
    s.armed && s.altRel > 0.5f -> {
        val nav = when { s.gpsFix >= 5 -> "RTK"; s.gpsFix >= 3 && (s.ekfHealthy || s.ekfFlags == 0) -> "GPS"; else -> "ATTI" }
        FlightStatus("In flight ($nav)", if (nav == "ATTI") GcsColors.Warn else GcsColors.Good)
    }
    s.armed -> FlightStatus("Motors armed", GcsColors.Warn)
    preArm != null -> FlightStatus("Not ready to fly", GcsColors.Warn)
    s.gpsFix < 3 -> FlightStatus("Ready (no GPS)", GcsColors.Warn)
    s.ekfFlags != 0 && !s.ekfHealthy -> FlightStatus("EKF not ready", GcsColors.Warn)
    else -> FlightStatus(if (s.gpsFix >= 5) "Ready to fly (RTK)" else "Ready to fly (GPS)", GcsColors.Good)
}

@Composable
private fun TopBar(modifier: Modifier, onBack: () -> Unit, onStatus: () -> Unit, onMode: () -> Unit, onMore: () -> Unit) {
    val app = GcsApp.instance
    val s by app.vehicle.ui.collectAsStateWithLifecycle()
    val conn by app.connection.state.collectAsStateWithLifecycle()
    val stats by app.connection.stats.collectAsStateWithLifecycle()
    val preArm by app.vehicle.preArm.collectAsStateWithLifecycle()
    val status = flightStatus(s, conn, preArm?.text)

    Row(modifier.fillMaxWidth().height(48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundIconButton(Icons.AutoMirrored.Filled.ArrowBack, "Home", size = 34.dp, onClick = onBack)
        HSpace(10)
        StatusPill(status.text, status.color, onClick = onStatus)
        if (s.armed) { HSpace(10); FlightTimer() }
        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        if (s.heartbeatOk) {
            Row(
                Modifier.glass(CircleShape).clickable(onClick = onMode).padding(start = 12.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(s.modeName.replace('_', ' '), color = GcsColors.Text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Icon(Icons.Filled.KeyboardArrowDown, null, tint = GcsColors.TextDim, modifier = Modifier.size(18.dp))
            }
            HSpace(14)
        }
        Indicator(Icons.Outlined.SatelliteAlt, if (s.heartbeatOk) "${s.satellites}" else "—") {
            SignalBars(gpsLevel(s), color = if (s.gpsFix >= 3) GcsColors.Text else GcsColors.Warn)
        }
        Indicator(Icons.Outlined.SettingsInputAntenna, null) { SignalBars(rcLevel(s)) }
        Indicator(Icons.Outlined.WifiTethering, null) { SignalBars(linkLevel(s.heartbeatOk, stats.lossPercent)) }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 10.dp)) {
            BatteryGlyph(if (s.heartbeatOk) s.batteryRemaining else -1)
            HSpace(5)
            Column {
                Text(if (s.heartbeatOk && s.batteryRemaining >= 0) "${s.batteryRemaining}%" else "—", style = GcsType.NumberSmall.copy(fontSize = 13.sp, shadow = textShadow))
                if (s.heartbeatOk) Text("%.1fV".format(s.batteryVoltage), style = GcsType.Label.copy(fontSize = 9.sp, shadow = textShadow))
            }
        }
        RoundIconButton(Icons.Outlined.MoreHoriz, "Quick settings", size = 34.dp, onClick = onMore)
    }
}

@Composable
private fun Indicator(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String?, bars: @Composable () -> Unit) {
    Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = GcsColors.Text, modifier = Modifier.size(16.dp))
        HSpace(3)
        bars()
        if (text != null) { HSpace(4); Text(text, style = GcsType.NumberSmall.copy(fontSize = 13.sp, shadow = textShadow)) }
    }
}

@Composable
private fun FlightTimer() {
    val v = GcsApp.instance.vehicle
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (isActive) { now = System.currentTimeMillis(); delay(1000) } }
    val sec = if (v.flightStartMillis == 0L) 0 else ((now - v.flightStartMillis) / 1000).toInt()
    Text("%02d:%02d".format(sec / 60, sec % 60), style = GcsType.NumberSmall.copy(fontSize = 13.sp, shadow = textShadow))
}

private fun gpsLevel(s: VehicleState) = when {
    !s.heartbeatOk || s.gpsFix < 2 -> 0; s.gpsFix >= 5 -> 4; s.satellites >= 14 && s.hdop <= 1f -> 4
    s.satellites >= 10 -> 3; s.satellites >= 6 -> 2; else -> 1
}

private fun rcLevel(s: VehicleState) = when {
    !s.heartbeatOk || s.rcChannels.isEmpty() || s.rcChannels.first() == 0 -> 0
    s.rssi in 1..254 -> (s.rssi * 4 / 254).coerceIn(1, 4)
    else -> 4
}

// ------------------------------------------------------------------------ banners

@Composable
private fun Banners(modifier: Modifier) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val preArm by v.preArm.collectAsStateWithLifecycle()
    val messages by v.statusMessages.collectAsStateWithLifecycle()

    val warning: Pair<String, Color>? = when {
        s.systemId != 0 && !s.heartbeatOk -> "Lost contact with the aircraft" to GcsColors.Bad
        !s.heartbeatOk -> null
        s.batteryRemaining in 0..15 -> "Battery critical (${s.batteryRemaining}%) — land now" to GcsColors.Bad
        s.batteryRemaining in 16..25 -> "Battery low (${s.batteryRemaining}%)" to GcsColors.Warn
        s.ekfFlags != 0 && !s.ekfHealthy && s.armed -> "EKF variance high — position may drift" to GcsColors.Warn
        s.maxVibration > 60 -> "Severe vibration (%.0f)".format(s.maxVibration) to GcsColors.Bad
        s.maxVibration > 30 && s.armed -> "High vibration (%.0f)".format(s.maxVibration) to GcsColors.Warn
        !s.armed && preArm != null -> preArm!!.text to GcsColors.Warn
        s.heartbeatOk && s.gpsFix < 3 -> "Weak GPS signal — position modes unavailable" to GcsColors.Warn
        else -> null
    }
    val latest = messages.lastOrNull()
    var showLatest by remember { mutableStateOf(false) }
    LaunchedEffect(latest) { if (latest != null && System.currentTimeMillis() - latest.timeMillis < 3000) { showLatest = true; delay(4500); showLatest = false } }

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AnimatedVisibility(warning != null, enter = fadeIn(), exit = fadeOut()) {
            val w = warning ?: ("" to GcsColors.Warn)
            Row(
                Modifier.clip(CircleShape).background(w.second.copy(alpha = 0.85f)).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) { Text(w.first, color = Color.Black, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1) }
        }
        AnimatedVisibility(showLatest && latest != null && latest.text != warning?.first, enter = fadeIn(), exit = fadeOut()) {
            Text(
                latest?.text ?: "", color = if (latest?.isError == true) GcsColors.Bad else GcsColors.Text, fontSize = 12.sp, maxLines = 1,
                modifier = Modifier.glass(CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
    }
}

// ------------------------------------------------------------------------ left controls

@Composable
private fun FlightControls(modifier: Modifier, onSheet: (FlySheet) -> Unit) {
    val v = GcsApp.instance.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val mission by v.missions.mission.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val airborne = s.armed && s.altRel > 0.5f
    val on = s.heartbeatOk
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when {
            airborne -> RoundIconButton(Icons.Outlined.FlightLand, "Land", size = 50.dp, enabled = on) { onSheet(FlySheet.Land) }
            s.armed -> RoundIconButton(Icons.Outlined.PowerSettingsNew, "Stop motors", size = 50.dp, tint = GcsColors.Bad, enabled = on) { onSheet(FlySheet.Disarm) }
            else -> RoundIconButton(Icons.Outlined.FlightTakeoff, "Take off", size = 50.dp, enabled = on) { onSheet(FlySheet.Takeoff) }
        }
        RoundIconButton(Icons.Outlined.Home, "Return to home", size = 50.dp, enabled = on) { onSheet(FlySheet.Rth) }
        RoundIconButton(Icons.Outlined.PanTool, "Pause / brake", size = 50.dp, enabled = on && s.armed) {
            Toaster.run("Brake") { v.pause() }
        }
        RoundIconButton(Icons.Outlined.Route, "Fly mission", size = 50.dp, enabled = on && mission.isNotEmpty()) { onSheet(FlySheet.Mission) }
    }
}

// ------------------------------------------------------------------------ bottom telemetry

@Composable
private fun BottomTelemetry(modifier: Modifier) {
    val s by GcsApp.instance.vehicle.ui.collectAsStateWithLifecycle()
    val homeBearing = if (s.hasPosition && s.hasHome) Geo.bearingDeg(s.lat, s.lon, s.homeLat, s.homeLon).toFloat() else null
    val dist = s.distanceToHome
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        AttitudeBall(s.roll, s.pitch, s.headingDeg, homeBearing, size = 72.dp)
        HSpace(16)
        Column {
            // "%.1f" prints tiny negatives as "-0.0"; clamp them to zero.
            fun f1(v: Float) = "%.1f".format(if (kotlin.math.abs(v) < 0.05f) 0f else v)
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.Bottom) {
                TelemetryValue("H", if (s.heartbeatOk) f1(s.altRel) else "—", "m")
                TelemetryValue("D", if (dist.isNaN()) "—" else if (dist < 1000) "%.0f".format(dist) else "%.2f".format(dist / 1000), if (!dist.isNaN() && dist >= 1000) "km" else "m")
                TelemetryValue("H.S", if (s.heartbeatOk) f1(s.groundSpeed) else "—", "m/s")
                TelemetryValue("V.S", if (s.heartbeatOk) f1(s.climbRate) else "—", "m/s")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                val extra = buildList {
                    if (s.heartbeatOk) add("%03.0f°".format((s.headingDeg + 360) % 360))
                    if (s.armed && s.wpDistance > 0) add("WP ${s.wpDistance} m")
                    if (s.heartbeatOk) add("THR ${s.throttle}%")
                    if (s.hasPosition) add("%.6f, %.6f".format(s.lat, s.lon))
                }
                extra.forEach { Text(it, style = GcsType.Label.copy(fontSize = 10.sp, shadow = textShadow, fontFeatureSettings = "tnum")) }
            }
        }
    }
}

// ------------------------------------------------------------------------ virtual sticks

/** Modes in which ArduPilot ignores pilot stick input (MANUAL_CONTROL / RC overrides). */
private val sticksIgnoredIn = setOf("GUIDED", "AUTO", "RTL", "SMART_RTL", "LAND", "AUTO_RTL", "BRAKE", "MISSION", "HOLD", "TAKEOFF", "QLAND", "QRTL")

/**
 * On-screen sticks, mode-2 layout: left = throttle (stays where released, centre = hold altitude
 * in ALT_HOLD/LOITER/POSHOLD) and yaw; right = pitch and roll (spring back to centre).
 * Sends MANUAL_CONTROL at 10 Hz. ArduPilot treats it like RC input from SYSID_MYGCS only, and hands
 * control back to the real radio ~3 s (RC_OVERRIDE_TIME) after the last packet.
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.Joysticks() {
    val app = GcsApp.instance
    val v = app.vehicle
    val s by v.ui.collectAsStateWithLifecycle()
    val params by v.params.params.collectAsStateWithLifecycle()
    var thr by remember { mutableFloatStateOf(0.5f) }
    var yaw by remember { mutableFloatStateOf(0f) }
    var pitch by remember { mutableFloatStateOf(0f) }
    var roll by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) { while (isActive) { v.sendManualControl(pitch, roll, thr, yaw); delay(100) } }
    androidx.compose.runtime.DisposableEffect(Unit) {
        // Leave the sticks centred (throttle mid = hold altitude) before the override times out.
        onDispose { repeat(3) { v.sendManualControl(0f, 0f, 0.5f, 0f) } }
    }
    VirtualStick(Modifier.align(Alignment.BottomStart).padding(start = 80.dp, bottom = 90.dp), size = 130.dp, springY = false) { x, y -> yaw = x; thr = (y + 1f) / 2f }
    VirtualStick(Modifier.align(Alignment.BottomEnd).padding(end = 70.dp, bottom = 90.dp), size = 130.dp) { x, y -> roll = x; pitch = y }

    val myGcs = params["SYSID_MYGCS"]?.value?.toInt()
    val hint: Pair<String, Boolean>? = when {
        !s.heartbeatOk -> null
        myGcs != null && myGcs != app.connection.gcsSystemId ->
            "Sticks ignored: vehicle SYSID_MYGCS=$myGcs, this app is ${app.connection.gcsSystemId} (Settings)" to false
        s.modeName in sticksIgnoredIn -> "Sticks inactive in ${s.modeName.replace('_', ' ')}" to true
        else -> null
    }
    if (hint != null) Row(
        Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp).glass(CircleShape).padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(hint.first, style = GcsType.Caption.copy(color = GcsColors.Warn))
        if (hint.second) {
            HSpace(8)
            Box(
                Modifier.clip(CircleShape).background(GcsColors.Accent).clickable { Toaster.run("Mode LOITER") { v.setMode("LOITER") } }
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) { Text("Switch to LOITER", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}
