package com.pixhawk.gcslab.ui.plan

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import com.pixhawk.gcslab.ui.components.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.mission.CommandInfo
import com.pixhawk.gcslab.mission.Frame
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionStats
import com.pixhawk.gcslab.mission.MissionType
import com.pixhawk.gcslab.mission.PlanFiles
import com.pixhawk.gcslab.mission.PlanTool
import com.pixhawk.gcslab.mission.SurveyGenerator
import com.pixhawk.gcslab.mission.SurveySettings
import com.pixhawk.gcslab.ui.components.NumberField
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.map.MapOverlays
import com.pixhawk.gcslab.ui.map.OsmMap
import com.pixhawk.gcslab.ui.map.VehicleMarkerState
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.Cmd
import kotlinx.coroutines.launch

@Composable
fun PlanScreen() {
    val app = GcsApp.instance
    val editor = app.planEditor
    val vehicle = app.vehicle
    val plan by editor.plan.collectAsStateWithLifecycle()
    val selected by editor.selected.collectAsStateWithLifecycle()
    val layer by editor.layer.collectAsStateWithLifecycle()
    val tool by editor.tool.collectAsStateWithLifecycle()
    val draft by editor.draft.collectAsStateWithLifecycle()
    val s by vehicle.ui.collectAsStateWithLifecycle()
    val transfer by vehicle.missions.transfer.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var surveyDialog by remember { mutableStateOf(false) }
    var exportMenu by remember { mutableStateOf(false) }

    val home = when {
        s.hasHome -> s.homeLat to s.homeLon
        plan.home != null -> plan.home!!.first to plan.home!!.second
        else -> null
    }

    val exportPlan = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            val homeT = if (s.hasHome) Triple(s.homeLat, s.homeLon, s.homeAlt) else plan.home
            context.contentResolver.openOutputStream(uri)?.use { it.write(PlanFiles.toQgcPlan(plan.copy(home = homeT)).toByteArray()) }
        }.onSuccess { Toaster.show("Plan saved") }.onFailure { Toaster.show("Save failed: ${it.message}") }
    }
    val exportWaypoints = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            val homeT = if (s.hasHome) Triple(s.homeLat, s.homeLon, s.homeAlt) else plan.home
            context.contentResolver.openOutputStream(uri)?.use { it.write(PlanFiles.toWaypoints(plan.mission, homeT).toByteArray()) }
        }.onSuccess { Toaster.show("Waypoints saved") }.onFailure { Toaster.show("Save failed: ${it.message}") }
    }
    val importPlan = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)!!.bufferedReader().readText()
            editor.replacePlan(PlanFiles.parseAny(text))
        }.onSuccess { Toaster.show("Plan loaded") }.onFailure { Toaster.show("Import failed: ${it.message}") }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > 720.dp
        val map: @Composable (Modifier) -> Unit = { m ->
            Box(m) {
                OsmMap(
                    MapOverlays(
                        vehicle = if (s.hasPosition) VehicleMarkerState(s.lat, s.lon, s.headingDeg, s.armed) else null,
                        home = home,
                        mission = plan.mission,
                        selectedMissionIndex = if (layer == MissionType.MISSION) selected else -1,
                        fence = plan.fence, rally = plan.rally, draftPolygon = draft,
                        missionDraggable = layer == MissionType.MISSION,
                    ),
                    Modifier.fillMaxSize(),
                    mapSource = app.settings.mapSource,
                    onTap = { lat, lon ->
                        editor.onMapTap(lat, lon, app.settings.defaultWaypointAlt, app.settings.defaultTakeoffAlt)?.let(Toaster::show)
                    },
                    onMissionMarkerClick = { i -> editor.setLayer(MissionType.MISSION); editor.select(i) },
                    onMissionMarkerDrag = { i, lat, lon ->
                        plan.mission.getOrNull(i)?.let { editor.setItems(MissionType.MISSION, plan.mission.toMutableList().also { l -> l[i] = it.copy(lat = lat, lon = lon) }) }
                    },
                )
                Text(
                    "Tap map: ${tool.label}" + if (draft.isNotEmpty()) " (${draft.size} points)" else "",
                    fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(8.dp).background(Color(0xCC0B1220), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        val panel: @Composable (Modifier) -> Unit = { m ->
            Column(m.background(GcsColors.Background).padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                com.pixhawk.gcslab.ui.components.PillTabs(
                    MissionType.entries.map { t -> "${t.label} ${editor.items(t).size}" }, layer.ordinal,
                    onSelect = { editor.setLayer(MissionType.entries[it]) },
                )
                // Tools for the active layer
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val tools = when (layer) {
                        MissionType.MISSION -> listOf(PlanTool.WAYPOINT, PlanTool.SURVEY, PlanTool.NONE)
                        MissionType.FENCE -> listOf(PlanTool.FENCE_POLYGON, PlanTool.FENCE_CIRCLE, PlanTool.NONE)
                        MissionType.RALLY -> listOf(PlanTool.RALLY, PlanTool.NONE)
                    }
                    tools.forEach { t -> FilterChip(selected = tool == t, onClick = { editor.setTool(t) }, label = { Text(t.label, fontSize = 12.sp) }) }
                }
                if (tool == PlanTool.SURVEY || tool == PlanTool.FENCE_POLYGON) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { editor.undoDraftPoint() }, enabled = draft.isNotEmpty()) { Text("Undo", fontSize = 12.sp) }
                        if (tool == PlanTool.SURVEY) Button(onClick = { surveyDialog = true }, enabled = draft.size >= 3) { Text("Generate survey", fontSize = 12.sp) }
                        else {
                            Button(onClick = { if (!editor.finishFencePolygon(true)) Toaster.show("Need 3+ points") }, enabled = draft.size >= 3) { Text("Keep-in", fontSize = 12.sp) }
                            OutlinedButton(onClick = { if (!editor.finishFencePolygon(false)) Toaster.show("Need 3+ points") }, enabled = draft.size >= 3) { Text("Keep-out", fontSize = 12.sp) }
                        }
                    }
                }

                // Summary
                if (layer == MissionType.MISSION) {
                    val dist = MissionStats.distanceMeters(plan.mission, home)
                    val speed = (vehicle.params.classicValue("WPNAV_SPEED") ?: 500f) / 100f
                    Text(
                        "Distance ${Geo.formatDistance(dist)} · ≈ %.1f min at %.1f m/s".format(dist / speed.coerceAtLeast(0.5f) / 60, speed),
                        fontSize = 12.sp, color = GcsColors.TextDim,
                    )
                }

                // Item list
                val items = editor.items(layer)
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    itemsIndexed(items) { i, item ->
                        val sel = i == selected
                        Column(
                            Modifier.fillMaxWidth()
                                .background(if (sel) GcsColors.SurfaceHigh else Color.Transparent, RoundedCornerShape(8.dp))
                                .clickable { editor.select(if (sel) -1 else i) }
                                .padding(8.dp)
                        ) {
                            Text("${i + 1}. ${item.info.name}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            val detail = buildString {
                                if (item.info.hasPosition && item.hasPosition) append("%.6f, %.6f  ".format(item.lat, item.lon))
                                if (item.info.hasPosition || item.command == Cmd.NAV_TAKEOFF) append("alt %.0f m (%s)".format(item.alt, Frame.name(item.frame)))
                                if (item.command in Cmd.NAV_FENCE_CIRCLE_INCLUSION..Cmd.NAV_FENCE_CIRCLE_EXCLUSION) append("  r=%.0f m".format(item.param1))
                            }
                            if (detail.isNotEmpty()) Text(detail, fontSize = 11.sp, color = GcsColors.TextDim)
                        }
                        if (sel) ItemEditor(item, layer, onChange = { editor.update(i, it) }, onUp = { editor.move(i, -1) }, onDown = { editor.move(i, 1) }, onDelete = { editor.remove(i) })
                    }
                }

                // Transfer progress
                if (transfer.active) {
                    Text(transfer.label, fontSize = 12.sp)
                    LinearProgressIndicator(progress = { if (transfer.total == 0) 0f else transfer.done.toFloat() / transfer.total }, modifier = Modifier.fillMaxWidth())
                } else transfer.lastResult?.let { Text(it, fontSize = 12.sp, color = GcsColors.TextDim) }

                HorizontalDivider()
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(enabled = s.heartbeatOk && !transfer.active, onClick = {
                        scope.launch {
                            vehicle.missions.upload(layer, editor.items(layer)).onSuccess { Toaster.show("${layer.label} uploaded") }
                                .onFailure { Toaster.show(it.message ?: "Upload failed") }
                        }
                    }) { Text("Upload") }
                    OutlinedButton(enabled = s.heartbeatOk && !transfer.active, onClick = {
                        scope.launch {
                            vehicle.missions.download(layer).onSuccess { editor.setItems(layer, it); Toaster.show("${it.size} items downloaded") }
                                .onFailure { Toaster.show(it.message ?: "Download failed") }
                        }
                    }) { Text("Download") }
                    OutlinedButton(onClick = { importPlan.launch(arrayOf("*/*")) }) { Text("Open") }
                    Box {
                        OutlinedButton(onClick = { exportMenu = true }) { Text("Save") }
                        DropdownMenu(expanded = exportMenu, onDismissRequest = { exportMenu = false }) {
                            DropdownMenuItem(text = { Text("QGroundControl .plan") }, onClick = { exportMenu = false; exportPlan.launch("mission.plan") })
                            DropdownMenuItem(text = { Text("Mission Planner .waypoints") }, onClick = { exportMenu = false; exportWaypoints.launch("mission.waypoints") })
                        }
                    }
                    TextButton(onClick = { editor.clearLayer() }) { Text("Clear") }
                    TextButton(enabled = s.heartbeatOk && !transfer.active, onClick = {
                        scope.launch { vehicle.missions.clear(layer).onSuccess { Toaster.show("Vehicle ${layer.label.lowercase()} cleared") }.onFailure { Toaster.show(it.message ?: "Clear failed") } }
                    }) { Text("Clear vehicle", color = GcsColors.Bad) }
                }
            }
        }

        if (wide) Row(Modifier.fillMaxSize()) { map(Modifier.weight(1f).fillMaxHeight()); panel(Modifier.width(360.dp).fillMaxHeight()) }
        else Column(Modifier.fillMaxSize()) { map(Modifier.weight(0.55f).fillMaxWidth()); panel(Modifier.weight(0.45f).fillMaxWidth()) }
    }

    if (surveyDialog) SurveyDialog(
        area = SurveyGenerator.polygonAreaM2(draft),
        defaultAlt = app.settings.defaultWaypointAlt,
        onDismiss = { surveyDialog = false },
        onGenerate = { st ->
            val n = editor.finishSurvey(st)
            Toaster.show(if (n > 0) "Survey: $n items added" else "Survey produced no lines — check spacing")
        },
    )
}

@Composable
private fun ItemEditor(item: MissionItem, layer: MissionType, onChange: (MissionItem) -> Unit, onUp: () -> Unit, onDown: () -> Unit, onDelete: () -> Unit) {
    var typeMenu by remember { mutableStateOf(false) }
    var frameMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (layer == MissionType.MISSION) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box {
                OutlinedButton(onClick = { typeMenu = true }) { Text(item.info.name, fontSize = 12.sp) }
                DropdownMenu(expanded = typeMenu, onDismissRequest = { typeMenu = false }) {
                    CommandInfo.missionPicker.forEach { ci ->
                        DropdownMenuItem(text = { Text(ci.name) }, onClick = {
                            typeMenu = false
                            onChange(item.copy(command = ci.command, frame = if (ci.hasPosition || ci.command == Cmd.NAV_RETURN_TO_LAUNCH) Frame.GLOBAL_RELATIVE_ALT else Frame.MISSION))
                        })
                    }
                }
            }
            if (item.info.hasPosition) Box {
                OutlinedButton(onClick = { frameMenu = true }) { Text(Frame.name(item.frame), fontSize = 12.sp) }
                DropdownMenu(expanded = frameMenu, onDismissRequest = { frameMenu = false }) {
                    listOf(Frame.GLOBAL_RELATIVE_ALT, Frame.GLOBAL, Frame.GLOBAL_TERRAIN_ALT).forEach { f ->
                        DropdownMenuItem(text = { Text(Frame.name(f)) }, onClick = { frameMenu = false; onChange(item.copy(frame = f)) })
                    }
                }
            }
        }
        val labels = item.info.paramLabels
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (item.info.hasPosition || item.command == Cmd.NAV_TAKEOFF) NumberField("Alt (m)", item.alt, { onChange(item.copy(alt = it)) }, Modifier.weight(1f))
            labels.getOrNull(0)?.let { NumberField(it, item.param1, { v -> onChange(item.copy(param1 = v)) }, Modifier.weight(1f)) }
        }
        val rest = listOfNotNull(labels.getOrNull(1)?.let { 2 to it }, labels.getOrNull(2)?.let { 3 to it }, labels.getOrNull(3)?.let { 4 to it })
        if (rest.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            rest.forEach { (idx, label) ->
                val v = when (idx) { 2 -> item.param2; 3 -> item.param3; else -> item.param4 }
                NumberField(label, v, { nv ->
                    onChange(when (idx) { 2 -> item.copy(param2 = nv); 3 -> item.copy(param3 = nv); else -> item.copy(param4 = nv) })
                }, Modifier.weight(1f))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onUp) { Icon(Icons.Filled.ArrowUpward, "Move up") }
            IconButton(onClick = onDown) { Icon(Icons.Filled.ArrowDownward, "Move down") }
            IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Delete", tint = GcsColors.Bad) }
        }
    }
}

@Composable
private fun SurveyDialog(area: Double, defaultAlt: Float, onDismiss: () -> Unit, onGenerate: (SurveySettings) -> Unit) {
    var alt by remember { mutableStateOf(defaultAlt) }
    var angle by remember { mutableStateOf(0f) }
    var sidelap by remember { mutableStateOf(70f) }
    var sensorW by remember { mutableStateOf(6.17f) }
    var focal by remember { mutableStateOf(4.5f) }
    var trigger by remember { mutableStateOf(0f) }
    var speed by remember { mutableStateOf(5f) }
    val spacing = SurveyGenerator.lineSpacingFor(alt, sensorW, focal, sidelap)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Survey grid") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Area %.2f ha · line spacing %.1f m".format(area / 10_000, spacing), fontSize = 13.sp, color = GcsColors.TextDim)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NumberField("Altitude (m)", alt, { alt = it }, Modifier.weight(1f))
                    NumberField("Angle (°)", angle, { angle = it }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NumberField("Sensor width (mm)", sensorW, { sensorW = it }, Modifier.weight(1f))
                    NumberField("Focal length (mm)", focal, { focal = it }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NumberField("Side overlap (%)", sidelap, { sidelap = it.coerceIn(0f, 95f) }, Modifier.weight(1f))
                    NumberField("Speed (m/s)", speed, { speed = it }, Modifier.weight(1f))
                }
                NumberField("Camera trigger distance (m, 0 = off)", trigger, { trigger = it })
            }
        },
        confirmButton = {
            Button(onClick = {
                onGenerate(SurveySettings(alt, spacing.coerceAtLeast(1f), angle, trigger, speed = speed)); onDismiss()
            }) { Text("Generate") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
