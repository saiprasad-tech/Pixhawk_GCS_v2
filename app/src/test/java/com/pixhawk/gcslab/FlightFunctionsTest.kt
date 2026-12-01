package com.pixhawk.gcslab

import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.TcpLink
import com.pixhawk.gcslab.mavlink.MavlinkConnection
import com.pixhawk.gcslab.mission.Frame
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionType
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.Cmd
import com.pixhawk.gcslab.vehicle.Firmware
import com.pixhawk.gcslab.vehicle.Vehicle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files

/**
 * Every flight function the UI exposes, driven through the real Kotlin stack.
 *
 * Target selection:
 *  - `GCS_TARGET=tcp:127.0.0.1:5760` → an already running vehicle, e.g. ArduPilot's real ArduCopter
 *    SITL (`ArduCopter.elf --model quad --speedup 5 --defaults copter.parm -w`).
 *  - otherwise tools/fake_vehicle.py is started automatically (skipped if Python is missing).
 */
class FlightFunctionsTest {
    private var sim: Process? = null
    private lateinit var scope: CoroutineScope
    private lateinit var connection: MavlinkConnection
    private lateinit var vehicle: Vehicle
    private val tmp: File = Files.createTempDirectory("gcs-ff").toFile()
    private var realFirmware = false
    private val log = StringBuilder()

    private fun note(s: String) { log.appendLine(s); println("[flight] $s") }

    @Before fun setUp() {
        val target = System.getenv("GCS_TARGET")
        val (host, port) = if (target != null) {
            realFirmware = true
            val p = target.removePrefix("tcp:").split(':'); p[0] to p[1].toInt()
        } else {
            val script = listOf(File("../tools/fake_vehicle.py"), File("tools/fake_vehicle.py")).firstOrNull { it.exists() }
            assumeTrue("tools/fake_vehicle.py not found", script != null)
            val port = ServerSocket(0).use { it.localPort }
            sim = runCatching {
                ProcessBuilder(
                    System.getenv("PYTHON") ?: "python", script!!.absolutePath, "--link", "tcpin:127.0.0.1:$port",
                    "--speedup", "5", "--param-file", "none", "--seed", "3",
                ).redirectErrorStream(true).redirectOutput(File(tmp, "sim.log")).start()
            }.getOrNull()
            assumeTrue("python not runnable", sim != null)
            Thread.sleep(2500)
            assumeTrue("simulator exited", sim!!.isAlive)
            "127.0.0.1" to port
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        connection = MavlinkConnection(scope, { TcpLink(it as LinkConfig.Tcp) }, { File(tmp, "tlogs") })
        vehicle = Vehicle(connection, scope)
        connection.connect(LinkConfig.Tcp(host, port))
    }

    @After fun tearDown() {
        println(log)
        if (::connection.isInitialized) connection.disconnect()
        if (::scope.isInitialized) scope.cancel()
        sim?.destroy()
    }

    private suspend fun retry(timeoutMs: Long, what: String, block: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (block()) return
            if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what")
            delay(1000)
        }
    }

    @Test fun everyFlightFunction() = runBlocking {
        withTimeout(420_000) {
            val s0 = withTimeout(30_000) { vehicle.state.first { it.heartbeatOk } }
            assertEquals(Firmware.ARDUCOPTER, s0.firmware)
            val dl = withTimeout(120_000) { vehicle.params.download.first { it.complete || it.error != null } }
            assertTrue("params: $dl", dl.complete)
            note("connected: ${vehicle.state.value.firmwareVersion}, ${vehicle.params.params.value.size} params")

            // Make sure the vehicle accepts our stick input (real ArduPilot default is 255 already)
            if (vehicle.params.classicValue("SYSID_MYGCS") != 255f) vehicle.params.setAll(mapOf("SYSID_MYGCS" to 255f))

            val home = withTimeout(120_000) { vehicle.state.first { it.hasHome && it.gpsFix >= 3 } }.let { it.homeLat to it.homeLon }
            fun at(n: Double, e: Double) = Geo.offset(home.first, home.second, n, e)

            // ---- geofence + rally round trip (mission_type 1 and 2)
            val f1 = at(150.0, -150.0); val f2 = at(150.0, 150.0); val f3 = at(-150.0, 150.0); val f4 = at(-150.0, -150.0)
            val fence = listOf(f1, f2, f3, f4).map { MissionItem(Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION, Frame.GLOBAL, param1 = 4f, lat = it.first, lon = it.second) } +
                MissionItem(Cmd.NAV_FENCE_CIRCLE_EXCLUSION, Frame.GLOBAL, param1 = 10f, lat = at(80.0, 80.0).first, lon = at(80.0, 80.0).second)
            assertTrue("fence upload", vehicle.missions.upload(MissionType.FENCE, fence).isSuccess)
            val fenceBack = vehicle.missions.download(MissionType.FENCE).getOrThrow()
            assertEquals(fence.map { it.command }, fenceBack.map { it.command })
            val rp = at(-40.0, 0.0)
            val rally = listOf(MissionItem(Cmd.NAV_RALLY_POINT, Frame.GLOBAL_RELATIVE_ALT, lat = rp.first, lon = rp.second, alt = 20f))
            assertTrue("rally upload", vehicle.missions.upload(MissionType.RALLY, rally).isSuccess)
            assertEquals(1, vehicle.missions.download(MissionType.RALLY).getOrThrow().size)
            note("fence (${fence.size}) and rally (1) round-tripped")

            // ---- mission for later AUTO test
            val w1 = at(25.0, 0.0); val w2 = at(25.0, 25.0)
            val mission = listOf(MissionItem.takeoff(12f), MissionItem.waypoint(w1.first, w1.second, 12f), MissionItem.waypoint(w2.first, w2.second, 14f), MissionItem.changeSpeed(4f))
            val up = vehicle.missions.upload(MissionType.MISSION, mission)
            assertTrue("mission upload: ${up.exceptionOrNull()?.message} (fence enabled=${vehicle.params.value("FENCE_ENABLE")})", up.isSuccess)
            assertEquals(mission.size, vehicle.missions.download(MissionType.MISSION).getOrThrow().size)

            // ---- takeoff (GUIDED → arm → NAV_TAKEOFF); real firmware needs EKF/GPS ready first
            retry(150_000, "takeoff accepted") {
                val r = vehicle.takeoff(10f)
                if (!r.ok) note("takeoff not yet: ${r.text} ${vehicle.preArm.value?.text ?: ""}")
                r.ok
            }
            withTimeout(60_000) { vehicle.state.first { it.altRel > 8.5f } }
            note("took off to %.1f m".format(vehicle.state.value.altRel))

            // ---- change altitude, change speed, fly to a point
            assertTrue(vehicle.changeAltitude(15f).ok)
            withTimeout(60_000) { vehicle.state.first { it.altRel > 13.5f } }
            assertTrue(vehicle.changeSpeed(6f).ok)
            val g = at(0.0, 35.0)
            assertTrue(vehicle.goTo(g.first, g.second, 15f).ok)
            withTimeout(90_000) { vehicle.state.first { Geo.distanceMeters(it.lat, it.lon, g.first, g.second) < 4 } }
            note("altitude/speed/goTo OK")

            // ---- virtual joystick: LOITER + forward stick moves the vehicle
            assertTrue(vehicle.setMode("LOITER").ok)
            withTimeout(10_000) { vehicle.state.first { it.modeName == "LOITER" } }
            val before = vehicle.state.value.let { it.lat to it.lon }
            var maxSpeed = 0f
            repeat(50) { // 5 s at 10 Hz
                vehicle.sendManualControl(pitch = 0.8f, roll = 0f, throttle = 0.5f, yaw = 0f)
                maxSpeed = maxOf(maxSpeed, vehicle.state.value.groundSpeed)
                delay(100)
            }
            repeat(20) { vehicle.sendManualControl(0f, 0f, 0.5f, 0f); delay(100) }
            val moved = vehicle.state.value.let { Geo.distanceMeters(before.first, before.second, it.lat, it.lon) }
            note("joystick: moved %.1f m, max %.1f m/s, alt %.1f m".format(moved, maxSpeed, vehicle.state.value.altRel))
            assertTrue("joystick should move the vehicle (moved $moved m)", moved > 4.0 && maxSpeed > 1.0f)
            assertTrue("throttle mid should hold altitude", vehicle.state.value.altRel > 10f)

            // ---- brake / pause
            assertTrue(vehicle.pause().ok)
            withTimeout(10_000) { vehicle.state.first { it.modeName == "BRAKE" } }

            // ---- AUTO mission in the air
            assertTrue(vehicle.startMission().ok)
            withTimeout(10_000) { vehicle.state.first { it.modeName == "AUTO" } }
            withTimeout(120_000) { vehicle.state.first { it.missionSeq >= 2 } }
            note("AUTO progressed to seq ${vehicle.state.value.missionSeq}")

            // ---- RTL → lands and disarms
            assertTrue(vehicle.rtl().ok)
            withTimeout(10_000) { vehicle.state.first { it.modeName == "RTL" } }
            withTimeout(240_000) { vehicle.state.first { !it.armed } }
            note("RTL landed, disarmed %.1f m from home".format(vehicle.state.value.distanceToHome))

            // ---- motor test (disarmed)
            val mt = vehicle.motorTest(1, 5f, 1f)
            note("motor test: ${mt.text}")
            assertTrue(mt.ok)

            // ---- DataFlash log list (+ download of the smallest one). Requested while the 1 s motor
            // test may still be spinning: the manager must hold it until the test ends (ArduPilot 4.7
            // raises an arming-blocking internal error for log requests during a motor test), then
            // retry until ArduPilot answers.
            val listStart = System.currentTimeMillis()
            var entries: List<com.pixhawk.gcslab.vehicle.LogEntry>? = null
            while (entries == null && System.currentTimeMillis() - listStart < 90_000) { // like a user tapping "List logs"
                vehicle.logs.refreshList()
                delay(500)
                vehicle.logs.listing.first { !it }
                entries = vehicle.logs.entries.value.ifEmpty { null }
            }
            if (entries != null) note("log list answered %.0f s after disarm".format((System.currentTimeMillis() - listStart) / 1000.0))
            if (entries == null) {
                note("no LOG_ENTRY; armed=${vehicle.state.value.armed} mode=${vehicle.state.value.modeName} comp=${vehicle.state.value.componentId}")
                note("recent STATUSTEXT: " + vehicle.statusMessages.value.takeLast(10).joinToString(" | ") { it.text })
                note("inspector: " + vehicle.inspectorSnapshot.value.filter { it.name.contains("LOG") }.joinToString { "${it.name}:${it.count} ${it.text}" })
                throw AssertionError("log list not answered")
            }
            val smallest = entries.minByOrNull { it.sizeBytes }!!
            if (System.getenv("GCS_SLOW_LINK") != null) {
                // Over a 57600-baud radio a full flight log takes many minutes (pilots use USB for
                // that). Check that the download runs, makes progress and can be cancelled.
                vehicle.logs.startDownload(smallest, File(tmp, "logs"))
                val prog = withTimeoutOrNull(60_000) { vehicle.logs.download.first { it.received >= 16_384 || it.done || it.error != null } }
                val st = vehicle.logs.download.value
                assertTrue("log download made no progress: $st", prog != null && st.error == null && st.received > 0)
                note("log download over the slow link: ${st.received} of ${st.total} bytes, ${st.bytesPerSec} B/s, then cancelled")
                vehicle.logs.cancelDownload()
            } else if (smallest.sizeBytes < 3_000_000) {
                vehicle.logs.startDownload(smallest, File(tmp, "logs"))
                val done = withTimeout(120_000) { vehicle.logs.download.first { it.done || it.error != null } }
                assertTrue("log download: $done", done.done)
                note("downloaded log ${smallest.id} (${smallest.sizeBytes} bytes)")
            }
            assertTrue(vehicle.statusMessages.value.isNotEmpty())

            // ---- still armable afterwards: nothing above may leave a latched autopilot error
            assertTrue(vehicle.setMode("GUIDED").ok)
            val rearm = vehicle.arm()
            note("re-arm check: ${rearm.text} ${vehicle.preArm.value?.text ?: ""}")
            assertTrue("vehicle must still arm after the motor test and log transfers: ${vehicle.preArm.value?.text}", rearm.ok)
            vehicle.disarm(force = true)
            note("ALL FLIGHT FUNCTIONS PASSED on ${if (realFirmware) "real ArduCopter SITL" else "fake_vehicle.py"}")
        }
    }
}
