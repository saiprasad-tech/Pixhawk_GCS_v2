package com.pixhawk.gcslab.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixhawk.gcslab.BuildConfig
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.components.LabeledSwitch
import com.pixhawk.gcslab.ui.components.NumberField
import com.pixhawk.gcslab.ui.components.SectionCard
import com.pixhawk.gcslab.ui.map.MapSources
import com.pixhawk.gcslab.ui.theme.GcsColors

@Composable
fun SettingsScreen() {
    val st = GcsApp.instance.settings
    var voice by remember { mutableStateOf(st.voiceEnabled) }
    var tlogs by remember { mutableStateOf(st.recordTlogs) }
    var joystick by remember { mutableStateOf(st.virtualJoystick) }
    var source by remember { mutableStateOf(st.mapSource) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard("General") {
            LabeledSwitch("Voice callouts", voice, { voice = it; st.voiceEnabled = it }, "Speak arming, mode changes, warnings and low battery")
            LabeledSwitch("Record telemetry logs (.tlog)", tlogs, { tlogs = it; st.recordTlogs = it }, "Applies to the next connection")
            LabeledSwitch(
                "Virtual joystick (experimental)", joystick, { joystick = it; st.virtualJoystick = it },
                "Adds on-screen sticks to the Fly view. Sends MANUAL_CONTROL; keep a real RC transmitter as backup.",
            )
        }
        SectionCard("Map") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MapSources.all.forEach { (name, _) -> FilterChip(selected = source == name, onClick = { source = name; st.mapSource = name }, label = { Text(name) }) }
            }
            Text("Tiles you view are cached on the phone for offline use. Respect each provider's usage policy.", fontSize = 12.sp, color = GcsColors.TextDim)
        }
        SectionCard("Mission defaults") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Takeoff alt (m)", st.defaultTakeoffAlt, { st.defaultTakeoffAlt = it.coerceIn(1f, 500f) }, Modifier.width(160.dp))
                NumberField("Waypoint alt (m)", st.defaultWaypointAlt, { st.defaultWaypointAlt = it.coerceIn(1f, 500f) }, Modifier.width(160.dp))
            }
        }
        SectionCard("MAVLink") {
            NumberField("GCS system ID", st.gcsSystemId.toFloat(), { st.gcsSystemId = it.toInt() }, Modifier.width(160.dp))
            Text("255 is the usual GCS ID. Must match SYSID_MYGCS (MAV_GCS_SYSID on ArduPilot 4.7+) for the virtual sticks and the GCS failsafe.", fontSize = 12.sp, color = GcsColors.TextDim)
        }
        SectionCard("About") {
            Text("Pixhawk GCS ${BuildConfig.VERSION_NAME}")
            Text("© 2026 saiprasad-tech · github.com/saiprasad-tech/Pixhawk_GCS_v2", fontSize = 13.sp)
            Text(
                "Free to use, modify and share — not for sale. Forks and derived work must credit saiprasad-tech " +
                    "and keep the same licence (see LICENSE: MIT + Commons Clause + Attribution + Share-Alike).",
                fontSize = 12.sp, color = GcsColors.TextDim,
            )
            Text("Ground control for ArduPilot/PX4 over MAVLink 2. Maps © OpenStreetMap contributors.", fontSize = 12.sp, color = GcsColors.TextDim)
        }
    }
}
