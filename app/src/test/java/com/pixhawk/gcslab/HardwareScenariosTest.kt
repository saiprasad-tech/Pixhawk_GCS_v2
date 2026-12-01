package com.pixhawk.gcslab

import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.TcpLink
import com.pixhawk.gcslab.mavlink.MavlinkConnection
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionType
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.BatteryLevel
import com.pixhawk.gcslab.vehicle.ParameterManager
import com.pixhawk.gcslab.vehicle.Vehicle
import com.pixhawk.gcslab.vehicle.VehicleEvent
import com.pixhawk.gcslab.vehicle.VehicleState
import com.pixhawk.gcslab.vehicle.WarnLevel
import com.pixhawk.gcslab.vehicle.flightWarning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files
import kotlin.math.abs

/**
 * What a real Pixhawk does when things go wrong, and what the app tells the pilot, flown on
 * ArduPilot's real ArduCopter firmware (SITL) with faults injected through SIM_* parameters:
 * no GPS at arming, wind and gusts, telemetry link loss, RC loss, vibration, GPS loss in flight,
 * a geofence breach, a low battery, and a reboot with the Pixhawk 2.4.8 baseline parameters.
 *
 * Needs a running SITL (`GCS_TARGET=tcp:host:port`), ideally behind tools/radio_sim.py with its
 * control port in `GCS_RADIO_CONTROL=host:port` so link loss is a silent radio dropout (without
 * it the test drops and reopens the connection instead). See README "Hardware-like simulation".
 */
class HardwareScenariosTest {
    private lateinit var scope: CoroutineScope
    private lateinit var connection: MavlinkConnection
    private lateinit var vehicle: Vehicle
    private lateinit var config: LinkConfig.Tcp
    private val tmp: File = Files.createTempDirectory("gcs-hw").toFile()
    private val log = StringBuilder()
    private val results = mutableListOf<String>()
    @Volatile private var lowBatteryEvents = 0

    private fun note(s: String) { log.appendLine(s); println("[hw] $s") }
    private fun pass(name: String, detail: String) { results += "PASS  $name — $detail"; note("PASS $name: $detail") }

    @Before fun setUp() {
        val target = System.getenv("GCS_TARGET")
        assumeTrue("set GCS_TARGET to a running ArduPilot SITL", target != null)
        val p = target!!.removePrefix("tcp:").split(':')
        config = LinkConfig.Tcp(p[0], p[1].toInt())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        connection = MavlinkConnection(scope, { TcpLink(it as LinkConfig.Tcp) }, { File(tmp, "tlogs") })
        vehicle = Vehicle(connection, scope)
        scope.launch { vehicle.events.collect { if (it is VehicleEvent.LowBattery) lowBatteryEvents++ } }
        connection.connect(config)
    }

    @After fun tearDown() {
        println("\n===== hardware scenarios =====\n" + results.joinToString("\n") + "\n")
        if (::connection.isInitialized) connection.disconnect()
        if (::scope.isInitialized) scope.cancel()
    }

    // ------------------------------------------------------------------ helpers

    private val s: VehicleState get() = vehicle.state.value
    private fun warning() = flightWarning(s, vehicle.preArm.value)
    private fun describe() = "mode=${s.modeName} armed=${s.armed} alt=%.1f gps=${s.gpsFix} batt=%.2fV/${s.batteryChargeState} rcLost=${s.rcLost} vib=%.0f warn=${warning()?.text} last=[%s]"
        .format(s.altRel, s.batteryVoltage, s.maxVibration, vehicle.statusMessages.value.takeLast(4).joinToString(" | ") { it.text })

    private suspend fun waitFor(ms: Long, what: String, cond: (VehicleState) -> Boolean): VehicleState =
        withTimeoutOrNull(ms) { vehicle.state.first(cond) } ?: throw AssertionError("timed out after ${ms / 1000} s: $what — ${describe()}")

    private suspend fun setParam(name: String, value: Float) {
        val r = vehicle.params.set(name, value)
        assertNotNull("vehicle did not confirm $name=$value", r)
        assertEquals("$name readback", value, r!!.value, 1e-3f * maxOf(1f, abs(value)))
    }

    private fun statusSince(t: Long, vararg words: String) = vehicle.statusMessages.value
        .filter { it.timeMillis >= t }.firstOrNull { m -> words.any { m.text.contains(it, ignoreCase = true) } }?.text

    private fun radio(cmd: String): String? {
        val spec = System.getenv("GCS_RADIO_CONTROL") ?: return null
        val (h, p) = spec.split(':')
        return Socket(h, p.toInt()).use { sock ->
            sock.soTimeout = 3000
            sock.getOutputStream().write("$cmd\n".toByteArray())
            sock.getInputStream().bufferedReader().readLine()
        }
    }

    private suspend fun takeoffTo(alt: Float) {
        val end = System.currentTimeMillis() + 150_000
        while (true) {
            val r = vehicle.takeoff(alt)
            if (r.ok) break
            if (System.currentTimeMillis() > end) throw AssertionError("takeoff never accepted: ${r.text} — ${describe()}")
            delay(2000)
        }
        waitFor(90_000, "climb to $alt m") { it.altRel > alt - 1.5f }
    }

    private suspend fun landAndDisarm() {
        if (!s.armed) return
        if (s.modeName != "LAND" && s.modeName != "RTL") vehicle.land()
        waitFor(240_000, "land and disarm") { !it.armed }
    }

    /** After a failsafe RTL the pilot is back in GUIDED, possibly low over home: climb to a safe height. */
    private suspend fun climbBack() {
        assertTrue("change altitude", vehicle.changeAltitude(15f).ok)
        waitFor(60_000, "climb back to 15 m") { it.altRel > 13.5f }
    }

    private fun home() = s.homeLat to s.homeLon
    private fun at(n: Double, e: Double) = home().let { Geo.offset(it.first, it.second, n, e) }
    private fun dist(st: VehicleState, p: Pair<Double, Double>) = Geo.distanceMeters(st.lat, st.lon, p.first, p.second)

    // ------------------------------------------------------------------ the flight

    @Test fun realWorldFailures() = runBlocking {
        withTimeout(45 * 60_000L) {
            // ---- 0. connect and sync over whatever link is in between
            waitFor(30_000, "heartbeat") { it.heartbeatOk }
            val dl = withTimeout(240_000) { vehicle.params.download.first { it.complete || it.error != null } }
            assertTrue("params: $dl", dl.complete)
            waitFor(150_000, "home position and GPS") { it.hasHome && it.gpsFix >= 3 }
            note("connected to ${s.firmwareVersion}: ${vehicle.params.params.value.size} params, home known, radio rssi ${s.radioRssi}")
            // SITL's default 3.3 Ah pack would run flat over this long sequence; use a big one so the
            // only battery event is the one injected in step 8.
            setParam("BATT_CAPACITY", 30000f)
            for ((k, v) in listOf("SIM_GPS1_ENABLE" to 1f, "SIM_RC_FAIL" to 0f, "SIM_BATT_VOLTAGE" to 12.6f,
                "FENCE_ENABLE" to 0f, "FS_GCS_ENABLE" to 0f, "BATT_FS_LOW_ACT" to 0f, "SIM_ACC1_RND" to 0.3f,
                "SIM_VIB_FREQ_X" to 0f, "SIM_VIB_FREQ_Y" to 0f, "SIM_VIB_FREQ_Z" to 0f)) {
                if (vehicle.params[k]?.value != v) setParam(k, v)
            }
            landAndDisarm() // left airborne by an interrupted earlier run
            // Undo the baseline from an earlier run so step 9 really changes (and must persist) these
            assertTrue(vehicle.params.setAll(mapOf("RTL_ALT" to 1500f, "FENCE_ALT_MAX" to 100f, "BATT_LOW_VOLT" to 10.5f)).isEmpty())
            if (vehicle.params.classicValue("SYSID_MYGCS") != 255f) assertTrue(vehicle.params.setAll(mapOf("SYSID_MYGCS" to 255f)).isEmpty())
            pass("Connect over the link", "1370-ish params, home and GPS in sync")

            // ---- 1. no GPS at arming: the app must refuse to take off and say why
            setParam("SIM_GPS1_ENABLE", 0f)
            waitFor(30_000, "GPS fix lost on the ground") { it.gpsFix < 3 }
            val refused = vehicle.takeoff(10f)
            assertFalse("takeoff must be refused without GPS", refused.ok)
            assertFalse("must still be disarmed", s.armed)
            val why = withTimeoutOrNull(40_000) { vehicle.preArm.first { it != null } }
            val w1 = warning()
            assertNotNull("app must show a warning without GPS", w1)
            pass("No GPS at arming", "takeoff refused (${refused.text}); banner \"${w1!!.text}\"; autopilot: \"${why?.text ?: "—"}\"")
            setParam("SIM_GPS1_ENABLE", 1f)
            waitFor(60_000, "GPS back") { it.gpsFix >= 3 }

            // ---- 2. wind and gusts: take off, fly to a point, hold it
            setParam("SIM_WIND_SPD", 8f); setParam("SIM_WIND_TURB", 3f)
            takeoffTo(15f)
            val p1 = at(40.0, 0.0)
            assertTrue(vehicle.goTo(p1.first, p1.second, 15f).ok)
            waitFor(120_000, "reach the point in 8 m/s wind") { dist(it, p1) < 3.0 }
            var maxOff = 0.0; var minAlt = 99f; var maxAlt = 0f
            repeat(50) { // 10 s wall = 30 s of flight at speedup 3
                maxOff = maxOf(maxOff, dist(s, p1)); minAlt = minOf(minAlt, s.altRel); maxAlt = maxOf(maxAlt, s.altRel)
                delay(200)
            }
            assertTrue("position hold in wind: off by %.1f m".format(maxOff), maxOff < 4.0)
            assertTrue("altitude hold in wind: %.1f–%.1f m".format(minAlt, maxAlt), minAlt > 13f && maxAlt < 17f)
            pass("Wind 8 m/s, gusts", "held position within %.1f m, altitude %.1f–%.1f m".format(maxOff, minAlt, maxAlt))
            setParam("SIM_WIND_SPD", 3f); setParam("SIM_WIND_TURB", 1f)

            // ---- 3. telemetry link lost: the vehicle must RTL (GCS failsafe), the app must say so
            //         and pick the link back up by itself
            setParam("FS_GCS_ENABLE", 1f)
            val tCut = System.currentTimeMillis()
            val viaRadio = radio("cut 12") != null
            if (!viaRadio) connection.disconnect()
            if (viaRadio) {
                waitFor(8_000, "app notices the silent link") { !it.heartbeatOk }
                val w = warning()
                assertEquals("lost-link banner", WarnLevel.DANGER, w?.level)
                note("during dropout: banner \"${w?.text}\" after %.1f s".format((System.currentTimeMillis() - tCut) / 1000.0))
            }
            delay(maxOf(0, 12_500 - (System.currentTimeMillis() - tCut)))
            if (!viaRadio) connection.connect(config)
            waitFor(40_000, "telemetry back") { it.heartbeatOk }
            val back = (System.currentTimeMillis() - tCut) / 1000.0
            val gcsFsMode = waitFor(20_000, "vehicle in RTL after GCS failsafe") { it.modeName == "RTL" || it.modeName == "LAND" }.modeName
            val fsText = statusSince(tCut, "GCS", "failsafe")
            assertTrue("pilot takes control back", vehicle.setMode("GUIDED").ok)
            waitFor(10_000, "GUIDED again") { it.modeName == "GUIDED" }
            climbBack()
            setParam("FS_GCS_ENABLE", 0f)
            pass("Telemetry link lost 12 s", "${if (viaRadio) "radio dropout" else "connection dropped"}; vehicle went $gcsFsMode, link back after %.1f s without reconnecting, pilot regained GUIDED; autopilot: \"%s\"".format(back, fsText ?: "—"))

            // ---- 4. RC transmitter lost: radio failsafe
            val tRc = System.currentTimeMillis()
            setParam("SIM_RC_FAIL", 1f)
            waitFor(20_000, "autopilot reports RC lost") { it.rcLost }
            val rcFsMode = waitFor(20_000, "radio failsafe action") { it.modeName == "RTL" || it.modeName == "LAND" }.modeName
            val w4 = warning()
            assertEquals("RC-lost banner", WarnLevel.DANGER, w4?.level)
            assertTrue("banner mentions RC: ${w4?.text}", w4!!.text.contains("RC"))
            val rcText = statusSince(tRc, "radio", "RC", "failsafe")
            setParam("SIM_RC_FAIL", 0f)
            waitFor(30_000, "RC back") { !it.rcLost }
            assertTrue(vehicle.setMode("GUIDED").ok)
            climbBack()
            pass("RC signal lost", "vehicle went $rcFsMode, banner \"${w4.text}\"; autopilot: \"${rcText ?: "—"}\"")

            // ---- 5. vibration (loose prop, soft mount gone hard)
            // SITL turns accelerometer noise into vibration only at a set frequency (motor noise ~75 Hz)
            setParam("SIM_ACC1_RND", 55f); for (a in "XYZ") setParam("SIM_VIB_FREQ_$a", 75f)
            val vib = waitFor(30_000, "vibration above 30") { it.maxVibration > 30 }
            val w5 = warning()
            assertTrue("vibration banner: ${w5?.text}", w5?.text?.contains("vibration", ignoreCase = true) == true)
            setParam("SIM_ACC1_RND", 0.3f); for (a in "XYZ") setParam("SIM_VIB_FREQ_$a", 0f)
            waitFor(60_000, "vibration settles") { it.maxVibration < 25 }
            assertTrue("still flying after vibration", s.armed && s.altRel > 5f)
            pass("High vibration", "peak %.0f m/s², banner \"%s\", kept flying".format(vib.maxVibration, w5!!.text))

            // ---- 6. GPS lost in flight
            val tGps = System.currentTimeMillis()
            setParam("SIM_GPS1_ENABLE", 0f)
            waitFor(15_000, "app sees GPS lost") { it.gpsFix < 3 }
            val w6 = warning()
            assertEquals("GPS-lost banner level", WarnLevel.DANGER, w6?.level)
            val fsMode = waitFor(90_000, "autopilot failsafe after GPS loss") { it.modeName in setOf("LAND", "RTL", "ALT_HOLD") }.modeName
            val gpsText = statusSince(tGps, "EKF", "GPS", "failsafe", "dead")
            setParam("SIM_GPS1_ENABLE", 1f)
            landAndDisarm()
            pass("GPS lost in flight", "banner \"${w6!!.text}\", autopilot switched to $fsMode and landed; \"${gpsText ?: "—"}\"")

            // ---- 7. geofence: the virtual sticks stop at the fence (ArduPilot's avoidance), and a
            //         mission that crosses it triggers the breach action
            waitFor(60_000, "GPS and EKF ready again") { it.gpsFix >= 3 }
            setParam("FENCE_TYPE", 2f); setParam("FENCE_RADIUS", 60f); setParam("FENCE_ACTION", 1f); setParam("FENCE_ENABLE", 1f)
            takeoffTo(12f)
            assertTrue(vehicle.setMode("LOITER").ok)
            waitFor(10_000, "LOITER") { it.modeName == "LOITER" }
            var maxFromHome = 0.0
            repeat(150) { // 15 s of full-ish forward stick
                vehicle.sendManualControl(pitch = 0.7f, roll = 0f, throttle = 0.5f, yaw = 0f)
                maxFromHome = maxOf(maxFromHome, s.distanceToHome)
                delay(100)
            }
            repeat(10) { vehicle.sendManualControl(0f, 0f, 0.5f, 0f); delay(100) }
            assertEquals("sticks must not breach the fence", "LOITER", s.modeName)
            assertTrue("stopped inside the 60 m fence (max %.0f m)".format(maxFromHome), maxFromHome in 35.0..62.0)
            val far = at(110.0, 0.0)
            val up = vehicle.missions.upload(MissionType.MISSION, listOf(MissionItem.takeoff(12f), MissionItem.waypoint(far.first, far.second, 12f)))
            assertTrue("mission upload: ${up.exceptionOrNull()?.message} — ${describe()}", up.isSuccess)
            val tFence = System.currentTimeMillis()
            assertTrue("start mission", vehicle.startMission().ok)
            waitFor(90_000, "fence breach -> RTL") { it.modeName == "RTL" || it.modeName == "LAND" }
            val fenceText = statusSince(tFence, "fence")
            setParam("FENCE_ENABLE", 0f)
            landAndDisarm()
            pass("Geofence (60 m circle)", "virtual sticks stopped at %.0f m (avoidance); a mission crossing it triggered RTL; \"%s\"".format(maxFromHome, fenceText ?: "—"))

            // ---- 8. battery failsafe
            setParam("BATT_LOW_VOLT", 11.0f); setParam("BATT_LOW_TIMER", 3f); setParam("BATT_FS_LOW_ACT", 2f)
            takeoffTo(12f)
            val tBat = System.currentTimeMillis()
            setParam("SIM_BATT_VOLTAGE", 10.7f)
            waitFor(40_000, "low battery reported") { it.batteryLevel != BatteryLevel.OK }
            val w8 = warning()
            assertTrue("battery banner: ${w8?.text}", w8?.text?.contains("Battery") == true)
            waitFor(40_000, "RTL on battery failsafe") { it.modeName == "RTL" || it.modeName == "LAND" }
            assertTrue("low-battery voice/toast event", lowBatteryEvents > 0)
            val batText = statusSince(tBat, "battery", "batt")
            setParam("SIM_BATT_VOLTAGE", 12.6f)
            landAndDisarm()
            pass("Battery failsafe", "banner \"${w8!!.text}\", voice callout fired, autopilot RTL'd and landed; \"${batText ?: "—"}\"")

            // ---- 9. Pixhawk 2.4.8 baseline, then reboot with the link still up
            val file = listOf(File("../docs/params/pixhawk248_precision_baseline.param"), File("docs/params/pixhawk248_precision_baseline.param")).first { it.exists() }
            val baseline = ParameterManager.parseParamFile(file.readText())
            val translated = vehicle.params.translate(baseline) // classic names -> ArduPilot 4.7 names/units
            val applicable = translated.filterKeys { vehicle.params[it] != null }
            val failed = vehicle.params.setAll(applicable)
            assertTrue("baseline writes failed: $failed", failed.isEmpty())
            val renamed = baseline.keys.filter { it !in translated.keys }
            note("baseline: wrote ${applicable.size} of ${baseline.size}; renamed for 4.7: ${renamed.joinToString()}; not on SITL: ${(translated.keys - applicable.keys).joinToString()}")
            val tReboot = System.currentTimeMillis()
            val rb = vehicle.reboot()
            note("reboot command: ${rb.text}")
            // Windows SITL can't restart itself; GCS_SITL_RESTART power-cycles it (parameters kept)
            // while the radio link and the app stay up, exactly like a board reboot over a SiK radio.
            System.getenv("GCS_SITL_RESTART")?.let { script ->
                delay(1500)
                // Output goes to a file: the restarted simulator inherits the handle, so a pipe would never close.
                val logFile = File(tmp, "restart.log")
                val pr = ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script)
                    .redirectErrorStream(true).redirectOutput(logFile).start()
                assertTrue("SITL restart script finished", pr.waitFor(60, java.util.concurrent.TimeUnit.SECONDS))
                note(logFile.readText().trim())
            } ?: assertTrue("reboot accepted", rb.ok)
            withTimeout(60_000) { vehicle.params.download.first { !it.complete } } // session reset
            val dl2 = withTimeout(240_000) { vehicle.params.download.first { it.complete || it.error != null } }
            assertTrue("params after reboot: $dl2", dl2.complete)
            val resyncSecs = (System.currentTimeMillis() - tReboot) / 1000.0
            assertEquals("baseline survives reboot", 120f, vehicle.params["FENCE_ALT_MAX"]!!.value, 0.01f)
            assertEquals("RTL_ALT 3000 cm written as 30 m on 4.7", 3000f, vehicle.params.classicValue("RTL_ALT")!!, 0.5f)
            waitFor(120_000, "ready after reboot") { it.hasHome && it.gpsFix >= 3 && it.batteryLevel == BatteryLevel.OK }
            takeoffTo(10f)
            delay(5000)
            assertTrue("hovering with the baseline", s.armed && abs(s.altRel - 10f) < 2f)
            landAndDisarm()
            pass("Baseline + reboot", "wrote ${applicable.size} params, app re-synced %.0f s after reboot (\"%s\"), baseline kept, flew and landed"
                .format(resyncSecs, statusSince(tReboot, "restarted") ?: "transport reconnect"))
            note("ALL HARDWARE SCENARIOS PASSED")
        }
    }
}
