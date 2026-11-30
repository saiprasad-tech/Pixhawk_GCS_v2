package com.pixhawk.gcslab.ui.components

import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.vehicle.CommandResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/** App-wide transient messages, shown as snackbars by the root scaffold. */
object Toaster {
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages

    fun show(text: String) { _messages.tryEmit(text) }

    /**
     * Runs a vehicle command and reports "label: accepted/denied/no response".
     * Uses the application scope on purpose: multi-step actions (mode → arm → takeoff) must keep
     * running after the dialog that started them closes.
     */
    fun run(label: String, block: suspend () -> CommandResult) {
        GcsApp.instance.appScope.launch {
            val r = block()
            show(if (r.ok) "$label: ${r.text}" else "$label failed: ${r.text}")
        }
    }
}
