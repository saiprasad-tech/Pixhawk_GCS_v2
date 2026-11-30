package com.pixhawk.gcslab.ui.tools

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.components.ConfirmDialog
import com.pixhawk.gcslab.ui.components.SectionCard
import com.pixhawk.gcslab.ui.theme.GcsColors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ToolsScreen() {
    var tab by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        com.pixhawk.gcslab.ui.components.PillTabs(
            listOf("Messages", "Flight logs", "Telemetry logs", "MAVLink inspector"), tab, onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
        when (tab) {
            0 -> MessagesTab()
            1 -> DataflashTab()
            2 -> TlogTab()
            3 -> InspectorTab()
        }
    }
}

@Composable
private fun MessagesTab() {
    val msgs by GcsApp.instance.vehicle.statusMessages.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    LaunchedEffect(msgs.size) { if (msgs.isNotEmpty()) listState.animateScrollToItem(msgs.lastIndex) }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    LazyColumn(Modifier.fillMaxSize().padding(10.dp), state = listState) {
        if (msgs.isEmpty()) item { Text("No messages from the vehicle yet.", color = GcsColors.TextDim) }
        items(msgs) { m ->
            Text(
                "${fmt.format(Date(m.timeMillis))}  ${m.text}", fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                color = when { m.isError -> GcsColors.Bad; m.isWarning -> GcsColors.Warn; else -> GcsColors.Text },
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun DataflashTab() {
    val app = GcsApp.instance
    val logs = app.vehicle.logs
    val entries by logs.entries.collectAsStateWithLifecycle()
    val listing by logs.listing.collectAsStateWithLifecycle()
    val dl by logs.download.collectAsStateWithLifecycle()
    val s by app.vehicle.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmErase by remember { mutableStateOf(false) }
    val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs")
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "DataFlash .bin logs are recorded on the Pixhawk's SD card. Download them for vibration/FFT analysis and tuning in Mission Planner, UAV Log Viewer or MAVExplorer. " +
                "Over a 57600-baud radio this takes ~6 KB/s; use USB or WiFi for big logs.",
            fontSize = 12.sp, color = GcsColors.TextDim,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { logs.refreshList() }, enabled = s.heartbeatOk && !listing && !dl.active) { Text(if (listing) "Listing…" else "List logs") }
            OutlinedButton(onClick = { confirmErase = true }, enabled = s.heartbeatOk && !s.armed && !dl.active) { Text("Erase all", color = GcsColors.Bad) }
        }
        val reportedNone by logs.reportedNone.collectAsStateWithLifecycle()
        if (s.armed) Text("ArduPilot only lists and sends logs while disarmed.", fontSize = 12.sp, color = GcsColors.Warn)
        else if (reportedNone && entries.isEmpty() && !listing) Text(
            "The vehicle reports no logs yet. A flight's log becomes available shortly after disarming (once it is closed) — try again in a moment.",
            fontSize = 12.sp, color = GcsColors.Warn,
        )
        if (dl.logId >= 0) SectionCard("Log ${dl.logId}") {
            LinearProgressIndicator(progress = { if (dl.total == 0L) 0f else dl.received.toFloat() / dl.total }, modifier = Modifier.fillMaxWidth())
            Text("%d / %d KB · %d KB/s".format(dl.received / 1024, dl.total / 1024, dl.bytesPerSec / 1024), fontSize = 13.sp)
            dl.error?.let { Text(it, color = GcsColors.Bad) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (dl.active) OutlinedButton(onClick = { logs.cancelDownload() }) { Text("Cancel") }
                if (dl.done && dl.file != null) Button(onClick = { share(context, dl.file!!, "application/octet-stream") }) { Text("Share .bin") }
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(entries) { e ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Log ${e.id}", fontWeight = FontWeight.SemiBold)
                        Text(
                            "%.1f KB".format(e.sizeBytes / 1024.0) + if (e.timeUtc > 0) " · " + fmt.format(Date(e.timeUtc * 1000)) else "",
                            fontSize = 12.sp, color = GcsColors.TextDim,
                        )
                    }
                    OutlinedButton(onClick = { logs.startDownload(e, dir) }, enabled = !dl.active) { Text("Download") }
                }
                HorizontalDivider(color = GcsColors.Outline.copy(alpha = 0.4f))
            }
        }
    }
    if (confirmErase) ConfirmDialog("Erase all logs", "Delete every DataFlash log on the flight controller's SD card? This cannot be undone.", "Erase", danger = true,
        onConfirm = { logs.eraseAll() }, onDismiss = { confirmErase = false })
}

@Composable
private fun TlogTab() {
    val app = GcsApp.instance
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val files = remember(refresh) { app.connection.tlogDirectory().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList() }
    var toDelete by remember { mutableStateOf<File?>(null) }
    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Every connection is recorded as a .tlog (open in Mission Planner → Telemetry Logs, or MAVExplorer). Turn recording off in Settings.", fontSize = 12.sp, color = GcsColors.TextDim)
        TextButton(onClick = { refresh++ }) { Text("Refresh") }
        LazyColumn(Modifier.fillMaxSize()) {
            if (files.isEmpty()) item { Text("No telemetry logs yet.", color = GcsColors.TextDim) }
            items(files, key = { it.name }) { f ->
                Row(Modifier.fillMaxWidth().clickable { share(context, f, "application/octet-stream") }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                        Text("%.1f KB".format(f.length() / 1024.0), fontSize = 12.sp, color = GcsColors.TextDim)
                    }
                    TextButton(onClick = { share(context, f, "application/octet-stream") }) { Text("Share") }
                    TextButton(onClick = { toDelete = f }) { Text("Delete", color = GcsColors.Bad) }
                }
                HorizontalDivider(color = GcsColors.Outline.copy(alpha = 0.4f))
            }
        }
    }
    toDelete?.let { f ->
        ConfirmDialog("Delete ${f.name}?", "This telemetry log will be removed from the phone.", "Delete", danger = true,
            onConfirm = { f.delete(); refresh++ }, onDismiss = { toDelete = null })
    }
}

@Composable
private fun InspectorTab() {
    val entries by GcsApp.instance.vehicle.inspectorSnapshot.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf<Int?>(null) }
    LazyColumn(Modifier.fillMaxSize().padding(10.dp)) {
        if (entries.isEmpty()) item { Text("No MAVLink traffic.", color = GcsColors.TextDim) }
        items(entries, key = { (it.sysId shl 24) or (it.compId shl 16) or it.msgId }) { e ->
            val key = (e.sysId shl 24) or (e.compId shl 16) or e.msgId
            Column(Modifier.fillMaxWidth().clickable { expanded = if (expanded == key) null else key }.padding(vertical = 6.dp)) {
                Row {
                    Text(e.name.removePrefix("MAVLINK_MSG_ID_"), Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    Text("%d:%d  %.1f Hz".format(e.sysId, e.compId, e.hz), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = GcsColors.Accent)
                }
                if (expanded == key) Text(
                    e.text.substringAfter(" - ").replace(" ", "\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = GcsColors.TextDim,
                )
            }
            HorizontalDivider(color = GcsColors.Outline.copy(alpha = 0.3f))
        }
    }
}

private fun share(context: Context, file: File, mime: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share ${file.name}"))
}
