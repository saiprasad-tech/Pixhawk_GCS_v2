package com.pixhawk.gcslab

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import com.pixhawk.gcslab.companion.CompanionClient
import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.link.LinkService
import com.pixhawk.gcslab.mavlink.ConnState
import com.pixhawk.gcslab.mavlink.MavlinkConnection
import com.pixhawk.gcslab.settings.AppSettings
import com.pixhawk.gcslab.vehicle.Vehicle
import com.pixhawk.gcslab.voice.VoiceAnnouncer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration

/** Application-wide singletons. The vehicle link outlives activities (rotation, background). */
class GcsApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var settings: AppSettings private set
    lateinit var connection: MavlinkConnection private set
    lateinit var vehicle: Vehicle private set
    lateinit var companion: CompanionClient private set
    lateinit var voice: VoiceAnnouncer private set
    val planEditor = com.pixhawk.gcslab.mission.PlanEditor()

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = AppSettings(this)
        connection = MavlinkConnection(this, appScope).apply {
            gcsSystemId = settings.gcsSystemId
            recordTlogs = settings.recordTlogs
        }
        vehicle = Vehicle(connection, appScope)
        companion = CompanionClient(settings)
        voice = VoiceAnnouncer(this, vehicle, settings)

        // osmdroid: identify ourselves to tile servers and keep the tile cache in app storage.
        Configuration.getInstance().apply {
            userAgentValue = "${BuildConfig.APPLICATION_ID}/${BuildConfig.VERSION_NAME}"
            osmdroidBasePath = getExternalFilesDir(null) ?: filesDir
            osmdroidTileCache = java.io.File(osmdroidBasePath, "tiles")
        }

        // Keep a foreground service running while a link is active so Android doesn't kill it.
        appScope.launch {
            connection.state.map { it != ConnState.DISCONNECTED }.distinctUntilChanged().collect { active ->
                val intent = Intent(this@GcsApp, LinkService::class.java)
                if (!active) stopService(intent)
                else runCatching { ContextCompat.startForegroundService(this@GcsApp, intent) }
            }
        }
    }

    fun connect(config: LinkConfig) {
        settings.lastLink = config
        connection.gcsSystemId = settings.gcsSystemId
        connection.recordTlogs = settings.recordTlogs
        connection.connect(config)
    }

    fun disconnect() = connection.disconnect()

    companion object {
        lateinit var instance: GcsApp private set
    }
}
