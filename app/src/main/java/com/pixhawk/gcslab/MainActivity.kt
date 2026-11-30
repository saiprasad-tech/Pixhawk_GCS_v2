package com.pixhawk.gcslab

import android.Manifest
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.pixhawk.gcslab.link.LinkConfig
import com.pixhawk.gcslab.mavlink.ConnState
import com.pixhawk.gcslab.ui.GcsRoot
import com.pixhawk.gcslab.ui.theme.GcsTheme

class MainActivity : ComponentActivity() {
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A GCS must not let the screen sleep mid-flight.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Draw under the camera cutout (content is inset by the cutout padding in the UI).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        // Immersive full screen: system bars appear only on a swipe from the edge.
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        val wanted = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) wanted += Manifest.permission.POST_NOTIFICATIONS
        permissions.launch(wanted.toTypedArray())

        handleUsbIntent(intent)
        setContent { GcsTheme { GcsRoot() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    /** A telemetry radio or the Pixhawk was plugged in: connect to it straight away. */
    private fun handleUsbIntent(intent: Intent?) {
        val app = GcsApp.instance
        // Debug builds: `adb shell am start -n com.pixhawk.gcslab/.MainActivity --es connect tcp:127.0.0.1:5760`
        if (BuildConfig.DEBUG) intent?.getStringExtra("connect")?.split(':')?.let { p ->
            when {
                p.size == 3 && p[0] == "tcp" -> app.connect(LinkConfig.Tcp(p[1], p[2].toInt()))
                p.size == 2 && p[0] == "udp" -> app.connect(LinkConfig.Udp(p[1].toInt()))
            }
            return
        }
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (app.connection.state.value != ConnState.DISCONNECTED) return
        val baud = (app.settings.lastLink as? LinkConfig.Usb)?.baud ?: 57600
        app.connect(LinkConfig.Usb(null, baud))
    }
}
