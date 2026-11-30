package com.pixhawk.gcslab.vehicle

import com.MAVLink.Messages.MAVLinkMessage
import com.MAVLink.common.msg_param_request_list
import com.MAVLink.common.msg_param_request_read
import com.MAVLink.common.msg_param_set
import com.MAVLink.common.msg_param_value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class Parameter(val name: String, val value: Float, val type: Int, val index: Int) {
    val isInteger: Boolean get() = type in 1..8 // MAV_PARAM_TYPE_UINT8..INT64
    val display: String
        get() = if (isInteger) value.toLong().toString() else formatFloat(value)

    companion object {
        fun formatFloat(v: Float): String {
            if (v == v.toLong().toFloat() && abs(v) < 1e7) return v.toLong().toString()
            return "%.6f".format(v).trimEnd('0').trimEnd('.')
        }
    }
}

data class ParamDownloadState(
    val received: Int = 0,
    val total: Int = 0,
    val inProgress: Boolean = false,
    val complete: Boolean = false,
    val error: String? = null,
) {
    val fraction: Float get() = if (total == 0) 0f else received.toFloat() / total
}

/**
 * Implements the MAVLink parameter microservice: full download with gap-filling,
 * verified writes, and Mission Planner (.param) file import/export.
 */
class ParameterManager(private val vehicle: Vehicle, private val scope: CoroutineScope) {
    private val byIndex = ConcurrentHashMap<Int, Parameter>()
    private val byName = ConcurrentHashMap<String, Parameter>()
    private val _params = MutableStateFlow<Map<String, Parameter>>(emptyMap())
    val params: StateFlow<Map<String, Parameter>> = _params.asStateFlow()

    private val _download = MutableStateFlow(ParamDownloadState())
    val download: StateFlow<ParamDownloadState> = _download.asStateFlow()

    private val pendingSets = ConcurrentHashMap<String, CompletableDeferred<Parameter>>()
    @Volatile private var expectedCount = 0
    @Volatile private var lastReceive = 0L
    private var downloadJob: Job? = null

    fun reset() {
        downloadJob?.cancel()
        byIndex.clear(); byName.clear()
        _params.value = emptyMap()
        _download.value = ParamDownloadState()
        expectedCount = 0
    }

    operator fun get(name: String): Parameter? = byName[name]
    fun value(name: String): Float? = byName[name]?.value

    fun onMessage(msg: MAVLinkMessage) {
        if (msg !is msg_param_value) return
        val name = msg.getParam_Id().trim { it <= ' ' || it == '\u0000' }
        val p = Parameter(name, msg.param_value, msg.param_type.toInt(), msg.param_index)
        lastReceive = System.currentTimeMillis()
        if (msg.param_count in 1..65534) expectedCount = msg.param_count
        if (msg.param_index in 0..65534) byIndex[msg.param_index] = p
        byName[name] = p
        pendingSets.remove(name)?.complete(p)
        publish()
    }

    private var lastPublish = 0L
    private fun publish(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val dl = _download.value
        if (dl.inProgress) _download.value = dl.copy(received = byIndex.size, total = expectedCount)
        // Rebuilding the map for every PARAM_VALUE during a 900-param download is wasteful; throttle.
        if (force || !dl.inProgress || now - lastPublish > 250) {
            lastPublish = now
            _params.value = HashMap(byName)
        }
    }

    /** Downloads every parameter, then re-requests any indexes that were lost on the link. */
    fun downloadAll() {
        downloadJob?.cancel()
        downloadJob = scope.launch {
            byIndex.clear(); byName.clear(); expectedCount = 0
            _download.value = ParamDownloadState(inProgress = true)
            var listAttempts = 0
            while (expectedCount == 0 && listAttempts < 3) {
                vehicle.send(msg_param_request_list().apply {
                    target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                })
                listAttempts++
                val start = System.currentTimeMillis()
                while (expectedCount == 0 && System.currentTimeMillis() - start < 3000) delay(100)
            }
            if (expectedCount == 0) {
                _download.value = ParamDownloadState(error = "Vehicle did not send parameters")
                return@launch
            }
            // Wait until the stream goes quiet, then fill gaps by index.
            var rounds = 0
            while (byIndex.size < expectedCount && rounds < 12) {
                while (System.currentTimeMillis() - lastReceive < 700) delay(100)
                val missing = (0 until expectedCount).filter { !byIndex.containsKey(it) }
                if (missing.isEmpty()) break
                rounds++
                for (idx in missing.take(25)) {
                    vehicle.send(msg_param_request_read().apply {
                        target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                        param_index = idx.toShort(); setParam_Id("")
                    })
                    delay(15)
                }
                lastReceive = System.currentTimeMillis()
            }
            val complete = byIndex.size >= expectedCount
            _download.value = ParamDownloadState(
                received = byIndex.size, total = expectedCount, complete = complete,
                error = if (complete) null else "Missing ${expectedCount - byIndex.size} parameters",
            )
            publish(force = true)
        }
    }

    /** Re-reads one parameter from the vehicle. */
    suspend fun refresh(name: String): Parameter? {
        val d = CompletableDeferred<Parameter>()
        pendingSets[name] = d
        repeat(3) {
            vehicle.send(msg_param_request_read().apply {
                target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                param_index = -1; setParam_Id(name)
            })
            withTimeoutOrNull(1000) { d.await() }?.let { return it }
        }
        pendingSets.remove(name)
        return null
    }

    /**
     * Writes a parameter and waits for the vehicle to echo it back. Returns the stored value, or
     * null if the vehicle never confirmed. ArduPilot saves to EEPROM automatically.
     */
    suspend fun set(name: String, value: Float): Parameter? {
        val type = byName[name]?.type ?: 9 // MAV_PARAM_TYPE_REAL32 if unknown
        repeat(3) {
            val d = CompletableDeferred<Parameter>()
            pendingSets[name] = d
            vehicle.send(msg_param_set().apply {
                target_system = vehicle.targetSystem; target_component = vehicle.targetComponent
                setParam_Id(name); param_value = value; param_type = type.toShort()
            })
            val echoed = withTimeoutOrNull(1200) { d.await() }
            if (echoed != null) return echoed
        }
        pendingSets.remove(name)
        return null
    }

    /** Applies many values sequentially; returns names that failed. */
    suspend fun setAll(values: Map<String, Float>, onProgress: (Int, Int) -> Unit = { _, _ -> }): List<String> {
        val failed = mutableListOf<String>()
        values.entries.forEachIndexed { i, (k, v) ->
            val r = set(k, v)
            if (r == null || abs(r.value - v) > 1e-4f * maxOf(1f, abs(v))) failed += k
            onProgress(i + 1, values.size)
        }
        publish(force = true)
        return failed
    }

    /** Mission Planner format: `NAME,VALUE` per line (QGC `sys comp NAME VALUE TYPE` also accepted on import). */
    fun exportParamFile(): String = buildString {
        appendLine("# Pixhawk GCS parameter export — ${vehicle.state.value.firmware.label} ${vehicle.state.value.firmwareVersion}")
        byName.values.sortedBy { it.name }.forEach { appendLine("${it.name},${it.display}") }
    }

    companion object {
        fun parseParamFile(text: String): Map<String, Float> {
            val out = LinkedHashMap<String, Float>()
            text.lineSequence().forEach { raw ->
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) return@forEach
                val parts = line.split(',', '\t', ' ').filter { it.isNotBlank() }
                when {
                    parts.size == 2 -> parts[1].toFloatOrNull()?.let { out[parts[0]] = it }
                    parts.size >= 4 && parts[0].toIntOrNull() != null -> parts[3].toFloatOrNull()?.let { out[parts[2]] = it }
                }
            }
            return out
        }
    }
}
