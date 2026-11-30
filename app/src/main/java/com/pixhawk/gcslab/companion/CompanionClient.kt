package com.pixhawk.gcslab.companion

import com.pixhawk.gcslab.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Result of a call to the Raspberry Pi companion API (see PI_API_SPEC.md). */
data class ApiResult(val success: Boolean, val message: String, val json: JSONObject? = null)

data class PiTelemetry(
    val lat: Double, val lon: Double, val alt: Double, val fix: String, val sats: Int,
    val hdop: Double, val speed: Double, val heading: Double,
)

data class TrackingStatus(
    val status: String, val mode: String, val targetDetected: Boolean, val targetDistance: Double,
    val confidence: Double, val duration: Double,
)

/** HTTP client for the companion computer: health, telemetry, person tracking, WiFi, commands. */
class CompanionClient(private val settings: AppSettings) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    private val json = "application/json; charset=utf-8".toMediaType()

    private suspend fun call(method: String, url: String, body: JSONObject? = null): ApiResult = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder().url(url).header("User-Agent", "PixhawkGCS/2")
            when (method) {
                "GET" -> builder.get()
                else -> builder.post((body ?: JSONObject()).toString().toRequestBody(json))
            }
            http.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val obj = runCatching { JSONObject(text) }.getOrNull()
                val success = resp.isSuccessful && (obj?.optBoolean("success", true) ?: true)
                val msg = obj?.optString("message")?.ifBlank { null }
                    ?: obj?.optString("status")?.ifBlank { null }
                    ?: if (resp.isSuccessful) "OK" else "HTTP ${resp.code}"
                ApiResult(success, msg, obj)
            }
        } catch (e: IOException) {
            ApiResult(false, e.message ?: "Network error")
        } catch (e: IllegalArgumentException) {
            ApiResult(false, "Invalid address: ${e.message}")
        }
    }

    private val base get() = settings.piApiBase

    suspend fun health() = call("GET", "$base/api/health")

    suspend fun telemetry(): PiTelemetry? {
        val r = call("GET", "$base/api/telemetry")
        val d = r.json?.optJSONObject("data") ?: r.json ?: return null
        if (!r.success) return null
        return PiTelemetry(
            d.optDouble("lat", Double.NaN), d.optDouble("lon", Double.NaN), d.optDouble("alt", 0.0),
            d.optString("fix", "—"), d.optInt("sats", 0), d.optDouble("hdop", 99.0),
            d.optDouble("speed", 0.0), d.optDouble("heading", 0.0),
        )
    }

    suspend fun startTracking(mode: String = "follow", distance: Double = 5.0, height: Double = 3.0) =
        call("POST", "$base/api/tracking/start", JSONObject().put("mode", mode).put("distance", distance).put("height", height))

    suspend fun stopTracking() = call("POST", "$base/api/tracking/stop")

    suspend fun trackingStatus(): TrackingStatus? {
        val r = call("GET", "$base/api/tracking/status")
        val j = r.json ?: return null
        if (!r.success) return null
        return TrackingStatus(
            j.optString("status", "idle"), j.optString("mode", ""), j.optBoolean("target_detected", false),
            j.optDouble("target_distance", 0.0), j.optDouble("confidence", 0.0), j.optDouble("tracking_duration", 0.0),
        )
    }

    /** Sends home-WiFi credentials to the Pi while the phone is joined to the Pi's setup hotspot. */
    suspend fun provisionWifi(ssid: String, password: String, security: String = "WPA2", country: String = "IN", host: String = "192.168.4.1") =
        call(
            "POST", "http://$host:${settings.piApiPort}/api/wifi",
            JSONObject().put("ssid", ssid).put("password", password).put("security", security).put("country", country),
        )

    suspend fun command(command: String, params: JSONObject = JSONObject()) =
        call("POST", "$base/api/command", JSONObject().put("command", command).put("params", params))
}
