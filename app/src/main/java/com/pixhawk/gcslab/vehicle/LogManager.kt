package com.pixhawk.gcslab.vehicle

import com.MAVLink.Messages.MAVLinkMessage
import com.MAVLink.common.msg_log_data
import com.MAVLink.common.msg_log_entry
import com.MAVLink.common.msg_log_erase
import com.MAVLink.common.msg_log_request_data
import com.MAVLink.common.msg_log_request_end
import com.MAVLink.common.msg_log_request_list
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.util.BitSet

data class LogEntry(val id: Int, val sizeBytes: Long, val timeUtc: Long)

data class LogDownloadState(
    val logId: Int = -1,
    val received: Long = 0,
    val total: Long = 0,
    val bytesPerSec: Long = 0,
    val file: File? = null,
    val done: Boolean = false,
    val error: String? = null,
) {
    val active: Boolean get() = logId >= 0 && !done && error == null
}

/** Downloads DataFlash (.bin) logs from the flight controller over MAVLink (LOG_* messages). */
class LogManager(private val vehicle: Vehicle, private val scope: CoroutineScope) {
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()
    private val _listing = MutableStateFlow(false)
    val listing: StateFlow<Boolean> = _listing.asStateFlow()
    private val _reportedNone = MutableStateFlow(false)
    /** The vehicle answered but reported zero logs (often: the last flight's log is still being closed). */
    val reportedNone: StateFlow<Boolean> = _reportedNone.asStateFlow()
    private val _download = MutableStateFlow(LogDownloadState())
    val download: StateFlow<LogDownloadState> = _download.asStateFlow()

    private val found = HashMap<Int, LogEntry>()
    @Volatile private var expected = -1
    @Volatile private var lastEntryAt = 0L

    // download bookkeeping
    private var raf: RandomAccessFile? = null
    private var chunks = BitSet()
    private var chunkCount = 0
    @Volatile private var lastDataAt = 0L
    private var job: Job? = null

    fun onMessage(msg: MAVLinkMessage) {
        when (msg) {
            is msg_log_entry -> synchronized(found) {
                lastEntryAt = System.currentTimeMillis()
                expected = msg.num_logs
                if (msg.num_logs > 0 && msg.size > 0) found[msg.id] = LogEntry(msg.id, msg.size, msg.time_utc)
                _entries.value = found.values.sortedByDescending { it.id }
            }
            is msg_log_data -> onData(msg)
        }
    }

    /**
     * ArduPilot 4.7 raises an internal error ("flow_of_ctrl", arming blocked until reboot) when a
     * log request arrives while a motor test is running, so wait for it to finish.
     */
    private suspend fun awaitMotorTestEnd() {
        while (System.currentTimeMillis() < vehicle.motorTestUntil) delay(200)
    }

    /** Stops any listing or download (before a motor test). */
    fun stopTransfers() {
        val busy = _listing.value || _download.value.active
        listJob?.cancel(); _listing.value = false
        job?.cancel()
        if (_download.value.active) { raf?.close(); raf = null; _download.value = _download.value.copy(error = "Stopped for motor test") }
        if (busy) vehicle.send(msg_log_request_end().apply { target_system = vehicle.targetSystem; target_component = vehicle.targetComponent })
    }

    private var listJob: Job? = null

    fun refreshList() {
        listJob?.cancel()
        listJob = scope.launch {
            _listing.value = true
            synchronized(found) { found.clear(); expected = -1 }
            _entries.value = emptyList()
            awaitMotorTestEnd()
            // ArduPilot ignores log requests while the motors are armed (a running motor test too)
            // and reports num_logs=0 while the last flight's log is still open, so a "0" answer
            // is not final: keep asking for a few seconds.
            for (attempt in 0 until 5) {
                if (expected > 0 && found.size >= expected) break
                vehicle.send(msg_log_request_list().apply {
                    target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                    start = 0; end = 0xFFFF
                })
                lastEntryAt = System.currentTimeMillis()
                while (System.currentTimeMillis() - lastEntryAt < 2000 && !(expected > 0 && found.size >= expected)) delay(100)
            }
            _reportedNone.value = expected == 0
            _listing.value = false
        }
    }

    fun startDownload(entry: LogEntry, dir: File) {
        job?.cancel()
        dir.mkdirs()
        val file = File(dir, "log_%03d.bin".format(entry.id))
        raf?.close()
        raf = RandomAccessFile(file, "rw").apply { setLength(entry.sizeBytes) }
        chunkCount = ((entry.sizeBytes + 89) / 90).toInt()
        chunks = BitSet(chunkCount)
        _download.value = LogDownloadState(entry.id, 0, entry.sizeBytes, file = file)
        job = scope.launch {
            awaitMotorTestEnd()
            requestRange(entry.id, 0, 0xFFFFFFFFL)
            lastDataAt = System.currentTimeMillis()
            var lastBytes = 0L
            var lastTick = System.currentTimeMillis()
            var stalls = 0
            while (true) {
                delay(250)
                val st = _download.value
                if (st.done || st.error != null) break
                val now = System.currentTimeMillis()
                if (now - lastTick >= 1000) {
                    _download.value = st.copy(bytesPerSec = (st.received - lastBytes) * 1000 / (now - lastTick))
                    lastBytes = st.received; lastTick = now
                }
                if (chunks.cardinality() >= chunkCount) { finish(); break }
                if (now - lastDataAt > 1200) {
                    // Stream went quiet with holes left: ask for the first missing run.
                    if (++stalls > 40) { fail("Download stalled"); break }
                    val first = chunks.nextClearBit(0)
                    val endClear = chunks.nextSetBit(first).let { if (it < 0) chunkCount else it }
                    val run = (endClear - first).coerceAtMost(500)
                    requestRange(entry.id, first * 90L, run * 90L)
                    lastDataAt = now
                }
            }
        }
    }

    private fun requestRange(id: Int, ofs: Long, count: Long) {
        vehicle.send(msg_log_request_data().apply {
            target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
            this.id = id; this.ofs = ofs; this.count = count
        })
    }

    private fun onData(msg: msg_log_data) {
        val st = _download.value
        if (!st.active || msg.id != st.logId) return
        val r = raf ?: return
        lastDataAt = System.currentTimeMillis()
        val n = msg.count.toInt()
        if (n <= 0) return
        val chunk = (msg.ofs / 90).toInt()
        if (chunk >= chunkCount || chunks[chunk]) return
        val bytes = ByteArray(n) { msg.data[it].toByte() }
        synchronized(this) { r.seek(msg.ofs); r.write(bytes) }
        chunks.set(chunk)
        _download.value = st.copy(received = (st.received + n).coerceAtMost(st.total))
    }

    private fun finish() {
        vehicle.send(msg_log_request_end().apply { target_system = vehicle.targetSystem; target_component = vehicle.targetComponent })
        raf?.close(); raf = null
        _download.value = _download.value.copy(received = _download.value.total, done = true)
    }

    private fun fail(reason: String) {
        vehicle.send(msg_log_request_end().apply { target_system = vehicle.targetSystem; target_component = vehicle.targetComponent })
        raf?.close(); raf = null
        _download.value = _download.value.copy(error = reason)
    }

    fun cancelDownload() {
        job?.cancel()
        if (_download.value.active) fail("Cancelled")
    }

    fun eraseAll() {
        scope.launch {
            awaitMotorTestEnd()
            vehicle.send(msg_log_erase().apply { target_system = vehicle.targetSystem; target_component = vehicle.targetComponent })
            synchronized(found) { found.clear() }
            _entries.value = emptyList()
        }
    }
}
