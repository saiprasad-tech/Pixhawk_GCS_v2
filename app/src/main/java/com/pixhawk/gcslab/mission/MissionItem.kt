package com.pixhawk.gcslab.mission

import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.Cmd

/** MAV_MISSION_TYPE */
enum class MissionType(val id: Int, val label: String) { MISSION(0, "Mission"), FENCE(1, "Geofence"), RALLY(2, "Rally") }

object Frame {
    const val GLOBAL = 0                 // altitude AMSL
    const val MISSION = 2                // no position (DO_ commands)
    const val GLOBAL_RELATIVE_ALT = 3    // altitude above home
    const val GLOBAL_TERRAIN_ALT = 10    // altitude above terrain
    fun name(f: Int) = when (f) { GLOBAL, 5 -> "AMSL"; GLOBAL_RELATIVE_ALT, 6 -> "Relative"; GLOBAL_TERRAIN_ALT, 11 -> "Terrain"; MISSION -> "—"; else -> "Frame $f" }
}

/** One mission/fence/rally item, independent of MAVLink classes so it can be saved and unit-tested. */
data class MissionItem(
    val command: Int,
    val frame: Int = Frame.GLOBAL_RELATIVE_ALT,
    val param1: Float = 0f,
    val param2: Float = 0f,
    val param3: Float = 0f,
    val param4: Float = 0f,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val alt: Float = 0f,
    val autoContinue: Boolean = true,
) {
    val info: CommandInfo get() = CommandInfo.of(command)
    val hasPosition: Boolean get() = info.hasPosition && !(lat == 0.0 && lon == 0.0)
    val isNav: Boolean get() = command < 95 || command == Cmd.NAV_RALLY_POINT

    companion object {
        fun waypoint(lat: Double, lon: Double, alt: Float, holdSec: Float = 0f) =
            MissionItem(Cmd.NAV_WAYPOINT, param1 = holdSec, lat = lat, lon = lon, alt = alt)
        fun takeoff(alt: Float, lat: Double = 0.0, lon: Double = 0.0) =
            MissionItem(Cmd.NAV_TAKEOFF, lat = lat, lon = lon, alt = alt)
        fun rtl() = MissionItem(Cmd.NAV_RETURN_TO_LAUNCH, frame = Frame.GLOBAL_RELATIVE_ALT)
        fun land(lat: Double = 0.0, lon: Double = 0.0) = MissionItem(Cmd.NAV_LAND, lat = lat, lon = lon)
        fun changeSpeed(speed: Float) = MissionItem(Cmd.DO_CHANGE_SPEED, frame = Frame.MISSION, param1 = 1f, param2 = speed, param3 = -1f)
        fun camTriggerDistance(meters: Float) = MissionItem(Cmd.DO_SET_CAM_TRIGG_DIST, frame = Frame.MISSION, param1 = meters, param3 = 1f)
    }
}

/** Human-readable description of each supported command and the meaning of its params. */
data class CommandInfo(
    val command: Int,
    val name: String,
    val hasPosition: Boolean,
    val paramLabels: List<String?> = listOf(null, null, null, null),
) {
    companion object {
        val supported: List<CommandInfo> = listOf(
            CommandInfo(Cmd.NAV_WAYPOINT, "Waypoint", true, listOf("Hold (s)", "Accept radius (m)", "Pass radius (m)", "Yaw (deg)")),
            CommandInfo(Cmd.NAV_SPLINE_WAYPOINT, "Spline waypoint", true, listOf("Hold (s)", null, null, null)),
            CommandInfo(Cmd.NAV_TAKEOFF, "Takeoff", true, listOf("Pitch (plane, deg)", null, null, "Yaw (deg)")),
            CommandInfo(Cmd.NAV_VTOL_TAKEOFF, "VTOL takeoff", true),
            CommandInfo(Cmd.NAV_LAND, "Land", true, listOf("Abort alt (m)", "Precision land", null, "Yaw (deg)")),
            CommandInfo(Cmd.NAV_VTOL_LAND, "VTOL land", true),
            CommandInfo(Cmd.NAV_RETURN_TO_LAUNCH, "Return to launch", false),
            CommandInfo(Cmd.NAV_LOITER_TIME, "Loiter (time)", true, listOf("Time (s)", null, "Radius (m)", null)),
            CommandInfo(Cmd.NAV_LOITER_TURNS, "Loiter (turns)", true, listOf("Turns", null, "Radius (m)", null)),
            CommandInfo(Cmd.NAV_LOITER_UNLIM, "Loiter (unlimited)", true, listOf(null, null, "Radius (m)", null)),
            CommandInfo(Cmd.NAV_DELAY, "Delay", false, listOf("Delay (s)", "Hour (UTC)", "Minute", "Second")),
            CommandInfo(Cmd.CONDITION_YAW, "Set yaw", false, listOf("Heading (deg)", "Rate (deg/s)", "Direction -1/1", "Relative 0/1")),
            CommandInfo(Cmd.DO_CHANGE_SPEED, "Change speed", false, listOf("Type 0=air 1=ground", "Speed (m/s)", "Throttle (%)", null)),
            CommandInfo(Cmd.DO_JUMP, "Jump to item", false, listOf("Item #", "Repeat count", null, null)),
            CommandInfo(Cmd.DO_SET_ROI_LOCATION, "Region of interest", true),
            CommandInfo(Cmd.DO_SET_ROI_NONE, "Clear ROI", false),
            CommandInfo(Cmd.DO_SET_CAM_TRIGG_DIST, "Camera trigger distance", false, listOf("Distance (m)", "Shutter (ms)", "Trigger now 0/1", null)),
            CommandInfo(Cmd.DO_DIGICAM_CONTROL, "Take photo", false, listOf("Session", "Zoom", "Zoom step", "Focus lock")),
            CommandInfo(Cmd.DO_SET_SERVO, "Set servo", false, listOf("Servo #", "PWM", null, null)),
            CommandInfo(Cmd.DO_GRIPPER, "Gripper", false, listOf("Gripper #", "0=release 1=grab", null, null)),
            CommandInfo(Cmd.DO_MOUNT_CONTROL, "Gimbal angle", false, listOf("Pitch (deg)", "Roll (deg)", "Yaw (deg)", null)),
            CommandInfo(Cmd.DO_FENCE_ENABLE, "Fence enable", false, listOf("0=off 1=on", null, null, null)),
            CommandInfo(Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION, "Fence vertex (inclusion)", true, listOf("Vertex count", "Group", null, null)),
            CommandInfo(Cmd.NAV_FENCE_POLYGON_VERTEX_EXCLUSION, "Fence vertex (exclusion)", true, listOf("Vertex count", null, null, null)),
            CommandInfo(Cmd.NAV_FENCE_CIRCLE_INCLUSION, "Fence circle (inclusion)", true, listOf("Radius (m)", "Group", null, null)),
            CommandInfo(Cmd.NAV_FENCE_CIRCLE_EXCLUSION, "Fence circle (exclusion)", true, listOf("Radius (m)", null, null, null)),
            CommandInfo(Cmd.NAV_RALLY_POINT, "Rally point", true),
        )
        private val byId = supported.associateBy { it.command }
        fun of(command: Int): CommandInfo = byId[command] ?: CommandInfo(command, "Command $command", true)
        /** Commands offered in the mission editor's type picker. */
        val missionPicker = supported.filter { it.command < 5000 }
    }
}

object MissionStats {
    /** Total horizontal path length through positioned nav items, starting at [home] if known. */
    fun distanceMeters(items: List<MissionItem>, home: Pair<Double, Double>?): Double {
        var total = 0.0
        var prev = home
        for (it in items) {
            if (!it.hasPosition || !it.isNav) continue
            prev?.let { p -> total += Geo.distanceMeters(p.first, p.second, it.lat, it.lon) }
            prev = it.lat to it.lon
        }
        return total
    }
}
