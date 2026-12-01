package com.pixhawk.gcslab.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.vehicle.ParamCompat
import kotlinx.coroutines.launch

/**
 * One editable vehicle parameter: a dropdown when [choices] are given, otherwise a number field.
 * Writes immediately (dropdown) or on "Set" (number), verified by the vehicle's echo.
 */
@Composable
fun ParamRow(classicName: String, label: String, choices: List<Pair<Int, String>>? = null, unit: String = "") {
    val pm = GcsApp.instance.vehicle.params
    val params by pm.params.collectAsStateWithLifecycle()
    // ArduPilot 4.7 renamed many parameters (and moved them to SI units): edit whichever this vehicle has.
    val name = ParamCompat.resolve(classicName) { params.containsKey(it) }
    val shownUnit = if (name == classicName) unit else ParamCompat.alias(classicName)?.unit ?: unit
    val p = params[name]
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 14.sp)
            Text(name, fontSize = 11.sp, color = GcsColors.TextDim)
        }
        if (p == null) {
            Text("not available", fontSize = 12.sp, color = GcsColors.TextDim)
            return@Row
        }
        if (choices != null) {
            Box {
                OutlinedButton(onClick = { menu = true }) {
                    Text(choices.firstOrNull { it.first == p.value.toInt() }?.second ?: p.display, fontSize = 12.sp, maxLines = 1)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    choices.forEach { (v, text) ->
                        DropdownMenuItem(text = { Text("$v: $text") }, onClick = {
                            menu = false
                            scope.launch { Toaster.show(setResult(name, v.toFloat(), pm.set(name, v.toFloat()))) }
                        })
                    }
                }
            }
        } else {
            var value by remember(p.value) { mutableFloatStateOf(p.value) }
            NumberField(if (shownUnit.isEmpty()) "value" else shownUnit, value, { value = it }, Modifier.width(120.dp))
            Button(enabled = value != p.value, onClick = {
                scope.launch { Toaster.show(setResult(name, value, pm.set(name, value))) }
            }) { Text("Set") }
        }
    }
}

/** What to tell the user after a parameter write: confirmed, refused (vehicle kept another value), or no answer. */
internal fun setResult(name: String, wanted: Float, stored: com.pixhawk.gcslab.vehicle.Parameter?): String = when {
    stored == null -> "$name not confirmed"
    kotlin.math.abs(stored.value - wanted) > 1e-4f * maxOf(1f, kotlin.math.abs(wanted)) -> "$name: vehicle kept ${stored.display}"
    else -> "$name = ${trimFloat(wanted)}"
}
