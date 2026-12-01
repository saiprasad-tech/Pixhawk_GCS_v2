package com.pixhawk.gcslab

import com.pixhawk.gcslab.vehicle.BatteryLevel
import com.pixhawk.gcslab.vehicle.SENSOR_RC_RECEIVER
import com.pixhawk.gcslab.vehicle.StatusMessage
import com.pixhawk.gcslab.vehicle.VehicleState
import com.pixhawk.gcslab.vehicle.WarnLevel
import com.pixhawk.gcslab.vehicle.flightWarning
import com.pixhawk.gcslab.vehicle.linkBars
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlightWarningsTest {
    private val flying = VehicleState(
        heartbeatOk = true, systemId = 1, armed = true, altRel = 20f, gpsFix = 3, batteryVoltage = 12.4f,
        batteryRemaining = 80, batteryChargeState = 1, ekfFlags = 0x1F,
    )

    @Test fun allGoodMeansNoBanner() = assertNull(flightWarning(flying, null))

    @Test fun lostLinkBeatsEverything() {
        val w = flightWarning(flying.copy(heartbeatOk = false, batteryChargeState = 3), null)
        assertEquals("Lost contact with the aircraft", w?.text)
        assertEquals(WarnLevel.DANGER, w?.level)
    }

    @Test fun batteryUsesAutopilotChargeStateNotPercent() {
        // ArduPilot counts % from mAh used: a half-charged pack shows 100 % but the voltage failsafe fires.
        val s = flying.copy(batteryRemaining = 100, batteryChargeState = 2)
        assertEquals(BatteryLevel.LOW, s.batteryLevel)
        assertEquals(WarnLevel.CAUTION, flightWarning(s, null)?.level)
        assertEquals(BatteryLevel.CRITICAL, flying.copy(batteryChargeState = 3).batteryLevel)
    }

    @Test fun voltageFallbackOnlyWithoutChargeState() {
        val sag = flying.copy(batteryVoltage = 10.4f, battLowVolt = 10.5f)
        assertEquals(BatteryLevel.OK, sag.batteryLevel) // autopilot says OK (its timer filters sag)
        assertEquals(BatteryLevel.LOW, sag.copy(batteryChargeState = 0).batteryLevel)
    }

    @Test fun rcLostInFlightIsDanger() {
        val s = flying.copy(sensorsPresent = SENSOR_RC_RECEIVER, sensorsEnabled = SENSOR_RC_RECEIVER, sensorsHealth = 0)
        val w = flightWarning(s, null)
        assertEquals("RC signal lost — radio failsafe", w?.text)
        assertEquals(WarnLevel.DANGER, w?.level)
        assertEquals("No RC signal", flightWarning(s.copy(armed = false), null)?.text)
    }

    @Test fun gpsLossInFlightIsDangerOnGroundIsCaution() {
        assertEquals(WarnLevel.DANGER, flightWarning(flying.copy(gpsFix = 1), null)?.level)
        assertEquals(WarnLevel.CAUTION, flightWarning(flying.copy(gpsFix = 1, armed = false), null)?.level)
    }

    @Test fun preArmShownOnlyOnTheGround() {
        val pre = StatusMessage(0, 3, "PreArm: Compass not calibrated")
        assertEquals(pre.text, flightWarning(flying.copy(armed = false), pre)?.text)
        assertNull(flightWarning(flying, pre))
    }

    @Test fun linkBarsPreferRadioRssi() {
        val now = 1_000_000L
        assertEquals(4, linkBars(true, 0f, null, now))
        val weak = flying.copy(radioRssi = 60, radioRemRssi = 140, radioMillis = now - 1000)
        assertEquals(2, linkBars(true, 0f, weak, now))
        assertEquals(4, linkBars(true, 0f, weak.copy(radioMillis = now - 10_000), now)) // stale report ignored
        assertEquals(0, linkBars(false, 0f, weak, now))
    }
}
