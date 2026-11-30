package com.pixhawk.gcslab.ui.connect

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.UsbDevices
import com.pixhawk.gcslab.mavlink.ConnState
import com.pixhawk.gcslab.ui.components.HSpace
import com.pixhawk.gcslab.ui.components.SectionCard
import com.pixhawk.gcslab.ui.components.StatusDot
import com.pixhawk.gcslab.ui.components.VSpace
import com.pixhawk.gcslab.ui.components.fieldColors
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.ui.theme.GcsType

private enum class LinkKind(val label: String) { UDP("UDP"), TCP("TCP"), USB("USB"), BT("Bluetooth") }

@SuppressLint("MissingPermission")
@Composable
fun ConnectScreen() {
    val app = GcsApp.instance
    val context = LocalContext.current
    val state by app.connection.state.collectAsStateWithLifecycle()
    val error by app.connection.error.collectAsStateWithLifecycle()
    val stats by app.connection.stats.collectAsStateWithLifecycle()
    val config by app.connection.config.collectAsStateWithLifecycle()
    val s by app.vehicle.ui.collectAsStateWithLifecycle()

    val last = remember { app.settings.lastLink }
    var kind by remember {
        mutableStateOf(when (last) { is LinkConfig.Tcp -> LinkKind.TCP; is LinkConfig.Usb -> LinkKind.USB; is LinkConfig.Bluetooth -> LinkKind.BT; else -> LinkKind.UDP })
    }
    var udpServer by remember { mutableStateOf((last as? LinkConfig.Udp)?.remoteHost.isNullOrBlank()) }
    var udpLocal by remember { mutableStateOf(((last as? LinkConfig.Udp)?.localPort ?: 14550).toString()) }
    var udpHost by remember { mutableStateOf((last as? LinkConfig.Udp)?.remoteHost ?: "192.168.4.1") }
    var udpRemote by remember { mutableStateOf(((last as? LinkConfig.Udp)?.remotePort ?: 14550).toString()) }
    var tcpHost by remember { mutableStateOf((last as? LinkConfig.Tcp)?.host ?: app.settings.piHost) }
    var tcpPort by remember { mutableStateOf(((last as? LinkConfig.Tcp)?.port ?: 5760).toString()) }
    var baud by remember { mutableIntStateOf((last as? LinkConfig.Usb)?.baud ?: 57600) }
    var usbDevice by remember { mutableStateOf((last as? LinkConfig.Usb)?.deviceName) }
    var usbRefresh by remember { mutableIntStateOf(0) }
    var btAddress by remember { mutableStateOf((last as? LinkConfig.Bluetooth)?.address) }
    var btName by remember { mutableStateOf((last as? LinkConfig.Bluetooth)?.name) }
    var btGranted by remember { mutableStateOf(hasBtPermission(context)) }
    val btPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r -> btGranted = r.values.all { it } }

    val active = state != ConnState.DISCONNECTED

    Row(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        // ------------------------------------------------ left: status + quick connect
        Column(Modifier.weight(0.45f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(GcsColors.Surface).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val (title, color) = when {
                    s.heartbeatOk -> "Connected" to GcsColors.Good
                    state == ConnState.CONNECTED -> "Waiting for heartbeat" to GcsColors.Warn
                    state == ConnState.CONNECTING -> "Connecting" to GcsColors.Warn
                    state == ConnState.RECONNECTING -> "Reconnecting" to GcsColors.Warn
                    else -> "Not connected" to GcsColors.Bad
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(color, size = 10.dp); HSpace(10)
                    Text(title, style = GcsType.Title)
                }
                Text(
                    when {
                        s.heartbeatOk -> "${s.firmware.label} ${s.firmwareVersion} · system ${s.systemId} · ${config?.label}"
                        active -> config?.label ?: ""
                        else -> "Pick a quick connection or set one up manually."
                    },
                    style = GcsType.Caption,
                )
                error?.let { Text(it, color = GcsColors.Bad, fontSize = 12.sp) }
                if (active) {
                    Text("%d packets · %d B/s · %.1f%% loss".format(stats.rxPackets, stats.rxBytesPerSec, stats.lossPercent), style = GcsType.Caption)
                    VSpace(4)
                    Button(
                        onClick = { app.disconnect() }, shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = GcsColors.Bad.copy(alpha = 0.9f), contentColor = Color.White),
                    ) { Text("Disconnect") }
                }
            }
            Text("QUICK CONNECT", style = GcsType.Label, modifier = Modifier.padding(start = 6.dp))
            QuickCard(Icons.Outlined.WifiTethering, "Wi-Fi bridge / router", "UDP · listen on 14550", !active) { app.connect(LinkConfig.Udp(14550)) }
            QuickCard(Icons.Outlined.Memory, "Raspberry Pi companion", "TCP · ${app.settings.piHost}:5760", !active) { app.connect(LinkConfig.Tcp(app.settings.piHost, 5760)) }
            QuickCard(Icons.Outlined.Usb, "Telemetry radio (USB)", "USB OTG · 57600 baud", !active) { app.connect(LinkConfig.Usb(null, 57600)) }
            QuickCard(Icons.Outlined.Computer, "Computer / simulator", "TCP · 10.0.2.2:5760 (Android emulator)", !active) { app.connect(LinkConfig.Tcp("10.0.2.2", 5760)) }
        }

        // ------------------------------------------------ right: manual setup
        Column(Modifier.weight(0.55f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SectionCard("Manual connection") {
                Row(Modifier.fillMaxWidth().clip(CircleShape).background(GcsColors.SurfaceHigh).padding(3.dp)) {
                    LinkKind.entries.forEach { k ->
                        Box(
                            Modifier.weight(1f).height(34.dp).clip(CircleShape)
                                .background(if (kind == k) GcsColors.SurfaceTop else Color.Transparent)
                                .clickable(enabled = !active) { kind = k },
                            contentAlignment = Alignment.Center,
                        ) { Text(k.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (kind == k) GcsColors.Text else GcsColors.TextDim) }
                    }
                }
                when (kind) {
                    LinkKind.UDP -> {
                        Choice("Listen — the vehicle or bridge sends to this phone", udpServer) { udpServer = true }
                        Choice("Send to a host", !udpServer) { udpServer = false }
                        if (udpServer) PortField("Local port", udpLocal, Modifier.width(140.dp)) { udpLocal = it }
                        else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Field("Host", udpHost, Modifier.weight(1f)) { udpHost = it }
                            PortField("Port", udpRemote, Modifier.width(110.dp)) { udpRemote = it }
                        }
                    }
                    LinkKind.TCP -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Field("Host", tcpHost, Modifier.weight(1f)) { tcpHost = it }
                        PortField("Port", tcpPort, Modifier.width(110.dp)) { tcpPort = it }
                    }
                    LinkKind.USB -> {
                        val drivers = remember(usbRefresh) { runCatching { UsbDevices.findDrivers(context) }.getOrDefault(emptyList()) }
                        if (drivers.isEmpty()) Text("No USB serial device. Plug in the SiK radio or the Pixhawk with an OTG adapter.", style = GcsType.Caption)
                        drivers.forEach { d ->
                            Choice(UsbDevices.describe(d.device), usbDevice == d.device.deviceName || (usbDevice == null && d == drivers.first())) { usbDevice = d.device.deviceName }
                        }
                        Text("Rescan", color = GcsColors.Accent, fontSize = 13.sp, modifier = Modifier.clickable { usbRefresh++ })
                        Text("BAUD RATE", style = GcsType.Label)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(57600, 115200, 460800, 921600).forEach { b ->
                                Box(
                                    Modifier.clip(CircleShape).background(if (baud == b) GcsColors.Accent else GcsColors.SurfaceHigh)
                                        .clickable { baud = b }.padding(horizontal = 12.dp, vertical = 7.dp)
                                ) { Text("$b", fontSize = 12.sp, color = GcsColors.Text) }
                            }
                        }
                    }
                    LinkKind.BT -> {
                        if (!btGranted) {
                            Button(onClick = { btPermission.launch(btPermissions()) }, shape = CircleShape) { Text("Allow Bluetooth access") }
                        } else {
                            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                            val bonded = runCatching { adapter?.bondedDevices?.toList() ?: emptyList() }.getOrDefault(emptyList())
                            if (adapter == null || !adapter.isEnabled) Text("Turn Bluetooth on.", color = GcsColors.Warn)
                            if (bonded.isEmpty()) Text("Pair your HC-05/HC-06 in Android Bluetooth settings first (PIN is usually 1234).", style = GcsType.Caption)
                            bonded.forEach { d -> Choice("${d.name ?: "Unnamed"}  ·  ${d.address}", btAddress == d.address) { btAddress = d.address; btName = d.name } }
                        }
                    }
                }
                val cfg: LinkConfig? = when (kind) {
                    LinkKind.UDP -> if (udpServer) udpLocal.toIntOrNull()?.let { LinkConfig.Udp(it) }
                        else udpRemote.toIntOrNull()?.let { LinkConfig.Udp(14551, udpHost.trim(), it) }
                    LinkKind.TCP -> tcpPort.toIntOrNull()?.takeIf { tcpHost.isNotBlank() }?.let { LinkConfig.Tcp(tcpHost.trim(), it) }
                    LinkKind.USB -> LinkConfig.Usb(usbDevice, baud)
                    LinkKind.BT -> btAddress?.let { LinkConfig.Bluetooth(it, btName) }
                }
                Button(onClick = { cfg?.let(app::connect) }, enabled = !active && cfg != null, shape = CircleShape, modifier = Modifier.height(44.dp)) {
                    Text("Connect", fontWeight = FontWeight.SemiBold)
                }
            }
            SectionCard("Wiring on a Pixhawk 2.4.8") {
                Text(
                    "SiK radio → TELEM1 · SERIAL1_PROTOCOL=2, SERIAL1_BAUD=57\n" +
                        "Wi-Fi bridge (ESP32/ESP8266) → TELEM2 · SERIAL2_BAUD=921 (match the bridge)\n" +
                        "HC-05 Bluetooth → TELEM2 · SERIAL2_BAUD=57\n" +
                        "Raspberry Pi → TELEM2 to GPIO14/15 · SERIAL2_BAUD=921\n" +
                        "Power the Pi or ESP from its own 5 V BEC, never from TELEM 5 V.",
                    style = GcsType.Caption.copy(lineHeight = 20.sp),
                )
            }
        }
    }
}

@Composable
private fun QuickCard(icon: ImageVector, title: String, subtitle: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(GcsColors.Surface)
            .border(0.5.dp, GcsColors.Outline, RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(38.dp).background(GcsColors.AccentSoft, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = if (enabled) GcsColors.Accent else GcsColors.TextFaint, modifier = Modifier.size(20.dp))
        }
        HSpace(14)
        Column(Modifier.weight(1f)) {
            Text(title, style = GcsType.Body.copy(fontWeight = FontWeight.SemiBold, color = if (enabled) GcsColors.Text else GcsColors.TextFaint))
            Text(subtitle, style = GcsType.Caption)
        }
    }
}

@Composable
private fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick, colors = RadioButtonDefaults.colors(selectedColor = GcsColors.Accent))
        Text(text, style = GcsType.Body)
    }
}

@Composable
private fun Field(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, modifier = modifier, shape = RoundedCornerShape(10.dp), colors = fieldColors())
}

@Composable
private fun PortField(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, label = { Text(label) }, singleLine = true, modifier = modifier, shape = RoundedCornerShape(10.dp), colors = fieldColors(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = value.toIntOrNull() == null,
    )
}

private fun btPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

private fun hasBtPermission(context: android.content.Context): Boolean =
    btPermissions().all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
