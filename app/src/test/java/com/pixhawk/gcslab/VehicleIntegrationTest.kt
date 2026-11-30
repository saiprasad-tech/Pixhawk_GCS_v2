package com.pixhawk.gcslab

import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.TcpLink
import com.pixhawk.gcslab.mavlink.MavlinkConnection
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionType
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.CalKind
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
 * End-to-end test of the real GCS protocol stack (TCP link → MAVLink parser → Vehicle, parameter,
 * mission, calibration and log managers) against tools/fake_vehicle.py.
 * Skipped automatically when Python or the simulator isn't available.
 */
class VehicleIntegrationTest {
    private var sim: Process? = null
    private lateinit var scope: CoroutineScope
    private lateinit var connection: MavlinkConnection
    private lateinit var vehicle: Vehicle
    private val tmp: File = Files.createTempDirectory("gcs-it").toFile()

    @Before fun setUp() {
        val script = listOf(File("../tools/fake_vehicle.py"), File("tools/fake_vehicle.py")).firstOrNull { it.exists() }
        assumeTrue("tools/fake_vehicle.py not found", script != null)
        val python = System.getenv("PYTHON") ?: "python"
        val port = ServerSocket(0).use { it.localPort }
        sim = runCatching {
            ProcessBuilder(
                python, script!!.absolutePath, "--link", "tcpin:127.0.0.1:$port", "--speedup", "6", "--param-drop", "0.05",
                "--param-file", File(tmp, "params.json").absolutePath, "--seed", "7",
            )
                .redirectErrorStream(true).redirectOutput(File(tmp, "sim.log")).start()
        }.getOrNull()
        assumeTrue("python not runnable", sim != null)
        Thread.sleep(2500)
        assumeTrue("simulator exited: " + File(tmp, "sim.log").readText().take(500), sim!!.isAlive)

        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        connection = MavlinkConnection(scope, { TcpLink(it as LinkConfig.Tcp) }, { File(tmp, "tlogs") })
        vehicle = Vehicle(connection, scope)
        connection.connect(LinkConfig.Tcp("127.0.0.1", port))
    }

    @After fun tearDown() {
        if (::connection.isInitialized) connection.disconnect()
        if (::scope.isInitialized) scope.cancel()
        sim?.destroy()
    }

    @Test fun fullSession() = runBlocking {
        withTimeout(180_000) {
            // Heartbeat and identity
            val s0 = withTimeout(10_000) { vehicle.state.first { it.heartbeatOk } }
            assertEquals(Firmware.ARDUCOPTER, s0.firmware)
            assertEquals(1, s0.systemId)

            // Parameter download (simulator drops 5 % of PARAM_VALUEs; the GCS must fill the gaps)
            val dl = withTimeout(60_000) { vehicle.params.download.first { it.complete || it.error != null } }
            assertTrue("param download: $dl", dl.complete)
            assertTrue(vehicle.params.params.value.size > 100)
            val set = vehicle.params.set("RTL_ALT", 2500f)
            assertEquals(2500f, set!!.value, 0f)

            // Telemetry flowing
            val s1 = withTimeout(10_000) { vehicle.state.first { it.hasPosition && it.gpsFix >= 3 && it.hasHome } }
            assertTrue(s1.satellites > 5)

            // Mission upload → download round trip
            val home = s1.homeLat to s1.homeLon
            val p1 = Geo.offset(home.first, home.second, 40.0, 0.0)
            val p2 = Geo.offset(home.first, home.second, 40.0, 40.0)
            val mission = listOf(
                MissionItem.takeoff(10f), MissionItem.waypoint(p1.first, p1.second, 15f),
                MissionItem.waypoint(p2.first, p2.second, 20f), MissionItem.rtl(),
            )
            assertTrue(vehicle.missions.upload(MissionType.MISSION, mission).isSuccess)
            val back = vehicle.missions.download(MissionType.MISSION).getOrThrow()
            assertEquals(mission.map { it.command }, back.map { it.command })
            assertEquals(p2.first, back[2].lat, 1e-6)
            assertEquals(20f, back[2].alt, 1e-3f)

            // Calibrations (vehicle on the ground)
            vehicle.calibration.start(CalKind.ACCEL)
            withTimeout(30_000) {
                while (vehicle.calibration.state.value.success == null) {
                    val pos = vehicle.calibration.state.value.accelPosition
                    if (pos in 1..6) { vehicle.calibration.confirmAccelPosition(); delay(400) } else delay(100)
                }
            }
            assertEquals(true, vehicle.calibration.state.value.success)
            vehicle.calibration.start(CalKind.COMPASS)
            withTimeout(30_000) { vehicle.calibration.state.first { it.success != null } }
            assertEquals(true, vehicle.calibration.state.value.success)
            vehicle.calibration.dismiss()

            // Takeoff in GUIDED, fly somewhere, RTL → lands and disarms
            assertTrue(vehicle.takeoff(10f).ok)
            withTimeout(30_000) { vehicle.state.first { it.altRel > 8f } }
            assertTrue(vehicle.goTo(p2.first, p2.second, 12f).ok)
            withTimeout(30_000) { vehicle.state.first { Geo.distanceMeters(it.lat, it.lon, p2.first, p2.second) < 5 } }
            assertTrue(vehicle.rtl().ok)
            withTimeout(60_000) { vehicle.state.first { it.modeName == "RTL" } }
            withTimeout(90_000) { vehicle.state.first { !it.armed } }

            // DataFlash log list + download
            vehicle.logs.refreshList()
            val entries = withTimeout(10_000) { vehicle.logs.entries.first { it.isNotEmpty() } }
            val smallest = entries.minByOrNull { it.sizeBytes }!!
            vehicle.logs.startDownload(smallest, File(tmp, "logs"))
            val done = withTimeout(60_000) { vehicle.logs.download.first { it.done || it.error != null } }
            assertTrue("log download: $done", done.done)
            assertEquals(smallest.sizeBytes, done.file!!.length())

            // Status text and inspector populated; a tlog was written
            assertTrue(vehicle.statusMessages.value.isNotEmpty())
            delay(600)
            assertTrue(vehicle.inspectorSnapshot.value.size >= 8)
            connection.disconnect()
            assertTrue((File(tmp, "tlogs").listFiles()?.sumOf { it.length() } ?: 0L) > 10_000)
        }
    }
}
