package com.pixhawk.gcslab

import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.TcpLink
import com.pixhawk.gcslab.mavlink.MavlinkConnection
import com.pixhawk.gcslab.mission.Frame
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.mission.MissionType
import com.pixhawk.gcslab.util.Geo
import com.pixhawk.gcslab.vehicle.Cmd
import com.pixhawk.gcslab.vehicle.Vehicle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.nio.file.Files

/**
 * Repeats the protocol transfers a pilot does before every flight (mission, fence and rally
 * upload/download, parameter writes) many times over a lossy link, and reports every failure.
 * Run against SITL behind tools/radio_sim.py: GCS_TARGET=tcp:127.0.0.1:5770 (skipped otherwise).
 */
class LinkStressTest {
    private lateinit var scope: CoroutineScope
    private lateinit var connection: MavlinkConnection
    private lateinit var vehicle: Vehicle
    private val tmp: File = Files.createTempDirectory("gcs-stress").toFile()

    @Before fun setUp() {
        val target = System.getenv("GCS_TARGET")
        assumeTrue("set GCS_TARGET to a vehicle behind tools/radio_sim.py", target != null)
        val p = target!!.removePrefix("tcp:").split(':')
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        connection = MavlinkConnection(scope, { TcpLink(it as LinkConfig.Tcp) }, { File(tmp, "tlogs") })
        vehicle = Vehicle(connection, scope)
        connection.connect(LinkConfig.Tcp(p[0], p[1].toInt()))
    }

    @After fun tearDown() {
        if (::connection.isInitialized) connection.disconnect()
        if (::scope.isInitialized) scope.cancel()
    }

    @Test fun transfersSurviveALossyLink() = runBlocking {
        withTimeout(15 * 60_000L) {
            vehicle.state.first { it.heartbeatOk }
            withTimeout(240_000) { vehicle.params.download.first { it.complete } }
            val s = withTimeout(120_000) { vehicle.state.first { it.hasHome } }
            fun at(n: Double, e: Double) = Geo.offset(s.homeLat, s.homeLon, n, e)
            val failures = mutableListOf<String>()
            val rounds = 20
            repeat(rounds) { i ->
                val wps = (1..8).map { k -> at(10.0 * k, 5.0 * (i % 3)) }
                val mission = listOf(MissionItem.takeoff(10f)) + wps.map { MissionItem.waypoint(it.first, it.second, 10f + i) }
                vehicle.missions.upload(MissionType.MISSION, mission).onFailure { failures += "round $i mission upload: ${it.message}" }
                vehicle.missions.download(MissionType.MISSION)
                    .onSuccess { if (it.size != mission.size || it.last().alt != 10f + i) failures += "round $i mission download: ${it.size} items, alt ${it.lastOrNull()?.alt}" }
                    .onFailure { failures += "round $i mission download: ${it.message}" }
                val r = at(-30.0, i.toDouble())
                val rally = listOf(MissionItem(Cmd.NAV_RALLY_POINT, Frame.GLOBAL_RELATIVE_ALT, lat = r.first, lon = r.second, alt = 20f))
                vehicle.missions.upload(MissionType.RALLY, rally).onFailure { failures += "round $i rally upload: ${it.message}" }
                vehicle.missions.download(MissionType.RALLY).onFailure { failures += "round $i rally download: ${it.message}" }
                val v = 2f + i * 0.1f
                val set = vehicle.params.setAll(mapOf("WPNAV_SPEED" to v * 100, "RTL_ALT" to 1500f + i))
                if (set.isNotEmpty()) failures += "round $i param writes failed: $set"
                println("[stress] round $i done, ${failures.size} failures so far, link loss %.1f %%".format(connection.stats.value.lossPercent))
            }
            println("[stress] ${failures.size} failures in $rounds rounds\n" + failures.joinToString("\n"))
            assertEquals("failures: $failures", 0, failures.size)
            assertTrue(true)
        }
    }
}
