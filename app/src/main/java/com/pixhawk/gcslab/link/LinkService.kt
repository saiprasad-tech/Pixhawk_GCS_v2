package com.pixhawk.gcslab.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.pixhawk.gcslab.GcsApp
import com.pixhawk.gcslab.MainActivity
import com.pixhawk.gcslab.R

/**
 * Foreground service that only exists to keep the process (and therefore the MAVLink link owned
 * by [GcsApp]) alive while the screen is off or another app is in front.
 */
class LinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.link_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val label = GcsApp.instance.connection.config.value?.label ?: ""
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.link_notification_text))
            .setContentText(label)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        runCatching { ServiceCompat.startForeground(this, 1, notification, type) }
            .onFailure { stopSelf() }
        return START_NOT_STICKY
    }

    companion object { private const val CHANNEL = "vehicle_link" }
}
