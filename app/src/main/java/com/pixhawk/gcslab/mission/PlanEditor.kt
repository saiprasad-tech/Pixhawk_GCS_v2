package com.pixhawk.gcslab.mission

import com.pixhawk.gcslab.vehicle.Cmd
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class PlanTool(val label: String) {
    WAYPOINT("Waypoint"), SURVEY("Survey area"), FENCE_POLYGON("Fence polygon"), FENCE_CIRCLE("Fence circle"), RALLY("Rally point"), NONE("Select")
}

/** Editable plan held across navigation (the Plan screen's model). */
class PlanEditor {
    private val _plan = MutableStateFlow(Plan())
    val plan: StateFlow<Plan> = _plan.asStateFlow()
    private val _selected = MutableStateFlow(-1)
    val selected: StateFlow<Int> = _selected.asStateFlow()
    private val _layer = MutableStateFlow(MissionType.MISSION)
    val layer: StateFlow<MissionType> = _layer.asStateFlow()
    private val _tool = MutableStateFlow(PlanTool.WAYPOINT)
    val tool: StateFlow<PlanTool> = _tool.asStateFlow()
    private val _draft = MutableStateFlow<List<Pair<Double, Double>>>(emptyList())
    val draft: StateFlow<List<Pair<Double, Double>>> = _draft.asStateFlow()

    fun setLayer(t: MissionType) {
        _layer.value = t; _selected.value = -1; _draft.value = emptyList()
        _tool.value = when (t) { MissionType.MISSION -> PlanTool.WAYPOINT; MissionType.FENCE -> PlanTool.FENCE_POLYGON; MissionType.RALLY -> PlanTool.RALLY }
    }
    fun setTool(t: PlanTool) { _tool.value = t; _draft.value = emptyList() }
    fun select(i: Int) { _selected.value = i }

    fun items(type: MissionType = _layer.value): List<MissionItem> = when (type) {
        MissionType.MISSION -> _plan.value.mission; MissionType.FENCE -> _plan.value.fence; MissionType.RALLY -> _plan.value.rally
    }

    fun setItems(type: MissionType, items: List<MissionItem>) = _plan.update {
        when (type) { MissionType.MISSION -> it.copy(mission = items); MissionType.FENCE -> it.copy(fence = items); MissionType.RALLY -> it.copy(rally = items) }
    }

    fun replacePlan(p: Plan) { _plan.value = p; _selected.value = -1; _draft.value = emptyList() }

    fun setHome(lat: Double, lon: Double, alt: Float) = _plan.update { it.copy(home = Triple(lat, lon, alt)) }

    /** Handles a map tap according to the active tool. Returns a message for the user, if any. */
    fun onMapTap(lat: Double, lon: Double, defaultAlt: Float, takeoffAlt: Float): String? {
        when (_tool.value) {
            PlanTool.WAYPOINT -> {
                val m = _plan.value.mission.toMutableList()
                if (m.isEmpty()) m += MissionItem.takeoff(takeoffAlt)
                val insertAt = if (_selected.value in m.indices) _selected.value + 1 else m.size
                m.add(insertAt, MissionItem.waypoint(lat, lon, defaultAlt))
                setItems(MissionType.MISSION, m)
                _selected.value = insertAt
            }
            PlanTool.RALLY -> setItems(MissionType.RALLY, _plan.value.rally + MissionItem(Cmd.NAV_RALLY_POINT, Frame.GLOBAL_RELATIVE_ALT, lat = lat, lon = lon, alt = defaultAlt))
            PlanTool.SURVEY, PlanTool.FENCE_POLYGON -> _draft.update { it + (lat to lon) }
            PlanTool.FENCE_CIRCLE -> {
                setItems(MissionType.FENCE, _plan.value.fence + MissionItem(Cmd.NAV_FENCE_CIRCLE_INCLUSION, Frame.GLOBAL, param1 = 100f, lat = lat, lon = lon))
                _selected.value = _plan.value.fence.lastIndex
                return "Circle fence added (100 m). Edit the radius in the list."
            }
            PlanTool.NONE -> Unit
        }
        return null
    }

    fun undoDraftPoint() = _draft.update { it.dropLast(1) }
    fun clearDraft() { _draft.value = emptyList() }

    fun finishFencePolygon(inclusion: Boolean): Boolean {
        val pts = _draft.value
        if (pts.size < 3) return false
        val cmd = if (inclusion) Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION else Cmd.NAV_FENCE_POLYGON_VERTEX_EXCLUSION
        setItems(MissionType.FENCE, _plan.value.fence + pts.map { MissionItem(cmd, Frame.GLOBAL, param1 = pts.size.toFloat(), lat = it.first, lon = it.second) })
        _draft.value = emptyList()
        return true
    }

    fun finishSurvey(settings: SurveySettings): Int {
        val generated = SurveyGenerator.generate(_draft.value, settings)
        if (generated.isEmpty()) return 0
        val m = _plan.value.mission.toMutableList()
        if (m.isEmpty()) m += MissionItem.takeoff(settings.altitude)
        m += generated
        setItems(MissionType.MISSION, m)
        _draft.value = emptyList()
        return generated.size
    }

    fun update(index: Int, item: MissionItem) {
        val list = items().toMutableList()
        if (index !in list.indices) return
        // Keep fence polygon vertex counts consistent when a vertex changes type.
        list[index] = item
        setItems(_layer.value, list)
    }

    fun move(index: Int, delta: Int) {
        val list = items().toMutableList()
        val to = index + delta
        if (index !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(index))
        setItems(_layer.value, list)
        _selected.value = to
    }

    fun remove(index: Int) {
        val list = items()
        if (index !in list.indices) return
        if (_layer.value == MissionType.FENCE) {
            // Polygon vertices travel as a group (param1 = vertex count): removing one removes the polygon.
            var i = 0
            while (i < list.size) {
                val f = list[i]
                val isPoly = f.command == Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION || f.command == Cmd.NAV_FENCE_POLYGON_VERTEX_EXCLUSION
                val n = if (isPoly) f.param1.toInt().coerceAtLeast(1) else 1
                if (index in i until i + n) {
                    setItems(MissionType.FENCE, list.subList(0, i) + list.subList(minOf(i + n, list.size), list.size))
                    break
                }
                i += n
            }
        } else setItems(_layer.value, list.filterIndexed { i, _ -> i != index })
        _selected.value = -1
    }

    fun clearLayer() { setItems(_layer.value, emptyList()); _selected.value = -1; _draft.value = emptyList() }
}
