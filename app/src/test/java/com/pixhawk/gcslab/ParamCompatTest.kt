package com.pixhawk.gcslab

import com.pixhawk.gcslab.vehicle.ParamCompat
import com.pixhawk.gcslab.vehicle.Parameter
import org.junit.Assert.assertEquals
import org.junit.Test

class ParamCompatTest {
    // Names as ArduCopter 4.7.3 reports them (checked against SITL's 1370-parameter list)
    private val copter47 = setOf("MAV_GCS_SYSID", "RTL_ALT_M", "WP_SPD", "ATC_ANGLE_MAX", "ATC_ACC_R_MAX", "ACRO_Y_RATE", "PSC_D_ACC_P", "ARMING_SKIPCHK", "FENCE_ALT_MAX")
    private val copter45 = setOf("SYSID_MYGCS", "RTL_ALT", "WPNAV_SPEED", "ANGLE_MAX", "ARMING_CHECK", "FENCE_ALT_MAX")

    @Test fun classicNamesPassThroughOnOlderFirmware() {
        assertEquals("RTL_ALT" to 3000f, ParamCompat.translate("RTL_ALT", 3000f) { it in copter45 })
        assertEquals("ARMING_CHECK" to 1f, ParamCompat.translate("ARMING_CHECK", 1f) { it in copter45 })
    }

    @Test fun renamedWithUnitsOn47() {
        assertEquals("RTL_ALT_M" to 30f, ParamCompat.translate("RTL_ALT", 3000f) { it in copter47 })
        assertEquals("WP_SPD" to 5f, ParamCompat.translate("WPNAV_SPEED", 500f) { it in copter47 })
        assertEquals("ATC_ANGLE_MAX" to 30f, ParamCompat.translate("ANGLE_MAX", 3000f) { it in copter47 })
        assertEquals("ATC_ACC_R_MAX" to 1100f, ParamCompat.translate("ATC_ACCEL_R_MAX", 110000f) { it in copter47 })
        assertEquals("ACRO_Y_RATE" to 202.5f, ParamCompat.translate("ACRO_YAW_P", 4.5f) { it in copter47 })
        assertEquals("PSC_D_ACC_P", ParamCompat.translate("PSC_ACCZ_P", 0.5f) { it in copter47 }.first)
        assertEquals(0.05f, ParamCompat.translate("PSC_ACCZ_P", 0.5f) { it in copter47 }.second, 1e-6f)
        assertEquals("MAV_GCS_SYSID" to 255f, ParamCompat.translate("SYSID_MYGCS", 255f) { it in copter47 })
        assertEquals("ARMING_SKIPCHK" to 0f, ParamCompat.translate("ARMING_CHECK", 1f) { it in copter47 })
        assertEquals("FENCE_ALT_MAX" to 120f, ParamCompat.translate("FENCE_ALT_MAX", 120f) { it in copter47 })
    }

    @Test fun readsBackInClassicUnits() {
        val params = mapOf("RTL_ALT_M" to Parameter("RTL_ALT_M", 15f, 9, 0), "MAV_GCS_SYSID" to Parameter("MAV_GCS_SYSID", 255f, 9, 1))
        assertEquals(1500f, ParamCompat.classicValue("RTL_ALT", params)!!, 1e-3f)
        assertEquals(255f, ParamCompat.classicValue("SYSID_MYGCS", params)!!, 0f)
        assertEquals("RTL_ALT_M", ParamCompat.resolve("RTL_ALT") { it in params })
        assertEquals("FENCE_RADIUS", ParamCompat.resolve("FENCE_RADIUS") { it in params })
    }
}
