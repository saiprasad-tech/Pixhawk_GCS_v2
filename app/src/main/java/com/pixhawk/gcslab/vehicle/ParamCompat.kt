package com.pixhawk.gcslab.vehicle

/**
 * ArduPilot 4.7 renamed many Copter parameters and moved them to SI units (RTL_ALT in cm became
 * RTL_ALT_M in m, WPNAV_SPEED became WP_SPD in m/s, SYSID_MYGCS became MAV_GCS_SYSID …).
 * The app keeps using the classic names and values; when the connected firmware only has the new
 * name, reads and writes go to it with the unit converted. A Pixhawk 2.4.8 can run either.
 */
object ParamCompat {
    /** [name] on 4.7+, where newValue = classicValue × [scale], shown in [unit]. */
    data class Alias(val name: String, val scale: Float, val unit: String)

    private val aliases: Map<String, Alias> = mapOf(
        "SYSID_MYGCS" to Alias("MAV_GCS_SYSID", 1f, ""),
        "SYSID_THISMAV" to Alias("MAV_SYSID", 1f, ""),
        "RTL_ALT" to Alias("RTL_ALT_M", 0.01f, "m"),
        "RTL_ALT_FINAL" to Alias("RTL_ALT_FINAL_M", 0.01f, "m"),
        "RTL_CLIMB_MIN" to Alias("RTL_CLIMB_MIN_M", 0.01f, "m"),
        "RTL_SPEED" to Alias("RTL_SPEED_MS", 0.01f, "m/s"),
        "LAND_SPEED" to Alias("LAND_SPD_MS", 0.01f, "m/s"),
        "LAND_SPEED_HIGH" to Alias("LAND_SPD_HIGH_MS", 0.01f, "m/s"),
        "LAND_ALT_LOW" to Alias("LAND_ALT_LOW_M", 0.01f, "m"),
        "WPNAV_SPEED" to Alias("WP_SPD", 0.01f, "m/s"),
        "WPNAV_SPEED_UP" to Alias("WP_SPD_UP", 0.01f, "m/s"),
        "WPNAV_SPEED_DN" to Alias("WP_SPD_DN", 0.01f, "m/s"),
        "WPNAV_RADIUS" to Alias("WP_RADIUS_M", 0.01f, "m"),
        "WPNAV_ACCEL" to Alias("WP_ACC", 0.01f, "m/s²"),
        "WPNAV_ACCEL_Z" to Alias("WP_ACC_Z", 0.01f, "m/s²"),
        "LOIT_SPEED" to Alias("LOIT_SPEED_MS", 0.01f, "m/s"),
        "LOIT_ACC_MAX" to Alias("LOIT_ACC_MAX_M", 0.01f, "m/s²"),
        "LOIT_BRK_ACCEL" to Alias("LOIT_BRK_ACC_M", 0.01f, "m/s²"),
        "LOIT_BRK_JERK" to Alias("LOIT_BRK_JRK_M", 0.01f, "m/s³"),
        "PILOT_SPEED_UP" to Alias("PILOT_SPD_UP", 0.01f, "m/s"),
        "PILOT_SPEED_DN" to Alias("PILOT_SPD_DN", 0.01f, "m/s"),
        "PILOT_ACCEL_Z" to Alias("PILOT_ACC_Z", 0.01f, "m/s²"),
        "PILOT_TKOFF_ALT" to Alias("PILOT_TKO_ALT_M", 0.01f, "m"),
        "ANGLE_MAX" to Alias("ATC_ANGLE_MAX", 0.01f, "deg"),
        "ATC_ACCEL_R_MAX" to Alias("ATC_ACC_R_MAX", 0.01f, "deg/s²"),
        "ATC_ACCEL_P_MAX" to Alias("ATC_ACC_P_MAX", 0.01f, "deg/s²"),
        "ATC_ACCEL_Y_MAX" to Alias("ATC_ACC_Y_MAX", 0.01f, "deg/s²"),
        "ACRO_YAW_P" to Alias("ACRO_Y_RATE", 45f, "deg/s"),
        "PSC_POSXY_P" to Alias("PSC_NE_POS_P", 1f, ""),
        "PSC_VELXY_P" to Alias("PSC_NE_VEL_P", 1f, ""),
        "PSC_VELXY_I" to Alias("PSC_NE_VEL_I", 1f, ""),
        "PSC_VELXY_D" to Alias("PSC_NE_VEL_D", 1f, ""),
        "PSC_POSZ_P" to Alias("PSC_D_POS_P", 1f, ""),
        "PSC_VELZ_P" to Alias("PSC_D_VEL_P", 1f, ""),
        "PSC_ACCZ_P" to Alias("PSC_D_ACC_P", 0.1f, ""),
        "PSC_ACCZ_I" to Alias("PSC_D_ACC_I", 0.1f, ""),
        "PSC_ACCZ_D" to Alias("PSC_D_ACC_D", 0.1f, ""),
    )

    fun alias(classicName: String): Alias? = aliases[classicName]

    /** The name this vehicle actually uses for [classicName] (the classic one if it has it). */
    fun resolve(classicName: String, has: (String) -> Boolean): String {
        if (has(classicName)) return classicName
        val a = aliases[classicName] ?: return classicName
        return if (has(a.name)) a.name else classicName
    }

    /** Value of [classicName] in classic units, whichever name the vehicle uses. */
    fun classicValue(classicName: String, params: Map<String, Parameter>): Float? {
        params[classicName]?.let { return it.value }
        val a = aliases[classicName] ?: return null
        return params[a.name]?.value?.div(a.scale)
    }

    /**
     * Translates a classic NAME→value (a preset, an old .param file) into what this vehicle
     * understands. Names the vehicle has, and names with no known alias, pass through unchanged.
     */
    fun translate(name: String, value: Float, has: (String) -> Boolean): Pair<String, Float> {
        if (has(name)) return name to value
        if (name == "ARMING_CHECK" && has("ARMING_SKIPCHK")) {
            // 4.7 inverted the meaning: a bitmask of checks to skip. Only "all checks" maps cleanly.
            if (value == 1f) return "ARMING_SKIPCHK" to 0f
            return name to value
        }
        val a = aliases[name] ?: return name to value
        return if (has(a.name)) a.name to value * a.scale else name to value
    }
}
