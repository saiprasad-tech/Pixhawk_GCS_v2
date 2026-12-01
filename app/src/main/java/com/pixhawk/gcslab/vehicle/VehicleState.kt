package com.pixhawk.gcslab.vehicle

import com.pixhawk.gcslab.util.Geo

/** MAVLink command ids used by the GCS (common + ardupilotmega dialects). */
object Cmd {
    const val NAV_WAYPOINT = 16
    const val NAV_LOITER_UNLIM = 17
    const val NAV_LOITER_TURNS = 18
    const val NAV_LOITER_TIME = 19
    const val NAV_RETURN_TO_LAUNCH = 20
    const val NAV_LAND = 21
    const val NAV_TAKEOFF = 22
    const val NAV_SPLINE_WAYPOINT = 82
    const val NAV_VTOL_TAKEOFF = 84
    const val NAV_VTOL_LAND = 85
    const val NAV_DELAY = 93
    const val CONDITION_DELAY = 112
    const val CONDITION_YAW = 115
    const val DO_SET_MODE = 176
    const val DO_JUMP = 177
    const val DO_CHANGE_SPEED = 178
    const val DO_SET_HOME = 179
    const val DO_SET_SERVO = 183
    const val DO_REPOSITION = 192
    const val DO_SET_ROI_LOCATION = 195
    const val DO_SET_ROI_NONE = 197
    const val DO_DIGICAM_CONTROL = 203
    const val DO_MOUNT_CONTROL = 205
    const val DO_SET_CAM_TRIGG_DIST = 206
    const val DO_FENCE_ENABLE = 207
    const val DO_MOTOR_TEST = 209
    const val DO_GRIPPER = 211
    const val PREFLIGHT_CALIBRATION = 241
    const val PREFLIGHT_STORAGE = 245
    const val PREFLIGHT_REBOOT_SHUTDOWN = 246
    const val MISSION_START = 300
    const val COMPONENT_ARM_DISARM = 400
    const val GET_HOME_POSITION = 410
    const val SET_MESSAGE_INTERVAL = 511
    const val REQUEST_MESSAGE = 512
    const val REQUEST_AUTOPILOT_CAPABILITIES = 520
    const val IMAGE_START_CAPTURE = 2000
    const val VIDEO_START_CAPTURE = 2500
    const val VIDEO_STOP_CAPTURE = 2501
    const val NAV_FENCE_POLYGON_VERTEX_INCLUSION = 5001
    const val NAV_FENCE_POLYGON_VERTEX_EXCLUSION = 5002
    const val NAV_FENCE_CIRCLE_INCLUSION = 5003
    const val NAV_FENCE_CIRCLE_EXCLUSION = 5004
    const val NAV_RALLY_POINT = 5100
    const val FIXED_MAG_CAL_YAW = 42006
    const val DO_START_MAG_CAL = 42424
    const val DO_ACCEPT_MAG_CAL = 42425
    const val DO_CANCEL_MAG_CAL = 42426
    const val ACCELCAL_VEHICLE_POS = 42429

    const val ARM_FORCE_MAGIC = 21196f
}

object MavResult {
    const val ACCEPTED = 0
    const val TEMPORARILY_REJECTED = 1
    const val DENIED = 2
    const val UNSUPPORTED = 3
    const val FAILED = 4
    const val IN_PROGRESS = 5
    const val CANCELLED = 6

    fun name(r: Int?): String = when (r) {
        null -> "no response"
        ACCEPTED -> "accepted"
        TEMPORARILY_REJECTED -> "temporarily rejected"
        DENIED -> "denied"
        UNSUPPORTED -> "unsupported"
        FAILED -> "failed"
        IN_PROGRESS -> "in progress"
        CANCELLED -> "cancelled"
        else -> "result $r"
    }
}

data class CommandResult(val command: Int, val result: Int?) {
    val ok: Boolean get() = result == MavResult.ACCEPTED || result == MavResult.IN_PROGRESS
    val text: String get() = MavResult.name(result)
}

data class StatusMessage(val timeMillis: Long, val severity: Int, val text: String) {
    /** MAV_SEVERITY: 0 emergency … 3 error, 4 warning, 5 notice, 6 info, 7 debug. */
    val isError: Boolean get() = severity <= 3
    val isWarning: Boolean get() = severity == 4
}

/** Immutable snapshot of everything the UI shows about the vehicle. */
data class VehicleState(
    val heartbeatOk: Boolean = false,
    val lastHeartbeatMillis: Long = 0,
    val systemId: Int = 0,
    val componentId: Int = 0,
    val firmware: Firmware = Firmware.UNKNOWN,
    val mavType: Int = 0,
    val firmwareVersion: String = "",
    val boardVersion: Long = 0,
    val armed: Boolean = false,
    val customMode: Long = -1,
    val modeName: String = "—",
    val systemStatus: Int = 0,

    // Attitude (radians) and rates
    val roll: Float = 0f,
    val pitch: Float = 0f,
    val yaw: Float = 0f,

    // Position
    val lat: Double = Double.NaN,
    val lon: Double = Double.NaN,
    val altMsl: Float = 0f,
    val altRel: Float = 0f,
    val headingDeg: Float = 0f,
    val groundSpeed: Float = 0f,
    val airSpeed: Float = 0f,
    val climbRate: Float = 0f,
    val throttle: Int = 0,

    // GPS
    val gpsFix: Int = 0,
    val satellites: Int = 0,
    val hdop: Float = 99.99f,
    val gpsLat: Double = Double.NaN,
    val gpsLon: Double = Double.NaN,

    // Battery
    val batteryVoltage: Float = 0f,
    val batteryCurrent: Float = 0f,
    val batteryRemaining: Int = -1,
    val batteryConsumedMah: Int = 0,
    val cellVoltages: List<Float> = emptyList(),
    /** MAV_BATTERY_CHARGE_STATE from BATTERY_STATUS: 0 unknown, 1 ok, 2 low, 3 critical, 4 emergency, 5 failed. */
    val batteryChargeState: Int = 0,
    /** BATT_LOW_VOLT / BATT_CRT_VOLT, used only when the autopilot does not report a charge state. */
    val battLowVolt: Float = 0f,
    val battCritVolt: Float = 0f,

    // Telemetry radio (SiK RADIO_STATUS), -1 when no radio reports
    val radioRssi: Int = -1,
    val radioRemRssi: Int = -1,
    val radioTxBuf: Int = -1,
    val radioMillis: Long = 0,

    // Home
    val homeLat: Double = Double.NaN,
    val homeLon: Double = Double.NaN,
    val homeAlt: Float = 0f,

    // Health
    val vibration: Triple<Float, Float, Float> = Triple(0f, 0f, 0f),
    val clipping: Triple<Long, Long, Long> = Triple(0, 0, 0),
    val ekfFlags: Int = 0,
    val ekfVelVar: Float = 0f,
    val ekfPosHorizVar: Float = 0f,
    val ekfPosVertVar: Float = 0f,
    val ekfCompassVar: Float = 0f,
    val ekfTerrainVar: Float = 0f,
    val sensorsPresent: Long = 0,
    val sensorsEnabled: Long = 0,
    val sensorsHealth: Long = 0,
    val cpuLoad: Int = 0,

    // RC & outputs
    val rcChannels: List<Int> = emptyList(),
    val rssi: Int = 0,
    val servoOutputs: List<Int> = emptyList(),

    // Navigation
    val missionSeq: Int = -1,
    val wpDistance: Int = 0,
    val navBearing: Int = 0,
    val targetBearing: Int = 0,
    val xtrackError: Float = 0f,
) {
    val hasPosition: Boolean get() = !lat.isNaN() && !lon.isNaN() && !(lat == 0.0 && lon == 0.0)
    val hasHome: Boolean get() = !homeLat.isNaN() && !homeLon.isNaN()

    val distanceToHome: Double
        get() = if (hasPosition && hasHome) Geo.distanceMeters(lat, lon, homeLat, homeLon) else Double.NaN

    val gpsFixName: String
        get() = when (gpsFix) {
            0 -> "No GPS"; 1 -> "No Fix"; 2 -> "2D"; 3 -> "3D"; 4 -> "DGPS"
            5 -> "RTK Float"; 6 -> "RTK Fixed"; 7 -> "Static"; 8 -> "PPP"; else -> "Fix $gpsFix"
        }

    /** EKF_STATUS_FLAGS: attitude(1) | vel horiz(2) | vel vert(4) | pos horiz rel(8) | pos horiz abs(16). */
    val ekfHealthy: Boolean
        get() = ekfFlags and 0x1F == 0x1F && maxOf(ekfVelVar, ekfPosHorizVar, ekfPosVertVar, ekfCompassVar) < 0.8f

    val maxVibration: Float get() = maxOf(vibration.first, vibration.second, vibration.third)

    /**
     * Battery state as the autopilot judges it. ArduPilot's charge state already applies
     * BATT_LOW_TIMER, so voltage sag under load does not flicker the warning. The percentage
     * alone can't be trusted: ArduPilot counts it from mAh used, so a half-charged pack plugged
     * in shows 100 %.
     */
    val batteryLevel: BatteryLevel
        get() {
            val v = batteryVoltage
            return when {
                batteryChargeState in 3..5 || batteryRemaining in 0..15 -> BatteryLevel.CRITICAL
                batteryChargeState == 0 && battCritVolt > 0 && v > 1f && v < battCritVolt -> BatteryLevel.CRITICAL
                batteryChargeState == 2 || batteryRemaining in 16..25 -> BatteryLevel.LOW
                batteryChargeState == 0 && battLowVolt > 0 && v > 1f && v < battLowVolt -> BatteryLevel.LOW
                else -> BatteryLevel.OK
            }
        }

    val batteryText: String
        get() = if (batteryRemaining >= 0) "%.1f V, %d%%".format(batteryVoltage, batteryRemaining) else "%.1f V".format(batteryVoltage)

    /** The autopilot reports its RC receiver as unhealthy: no signal, radio failsafe. */
    val rcLost: Boolean get() = sensorUnhealthy(SENSOR_RC_RECEIVER)

    fun sensorUnhealthy(bit: Long): Boolean =
        (sensorsPresent and bit) != 0L && (sensorsEnabled and bit) != 0L && (sensorsHealth and bit) == 0L
}
