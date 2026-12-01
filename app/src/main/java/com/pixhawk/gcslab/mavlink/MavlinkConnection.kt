package com.pixhawk.gcslab.mavlink

import android.content.Context
import android.util.Log
import com.MAVLink.MAVLinkPacket
import com.MAVLink.Messages.MAVLinkMessage
import com.MAVLink.Parser
import com.MAVLink.enums.MAV_AUTOPILOT
import com.MAVLink.enums.MAV_STATE
import com.MAVLink.enums.MAV_TYPE
import com.MAVLink.minimal.msg_heartbeat
import com.pixhawk.gcslab.link.Link
import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.createLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

data class LinkStats(
    val rxPackets: Long = 0,
    val txPackets: Long = 0,
    val rxBytes: Long = 0,
    val crcErrors: Int = 0,
    val lostPackets: Int = 0,
    val rxBytesPerSec: Int = 0,
    val lastRxMillis: Long = 0,
    /** Received / lost (sequence gaps) for the busiest sender on the link: the flight controller. */
    val mainRx: Int = 0,
    val mainLost: Int = 0,
) {
    /**
     * Percentage of the flight controller's packets lost, from its MAVLink sequence numbers. Other
     * senders (a radio's RADIO_STATUS, a companion computer) and stray "packets" decoded from line
     * noise have sequence numbers of their own and would distort a link-wide figure.
     */
    val lossPercent: Float
        get() = when {
            mainRx > 0 -> mainLost * 100f / (mainRx + mainLost)
            rxPackets + lostPackets == 0L -> 0f
            else -> lostPackets * 100f / (rxPackets + lostPackets)
        }
}

/**
 * Owns the transport, parses MAVLink, sends the GCS heartbeat, reconnects, and records a .tlog.
 * Everything above this layer works with [MAVLinkMessage] objects only.
 *
 * [linkFactory] and [tlogDir] are injected so the whole stack can run in JVM tests.
 */
class MavlinkConnection(
    private val scope: CoroutineScope,
    private val linkFactory: (LinkConfig) -> Link,
    private val tlogDir: () -> File,
) {
    constructor(context: Context, scope: CoroutineScope) :
        this(scope, { createLink(context, it) }, { TlogWriter.directory(context) })

    private val _state = MutableStateFlow(ConnState.DISCONNECTED)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _stats = MutableStateFlow(LinkStats())
    val stats: StateFlow<LinkStats> = _stats.asStateFlow()

    private val _messages = MutableSharedFlow<MAVLinkMessage>(
        extraBufferCapacity = 2048, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    /** Every decoded message from every system on the link. */
    val messages: SharedFlow<MAVLinkMessage> = _messages.asSharedFlow()

    private val _config = MutableStateFlow<LinkConfig?>(null)
    val config: StateFlow<LinkConfig?> = _config.asStateFlow()

    var gcsSystemId = 255
    var gcsComponentId = 190 // MAV_COMP_ID_MISSIONPLANNER
    var recordTlogs = true

    @Volatile private var useMavlink2 = false
    @Volatile private var link: Link? = null
    private var sessionJob: Job? = null
    private var writeQueue = Channel<ByteArray>(Channel.UNLIMITED)
    private val seqLock = Any()
    private var txSeq = 0
    private var tlog: TlogWriter? = null

    val isConnected: Boolean get() = _state.value == ConnState.CONNECTED

    fun connect(config: LinkConfig) {
        disconnect()
        _config.value = config
        _error.value = null
        _stats.value = LinkStats()
        writeQueue = Channel(Channel.UNLIMITED)
        val queue = writeQueue
        sessionJob = scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (isActive) {
                _state.value = if (attempt == 0) ConnState.CONNECTING else ConnState.RECONNECTING
                val l = linkFactory(config)
                try {
                    l.open()
                    if (!isActive) return@launch
                    link = l
                    _state.value = ConnState.CONNECTED
                    _error.value = null
                    attempt = 0
                    if (recordTlogs && tlog == null) tlog = runCatching { TlogWriter.create(tlogDir()) }.getOrNull()
                    val writer = launch { writerLoop(l, queue) }
                    val hb = launch { heartbeatLoop() }
                    readerLoop(l) // returns when the link dies
                    writer.cancel(); hb.cancel()
                } catch (e: IOException) {
                    Log.w(TAG, "link error: ${e.message}")
                    _error.value = e.message ?: e.javaClass.simpleName
                } catch (e: SecurityException) {
                    _error.value = "Permission missing: ${e.message}"
                } finally {
                    link = null
                    l.close()
                }
                if (!isActive) break
                attempt++
                _state.value = ConnState.RECONNECTING
                delay(if (attempt < 5) 1500L else 4000L)
            }
        }
    }

    fun disconnect() {
        sessionJob?.cancel()
        sessionJob = null
        link?.close()
        link = null
        writeQueue.close()
        tlog?.close()
        tlog = null
        _state.value = ConnState.DISCONNECTED
    }

    /** Queues a message for transmission. Safe to call from any thread, including the UI thread. */
    fun send(message: MAVLinkMessage) {
        message.sysid = gcsSystemId
        message.compid = gcsComponentId
        message.isMavlink2 = useMavlink2
        val packet: MAVLinkPacket = message.pack()
        val bytes = synchronized(seqLock) {
            packet.seq = txSeq
            txSeq = (txSeq + 1) and 0xFF
            packet.encodePacket()
        }
        if (writeQueue.trySend(bytes).isSuccess) {
            tlog?.write(bytes)
        }
    }

    private suspend fun writerLoop(l: Link, queue: Channel<ByteArray>) {
        for (bytes in queue) {
            try {
                l.write(bytes)
                _stats.value = _stats.value.copy(txPackets = _stats.value.txPackets + 1)
            } catch (e: IOException) {
                Log.w(TAG, "write failed: ${e.message}")
            }
        }
    }

    private suspend fun heartbeatLoop() {
        while (true) {
            send(msg_heartbeat().apply {
                type = MAV_TYPE.MAV_TYPE_GCS.toShort()
                autopilot = MAV_AUTOPILOT.MAV_AUTOPILOT_INVALID.toShort()
                base_mode = 0
                custom_mode = 0
                system_status = MAV_STATE.MAV_STATE_ACTIVE.toShort()
                mavlink_version = 3
            })
            delay(1000)
        }
    }

    private fun CoroutineScope.readerLoop(l: Link) {
        val parser = Parser()
        val buffer = ByteArray(4096)
        var windowStart = System.currentTimeMillis()
        var windowBytes = 0
        var rxPackets = 0L
        var rxBytes = 0L
        while (isActive) {
            val n = l.read(buffer)
            if (n < 0) throw IOException("Link closed")
            val now = System.currentTimeMillis()
            if (n > 0) {
                rxBytes += n
                windowBytes += n
                for (i in 0 until n) {
                    val packet = parser.mavlink_parse_char(buffer[i].toInt() and 0xFF) ?: continue
                    rxPackets++
                    if (packet.isMavlink2) useMavlink2 = true
                    tlog?.write(packet.encodePacket())
                    val msg = try { packet.unpack() } catch (e: Exception) { null } ?: continue
                    _messages.tryEmit(msg)
                }
            }
            if (now - windowStart >= 1000 || n > 0) {
                val elapsed = now - windowStart
                val rate = if (elapsed >= 1000) (windowBytes * 1000L / elapsed).toInt() else _stats.value.rxBytesPerSec
                if (elapsed >= 1000) { windowStart = now; windowBytes = 0 }
                // Busiest sender, looked up once a second (the tables hold 256×256 slots)
                var main: com.MAVLink.Messages.MAVLinkStats.ComponentStat? = null
                if (elapsed >= 1000 || _stats.value.mainRx == 0) {
                    for (sys in parser.stats.systemStats) {
                        if (sys == null) continue
                        for (c in sys.componentStats) if (c != null && (main == null || c.receivedPacketCount > main.receivedPacketCount)) main = c
                    }
                }
                _stats.value = _stats.value.copy(
                    mainRx = main?.receivedPacketCount ?: _stats.value.mainRx,
                    mainLost = main?.lostPacketCount ?: _stats.value.mainLost,
                    rxPackets = rxPackets,
                    rxBytes = rxBytes,
                    crcErrors = parser.stats.crcErrorCount,
                    lostPackets = parser.stats.lostPacketCount,
                    rxBytesPerSec = rate,
                    lastRxMillis = if (n > 0) now else _stats.value.lastRxMillis,
                )
            }
        }
    }

    fun tlogDirectory(): File = tlogDir()

    companion object { private const val TAG = "MavlinkConnection" }
}
