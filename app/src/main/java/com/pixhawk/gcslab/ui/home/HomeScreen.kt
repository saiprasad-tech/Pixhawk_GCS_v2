package com.pixhawk.gcslab.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.SatelliteAlt
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.Icon
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.mavlink.ConnState
import com.pixhawk.gcslab.ui.Dest
import com.pixhawk.gcslab.ui.SafeInsets
import com.pixhawk.gcslab.ui.components.BatteryGlyph
import com.pixhawk.gcslab.ui.components.DroneIllustration
import com.pixhawk.gcslab.ui.components.HSpace
import com.pixhawk.gcslab.ui.components.PillButton
import com.pixhawk.gcslab.ui.components.SignalBars
import com.pixhawk.gcslab.ui.components.StatusPill
import com.pixhawk.gcslab.ui.components.VSpace
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.ui.theme.GcsType

@Composable
fun HomeScreen(onNavigate: (Dest) -> Unit) {
    val app = GcsApp.instance
    val s by app.vehicle.ui.collectAsStateWithLifecycle()
    val conn by app.connection.state.collectAsStateWithLifecycle()
    val stats by app.connection.stats.collectAsStateWithLifecycle()
    val cfg by app.connection.config.collectAsStateWithLifecycle()
    val params by app.vehicle.params.params.collectAsStateWithLifecycle()
    val plan by app.planEditor.plan.collectAsStateWithLifecycle()
    val vMission by app.vehicle.missions.mission.collectAsStateWithLifecycle()
    val messages by app.vehicle.statusMessages.collectAsStateWithLifecycle()

    Box(
        Modifier.fillMaxSize().background(
            Brush.radialGradient(listOf(Color(0xFF0F1E36), GcsColors.Background), center = androidx.compose.ui.geometry.Offset(380f, 260f), radius = 1400f)
        )
    ) {
        Row(Modifier.fillMaxSize().windowInsetsPadding(SafeInsets).padding(horizontal = 22.dp, vertical = 16.dp)) {
            // ---------------- left: vehicle hero
            Column(Modifier.weight(1.1f).fillMaxHeight()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(26.dp).background(GcsColors.Accent, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                        Text("P", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    HSpace(10)
                    Text("Pixhawk GCS", style = GcsType.Title)
                    Spacer(Modifier.weight(1f))
                    val (pillText, pillColor) = when {
                        s.heartbeatOk -> "Connected" to GcsColors.Good
                        conn == ConnState.DISCONNECTED -> "No link" to GcsColors.Bad
                        conn == ConnState.CONNECTED -> "Waiting for vehicle" to GcsColors.Warn
                        else -> "Connecting…" to GcsColors.Warn
                    }
                    StatusPill(pillText, pillColor, onClick = { onNavigate(Dest.LINK) })
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    DroneIllustration(Modifier.size(210.dp), spinning = s.armed)
                }
                Text(
                    if (s.heartbeatOk) s.firmware.label else "No vehicle",
                    style = GcsType.Hero,
                )
                Text(
                    when {
                        s.heartbeatOk -> listOfNotNull(s.firmwareVersion.ifBlank { null }, cfg?.label, if (s.armed) "ARMED" else null).joinToString("  ·  ")
                        conn == ConnState.DISCONNECTED -> "Connect a telemetry radio, Wi-Fi bridge, Bluetooth module or the Pi"
                        else -> cfg?.label ?: ""
                    },
                    style = GcsType.Caption, maxLines = 1,
                )
                VSpace(12)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Fact(icon = { BatteryGlyph(s.batteryRemaining) }, text = if (s.heartbeatOk && s.batteryRemaining >= 0) "%d%%  %.1fV".format(s.batteryRemaining, s.batteryVoltage) else "—")
                    Fact(icon = { Icon(Icons.Outlined.SatelliteAlt, null, tint = GcsColors.TextDim, modifier = Modifier.size(16.dp)) },
                        text = if (s.heartbeatOk) "${s.satellites}  ${s.gpsFixName}" else "—")
                    Fact(icon = { SignalBars(linkLevel(s.heartbeatOk, stats.lossPercent)) },
                        text = if (s.heartbeatOk) "%.0f%% loss".format(stats.lossPercent) else "—")
                }
                VSpace(14)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { onNavigate(Dest.LINK) }, shape = CircleShape, modifier = Modifier.padding(0.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = GcsColors.Text),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0x40FFFFFF)),
                    ) {
                        Icon(Icons.Outlined.WifiTethering, null, Modifier.size(18.dp)); HSpace(8)
                        Text(if (conn == ConnState.DISCONNECTED) "Connect" else "Connection")
                    }
                    PillButton("GO FLY", Modifier.width(170.dp)) { onNavigate(Dest.FLY) }
                }
            }
            HSpace(24)
            // ---------------- right: feature tiles
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile(Icons.Outlined.Map, "Missions", "${plan.mission.size} planned · ${vMission.size} on vehicle", Modifier.weight(1f)) { onNavigate(Dest.PLAN) }
                    Tile(Icons.Outlined.Build, "Setup", if (s.heartbeatOk) "Calibrate · tune · failsafes" else "Connect first", Modifier.weight(1f)) { onNavigate(Dest.SETUP) }
                }
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile(Icons.Outlined.Tune, "Parameters", if (params.isEmpty()) "Not loaded" else "${params.size} loaded", Modifier.weight(1f)) { onNavigate(Dest.PARAMS) }
                    Tile(Icons.Outlined.Article, "Logs & tools", "${messages.size} messages", Modifier.weight(1f)) { onNavigate(Dest.TOOLS) }
                }
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile(Icons.Outlined.Videocam, "Companion", app.settings.piHost, Modifier.weight(1f)) { onNavigate(Dest.COMPANION) }
                    Tile(Icons.Outlined.Settings, "Settings", "Voice · map · defaults", Modifier.weight(1f)) { onNavigate(Dest.SETTINGS) }
                }
            }
        }
    }
}

fun linkLevel(ok: Boolean, loss: Float): Int = when {
    !ok -> 0; loss < 2 -> 4; loss < 8 -> 3; loss < 20 -> 2; else -> 1
}

@Composable
private fun Fact(icon: @Composable () -> Unit, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        icon(); HSpace(6)
        Text(text, style = GcsType.NumberSmall.copy(fontSize = 13.sp, color = GcsColors.TextDim))
    }
}

@Composable
private fun Tile(icon: ImageVector, title: String, subtitle: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.fillMaxHeight().clip(RoundedCornerShape(18.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF17181C), Color(0xFF111215))))
            .border(0.5.dp, GcsColors.Outline, RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(Modifier.size(34.dp).background(GcsColors.AccentSoft, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = GcsColors.Accent, modifier = Modifier.size(19.dp))
        }
        Column {
            Text(title, style = GcsType.Body.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp))
            Text(subtitle, style = GcsType.Caption, maxLines = 1)
        }
    }
}
