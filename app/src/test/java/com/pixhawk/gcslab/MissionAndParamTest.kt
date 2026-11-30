package com.pixhawk.gcslab

import com.MAVLink.Parser
import com.MAVLink.common.msg_command_long
import com.MAVLink.common.msg_mission_item_int
import com.pixhawk.gcslab.mission.Frame
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionStats
import com.pixhawk.gcslab.mission.Plan
import com.pixhawk.gcslab.mission.PlanFiles
import com.pixhawk.gcslab.mission.SurveyGenerator
import com.pixhawk.gcslab.mission.SurveySettings
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.Cmd
import com.pixhawk.gcslab.vehicle.Firmware
import com.pixhawk.gcslab.vehicle.FlightModes
import com.pixhawk.gcslab.vehicle.ParameterManager
import com.pixhawk.gcslab.vehicle.TuningPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionAndParamTest {
    private val home = Triple(-35.363261, 149.165230, 584f)
    private val mission = listOf(
        MissionItem.takeoff(15f),
        MissionItem.waypoint(-35.3620, 149.1650, 30f, holdSec = 2f),
        MissionItem.changeSpeed(7f),
        MissionItem.waypoint(-35.3625, 149.1665, 40f),
        MissionItem.rtl(),
    )

    @Test fun qgcPlanRoundTrip() {
        val fence = listOf(
            MissionItem(Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION, Frame.GLOBAL, param1 = 3f, lat = -35.36, lon = 149.16),
            MissionItem(Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION, Frame.GLOBAL, param1 = 3f, lat = -35.37, lon = 149.16),
            MissionItem(Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION, Frame.GLOBAL, param1 = 3f, lat = -35.37, lon = 149.17),
            MissionItem(Cmd.NAV_FENCE_CIRCLE_EXCLUSION, Frame.GLOBAL, param1 = 25f, lat = -35.365, lon = 149.165),
        )
        val rally = listOf(MissionItem(Cmd.NAV_RALLY_POINT, Frame.GLOBAL_RELATIVE_ALT, lat = -35.364, lon = 149.166, alt = 25f))
        val text = PlanFiles.toQgcPlan(Plan(mission, fence, rally, home))
        val back = PlanFiles.fromQgcPlan(text)
        assertEquals(mission.map { it.command }, back.mission.map { it.command })
        assertEquals(mission[1].lat, back.mission[1].lat, 1e-9)
        assertEquals(2f, back.mission[1].param1, 1e-6f)
        assertEquals(7f, back.mission[2].param2, 1e-6f)
        assertEquals(fence.map { it.command }, back.fence.map { it.command })
        assertEquals(25f, back.fence.last().param1, 1e-3f)
        assertEquals(1, back.rally.size)
        assertEquals(home.first, back.home!!.first, 1e-9)
    }

    @Test fun waypointsRoundTrip() {
        val text = PlanFiles.toWaypoints(mission, home)
        assertTrue(text.startsWith("QGC WPL 110"))
        val back = PlanFiles.fromWaypoints(text)
        assertEquals(mission.size, back.mission.size)
        assertEquals(mission[3].lon, back.mission[3].lon, 1e-7)
        assertEquals(40f, back.mission[3].alt, 1e-4f)
        assertEquals(home.first, back.home!!.first, 1e-7)
        assertEquals(PlanFiles.parseAny(text).mission.size, mission.size)
    }

    @Test fun surveyCoversPolygon() {
        // ~200 m × 100 m rectangle
        val o = -35.3632 to 149.1652
        val (lat2, lon2) = Geo.offset(o.first, o.second, 100.0, 200.0)
        val poly = listOf(o, o.first to lon2, lat2 to lon2, lat2 to o.second)
        // Angle 90° = east-west lines (QGC convention: angle of the transects from north).
        val items = SurveyGenerator.generate(poly, SurveySettings(altitude = 40f, lineSpacing = 20f, angleDeg = 90f, triggerDistance = 10f, turnaround = 0f))
        val wps = items.filter { it.command == Cmd.NAV_WAYPOINT }
        // 100 m tall / 20 m spacing → 5 lines, 2 waypoints each
        assertEquals(10, wps.size)
        // Angle 0° = north-south lines across the 200 m width → 10 lines
        val ns = SurveyGenerator.generate(poly, SurveySettings(altitude = 40f, lineSpacing = 20f, angleDeg = 0f, turnaround = 0f))
        assertEquals(20, ns.count { it.command == Cmd.NAV_WAYPOINT })
        assertTrue(items.any { it.command == Cmd.DO_SET_CAM_TRIGG_DIST && it.param1 == 10f })
        wps.forEach { assertEquals(40f, it.alt, 0f) }
        assertEquals(20_000.0, SurveyGenerator.polygonAreaM2(poly), 200.0)
        assertTrue(MissionStats.distanceMeters(items, null) > 5 * 190)
    }

    @Test fun paramFileFormats() {
        val mp = "# comment\nATC_RAT_RLL_P,0.135\nINS_GYRO_FILTER,42\n"
        val qgc = "1\t1\tFENCE_ENABLE\t1\t2\n1\t1\tRTL_ALT\t1500\t6\n"
        assertEquals(0.135f, ParameterManager.parseParamFile(mp)["ATC_RAT_RLL_P"]!!, 1e-6f)
        assertEquals(42f, ParameterManager.parseParamFile(mp)["INS_GYRO_FILTER"]!!, 0f)
        assertEquals(1500f, ParameterManager.parseParamFile(qgc)["RTL_ALT"]!!, 0f)
    }

    @Test fun flightModes() {
        assertEquals("LOITER", FlightModes.name(Firmware.ARDUCOPTER, 5))
        assertEquals("RTL", FlightModes.name(Firmware.ARDUPLANE, 11))
        assertEquals("HOLD", FlightModes.name(Firmware.ARDUROVER, 4))
        assertEquals(4L, FlightModes.find(Firmware.ARDUCOPTER, "guided")!!.customMode)
        assertEquals("MISSION", FlightModes.name(Firmware.PX4, (4L shl 16) or (4L shl 24)))
        assertEquals(Firmware.ARDUCOPTER, Firmware.detect(3, 2))
        assertEquals(Firmware.ARDUPLANE, Firmware.detect(3, 1))
        assertEquals(Firmware.PX4, Firmware.detect(12, 2))
    }

    @Test fun tuningPresets() {
        assertEquals(42, TuningPresets.gyroFilterHz(10f))
        assertEquals(75, TuningPresets.gyroFilterHz(5f))
        val tune = TuningPresets.initialTune(10f, 4, com.pixhawk.gcslab.vehicle.BatteryChem.LIPO).associate { it.name to it.value }
        assertEquals(16.8f, tune["MOT_BAT_VOLT_MAX"]!!, 1e-4f)
        assertEquals(14.4f, tune["BATT_LOW_VOLT"]!!, 1e-4f)
        assertEquals(110000f, tune["ATC_ACCEL_P_MAX"]!!, 0f)
    }

    @Test fun geo() {
        val d = Geo.distanceMeters(-35.0, 149.0, -35.0, 149.001)
        assertEquals(91.2, d, 0.5)
        assertEquals(90.0, Geo.bearingDeg(0.0, 0.0, 0.0, 1.0), 1e-6)
        val (lat, lon) = Geo.offset(10.0, 20.0, 100.0, 50.0)
        val (e, n) = Geo.toLocal(10.0, 20.0, lat, lon)
        assertEquals(50.0, e, 0.01); assertEquals(100.0, n, 0.01)
    }

    /** The generated MAVLink library must round-trip v2 frames through its own parser. */
    @Test fun mavlinkV2RoundTrip() {
        val out = msg_command_long().apply {
            sysid = 255; compid = 190; isMavlink2 = true
            target_system = 1; target_component = 1; command = Cmd.COMPONENT_ARM_DISARM; param1 = 1f; param2 = 21196f
        }
        val bytes = out.pack().apply { seq = 42 }.encodePacket()
        assertEquals(0xFD, bytes[0].toInt() and 0xFF)
        val parser = Parser()
        var parsed: com.MAVLink.MAVLinkPacket? = null
        for (b in bytes) parser.mavlink_parse_char(b.toInt() and 0xFF)?.let { parsed = it }
        assertNotNull(parsed)
        val back = parsed!!.unpack() as msg_command_long
        assertEquals(42, parsed!!.seq)
        assertEquals(Cmd.COMPONENT_ARM_DISARM, back.command)
        assertEquals(21196f, back.param2, 0f)

        val item = msg_mission_item_int().apply {
            isMavlink2 = true; seq = 3; command = Cmd.NAV_WAYPOINT; x = -353632610; y = 1491652300; z = 30f; frame = 6; mission_type = 0
        }
        val p2 = Parser()
        var got: com.MAVLink.MAVLinkPacket? = null
        for (b in item.pack().encodePacket()) p2.mavlink_parse_char(b.toInt() and 0xFF)?.let { got = it }
        val i2 = got!!.unpack() as msg_mission_item_int
        assertEquals(-353632610, i2.x); assertEquals(1491652300, i2.y); assertEquals(30f, i2.z, 0f)
    }
}
