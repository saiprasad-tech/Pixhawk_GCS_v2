package com.pixhawk.gcslab.vehicle

enum class WarnLevel { CAUTION, DANGER }

data class FlightWarning(val text: String, val level: WarnLevel)

enum class BatteryLevel { OK, LOW, CRITICAL }

/** MAV_SYS_STATUS_SENSOR_RC_RECEIVER */
const val SENSOR_RC_RECEIVER = 1L shl 16

/**
 * The one thing the pilot most needs to know right now, or null when all is well.
 *
 * A pure function of the vehicle state so it can be checked against simulated failures (see
 * HardwareScenariosTest). Order matters: what can bring the aircraft down comes first.
 */
fun flightWarning(s: VehicleState, preArm: StatusMessage?): FlightWarning? = when {
    s.systemId != 0 && !s.heartbeatOk -> FlightWarning("Lost contact with the aircraft", WarnLevel.DANGER)
    !s.heartbeatOk -> null
    s.batteryLevel == BatteryLevel.CRITICAL -> FlightWarning("Battery critical (${s.batteryText}) — land now", WarnLevel.DANGER)
    s.armed && s.rcLost -> FlightWarning("RC signal lost — radio failsafe", WarnLevel.DANGER)
    s.armed && s.gpsFix < 3 -> FlightWarning("GPS lost — position modes unavailable", WarnLevel.DANGER)
    s.batteryLevel == BatteryLevel.LOW -> FlightWarning("Battery low (${s.batteryText})", WarnLevel.CAUTION)
    s.armed && s.ekfFlags != 0 && !s.ekfHealthy -> FlightWarning("EKF variance high — position may drift", WarnLevel.CAUTION)
    s.maxVibration > 60 -> FlightWarning("Severe vibration (%.0f)".format(s.maxVibration), WarnLevel.DANGER)
    s.armed && s.maxVibration > 30 -> FlightWarning("High vibration (%.0f)".format(s.maxVibration), WarnLevel.CAUTION)
    !s.armed && preArm != null -> FlightWarning(preArm.text, WarnLevel.CAUTION)
    !s.armed && s.rcLost -> FlightWarning("No RC signal", WarnLevel.CAUTION)
    s.gpsFix < 3 -> FlightWarning("Weak GPS signal — position modes unavailable", WarnLevel.CAUTION)
    else -> null
}

/**
 * 0–4 bars for the telemetry link. Uses the SiK radio's own RSSI report (RADIO_STATUS) when a
 * radio is in the path, otherwise packet loss measured from MAVLink sequence numbers.
 */
fun linkBars(heartbeatOk: Boolean, lossPercent: Float, s: VehicleState? = null, now: Long = System.currentTimeMillis()): Int {
    if (!heartbeatOk) return 0
    val byLoss = when { lossPercent < 2 -> 4; lossPercent < 8 -> 3; lossPercent < 20 -> 2; else -> 1 }
    if (s == null || s.radioRssi < 0 || now - s.radioMillis > 5000) return byLoss
    val rssi = minOf(s.radioRssi, if (s.radioRemRssi >= 0) s.radioRemRssi else s.radioRssi)
    val byRssi = when { rssi >= 110 -> 4; rssi >= 75 -> 3; rssi >= 45 -> 2; else -> 1 }
    return minOf(byLoss, byRssi)
}
