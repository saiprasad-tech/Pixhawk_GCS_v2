package com.pixhawk.gcslab.vehicle

import com.MAVLink.Messages.MAVLinkMessage
import com.MAVLink.ardupilotmega.msg_ekf_status_report
import com.MAVLink.common.*
import com.MAVLink.minimal.msg_heartbeat
import com.pixhawk.gcslab.mavlink.ConnState
import com.pixhawk.gcslab.mavlink.MavlinkConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Something worth announcing (voice/toast). */
sealed interface VehicleEvent {
    data class Connected(val firmware: Firmware) : VehicleEvent
    data object HeartbeatLost : VehicleEvent
    data class ArmedChanged(val armed: Boolean) : VehicleEvent
    data class ModeChanged(val mode: String) : VehicleEvent
    data class Status(val message: StatusMessage) : VehicleEvent
    data class LowBattery(val percent: Int, val voltage: Float) : VehicleEvent
}

/** Last message of each type plus its receive rate, for the MAVLink inspector. */
data class InspectorEntry(val name: String, val msgId: Int, val sysId: Int, val compId: Int, val text: String, val hz: Float, val count: Long)

/**
 * The flight controller as seen by the GCS: decodes telemetry into [VehicleState] and offers
 * high-level commands. One instance lives for the app's lifetime (see GcsApp).
 */
class Vehicle(val connection: MavlinkConnection, private val scope: CoroutineScope) {

    private val _state = MutableStateFlow(VehicleState())
    val state: StateFlow<VehicleState> = _state.asStateFlow()

    /**
     * The same state sampled at ~12 Hz for the UI. Telemetry arrives at 40+ messages/s; redrawing
     * the screen for each one wastes battery and makes the map stutter.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val ui: StateFlow<VehicleState> = _state.sample(80).stateIn(scope, SharingStarted.Eagerly, VehicleState())

    private val _preArm = MutableStateFlow<StatusMessage?>(null)
    /** Most recent "PreArm:" / "Arm:" failure reported by the autopilot (cleared when armed). */
    val preArm: StateFlow<StatusMessage?> = _preArm.asStateFlow()

    private val _statusMessages = MutableStateFlow<List<StatusMessage>>(emptyList())
    val statusMessages: StateFlow<List<StatusMessage>> = _statusMessages.asStateFlow()

    private val _events = MutableSharedFlow<VehicleEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<VehicleEvent> = _events.asSharedFlow()

    private val _trail = MutableStateFlow<List<Pair<Double, Double>>>(emptyList())
    /** Recent flight path (lat, lon) for the map. */
    val trail: StateFlow<List<Pair<Double, Double>>> = _trail.asStateFlow()

    private val inspector = ConcurrentHashMap<Int, InspectorEntry>()
    private val inspectorTimes = ConcurrentHashMap<Int, ArrayDeque<Long>>()
    private val _inspectorSnapshot = MutableStateFlow<List<InspectorEntry>>(emptyList())
    val inspectorSnapshot: StateFlow<List<InspectorEntry>> = _inspectorSnapshot.asStateFlow()

    val params = ParameterManager(this, scope)
    val missions = MissionManager(this, scope)
    val calibration = CalibrationManager(this, scope)
    val logs = LogManager(this, scope)

    @Volatile private var resyncPending = true

    /** When the vehicle last armed (for the flight timer), 0 if never. */
    @Volatile var flightStartMillis: Long = 0L
        private set

    private val pendingAcks = ConcurrentHashMap<Int, CompletableDeferred<msg_command_ack>>()
    private val commandMutex = Mutex()
    private var lowBatteryWarned = false

    val targetSystem: Short get() = _state.value.systemId.toShort()
    val targetComponent: Short get() = _state.value.componentId.toShort()

    init {
        scope.launch(Dispatchers.Default) {
            connection.messages.collect { msg -> runCatching { handle(msg) } }
        }
        // Every time the transport (re)opens, the next heartbeat starts a clean session.
        scope.launch(Dispatchers.Default) {
            connection.state.collect { if (it == ConnState.CONNECTED) resyncPending = true }
        }
        // Battery failsafe voltages, for autopilots that don't report a charge state.
        scope.launch(Dispatchers.Default) {
            params.params.collect { p ->
                val low = p["BATT_LOW_VOLT"]?.value ?: 0f
                val crit = p["BATT_CRT_VOLT"]?.value ?: 0f
                if (low != _state.value.battLowVolt || crit != _state.value.battCritVolt) {
                    _state.update { it.copy(battLowVolt = low, battCritVolt = crit) }
                }
            }
        }
        // Heartbeat watchdog + inspector refresh
        scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(500)
                val s = _state.value
                if (s.heartbeatOk && System.currentTimeMillis() - s.lastHeartbeatMillis > 3500) {
                    _state.update { it.copy(heartbeatOk = false) }
                    _events.tryEmit(VehicleEvent.HeartbeatLost)
                }
                if (connection.state.value == ConnState.DISCONNECTED && s.systemId != 0) {
                    _state.value = VehicleState()
                    params.reset(); missions.reset()
                }
                if (s.heartbeatOk) keepLinkFed(s)
                _inspectorSnapshot.value = inspector.values.sortedBy { it.name }
            }
        }
    }

    // ---------------------------------------------------------------- telemetry decoding

    private fun handle(msg: MAVLinkMessage) {
        recordInspector(msg)
        if (msg is msg_heartbeat) { onHeartbeat(msg); return }
        if (msg is msg_radio_status) { // injected by the SiK radio itself (sysid 51), not the autopilot
            _state.update {
                it.copy(radioRssi = msg.rssi.toInt(), radioRemRssi = msg.remrssi.toInt(), radioTxBuf = msg.txbuf.toInt(), radioMillis = System.currentTimeMillis())
            }
            return
        }
        val s = _state.value
        if (s.systemId == 0 || msg.sysid != s.systemId) return

        when (msg) {
            is msg_command_ack -> pendingAcks[msg.command]?.let { d ->
                if (msg.result.toInt() != MavResult.IN_PROGRESS) d.complete(msg)
            }
            is msg_attitude -> {
                lastAttitudeMillis = System.currentTimeMillis()
                checkReboot(msg.time_boot_ms)
                _state.update { it.copy(roll = msg.roll, pitch = msg.pitch, yaw = msg.yaw) }
            }
            is msg_global_position_int -> {
                val lat = msg.lat / 1e7
                val lon = msg.lon / 1e7
                _state.update {
                    it.copy(
                        lat = lat, lon = lon, altMsl = msg.alt / 1000f, altRel = msg.relative_alt / 1000f,
                        headingDeg = if (msg.hdg != 65535) msg.hdg / 100f else it.headingDeg,
                    )
                }
                appendTrail(lat, lon)
            }
            is msg_gps_raw_int -> _state.update {
                it.copy(
                    gpsFix = msg.fix_type.toInt(), satellites = msg.satellites_visible.toInt().let { n -> if (n == 255) 0 else n },
                    hdop = if (msg.eph == 65535) 99.99f else msg.eph / 100f,
                    gpsLat = msg.lat / 1e7, gpsLon = msg.lon / 1e7,
                )
            }
            is msg_vfr_hud -> _state.update {
                it.copy(groundSpeed = msg.groundspeed, airSpeed = msg.airspeed, climbRate = msg.climb, throttle = msg.throttle)
            }
            is msg_sys_status -> {
                _state.update {
                    it.copy(
                        batteryVoltage = if (msg.voltage_battery != 65535) msg.voltage_battery / 1000f else it.batteryVoltage,
                        batteryCurrent = if (msg.current_battery.toInt() != -1) msg.current_battery / 100f else it.batteryCurrent,
                        batteryRemaining = msg.battery_remaining.toInt(),
                        sensorsPresent = msg.onboard_control_sensors_present,
                        sensorsEnabled = msg.onboard_control_sensors_enabled,
                        sensorsHealth = msg.onboard_control_sensors_health,
                        cpuLoad = msg.load / 10,
                    )
                }
                checkBattery()
            }
            is msg_battery_status -> if (msg.id.toInt() == 0) {
                val cells = msg.voltages.filter { it != 65535 && it != 0 }.map { it / 1000f }
                _state.update {
                    it.copy(
                        cellVoltages = cells,
                        batteryConsumedMah = if (msg.current_consumed >= 0) msg.current_consumed else it.batteryConsumedMah,
                        batteryChargeState = msg.charge_state.toInt(),
                    )
                }
                checkBattery()
            }
            is msg_home_position -> _state.update {
                it.copy(homeLat = msg.latitude / 1e7, homeLon = msg.longitude / 1e7, homeAlt = msg.altitude / 1000f)
            }
            is msg_vibration -> _state.update {
                it.copy(
                    vibration = Triple(msg.vibration_x, msg.vibration_y, msg.vibration_z),
                    clipping = Triple(msg.clipping_0, msg.clipping_1, msg.clipping_2),
                )
            }
            is msg_ekf_status_report -> _state.update {
                it.copy(
                    ekfFlags = msg.flags, ekfVelVar = msg.velocity_variance, ekfPosHorizVar = msg.pos_horiz_variance,
                    ekfPosVertVar = msg.pos_vert_variance, ekfCompassVar = msg.compass_variance,
                    ekfTerrainVar = msg.terrain_alt_variance,
                )
            }
            is msg_rc_channels -> _state.update {
                val ch = listOf(
                    msg.chan1_raw, msg.chan2_raw, msg.chan3_raw, msg.chan4_raw, msg.chan5_raw, msg.chan6_raw,
                    msg.chan7_raw, msg.chan8_raw, msg.chan9_raw, msg.chan10_raw, msg.chan11_raw, msg.chan12_raw,
                    msg.chan13_raw, msg.chan14_raw, msg.chan15_raw, msg.chan16_raw,
                ).take(maxOf(8, msg.chancount.toInt().coerceAtMost(16)))
                it.copy(rcChannels = ch, rssi = msg.rssi.toInt())
            }
            is msg_servo_output_raw -> if (msg.port.toInt() == 0) _state.update {
                it.copy(
                    servoOutputs = listOf(
                        msg.servo1_raw, msg.servo2_raw, msg.servo3_raw, msg.servo4_raw,
                        msg.servo5_raw, msg.servo6_raw, msg.servo7_raw, msg.servo8_raw,
                    )
                )
            }
            is msg_mission_current -> _state.update { it.copy(missionSeq = msg.seq) }
            is msg_nav_controller_output -> _state.update {
                it.copy(
                    wpDistance = msg.wp_dist, navBearing = msg.nav_bearing.toInt(),
                    targetBearing = msg.target_bearing.toInt(), xtrackError = msg.xtrack_error,
                )
            }
            is msg_statustext -> {
                val m = StatusMessage(System.currentTimeMillis(), msg.severity.toInt(), msg.getText().trim())
                _statusMessages.update { (it + m).takeLast(300) }
                if (m.text.startsWith("PreArm", ignoreCase = true) || m.text.startsWith("Arm:", ignoreCase = true)) _preArm.value = m
                _events.tryEmit(VehicleEvent.Status(m))
            }
            is msg_autopilot_version -> {
                val v = msg.flight_sw_version
                val major = (v shr 24) and 0xFF
                val minor = (v shr 16) and 0xFF
                val patch = (v shr 8) and 0xFF
                val type = when ((v and 0xFF).toInt()) { 0 -> "dev"; 64 -> "alpha"; 128 -> "beta"; 192 -> "rc"; 255 -> "official"; else -> "" }
                _state.update { it.copy(firmwareVersion = "$major.$minor.$patch $type".trim(), boardVersion = msg.board_version) }
            }
        }
        params.onMessage(msg)
        missions.onMessage(msg)
        calibration.onMessage(msg)
        logs.onMessage(msg)
    }

    private fun onHeartbeat(hb: msg_heartbeat) {
        val autopilot = hb.autopilot.toInt()
        // Ignore GCSs, the companion computer, gimbals etc.: track the first real autopilot.
        if (autopilot == com.MAVLink.enums.MAV_AUTOPILOT.MAV_AUTOPILOT_INVALID) return
        if (hb.type.toInt() == com.MAVLink.enums.MAV_TYPE.MAV_TYPE_GCS) return
        // A new link session (reconnect, different radio, rebooted FC) must not inherit telemetry,
        // parameters or missions from whatever was connected before.
        val resync = resyncPending
        if (resync) {
            resyncPending = false
            lastBootMs = -1
            _state.value = VehicleState()
            _trail.value = emptyList()
            _preArm.value = null
            params.reset(); missions.reset()
        }
        val prev = _state.value
        if (prev.systemId != 0 && (hb.sysid != prev.systemId || hb.compid != prev.componentId)) return

        val firmware = Firmware.detect(autopilot, hb.type.toInt())
        val armed = (hb.base_mode.toInt() and com.MAVLink.enums.MAV_MODE_FLAG.MAV_MODE_FLAG_SAFETY_ARMED) != 0
        val modeName = FlightModes.name(firmware, hb.custom_mode)
        val firstContact = prev.systemId == 0 || !prev.heartbeatOk
        _state.update {
            it.copy(
                heartbeatOk = true, lastHeartbeatMillis = System.currentTimeMillis(),
                systemId = hb.sysid, componentId = hb.compid, firmware = firmware, mavType = hb.type.toInt(),
                armed = armed, customMode = hb.custom_mode, modeName = modeName, systemStatus = hb.system_status.toInt(),
            )
        }
        if (firstContact) {
            _events.tryEmit(VehicleEvent.Connected(firmware))
            scope.launch { onFirstContact(prev.systemId == 0) }
        }
        if (!firstContact && prev.armed != armed) {
            _events.tryEmit(VehicleEvent.ArmedChanged(armed))
            if (armed) {
                _trail.value = emptyList(); _preArm.value = null; flightStartMillis = System.currentTimeMillis()
                homeCheckAt = System.currentTimeMillis() + 1500 // ArduPilot moves home to the arming point
            }
            else lowBatteryWarned = false
        }
        if (!firstContact && prev.customMode != hb.custom_mode) _events.tryEmit(VehicleEvent.ModeChanged(modeName))
    }

    // On a radio link any single message can be lost, and ArduPilot announces some things only
    // once (HOME_POSITION when home is set or moved at arming). Keep asking until we have them.
    @Volatile private var lastAttitudeMillis = 0L
    @Volatile private var firstContactMillis = 0L
    @Volatile private var lastStreamRequest = 0L
    @Volatile private var lastHomeRequest = 0L
    @Volatile private var lastVersionRequest = 0L
    @Volatile private var homeCheckAt = 0L

    private fun keepLinkFed(s: VehicleState) {
        val now = System.currentTimeMillis()
        if (now - firstContactMillis < 3000) return
        if (s.firmware.isArduPilot && now - lastAttitudeMillis > 3000 && now - lastStreamRequest > 5000) {
            lastStreamRequest = now
            requestDataStreams()
        }
        val homeDue = if (!s.hasHome) 4000L else 120_000L
        if (now - lastHomeRequest > homeDue || (homeCheckAt in 1..now)) {
            lastHomeRequest = now; homeCheckAt = 0
            requestMessageNoAck(MSG_HOME_POSITION)
        }
        if (s.firmwareVersion.isEmpty() && now - lastVersionRequest > 6000) {
            lastVersionRequest = now
            requestMessageNoAck(MSG_AUTOPILOT_VERSION)
        }
    }

    @Volatile private var lastBootMs = -1L

    /**
     * Over a telemetry radio the link stays up when the flight controller restarts (reboot after
     * a parameter change, brownout), so the transport never reconnects. A boot clock that jumps
     * backwards means everything we know about the vehicle is stale: start a clean session.
     */
    private fun checkReboot(bootMs: Long) {
        val last = lastBootMs
        lastBootMs = bootMs
        if (last > 0 && bootMs + 3000 < last) {
            resyncPending = true
            lastBootMs = -1
            _statusMessages.update { (it + StatusMessage(System.currentTimeMillis(), 5, "Flight controller restarted — resyncing")).takeLast(300) }
        }
    }

    /** REQUEST_MESSAGE without waiting for the ACK, so background refreshes never block user commands. */
    private fun requestMessageNoAck(msgId: Int) = send(msg_command_long().apply {
        target_system = targetSystem; target_component = targetComponent
        command = Cmd.REQUEST_MESSAGE; param1 = msgId.toFloat()
    })

    private suspend fun onFirstContact(brandNew: Boolean) {
        val now = System.currentTimeMillis()
        firstContactMillis = now; lastStreamRequest = now; lastHomeRequest = now; lastVersionRequest = now
        requestDataStreams()
        requestMessage(MSG_AUTOPILOT_VERSION)
        requestMessage(MSG_HOME_POSITION)
        if (brandNew) {
            delay(300)
            params.downloadAll()
        }
    }

    private fun checkBattery() {
        val s = _state.value
        if (!s.armed || lowBatteryWarned) return
        if (s.batteryLevel != BatteryLevel.OK) {
            lowBatteryWarned = true
            _events.tryEmit(VehicleEvent.LowBattery(s.batteryRemaining, s.batteryVoltage))
        }
    }

    private fun appendTrail(lat: Double, lon: Double) {
        if (lat == 0.0 && lon == 0.0) return
        val t = _trail.value
        val last = t.lastOrNull()
        if (last == null || com.pixhawk.gcslab.util.Geo.distanceMeters(last.first, last.second, lat, lon) > 1.0) {
            _trail.value = (t + (lat to lon)).takeLast(3000)
        }
    }

    private fun recordInspector(msg: MAVLinkMessage) {
        val now = System.currentTimeMillis()
        val key = (msg.sysid shl 24) or (msg.compid shl 16) or (msg.msgid and 0xFFFF)
        val times = inspectorTimes.getOrPut(key) { ArrayDeque() }
        synchronized(times) {
            times.addLast(now)
            while (times.isNotEmpty() && now - times.first() > 5000) times.removeFirst()
        }
        val hz = synchronized(times) { if (times.size < 2) 0f else (times.size - 1) * 1000f / (times.last() - times.first()).coerceAtLeast(1) }
        val prevCount = inspector[key]?.count ?: 0
        inspector[key] = InspectorEntry(msg.name(), msg.msgid, msg.sysid, msg.compid, msg.toString(), hz, prevCount + 1)
    }

    // ---------------------------------------------------------------- low-level senders

    fun send(msg: MAVLinkMessage) = connection.send(msg)

    /**
     * Sends COMMAND_LONG and waits for COMMAND_ACK, retrying with increasing confirmation.
     * Returns result == null on timeout.
     */
    suspend fun commandLong(
        command: Int, p1: Float = 0f, p2: Float = 0f, p3: Float = 0f, p4: Float = 0f,
        p5: Float = 0f, p6: Float = 0f, p7: Float = 0f, retries: Int = 3, timeoutMs: Long = 1500,
    ): CommandResult = commandMutex.withLock {
        val deferred = CompletableDeferred<msg_command_ack>()
        pendingAcks[command] = deferred
        try {
            repeat(retries) { attempt ->
                send(msg_command_long().apply {
                    target_system = targetSystem; target_component = targetComponent
                    this.command = command; confirmation = attempt.toShort()
                    param1 = p1; param2 = p2; param3 = p3; param4 = p4; param5 = p5; param6 = p6; param7 = p7
                })
                val ack = withTimeoutOrNull(timeoutMs) { deferred.await() }
                if (ack != null) return@withLock CommandResult(command, ack.result.toInt())
            }
            CommandResult(command, null)
        } finally {
            pendingAcks.remove(command)
        }
    }

    /** COMMAND_INT, used where lat/lon need full integer precision (DO_REPOSITION, DO_SET_HOME…). */
    suspend fun commandInt(
        command: Int, frame: Int, p1: Float = 0f, p2: Float = 0f, p3: Float = 0f, p4: Float = 0f,
        latE7: Int = 0, lonE7: Int = 0, z: Float = 0f, retries: Int = 3, timeoutMs: Long = 1500,
    ): CommandResult = commandMutex.withLock {
        val deferred = CompletableDeferred<msg_command_ack>()
        pendingAcks[command] = deferred
        try {
            repeat(retries) {
                send(msg_command_int().apply {
                    target_system = targetSystem; target_component = targetComponent
                    this.command = command; this.frame = frame.toShort(); current = 0; autocontinue = 0
                    param1 = p1; param2 = p2; param3 = p3; param4 = p4; x = latE7; y = lonE7; this.z = z
                })
                val ack = withTimeoutOrNull(timeoutMs) { deferred.await() }
                if (ack != null) return@withLock CommandResult(command, ack.result.toInt())
            }
            CommandResult(command, null)
        } finally {
            pendingAcks.remove(command)
        }
    }

    suspend fun requestMessage(msgId: Int): CommandResult {
        val r = commandLong(Cmd.REQUEST_MESSAGE, msgId.toFloat(), retries = 2, timeoutMs = 1000)
        if (!r.ok && msgId == MSG_AUTOPILOT_VERSION) return commandLong(Cmd.REQUEST_AUTOPILOT_CAPABILITIES, 1f, retries = 1)
        if (!r.ok && msgId == MSG_HOME_POSITION) return commandLong(Cmd.GET_HOME_POSITION, retries = 1)
        return r
    }

    /** Asks ArduPilot for the classic stream groups (what Mission Planner does on connect). */
    fun requestDataStreams() {
        val streams = listOf(
            1 to 2,  // RAW_SENSORS
            2 to 2,  // EXTENDED_STATUS: SYS_STATUS, GPS_RAW_INT, MISSION_CURRENT, NAV_CONTROLLER_OUTPUT
            3 to 2,  // RC_CHANNELS, SERVO_OUTPUT_RAW
            6 to 4,  // POSITION: GLOBAL_POSITION_INT
            10 to 10, // EXTRA1: ATTITUDE
            11 to 4, // EXTRA2: VFR_HUD
            12 to 2, // EXTRA3: VIBRATION, BATTERY_STATUS, EKF_STATUS_REPORT, SYSTEM_TIME
        )
        for ((id, hz) in streams) {
            send(msg_request_data_stream().apply {
                target_system = targetSystem; target_component = targetComponent
                req_stream_id = id.toShort(); req_message_rate = hz; start_stop = 1
            })
        }
    }

    // ---------------------------------------------------------------- high-level actions

    suspend fun setMode(name: String): CommandResult {
        val s = _state.value
        val mode = FlightModes.find(s.firmware, name) ?: return CommandResult(Cmd.DO_SET_MODE, MavResult.UNSUPPORTED)
        return setMode(mode)
    }

    suspend fun setMode(mode: FlightMode): CommandResult {
        val s = _state.value
        val base = com.MAVLink.enums.MAV_MODE_FLAG.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED.toFloat()
        val r = if (s.firmware == Firmware.PX4) {
            val main = ((mode.customMode shr 16) and 0xFF).toFloat()
            val sub = ((mode.customMode shr 24) and 0xFF).toFloat()
            commandLong(Cmd.DO_SET_MODE, base, main, sub)
        } else {
            commandLong(Cmd.DO_SET_MODE, base, mode.customMode.toFloat())
        }
        if (r.result == null || r.result == MavResult.UNSUPPORTED) {
            // Very old firmware: fall back to the SET_MODE message (no ACK).
            send(msg_set_mode().apply {
                target_system = targetSystem
                base_mode = com.MAVLink.enums.MAV_MODE_FLAG.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED.toShort()
                custom_mode = mode.customMode
            })
        }
        return r
    }

    suspend fun arm(force: Boolean = false) =
        commandLong(Cmd.COMPONENT_ARM_DISARM, 1f, if (force) Cmd.ARM_FORCE_MAGIC else 0f)

    suspend fun disarm(force: Boolean = false) =
        commandLong(Cmd.COMPONENT_ARM_DISARM, 0f, if (force) Cmd.ARM_FORCE_MAGIC else 0f)

    /** Copter/VTOL takeoff: GUIDED → arm → NAV_TAKEOFF. Returns the first failing step. */
    suspend fun takeoff(altitude: Float): CommandResult {
        val fw = _state.value.firmware
        if (fw == Firmware.PX4) {
            if (!_state.value.armed) arm().let { if (!it.ok) return it }
            return commandLong(Cmd.NAV_TAKEOFF, p7 = altitude + _state.value.altMsl - _state.value.altRel)
        }
        if (_state.value.modeName != FlightModes.guided(fw)) setMode(FlightModes.guided(fw)).let { if (!it.ok) return it }
        if (!_state.value.armed) {
            arm().let { if (!it.ok) return it }
            delay(400)
        }
        val cmd = if (fw == Firmware.ARDUPLANE) Cmd.NAV_VTOL_TAKEOFF else Cmd.NAV_TAKEOFF
        return commandLong(cmd, p7 = altitude)
    }

    suspend fun land() = setMode(FlightModes.land(_state.value.firmware))
    suspend fun rtl() = setMode(FlightModes.rtl(_state.value.firmware))
    suspend fun pause() = setMode(FlightModes.hold(_state.value.firmware))

    /** Start the uploaded mission (arms in GUIDED first when on the ground, like Mission Planner). */
    suspend fun startMission(): CommandResult {
        val s = _state.value
        if (!s.armed) {
            if (s.firmware.isArduPilot) setMode(FlightModes.guided(s.firmware))
            arm().let { if (!it.ok) return it }
            delay(400)
        }
        setMode(FlightModes.auto(s.firmware)).let { if (!it.ok) return it }
        return commandLong(Cmd.MISSION_START)
    }

    /** "Fly here": go to a point at [altRel] metres above home. */
    suspend fun goTo(lat: Double, lon: Double, altRel: Float): CommandResult {
        val s = _state.value
        return when (s.firmware) {
            Firmware.ARDUCOPTER, Firmware.ARDUROVER, Firmware.ARDUSUB -> {
                if (s.modeName != "GUIDED") setMode("GUIDED").let { if (!it.ok) return it }
                send(msg_set_position_target_global_int().apply {
                    target_system = targetSystem; target_component = targetComponent
                    coordinate_frame = 6 // MAV_FRAME_GLOBAL_RELATIVE_ALT_INT
                    type_mask = 0x0FF8   // position only
                    lat_int = (lat * 1e7).toInt(); lon_int = (lon * 1e7).toInt(); alt = altRel
                })
                CommandResult(Cmd.DO_REPOSITION, MavResult.ACCEPTED)
            }
            else -> commandInt(
                Cmd.DO_REPOSITION, frame = 6, p1 = -1f, p2 = 1f /* change mode */, p4 = Float.NaN,
                latE7 = (lat * 1e7).toInt(), lonE7 = (lon * 1e7).toInt(), z = altRel,
            )
        }
    }

    suspend fun changeAltitude(altRel: Float): CommandResult {
        val s = _state.value
        if (!s.hasPosition) return CommandResult(Cmd.DO_REPOSITION, MavResult.DENIED)
        return goTo(s.lat, s.lon, altRel)
    }

    suspend fun changeSpeed(speed: Float) = commandLong(Cmd.DO_CHANGE_SPEED, 1f, speed, -1f)

    suspend fun setYaw(headingDeg: Float, rateDegPerSec: Float = 30f) =
        commandLong(Cmd.CONDITION_YAW, headingDeg, rateDegPerSec, 0f, 0f)

    suspend fun setHomeHere() = commandLong(Cmd.DO_SET_HOME, 1f)

    suspend fun setHome(lat: Double, lon: Double, altMsl: Float) =
        commandInt(Cmd.DO_SET_HOME, frame = 0, p1 = 0f, latE7 = (lat * 1e7).toInt(), lonE7 = (lon * 1e7).toInt(), z = altMsl)

    /**
     * Reboots the autopilot. ArduPilot restarts ~200 ms after acknowledging, and over a slow radio
     * that ACK is often still queued in the UART when it does, so the vehicle going silent counts
     * as the answer. Never retried: a second request would hit the rebooting board.
     */
    suspend fun reboot(): CommandResult {
        val r = commandLong(Cmd.PREFLIGHT_REBOOT_SHUTDOWN, 1f, retries = 1, timeoutMs = 2500)
        if (r.result != null) return r
        val wentQuiet = withTimeoutOrNull(5000) { state.first { !it.heartbeatOk } } != null
        return if (wentQuiet) CommandResult(Cmd.PREFLIGHT_REBOOT_SHUTDOWN, MavResult.ACCEPTED) else r
    }

    /** Until when a motor test we started may still be spinning (0 = none). */
    @Volatile var motorTestUntil: Long = 0L
        private set

    /**
     * Spins motor [motor] (or [motorCount] motors in sequence) for [seconds] each. ArduPilot 4.7
     * raises an internal error, which blocks arming until a reboot, when a log transfer runs during
     * a motor test, so any log transfer is stopped first and new ones wait (see [LogManager]).
     */
    suspend fun motorTest(motor: Int, throttlePercent: Float, seconds: Float, motorCount: Int = 0): CommandResult {
        logs.stopTransfers()
        motorTestUntil = System.currentTimeMillis() + (seconds * 1000 * maxOf(1, motorCount)).toLong() + 2000
        val r = commandLong(Cmd.DO_MOTOR_TEST, motor.toFloat(), 0f, throttlePercent, seconds, motorCount.toFloat(), 0f)
        if (!r.ok) motorTestUntil = 0L
        return r
    }

    suspend fun setCurrentMissionItem(seq: Int): CommandResult {
        send(msg_mission_set_current().apply { target_system = targetSystem; target_component = targetComponent; this.seq = seq })
        return CommandResult(0, MavResult.ACCEPTED)
    }

    /** Virtual joystick: x/y/r in -1..1, z (throttle) 0..1. */
    fun sendManualControl(pitch: Float, roll: Float, throttle: Float, yaw: Float) {
        send(msg_manual_control().apply {
            target = targetSystem
            x = (pitch * 1000).toInt().coerceIn(-1000, 1000).toShort()
            y = (roll * 1000).toInt().coerceIn(-1000, 1000).toShort()
            z = (throttle * 1000).toInt().coerceIn(0, 1000).toShort()
            r = (yaw * 1000).toInt().coerceIn(-1000, 1000).toShort()
            buttons = 0
        })
    }

    companion object {
        const val MSG_AUTOPILOT_VERSION = 148
        const val MSG_HOME_POSITION = 242
    }
}
