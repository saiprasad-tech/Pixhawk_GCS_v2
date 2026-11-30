package com.pixhawk.gcslab.ui.companion

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.companion.BleProvisioner
import com.pixhawk.gcslab.companion.PiTelemetry
import com.pixhawk.gcslab.companion.TrackingStatus
import com.pixhawk.gcslab.ui.components.ConfirmDialog
import com.pixhawk.gcslab.ui.components.MjpegVideo
import com.pixhawk.gcslab.ui.components.SectionCard
import com.pixhawk.gcslab.ui.components.StatusDot
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.theme.GcsColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Raspberry Pi companion: health, camera, person-follow, WiFi provisioning and commands. */
@Composable
fun CompanionScreen() {
    val app = GcsApp.instance
    val client = app.companion
    val settings = app.settings
    val scope = rememberCoroutineScope()

    var host by remember { mutableStateOf(settings.piHost) }
    var port by remember { mutableStateOf(settings.piApiPort.toString()) }
    var streamPort by remember { mutableStateOf(settings.piStreamPort.toString()) }
    var health by remember { mutableStateOf<String?>(null) }
    var healthy by remember { mutableStateOf(false) }
    var telemetry by remember { mutableStateOf<PiTelemetry?>(null) }
    var tracking by remember { mutableStateOf<TrackingStatus?>(null) }
    var showVideo by remember { mutableStateOf(false) }
    var followDistance by remember { mutableStateOf("5") }
    var confirmFollow by remember { mutableStateOf(false) }
    // Settings live in SharedPreferences (not Compose state): bump this on Save so the URLs refresh.
    var savedTick by remember { mutableStateOf(0) }
    val apiBase = remember(savedTick) { settings.piApiBase }
    val streamUrl = remember(savedTick) { settings.piStreamUrl }

    // Poll the Pi once a second while this screen is visible.
    LaunchedEffect(apiBase) {
        while (isActive) {
            val h = client.health()
            healthy = h.success
            health = if (h.success) "Online (${h.json?.optString("version") ?: "?"})" else h.message
            if (h.success) {
                telemetry = client.telemetry()
                tracking = client.trackingStatus()
            }
            delay(1000)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard("Companion computer", subtitle = "Raspberry Pi running companion/ (see companion/README.md).") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(host, { host = it }, label = { Text("Pi host / IP") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(port, { port = it }, label = { Text("API port") }, singleLine = true, modifier = Modifier.width(100.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(streamPort, { streamPort = it }, label = { Text("Video port") }, singleLine = true, modifier = Modifier.width(100.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    settings.piHost = host; port.toIntOrNull()?.let { settings.piApiPort = it }; streamPort.toIntOrNull()?.let { settings.piStreamPort = it }
                    savedTick++
                    Toaster.show("Saved")
                }) { Text("Save") }
                StatusDot(if (healthy) GcsColors.Good else GcsColors.Bad)
                Text(health ?: "Checking…", fontSize = 13.sp)
            }
            telemetry?.let { t ->
                Text("Pi sees: %.6f, %.6f · %.1f m · %s · %d sats · HDOP %.1f".format(t.lat, t.lon, t.alt, t.fix, t.sats, t.hdop), fontSize = 13.sp, color = GcsColors.TextDim)
            }
        }

        SectionCard("Camera") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showVideo = !showVideo }) { Text(if (showVideo) "Hide video" else "Show video") }
                Text(streamUrl, fontSize = 12.sp, color = GcsColors.TextDim, modifier = Modifier.align(Alignment.CenterVertically))
            }
            if (showVideo) MjpegVideo(streamUrl, Modifier.fillMaxWidth().height(260.dp))
        }

        SectionCard(
            "Person follow",
            subtitle = "The Pi detects a person and steers the drone with velocity commands. It only acts while the vehicle is ARMED and in GUIDED, never arms or takes off itself, and hovers if the person is lost. Switch to LOITER or RTL at any time to take over.",
        ) {
            val t = tracking
            Text(
                when {
                    t == null -> "Status unknown"
                    else -> "Status: ${t.status}" + if (t.targetDetected) " · target %.1f m · confidence %.0f%% · %.0f s".format(t.targetDistance, t.confidence * 100, t.duration) else ""
                },
                fontWeight = FontWeight.SemiBold,
                color = when (t?.status) { "tracking_active" -> GcsColors.Good; "target_lost" -> GcsColors.Warn; "error" -> GcsColors.Bad; else -> GcsColors.Text },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(followDistance, { followDistance = it }, label = { Text("Distance (m)") }, singleLine = true, modifier = Modifier.width(130.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                Button(enabled = healthy, onClick = { confirmFollow = true }) { Text("Start follow") }
                Button(enabled = healthy, colors = ButtonDefaults.buttonColors(containerColor = GcsColors.Bad), onClick = {
                    scope.launch { val r = client.stopTracking(); Toaster.show(if (r.success) "Tracking stopped" else "Stop failed: ${r.message}") }
                }) { Text("Stop") }
            }
        }

        WifiProvisioning()

        SectionCard("Companion commands", subtitle = "Sent by the Pi to the flight controller over its own MAVLink connection.") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("rtl" to "RTL", "land" to "Land", "disarm" to "Disarm").forEach { (cmd, label) ->
                    OutlinedButton(enabled = healthy, onClick = {
                        scope.launch { val r = client.command(cmd); Toaster.show("$label: ${r.message}") }
                    }) { Text(label) }
                }
            }
        }
    }

    if (confirmFollow) ConfirmDialog(
        "Start person follow",
        "The vehicle must already be flying in GUIDED mode at a safe height. Keep your RC transmitter in hand.",
        "Start", onConfirm = {
            scope.launch {
                val r = client.startTracking(distance = followDistance.toDoubleOrNull() ?: 5.0)
                Toaster.show(if (r.success) "Tracking started" else "Start failed: ${r.message}")
            }
        }, onDismiss = { confirmFollow = false },
    )
}

@Composable
private fun WifiProvisioning() {
    val app = GcsApp.instance
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ble = remember { BleProvisioner(context.applicationContext) }
    val devices by ble.devices.collectAsStateWithLifecycle()
    val scanning by ble.scanning.collectAsStateWithLifecycle()
    var ssid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<String?>(null) }
    val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    var granted by remember { mutableStateOf(perms.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r -> granted = r.values.all { it } }

    SectionCard("Put the Pi on your WiFi", subtitle = "Either join the Pi's setup hotspot and send over HTTP (192.168.4.1), or send over Bluetooth LE.") {
        OutlinedTextField(ssid, { ssid = it }, label = { Text("Network name (SSID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = ssid.isNotBlank(), onClick = {
                scope.launch { val r = app.companion.provisionWifi(ssid, password); Toaster.show(if (r.success) "Sent. The Pi will restart its WiFi." else "Failed: ${r.message}") }
            }) { Text("Send via hotspot") }
            if (!granted) OutlinedButton(onClick = { launcher.launch(perms) }) { Text("Allow Bluetooth") }
            else OutlinedButton(enabled = !scanning, onClick = { scope.launch { ble.scan() } }) { Text(if (scanning) "Scanning…" else "Scan BLE") }
        }
        devices.forEach { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.RadioButton(selected = selected == d.address, onClick = { selected = d.address })
                Text("${d.name} (${d.address}) ${d.rssi} dBm", fontSize = 13.sp)
            }
        }
        if (selected != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = ssid.isNotBlank(), onClick = {
                scope.launch { val r = ble.provisionWifi(selected!!, ssid, password); Toaster.show(r.fold({ "WiFi sent over BLE" }, { "BLE failed: ${it.message}" })) }
            }) { Text("Send via BLE") }
            OutlinedButton(onClick = { scope.launch { ble.sendCommand(selected!!, "TRACK_STOP").let { Toaster.show(if (it.isSuccess) "TRACK_STOP sent" else "BLE failed") } } }) { Text("BLE: stop tracking") }
        }
    }
}
