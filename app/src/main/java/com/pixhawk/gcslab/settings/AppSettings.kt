package com.pixhawk.gcslab.settings

import android.content.Context
import com.pixhawk.gcslab.link.LinkConfig
import org.json.JSONObject

/** Small SharedPreferences wrapper for user settings. */
class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("gcs_settings", Context.MODE_PRIVATE)

    var gcsSystemId: Int
        get() = prefs.getInt("gcs_sysid", 255)
        set(v) = prefs.edit().putInt("gcs_sysid", v.coerceIn(1, 255)).apply()

    var recordTlogs: Boolean
        get() = prefs.getBoolean("record_tlogs", true)
        set(v) = prefs.edit().putBoolean("record_tlogs", v).apply()

    var voiceEnabled: Boolean
        get() = prefs.getBoolean("voice", true)
        set(v) = prefs.edit().putBoolean("voice", v).apply()

    /** Shows the virtual-sticks button in the Fly view (the sticks themselves open only when tapped). */
    var virtualJoystick: Boolean
        get() = prefs.getBoolean("virtual_joystick", true)
        set(v) = prefs.edit().putBoolean("virtual_joystick", v).apply()

    /** Show the companion's MJPEG video in the flight view (main view, with the map as mini view). */
    var videoEnabled: Boolean
        get() = prefs.getBoolean("video_enabled", false)
        set(v) = prefs.edit().putBoolean("video_enabled", v).apply()

    var mapSource: String
        get() = prefs.getString("map_source", "OSM") ?: "OSM"
        set(v) = prefs.edit().putString("map_source", v).apply()

    var defaultTakeoffAlt: Float
        get() = prefs.getFloat("takeoff_alt", 10f)
        set(v) = prefs.edit().putFloat("takeoff_alt", v).apply()

    var defaultWaypointAlt: Float
        get() = prefs.getFloat("wp_alt", 30f)
        set(v) = prefs.edit().putFloat("wp_alt", v).apply()

    // Raspberry Pi companion
    var piHost: String
        get() = prefs.getString("pi_host", "pi.local") ?: "pi.local"
        set(v) = prefs.edit().putString("pi_host", v.trim()).apply()

    var piApiPort: Int
        get() = prefs.getInt("pi_api_port", 8000)
        set(v) = prefs.edit().putInt("pi_api_port", v).apply()

    var piStreamPort: Int
        get() = prefs.getInt("pi_stream_port", 8080)
        set(v) = prefs.edit().putInt("pi_stream_port", v).apply()

    var piStreamPath: String
        get() = prefs.getString("pi_stream_path", "/stream.mjpeg") ?: "/stream.mjpeg"
        set(v) = prefs.edit().putString("pi_stream_path", v).apply()

    val piApiBase: String get() = "http://$piHost:$piApiPort"
    val piStreamUrl: String get() = "http://$piHost:$piStreamPort$piStreamPath"

    var lastLink: LinkConfig?
        get() = prefs.getString("last_link", null)?.let { decode(it) }
        set(v) = prefs.edit().putString("last_link", v?.let { encode(it) }).apply()

    private fun encode(c: LinkConfig): String = JSONObject().apply {
        when (c) {
            is LinkConfig.Udp -> { put("t", "udp"); put("lp", c.localPort); put("h", c.remoteHost ?: ""); put("rp", c.remotePort) }
            is LinkConfig.Tcp -> { put("t", "tcp"); put("h", c.host); put("rp", c.port) }
            is LinkConfig.Usb -> { put("t", "usb"); put("d", c.deviceName ?: ""); put("b", c.baud) }
            is LinkConfig.Bluetooth -> { put("t", "bt"); put("a", c.address); put("n", c.name ?: "") }
        }
    }.toString()

    private fun decode(s: String): LinkConfig? = runCatching {
        val o = JSONObject(s)
        when (o.getString("t")) {
            "udp" -> LinkConfig.Udp(o.optInt("lp", 14550), o.optString("h").ifBlank { null }, o.optInt("rp", 14550))
            "tcp" -> LinkConfig.Tcp(o.getString("h"), o.optInt("rp", 5760))
            "usb" -> LinkConfig.Usb(o.optString("d").ifBlank { null }, o.optInt("b", 57600))
            "bt" -> LinkConfig.Bluetooth(o.getString("a"), o.optString("n").ifBlank { null })
            else -> null
        }
    }.getOrNull()
}
