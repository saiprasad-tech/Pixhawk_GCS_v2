package com.pixhawk.gcslab.vehicle

import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

enum class BatteryChem(val label: String, val cellMax: Float, val cellMin: Float, val arm: Float, val low: Float, val crit: Float) {
    LIPO("LiPo", 4.2f, 3.3f, 3.8f, 3.6f, 3.5f),
    LIHV("LiHV", 4.35f, 3.3f, 3.9f, 3.7f, 3.6f),
    LIION("Li-ion", 4.1f, 3.0f, 3.6f, 3.3f, 3.1f),
}

/** One proposed parameter change with the reason shown to the user. */
data class ParamChange(val name: String, val value: Float, val why: String)

/**
 * Starting-point parameters for ArduCopter on a Pixhawk 2.4.8 (STM32F427, MPU6000 + LSM303D/L3GD20,
 * no IMU heater, no internal isolation). Mirrors ArduPilot's "initial tuning" guidance and
 * Mission Planner's Initial Parameters calculator. AUTOTUNE refines the rate gains afterwards.
 */
object TuningPresets {

    fun gyroFilterHz(propInches: Float): Int =
        (289.22 * propInches.toDouble().pow(-0.838)).roundToInt().coerceIn(20, 120)

    fun initialTune(propInches: Float, cells: Int, chem: BatteryChem): List<ParamChange> {
        val p = propInches.toDouble()
        val gyro = gyroFilterHz(propInches)
        val rateFilt = (gyro / 2f).coerceAtLeast(10f)
        val accelRp = (-2.613267 * p.pow(3) + 343.39216 * p.pow(2) - 15083.7121 * p + 235771.4)
            .coerceIn(10000.0, 110000.0).roundToInt()
        val accelY = (accelRp / 4).coerceIn(8000, 72000)
        val expo = (0.15686 * ln(p) + 0.23693).coerceIn(0.2, 0.8)
        return listOf(
            ParamChange("INS_GYRO_FILTER", gyro.toFloat(), "Gyro low-pass sized for ${propInches}\" props"),
            ParamChange("INS_ACCEL_FILTER", 10f, "Smoother accelerometer for altitude/position hold"),
            ParamChange("ATC_RAT_RLL_FLTD", rateFilt, "Roll D-term filter = gyro filter / 2"),
            ParamChange("ATC_RAT_RLL_FLTT", rateFilt, "Roll target filter = gyro filter / 2"),
            ParamChange("ATC_RAT_PIT_FLTD", rateFilt, "Pitch D-term filter = gyro filter / 2"),
            ParamChange("ATC_RAT_PIT_FLTT", rateFilt, "Pitch target filter = gyro filter / 2"),
            ParamChange("ATC_RAT_YAW_FLTE", 2f, "Yaw error filter (recommended 2 Hz)"),
            ParamChange("ATC_RAT_YAW_FLTT", rateFilt, "Yaw target filter = gyro filter / 2"),
            ParamChange("ATC_ACCEL_R_MAX", accelRp.toFloat(), "Max roll acceleration for this prop size"),
            ParamChange("ATC_ACCEL_P_MAX", accelRp.toFloat(), "Max pitch acceleration for this prop size"),
            ParamChange("ATC_ACCEL_Y_MAX", accelY.toFloat(), "Max yaw acceleration (heuristic, AUTOTUNE refines)"),
            ParamChange("ACRO_YAW_P", (0.5f * accelY / 4500f), "Acro yaw rate matched to yaw accel"),
            ParamChange("MOT_THST_EXPO", (expo * 100).roundToInt() / 100f, "Thrust curve linearisation for ${propInches}\" props"),
            ParamChange("MOT_BAT_VOLT_MAX", chem.cellMax * cells, "${cells}S ${chem.label} full voltage (thrust compensation)"),
            ParamChange("MOT_BAT_VOLT_MIN", chem.cellMin * cells, "${cells}S ${chem.label} empty voltage"),
            ParamChange("BATT_ARM_VOLT", chem.arm * cells, "Refuse to arm below ${chem.arm} V/cell"),
            ParamChange("BATT_LOW_VOLT", chem.low * cells, "Low-battery failsafe at ${chem.low} V/cell"),
            ParamChange("BATT_CRT_VOLT", chem.crit * cells, "Critical failsafe at ${chem.crit} V/cell"),
            ParamChange("BATT_FS_LOW_ACT", 2f, "Low battery → RTL"),
            ParamChange("BATT_FS_CRT_ACT", 1f, "Critical battery → LAND"),
        )
    }

    /** Board-level settings that help a Pixhawk 2.4.8 (F4 CPU, no heater) hold position precisely. */
    fun pixhawk248Baseline(): List<ParamChange> = listOf(
        ParamChange("AHRS_EKF_TYPE", 3f, "Use EKF3"),
        ParamChange("EK3_ENABLE", 1f, "EKF3 on"),
        ParamChange("EK2_ENABLE", 0f, "EKF2 off — frees CPU and RAM on the F427"),
        ParamChange("INS_FAST_SAMPLE", 1f, "Fast (8 kHz) sampling on the MPU6000"),
        ParamChange("SCHED_LOOP_RATE", 400f, "400 Hz main loop: the safe maximum on the F427"),
        ParamChange("COMPASS_AUTODEC", 1f, "Automatic magnetic declination from GPS"),
        ParamChange("GPS_AUTO_CONFIG", 1f, "Let ArduPilot configure the u-blox receiver"),
        ParamChange("INS_LOG_BAT_MASK", 1f, "Batch-sample IMU1 so the FFT can find motor noise (turn off after the notch is set)"),
        ParamChange("LOG_DISARMED", 0f, "Don't fill the SD card while disarmed"),
        ParamChange("ARMING_CHECK", 1f, "All pre-arm checks enabled"),
        ParamChange("FS_EKF_ACTION", 1f, "EKF failsafe → LAND"),
        ParamChange("FS_THR_ENABLE", 1f, "RC loss → RTL"),
        ParamChange("FENCE_ENABLE", 1f, "Geofence on (altitude + circle)"),
        ParamChange("FENCE_TYPE", 3f, "Max-altitude and circle fence"),
        ParamChange("FENCE_ALT_MAX", 120f, "Altitude ceiling 120 m (check your local rules)"),
        ParamChange("FENCE_RADIUS", 500f, "Stay within 500 m of home"),
    )

    /** Throttle-based harmonic notch (works on any Pixhawk without ESC telemetry). */
    fun harmonicNotch(hoverFreqHz: Float, hoverThrottle: Float): List<ParamChange> = listOf(
        ParamChange("INS_HNTCH_MODE", 1f, "Track throttle"),
        ParamChange("INS_HNTCH_REF", hoverThrottle.coerceIn(0.1f, 0.8f), "Hover throttle (MOT_THST_HOVER)"),
        ParamChange("INS_HNTCH_FREQ", hoverFreqHz, "Motor noise peak at hover, from the FFT"),
        ParamChange("INS_HNTCH_BW", (hoverFreqHz / 2f), "Bandwidth = half the frequency"),
        ParamChange("INS_HNTCH_ATT", 40f, "40 dB attenuation"),
        ParamChange("INS_HNTCH_HMNCS", 3f, "Filter 1st and 2nd harmonics"),
    )

    /** After MOT_THST_HOVER has been learned in a hover: altitude controller from hover throttle. */
    fun altitudeFromHover(hoverThrottle: Float): List<ParamChange> = listOf(
        ParamChange("PSC_ACCZ_P", hoverThrottle, "Vertical accel P = hover throttle"),
        ParamChange("PSC_ACCZ_I", 2f * hoverThrottle, "Vertical accel I = 2 × hover throttle"),
    )
}
