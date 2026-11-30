package com.pixhawk.gcslab.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import com.pixhawk.gcslab.settings.AppSettings
import com.pixhawk.gcslab.vehicle.Vehicle
import com.pixhawk.gcslab.vehicle.VehicleEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

/** Spoken callouts like Mission Planner/QGC: arming, mode changes, warnings, low battery. */
class VoiceAnnouncer(context: Context, vehicle: Vehicle, private val settings: AppSettings) {
    private var ready = false
    private val tts = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
    }.also { it.language = Locale.US }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            vehicle.events.collect { e ->
                when (e) {
                    is VehicleEvent.Connected -> say("${e.firmware.label} connected")
                    VehicleEvent.HeartbeatLost -> say("Communication lost")
                    is VehicleEvent.ArmedChanged -> say(if (e.armed) "Armed" else "Disarmed")
                    is VehicleEvent.ModeChanged -> say(e.mode.replace('_', ' ').lowercase())
                    is VehicleEvent.LowBattery -> say("Battery low, ${e.percent} percent")
                    is VehicleEvent.Status -> if (e.message.severity <= 4) say(e.message.text.take(80))
                }
            }
        }
    }

    fun say(text: String) {
        if (!ready || !settings.voiceEnabled) return
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
    }
}
