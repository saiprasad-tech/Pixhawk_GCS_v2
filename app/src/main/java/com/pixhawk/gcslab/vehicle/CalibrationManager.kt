package com.pixhawk.gcslab.vehicle

import com.MAVLink.Messages.MAVLinkMessage
import com.MAVLink.ardupilotmega.msg_mag_cal_progress
import com.MAVLink.common.msg_command_long
import com.MAVLink.common.msg_mag_cal_report
import com.MAVLink.common.msg_statustext
import com.MAVLink.enums.ACCELCAL_VEHICLE_POS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CalKind(val label: String) {
    ACCEL("Accelerometer (6 positions)"), ACCEL_SIMPLE("Accelerometer (simple, level only)"),
    LEVEL("Level horizon"), GYRO("Gyroscope"), BARO("Barometer / airspeed"), COMPASS("Compass"),
}

data class MagReport(val compassId: Int, val status: Int, val fitness: Float, val offsets: Triple<Float, Float, Float>) {
    /** MAG_CAL_STATUS: 4 = success, 5 = failed, 6 = bad orientation, 7 = bad radius. */
    val success: Boolean get() = status == 4
    val statusText: String
        get() = when (status) { 4 -> "success"; 5 -> "failed"; 6 -> "bad orientation"; 7 -> "bad radius"; else -> "status $status" }
}

data class CalibrationState(
    val kind: CalKind? = null,
    val running: Boolean = false,
    /** ACCELCAL_VEHICLE_POS requested by the vehicle: 1 level … 6 back, then SUCCESS (16777215) or FAILED (16777216). */
    val accelPosition: Int = 0,
    val compassProgress: Map<Int, Int> = emptyMap(),
    val compassReports: Map<Int, MagReport> = emptyMap(),
    val log: List<String> = emptyList(),
    val result: String? = null,
    val success: Boolean? = null,
) {
    val accelPositionName: String
        get() = when (accelPosition) {
            1 -> "LEVEL"; 2 -> "on its LEFT side"; 3 -> "on its RIGHT side"; 4 -> "NOSE DOWN"
            5 -> "NOSE UP"; 6 -> "on its BACK (upside down)"
            ACCELCAL_VEHICLE_POS.ACCELCAL_VEHICLE_POS_SUCCESS -> "done"
            ACCELCAL_VEHICLE_POS.ACCELCAL_VEHICLE_POS_FAILED -> "failed"
            else -> "—"
        }
}

/** Sensor calibrations driven over MAVLink, matching ArduPilot's GCS calibration protocol. */
class CalibrationManager(private val vehicle: Vehicle, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(CalibrationState())
    val state: StateFlow<CalibrationState> = _state.asStateFlow()

    fun onMessage(msg: MAVLinkMessage) {
        val s = _state.value
        when (msg) {
            is msg_command_long -> if (msg.command == Cmd.ACCELCAL_VEHICLE_POS && s.kind == CalKind.ACCEL) {
                val pos = msg.param1.toInt()
                _state.update {
                    when (pos) {
                        ACCELCAL_VEHICLE_POS.ACCELCAL_VEHICLE_POS_SUCCESS ->
                            it.copy(accelPosition = pos, running = false, success = true, result = "Accelerometer calibrated — reboot the flight controller")
                        ACCELCAL_VEHICLE_POS.ACCELCAL_VEHICLE_POS_FAILED ->
                            it.copy(accelPosition = pos, running = false, success = false, result = "Accelerometer calibration failed")
                        else -> it.copy(accelPosition = pos)
                    }
                }
            }
            is msg_mag_cal_progress -> if (s.kind == CalKind.COMPASS) _state.update {
                it.copy(compassProgress = it.compassProgress + (msg.compass_id.toInt() to msg.completion_pct.toInt()))
            }
            is msg_mag_cal_report -> if (s.kind == CalKind.COMPASS) {
                val r = MagReport(msg.compass_id.toInt(), msg.cal_status.toInt(), msg.fitness, Triple(msg.ofs_x, msg.ofs_y, msg.ofs_z))
                _state.update {
                    val reports = it.compassReports + (r.compassId to r)
                    val expected = it.compassProgress.keys.ifEmpty { setOf(r.compassId) }
                    val allDone = expected.all { id -> id in reports }
                    if (allDone) {
                        val ok = reports.values.all { m -> m.success }
                        it.copy(
                            compassReports = reports, running = false, success = ok,
                            result = if (ok) "Compass calibrated — reboot the flight controller" else "Compass calibration failed: " +
                                reports.values.filter { m -> !m.success }.joinToString { m -> "#${m.compassId + 1} ${m.statusText}" },
                        )
                    } else it.copy(compassReports = reports)
                }
            }
            is msg_statustext -> if (s.running) _state.update { it.copy(log = (it.log + msg.getText().trim()).takeLast(30)) }
        }
    }

    fun start(kind: CalKind) {
        _state.value = CalibrationState(kind = kind, running = true)
        scope.launch {
            val r = when (kind) {
                CalKind.ACCEL -> vehicle.commandLong(Cmd.PREFLIGHT_CALIBRATION, p5 = 1f, retries = 1, timeoutMs = 3000)
                CalKind.ACCEL_SIMPLE -> vehicle.commandLong(Cmd.PREFLIGHT_CALIBRATION, p5 = 4f, retries = 1, timeoutMs = 10000)
                CalKind.LEVEL -> vehicle.commandLong(Cmd.PREFLIGHT_CALIBRATION, p5 = 2f, retries = 1, timeoutMs = 10000)
                CalKind.GYRO -> vehicle.commandLong(Cmd.PREFLIGHT_CALIBRATION, p1 = 1f, retries = 1, timeoutMs = 10000)
                CalKind.BARO -> vehicle.commandLong(Cmd.PREFLIGHT_CALIBRATION, p3 = 1f, retries = 1, timeoutMs = 10000)
                // mask 0 = all compasses, retry on failure, autosave, no delay, no auto-reboot
                CalKind.COMPASS -> vehicle.commandLong(Cmd.DO_START_MAG_CAL, 0f, 1f, 1f, 0f, 0f, retries = 2)
            }
            when {
                !r.ok -> _state.update { it.copy(running = false, success = false, result = "${kind.label}: ${r.text}") }
                kind in setOf(CalKind.ACCEL_SIMPLE, CalKind.LEVEL, CalKind.GYRO, CalKind.BARO) ->
                    _state.update { it.copy(running = false, success = true, result = "${kind.label}: done") }
            }
        }
    }

    /** User confirms the vehicle is in the requested 6-point position. */
    fun confirmAccelPosition() {
        val pos = _state.value.accelPosition
        if (pos !in 1..6) return
        scope.launch { vehicle.commandLong(Cmd.ACCELCAL_VEHICLE_POS, pos.toFloat(), retries = 1, timeoutMs = 2000) }
    }

    fun acceptCompass() = scope.launch { vehicle.commandLong(Cmd.DO_ACCEPT_MAG_CAL, 0f) }

    fun cancel() {
        val kind = _state.value.kind
        scope.launch {
            if (kind == CalKind.COMPASS) vehicle.commandLong(Cmd.DO_CANCEL_MAG_CAL, 0f)
        }
        _state.update { it.copy(running = false, result = "Cancelled", success = false) }
    }

    /** "Large vehicle" compass cal from a known heading (needs GPS lock). */
    fun fixedYawCompassCal(yawDeg: Float) {
        _state.value = CalibrationState(kind = CalKind.COMPASS, running = true)
        scope.launch {
            val r = vehicle.commandLong(Cmd.FIXED_MAG_CAL_YAW, yawDeg, 0f, 0f, 0f)
            _state.update { it.copy(running = false, success = r.ok, result = "Fixed-yaw compass cal: ${r.text}") }
        }
    }

    fun dismiss() { _state.value = CalibrationState() }
}
