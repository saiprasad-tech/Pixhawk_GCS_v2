package com.pixhawk.gcslab.vehicle

import com.MAVLink.enums.MAV_AUTOPILOT
import com.MAVLink.enums.MAV_TYPE

enum class Firmware(val label: String, val paramMetadataName: String?) {
    ARDUCOPTER("ArduCopter", "ArduCopter"),
    ARDUPLANE("ArduPlane", "ArduPlane"),
    ARDUROVER("ArduRover", "Rover"),
    ARDUSUB("ArduSub", "ArduSub"),
    PX4("PX4", null),
    GENERIC("Generic MAVLink", null),
    UNKNOWN("Unknown", null);

    val isArduPilot: Boolean get() = this in setOf(ARDUCOPTER, ARDUPLANE, ARDUROVER, ARDUSUB)

    companion object {
        fun detect(autopilot: Int, type: Int): Firmware = when (autopilot) {
            MAV_AUTOPILOT.MAV_AUTOPILOT_ARDUPILOTMEGA -> when (type) {
                MAV_TYPE.MAV_TYPE_FIXED_WING -> ARDUPLANE
                in 19..25 -> ARDUPLANE // MAV_TYPE_VTOL_* (QuadPlane, tailsitters, tiltrotors)
                MAV_TYPE.MAV_TYPE_GROUND_ROVER, MAV_TYPE.MAV_TYPE_SURFACE_BOAT -> ARDUROVER
                MAV_TYPE.MAV_TYPE_SUBMARINE -> ARDUSUB
                else -> ARDUCOPTER
            }
            MAV_AUTOPILOT.MAV_AUTOPILOT_PX4 -> PX4
            MAV_AUTOPILOT.MAV_AUTOPILOT_INVALID -> UNKNOWN
            else -> GENERIC
        }
    }
}

/** A flight mode as shown to the user and the custom_mode value the autopilot expects. */
data class FlightMode(val name: String, val customMode: Long)

object FlightModes {
    private val copter = listOf(
        "STABILIZE" to 0, "ACRO" to 1, "ALT_HOLD" to 2, "AUTO" to 3, "GUIDED" to 4, "LOITER" to 5,
        "RTL" to 6, "CIRCLE" to 7, "LAND" to 9, "DRIFT" to 11, "SPORT" to 13, "FLIP" to 14,
        "AUTOTUNE" to 15, "POSHOLD" to 16, "BRAKE" to 17, "THROW" to 18, "AVOID_ADSB" to 19,
        "GUIDED_NOGPS" to 20, "SMART_RTL" to 21, "FLOWHOLD" to 22, "FOLLOW" to 23, "ZIGZAG" to 24,
        "SYSTEMID" to 25, "AUTOROTATE" to 26, "AUTO_RTL" to 27, "TURTLE" to 28,
    )
    private val plane = listOf(
        "MANUAL" to 0, "CIRCLE" to 1, "STABILIZE" to 2, "TRAINING" to 3, "ACRO" to 4, "FBWA" to 5,
        "FBWB" to 6, "CRUISE" to 7, "AUTOTUNE" to 8, "AUTO" to 10, "RTL" to 11, "LOITER" to 12,
        "TAKEOFF" to 13, "AVOID_ADSB" to 14, "GUIDED" to 15, "QSTABILIZE" to 17, "QHOVER" to 18,
        "QLOITER" to 19, "QLAND" to 20, "QRTL" to 21, "QAUTOTUNE" to 22, "QACRO" to 23,
        "THERMAL" to 24, "LOITER_ALT_QLAND" to 25,
    )
    private val rover = listOf(
        "MANUAL" to 0, "ACRO" to 1, "STEERING" to 3, "HOLD" to 4, "LOITER" to 5, "FOLLOW" to 6,
        "SIMPLE" to 7, "DOCK" to 8, "CIRCLE" to 9, "AUTO" to 10, "RTL" to 11, "SMART_RTL" to 12,
        "GUIDED" to 15,
    )
    private val sub = listOf(
        "STABILIZE" to 0, "ACRO" to 1, "ALT_HOLD" to 2, "AUTO" to 3, "GUIDED" to 4, "CIRCLE" to 7,
        "SURFACE" to 9, "POSHOLD" to 16, "MANUAL" to 19, "MOTOR_DETECT" to 20, "SURFTRAK" to 21,
    )

    private fun px4(main: Int, sub: Int = 0): Long = (main.toLong() shl 16) or (sub.toLong() shl 24)
    private val px4Modes = listOf(
        FlightMode("MANUAL", px4(1)), FlightMode("STABILIZED", px4(7)), FlightMode("ACRO", px4(5)),
        FlightMode("ALTCTL", px4(2)), FlightMode("POSCTL", px4(3)), FlightMode("OFFBOARD", px4(6)),
        FlightMode("TAKEOFF", px4(4, 2)), FlightMode("HOLD", px4(4, 3)), FlightMode("MISSION", px4(4, 4)),
        FlightMode("RTL", px4(4, 5)), FlightMode("LAND", px4(4, 6)), FlightMode("FOLLOW", px4(4, 8)),
        FlightMode("PRECLAND", px4(4, 9)),
    )

    fun modesFor(fw: Firmware): List<FlightMode> = when (fw) {
        Firmware.ARDUCOPTER -> copter.map { FlightMode(it.first, it.second.toLong()) }
        Firmware.ARDUPLANE -> plane.map { FlightMode(it.first, it.second.toLong()) }
        Firmware.ARDUROVER -> rover.map { FlightMode(it.first, it.second.toLong()) }
        Firmware.ARDUSUB -> sub.map { FlightMode(it.first, it.second.toLong()) }
        Firmware.PX4 -> px4Modes
        else -> emptyList()
    }

    fun name(fw: Firmware, customMode: Long): String {
        if (fw == Firmware.PX4) {
            // PX4 sometimes reports sub-mode 0 for non-AUTO modes; compare main mode only then.
            px4Modes.firstOrNull { it.customMode == customMode }?.let { return it.name }
            val main = (customMode shr 16) and 0xFF
            return px4Modes.firstOrNull { ((it.customMode shr 16) and 0xFF) == main && main != 4L }?.name
                ?: "MODE $customMode"
        }
        return modesFor(fw).firstOrNull { it.customMode == customMode }?.name ?: "MODE $customMode"
    }

    fun find(fw: Firmware, name: String): FlightMode? = modesFor(fw).firstOrNull { it.name.equals(name, true) }

    /** The mode names used by quick actions, per firmware. */
    fun guided(fw: Firmware) = when (fw) { Firmware.PX4 -> "HOLD"; else -> "GUIDED" }
    fun rtl(fw: Firmware) = "RTL"
    fun land(fw: Firmware) = when (fw) { Firmware.ARDUPLANE -> "QLAND"; Firmware.ARDUROVER -> "HOLD"; else -> "LAND" }
    fun auto(fw: Firmware) = when (fw) { Firmware.PX4 -> "MISSION"; else -> "AUTO" }
    fun hold(fw: Firmware) = when (fw) {
        Firmware.ARDUCOPTER -> "BRAKE"; Firmware.ARDUPLANE -> "LOITER"; Firmware.ARDUROVER -> "HOLD"
        Firmware.ARDUSUB -> "POSHOLD"; Firmware.PX4 -> "HOLD"; else -> "LOITER"
    }
}
