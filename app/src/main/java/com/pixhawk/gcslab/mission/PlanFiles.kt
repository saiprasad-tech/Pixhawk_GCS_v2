package com.pixhawk.gcslab.mission

import com.pixhawk.gcslab.vehicle.Cmd
import org.json.JSONArray
import org.json.JSONObject

/** A complete plan: mission + geofence + rally points + planned home. */
data class Plan(
    val mission: List<MissionItem> = emptyList(),
    val fence: List<MissionItem> = emptyList(),
    val rally: List<MissionItem> = emptyList(),
    val home: Triple<Double, Double, Float>? = null,
)

/**
 * Plan import/export:
 *  - QGroundControl `.plan` (JSON, mission + fence + rally)
 *  - Mission Planner / ArduPilot `.waypoints` ("QGC WPL 110" text, mission only)
 */
object PlanFiles {

    // ------------------------------------------------------------------ QGC .plan

    fun toQgcPlan(plan: Plan, firmwareType: Int = 3, vehicleType: Int = 2): String {
        val items = JSONArray()
        plan.mission.forEachIndexed { i, m ->
            items.put(JSONObject().apply {
                put("type", "SimpleItem")
                put("autoContinue", m.autoContinue)
                put("command", m.command)
                put("doJumpId", i + 1)
                put("frame", m.frame)
                put("params", JSONArray().apply {
                    put(m.param1.toDouble()); put(m.param2.toDouble()); put(m.param3.toDouble()); put(m.param4.toDouble())
                    put(if (m.info.hasPosition) m.lat else 0.0); put(if (m.info.hasPosition) m.lon else 0.0); put(m.alt.toDouble())
                })
                put("Altitude", m.alt.toDouble())
                put("AltitudeMode", if (m.frame == Frame.GLOBAL) 2 else if (m.frame == Frame.GLOBAL_TERRAIN_ALT) 3 else 1)
                put("AMSLAltAboveTerrain", JSONObject.NULL)
            })
        }
        val home = plan.home ?: plan.mission.firstOrNull { it.hasPosition }?.let { Triple(it.lat, it.lon, 0f) }
        val mission = JSONObject().apply {
            put("cruiseSpeed", 15); put("hoverSpeed", 5)
            put("firmwareType", firmwareType); put("vehicleType", vehicleType)
            put("globalPlanAltitudeMode", 1)
            put("items", items)
            put("plannedHomePosition", JSONArray().apply {
                put(home?.first ?: 0.0); put(home?.second ?: 0.0); put((home?.third ?: 0f).toDouble())
            })
            put("version", 2)
        }
        // Fence: consecutive polygon vertices form polygons; circles stand alone.
        val polygons = JSONArray()
        val circles = JSONArray()
        var i = 0
        while (i < plan.fence.size) {
            val f = plan.fence[i]
            when (f.command) {
                Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION, Cmd.NAV_FENCE_POLYGON_VERTEX_EXCLUSION -> {
                    val n = f.param1.toInt().coerceAtLeast(1)
                    val pts = JSONArray()
                    for (k in i until minOf(i + n, plan.fence.size)) pts.put(JSONArray().put(plan.fence[k].lat).put(plan.fence[k].lon))
                    polygons.put(JSONObject().put("inclusion", f.command == Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION).put("polygon", pts).put("version", 1))
                    i += n
                }
                Cmd.NAV_FENCE_CIRCLE_INCLUSION, Cmd.NAV_FENCE_CIRCLE_EXCLUSION -> {
                    circles.put(JSONObject()
                        .put("inclusion", f.command == Cmd.NAV_FENCE_CIRCLE_INCLUSION)
                        .put("circle", JSONObject().put("center", JSONArray().put(f.lat).put(f.lon)).put("radius", f.param1.toDouble()))
                        .put("version", 1))
                    i++
                }
                else -> i++
            }
        }
        val rally = JSONArray()
        plan.rally.forEach { rally.put(JSONArray().put(it.lat).put(it.lon).put(it.alt.toDouble())) }

        return JSONObject().apply {
            put("fileType", "Plan")
            put("groundStation", "PixhawkGCS")
            put("version", 1)
            put("mission", mission)
            put("geoFence", JSONObject().put("circles", circles).put("polygons", polygons).put("version", 2))
            put("rallyPoints", JSONObject().put("points", rally).put("version", 2))
        }.toString(2)
    }

    fun fromQgcPlan(text: String): Plan {
        val root = JSONObject(text)
        require(root.optString("fileType") == "Plan") { "Not a QGroundControl plan file" }
        val m = root.getJSONObject("mission")
        val out = ArrayList<MissionItem>()
        val items = m.optJSONArray("items") ?: JSONArray()
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            if (it.optString("type") == "SimpleItem") out += simpleItem(it)
            else if (it.optString("type") == "ComplexItem") {
                // Survey/corridor scans: QGC stores the generated items under TransectStyleComplexItem.Items
                val inner = it.optJSONObject("TransectStyleComplexItem")?.optJSONArray("Items") ?: continue
                for (k in 0 until inner.length()) out += simpleItem(inner.getJSONObject(k))
            }
        }
        val home = m.optJSONArray("plannedHomePosition")?.let { Triple(it.optDouble(0), it.optDouble(1), it.optDouble(2).toFloat()) }

        val fence = ArrayList<MissionItem>()
        root.optJSONObject("geoFence")?.let { gf ->
            val polys = gf.optJSONArray("polygons") ?: JSONArray()
            for (i in 0 until polys.length()) {
                val p = polys.getJSONObject(i)
                val pts = p.getJSONArray("polygon")
                val cmd = if (p.optBoolean("inclusion", true)) Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION else Cmd.NAV_FENCE_POLYGON_VERTEX_EXCLUSION
                for (k in 0 until pts.length()) {
                    val pt = pts.getJSONArray(k)
                    fence += MissionItem(cmd, Frame.GLOBAL, param1 = pts.length().toFloat(), lat = pt.getDouble(0), lon = pt.getDouble(1))
                }
            }
            val circles = gf.optJSONArray("circles") ?: JSONArray()
            for (i in 0 until circles.length()) {
                val c = circles.getJSONObject(i)
                val circle = c.getJSONObject("circle")
                val center = circle.getJSONArray("center")
                val cmd = if (c.optBoolean("inclusion", true)) Cmd.NAV_FENCE_CIRCLE_INCLUSION else Cmd.NAV_FENCE_CIRCLE_EXCLUSION
                fence += MissionItem(cmd, Frame.GLOBAL, param1 = circle.getDouble("radius").toFloat(), lat = center.getDouble(0), lon = center.getDouble(1))
            }
        }
        val rally = ArrayList<MissionItem>()
        root.optJSONObject("rallyPoints")?.optJSONArray("points")?.let { pts ->
            for (i in 0 until pts.length()) {
                val p = pts.getJSONArray(i)
                rally += MissionItem(Cmd.NAV_RALLY_POINT, Frame.GLOBAL_RELATIVE_ALT, lat = p.getDouble(0), lon = p.getDouble(1), alt = p.optDouble(2, 30.0).toFloat())
            }
        }
        return Plan(out, fence, rally, home)
    }

    private fun simpleItem(o: JSONObject): MissionItem {
        val p = o.getJSONArray("params")
        fun d(i: Int) = if (p.isNull(i)) 0.0 else p.optDouble(i, 0.0).let { if (it.isNaN()) 0.0 else it }
        return MissionItem(
            command = o.getInt("command"), frame = o.optInt("frame", Frame.GLOBAL_RELATIVE_ALT),
            param1 = d(0).toFloat(), param2 = d(1).toFloat(), param3 = d(2).toFloat(), param4 = d(3).toFloat(),
            lat = d(4), lon = d(5), alt = d(6).toFloat(), autoContinue = o.optBoolean("autoContinue", true),
        )
    }

    // ------------------------------------------------------------------ Mission Planner .waypoints

    fun toWaypoints(mission: List<MissionItem>, home: Triple<Double, Double, Float>?): String = buildString {
        appendLine("QGC WPL 110")
        val h = home ?: Triple(0.0, 0.0, 0f)
        appendLine("0\t1\t0\t16\t0\t0\t0\t0\t%.8f\t%.8f\t%.2f\t1".format(h.first, h.second, h.third))
        mission.forEachIndexed { i, m ->
            appendLine(
                "%d\t0\t%d\t%d\t%.8f\t%.8f\t%.8f\t%.8f\t%.8f\t%.8f\t%.6f\t%d".format(
                    i + 1, m.frame, m.command, m.param1, m.param2, m.param3, m.param4, m.lat, m.lon, m.alt, if (m.autoContinue) 1 else 0,
                )
            )
        }
    }

    fun fromWaypoints(text: String): Plan {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        require(lines.firstOrNull()?.startsWith("QGC WPL") == true) { "Not a .waypoints file" }
        var home: Triple<Double, Double, Float>? = null
        val items = ArrayList<MissionItem>()
        for (line in lines.drop(1)) {
            val f = line.split('\t', ' ').filter { it.isNotEmpty() }
            if (f.size < 12) continue
            val item = MissionItem(
                command = f[3].toInt(), frame = f[2].toInt(),
                param1 = f[4].toFloat(), param2 = f[5].toFloat(), param3 = f[6].toFloat(), param4 = f[7].toFloat(),
                lat = f[8].toDouble(), lon = f[9].toDouble(), alt = f[10].toFloat(), autoContinue = f[11].toInt() != 0,
            )
            if (f[0] == "0") home = Triple(item.lat, item.lon, item.alt) else items += item
        }
        return Plan(mission = items, home = home)
    }

    fun parseAny(text: String): Plan = if (text.trimStart().startsWith("{")) fromQgcPlan(text) else fromWaypoints(text)
}
