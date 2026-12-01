package com.pixhawk.gcslab.vehicle

import com.MAVLink.Messages.MAVLinkMessage
import com.MAVLink.common.*
import com.pixhawk.gcslab.mission.Frame
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class TransferState(
    val active: Boolean = false,
    val label: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val lastResult: String? = null,
)

class MissionTransferException(message: String) : Exception(message)

/**
 * MAVLink mission microservice (https://mavlink.io/en/services/mission.html) for missions,
 * geofences and rally points. ArduPilot reserves mission seq 0 for home; that is handled here so
 * callers only ever see their own items.
 */
class MissionManager(private val vehicle: Vehicle, private val scope: CoroutineScope) {
    private val inbox = Channel<MAVLinkMessage>(Channel.UNLIMITED)
    @Volatile private var activeType: Int = -1
    private val mutex = Mutex()

    private val _transfer = MutableStateFlow(TransferState())
    val transfer: StateFlow<TransferState> = _transfer.asStateFlow()

    private val _mission = MutableStateFlow<List<MissionItem>>(emptyList())
    /** Mission currently stored on the vehicle (as last uploaded/downloaded). */
    val mission: StateFlow<List<MissionItem>> = _mission.asStateFlow()
    private val _fence = MutableStateFlow<List<MissionItem>>(emptyList())
    val fence: StateFlow<List<MissionItem>> = _fence.asStateFlow()
    private val _rally = MutableStateFlow<List<MissionItem>>(emptyList())
    val rally: StateFlow<List<MissionItem>> = _rally.asStateFlow()

    private val _reached = MutableStateFlow(-1)
    val lastReached: StateFlow<Int> = _reached.asStateFlow()

    fun reset() {
        _mission.value = emptyList(); _fence.value = emptyList(); _rally.value = emptyList()
    }

    fun onMessage(msg: MAVLinkMessage) {
        if (msg is msg_mission_item_reached) {
            _reached.value = msg.seq - if (vehicle.state.value.firmware.isArduPilot) 1 else 0
            return
        }
        if (activeType < 0) return
        val type = when (msg) {
            is msg_mission_request_int -> msg.mission_type.toInt()
            is msg_mission_request -> msg.mission_type.toInt()
            is msg_mission_count -> msg.mission_type.toInt()
            is msg_mission_item_int -> msg.mission_type.toInt()
            is msg_mission_item -> msg.mission_type.toInt()
            is msg_mission_ack -> msg.mission_type.toInt()
            else -> return
        }
        if (type == activeType) inbox.trySend(msg)
    }

    private val usesHomeSlot: Boolean get() = vehicle.state.value.firmware.isArduPilot

    private fun store(type: MissionType, items: List<MissionItem>) = when (type) {
        MissionType.MISSION -> _mission.value = items
        MissionType.FENCE -> _fence.value = items
        MissionType.RALLY -> _rally.value = items
    }

    private fun drain() { while (inbox.tryReceive().isSuccess) Unit }

    // -------------------------------------------------------------- upload

    suspend fun upload(type: MissionType, items: List<MissionItem>): Result<Unit> = mutex.withLock {
        val s = vehicle.state.value
        val wire = if (type == MissionType.MISSION && usesHomeSlot) {
            val home = MissionItem(
                Cmd.NAV_WAYPOINT, frame = Frame.GLOBAL,
                lat = if (s.hasHome) s.homeLat else items.firstOrNull { it.hasPosition }?.lat ?: 0.0,
                lon = if (s.hasHome) s.homeLon else items.firstOrNull { it.hasPosition }?.lon ?: 0.0,
                alt = if (s.hasHome) s.homeAlt else 0f,
            )
            listOf(home) + items
        } else items

        activeType = type.id
        drain()
        _transfer.value = TransferState(true, "Uploading ${type.label.lowercase()}", 0, wire.size)
        try {
            val sendCount = {
                vehicle.send(msg_mission_count().apply {
                    target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                    count = wire.size; mission_type = type.id.toShort()
                })
            }
            sendCount()
            var lastSent: (() -> Unit) = sendCount
            var lastSentSeq = -1
            var resentFinal = false
            var earlyRejects = 0
            var outOfSequence = 0
            var timeouts = 0
            while (true) {
                val msg = withTimeoutOrNull(2500) { inbox.receive() }
                if (msg == null) {
                    if (++timeouts > 5) throw MissionTransferException("Vehicle stopped responding")
                    if (lastSentSeq == wire.lastIndex) resentFinal = true
                    lastSent(); continue
                }
                when (msg) {
                    is msg_mission_request_int, is msg_mission_request -> {
                        val seq = if (msg is msg_mission_request_int) msg.seq else (msg as msg_mission_request).seq
                        if (seq !in wire.indices) throw MissionTransferException("Vehicle asked for item $seq")
                        val legacy = msg is msg_mission_request
                        val sender = { sendItem(type, seq, wire[seq], legacy) }
                        sender(); lastSent = sender; lastSentSeq = seq; timeouts = 0
                        _transfer.value = _transfer.value.copy(done = seq + 1)
                    }
                    is msg_mission_ack -> {
                        val r = msg.type.toInt()
                        // The vehicle's final ACK was lost on the radio, we re-sent the last item and the
                        // vehicle (already finished) objected. Ask what it actually holds before failing.
                        if (r != 0 && resentFinal && vehicleCount(type) == wire.size) {
                            store(type, items)
                            _transfer.value = TransferState(lastResult = "${type.label} uploaded (${items.size} items)")
                            return@withLock Result.success(Unit)
                        }
                        // "Out of sequence": we re-sent an item the vehicle already had (a duplicate
                        // request on a lossy link). ArduPilot keeps waiting for the right one.
                        if (r == MAV_MISSION_INVALID_SEQUENCE && ++outOfSequence < 20) continue
                        // A reject before the vehicle asked for anything may be a late reply to the
                        // previous transfer; a real refusal of the count repeats when we re-send it.
                        if (r != 0 && lastSentSeq < 0 && ++earlyRejects < 2) { sendCount(); continue }
                        if (r != 0) throw MissionTransferException("Rejected: ${missionResult(r)}")
                        store(type, items)
                        _transfer.value = TransferState(lastResult = "${type.label} uploaded (${items.size} items)")
                        return@withLock Result.success(Unit)
                    }
                    else -> Unit
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Result.success(Unit)
        } catch (e: MissionTransferException) {
            _transfer.value = TransferState(lastResult = "Upload failed: ${e.message}")
            Result.failure(e)
        } finally {
            activeType = -1
        }
    }

    /** How many items of [type] the vehicle holds (MISSION_REQUEST_LIST → MISSION_COUNT), or -1. */
    private suspend fun vehicleCount(type: MissionType): Int {
        drain()
        repeat(3) {
            vehicle.send(msg_mission_request_list().apply {
                target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                mission_type = type.id.toShort()
            })
            val count = withTimeoutOrNull(2500) {
                var m: MAVLinkMessage
                do { m = inbox.receive() } while (m !is msg_mission_count)
                (m as msg_mission_count).count
            }
            if (count != null) {
                // End the download the vehicle just started, so it doesn't wait for item requests.
                vehicle.send(msg_mission_ack().apply {
                    target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                    this.type = 0; mission_type = type.id.toShort()
                })
                return count
            }
        }
        return -1
    }

    private fun sendItem(type: MissionType, seq: Int, item: MissionItem, legacy: Boolean) {
        if (legacy) {
            vehicle.send(msg_mission_item().apply {
                target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                this.seq = seq; frame = item.frame.toShort(); command = item.command
                current = 0; autocontinue = if (item.autoContinue) 1 else 0
                param1 = item.param1; param2 = item.param2; param3 = item.param3; param4 = item.param4
                x = item.lat.toFloat(); y = item.lon.toFloat(); z = item.alt; mission_type = type.id.toShort()
            })
        } else {
            vehicle.send(msg_mission_item_int().apply {
                target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                this.seq = seq; frame = intFrame(item.frame).toShort(); command = item.command
                current = 0; autocontinue = if (item.autoContinue) 1 else 0
                param1 = item.param1; param2 = item.param2; param3 = item.param3; param4 = item.param4
                x = (item.lat * 1e7).toInt(); y = (item.lon * 1e7).toInt(); z = item.alt; mission_type = type.id.toShort()
            })
        }
    }

    /** MISSION_ITEM_INT uses the *_INT frame variants for global frames. */
    private fun intFrame(f: Int) = when (f) { 0 -> 5; 3 -> 6; 10 -> 11; else -> f }
    private fun plainFrame(f: Int) = when (f) { 5 -> 0; 6 -> 3; 11 -> 10; else -> f }

    // -------------------------------------------------------------- download

    suspend fun download(type: MissionType): Result<List<MissionItem>> = mutex.withLock {
        activeType = type.id
        drain()
        _transfer.value = TransferState(true, "Downloading ${type.label.lowercase()}")
        try {
            var count = -1
            var lastError: Int? = null
            repeat(4) {
                if (count >= 0) return@repeat
                vehicle.send(msg_mission_request_list().apply {
                    target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                    mission_type = type.id.toShort()
                })
                val start = System.currentTimeMillis()
                while (count < 0 && System.currentTimeMillis() - start < 2500) {
                    val m = withTimeoutOrNull(2500) { inbox.receive() } ?: break
                    if (m is msg_mission_count) count = m.count
                    // Often a late reply to the previous transfer (a duplicate item re-sent over a lossy
                    // link): only believe it if the vehicle never sends the count.
                    if (m is msg_mission_ack && m.type.toInt() != 0) lastError = m.type.toInt()
                }
            }
            if (count < 0) throw MissionTransferException(lastError?.let { missionResult(it) } ?: "No MISSION_COUNT from vehicle")
            _transfer.value = _transfer.value.copy(total = count)
            val items = ArrayList<MissionItem>(count)
            for (seq in 0 until count) {
                var item: MissionItem? = null
                var tries = 0
                while (item == null) {
                    if (tries++ >= 6) throw MissionTransferException("Item $seq not received")
                    vehicle.send(msg_mission_request_int().apply {
                        target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                        this.seq = seq; mission_type = type.id.toShort()
                    })
                    val deadline = System.currentTimeMillis() + 1500
                    while (item == null && System.currentTimeMillis() < deadline) {
                        val m = withTimeoutOrNull(deadline - System.currentTimeMillis()) { inbox.receive() } ?: break
                        item = when {
                            m is msg_mission_item_int && m.seq == seq -> MissionItem(
                                m.command, plainFrame(m.frame.toInt()), m.param1, m.param2, m.param3, m.param4,
                                m.x / 1e7, m.y / 1e7, m.z, m.autocontinue.toInt() != 0,
                            )
                            m is msg_mission_item && m.seq == seq -> MissionItem(
                                m.command, m.frame.toInt(), m.param1, m.param2, m.param3, m.param4,
                                m.x.toDouble(), m.y.toDouble(), m.z, m.autocontinue.toInt() != 0,
                            )
                            else -> null
                        }
                    }
                }
                items += item
                _transfer.value = _transfer.value.copy(done = seq + 1)
            }
            vehicle.send(msg_mission_ack().apply {
                target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                this.type = 0; mission_type = type.id.toShort()
            })
            val result = if (type == MissionType.MISSION && usesHomeSlot && items.isNotEmpty()) items.drop(1) else items
            store(type, result)
            _transfer.value = TransferState(lastResult = "${type.label} downloaded (${result.size} items)")
            Result.success(result)
        } catch (e: MissionTransferException) {
            _transfer.value = TransferState(lastResult = "Download failed: ${e.message}")
            Result.failure(e)
        } finally {
            activeType = -1
        }
    }

    suspend fun clear(type: MissionType): Result<Unit> = mutex.withLock {
        activeType = type.id
        drain()
        try {
            repeat(3) {
                vehicle.send(msg_mission_clear_all().apply {
                    target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                    mission_type = type.id.toShort()
                })
                val ack = withTimeoutOrNull(2000) {
                    var m: MAVLinkMessage
                    do { m = inbox.receive() } while (m !is msg_mission_ack)
                    m as msg_mission_ack
                }
                if (ack != null) {
                    if (ack.type.toInt() == 0) { store(type, emptyList()); return@withLock Result.success(Unit) }
                    return@withLock Result.failure(MissionTransferException(missionResult(ack.type.toInt())))
                }
            }
            Result.failure(MissionTransferException("No response"))
        } finally {
            activeType = -1
        }
    }

    private companion object { const val MAV_MISSION_INVALID_SEQUENCE = 13 }

    private fun missionResult(r: Int) = when (r) {
        0 -> "accepted"; 1 -> "error"; 2 -> "unsupported frame"; 3 -> "unsupported command"
        4 -> "no space"; 5 -> "invalid"; 6 -> "invalid param1"; 7 -> "invalid param2"; 8 -> "invalid param3"
        9 -> "invalid param4"; 10 -> "invalid x/lat"; 11 -> "invalid y/lon"; 12 -> "invalid z/alt"
        13 -> "invalid sequence"; 14 -> "denied"; 15 -> "operation cancelled"; else -> "code $r"
    }
}
