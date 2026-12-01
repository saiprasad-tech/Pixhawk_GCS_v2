package com.pixhawk.gcslab.ui.params

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.components.NumberField
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.components.trimFloat
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.vehicle.Parameter
import com.pixhawk.gcslab.vehicle.ParameterManager
import kotlinx.coroutines.launch

@Composable
fun ParamsScreen() {
    val v = GcsApp.instance.vehicle
    val params by v.params.params.collectAsStateWithLifecycle()
    val dl by v.params.download.collectAsStateWithLifecycle()
    val s by v.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Parameter?>(null) }
    var pendingImport by remember { mutableStateOf<Map<String, Float>?>(null) }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(v.params.exportParamFile().toByteArray()) } }
            .onSuccess { Toaster.show("Saved ${params.size} parameters") }.onFailure { Toaster.show("Save failed: ${it.message}") }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching { context.contentResolver.openInputStream(uri)!!.bufferedReader().readText() }
            .onSuccess { text ->
                // Files from older firmware use classic names; map them to this vehicle's names.
                val parsed = v.params.translate(ParameterManager.parseParamFile(text))
                // Only offer values that exist on this vehicle and differ.
                pendingImport = parsed.filter { (k, value) -> params[k]?.let { kotlin.math.abs(it.value - value) > 1e-5f } ?: false }
            }.onFailure { Toaster.show("Open failed: ${it.message}") }
    }

    val filtered = remember(params, query) {
        val q = query.trim().uppercase()
        params.values.filter { q.isEmpty() || it.name.contains(q) }.sortedBy { it.name }
    }

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.weight(1f),
                leadingIcon = { Icon(Icons.Filled.Search, null) }, placeholder = { Text("Search e.g. ATC_RAT, INS_HNTCH, FENCE") },
            )
            OutlinedButton(onClick = { v.params.downloadAll() }, enabled = s.heartbeatOk && !dl.inProgress) { Text("Refresh") }
            OutlinedButton(onClick = { import.launch(arrayOf("*/*")) }, enabled = params.isNotEmpty()) { Text("Load file") }
            OutlinedButton(onClick = { export.launch("${s.firmware.label}.param") }, enabled = params.isNotEmpty()) { Text("Save file") }
        }
        if (dl.inProgress) {
            Text("Downloading ${dl.received}/${dl.total}", fontSize = 13.sp)
            LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
        } else Text("${filtered.size} of ${params.size} parameters" + (dl.error?.let { " · $it" } ?: ""), fontSize = 12.sp, color = GcsColors.TextDim)

        LazyColumn(Modifier.fillMaxSize()) {
            items(filtered, key = { it.name }) { p ->
                Row(
                    Modifier.fillMaxWidth().clickable { editing = p }.padding(vertical = 10.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(p.name, Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                    Text(p.display, fontFamily = FontFamily.Monospace, fontSize = 14.sp, color = GcsColors.Accent)
                }
                HorizontalDivider(color = GcsColors.Outline.copy(alpha = 0.4f))
            }
        }
    }

    editing?.let { p ->
        var value by remember(p) { mutableStateOf(p.value) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(p.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Current: ${p.display}  (${if (p.isInteger) "integer" else "float"}, index ${p.index})", fontSize = 13.sp, color = GcsColors.TextDim)
                    NumberField("New value", value, { value = it })
                    Text("Full documentation: ardupilot.org → Parameters → ${p.name}", fontSize = 12.sp, color = GcsColors.TextDim)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val target = if (p.isInteger) kotlin.math.round(value) else value
                    editing = null
                    scope.launch {
                        val r = v.params.set(p.name, target)
                        Toaster.show(if (r != null) "${p.name} = ${r.display}" else "${p.name}: vehicle did not confirm")
                    }
                }) { Text("Write") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }

    pendingImport?.let { changes ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("Apply ${changes.size} changed parameters?") },
            text = {
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(changes.entries.toList()) { (k, nv) ->
                        Text("$k: ${params[k]?.display} → ${trimFloat(nv)}", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(enabled = changes.isNotEmpty(), onClick = {
                    pendingImport = null
                    scope.launch {
                        val failed = v.params.setAll(changes)
                        Toaster.show(if (failed.isEmpty()) "Applied ${changes.size} parameters" else "${failed.size} not confirmed: ${failed.take(5).joinToString()}")
                    }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("Cancel") } },
        )
    }
}
