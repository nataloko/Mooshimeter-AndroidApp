package com.mooshim.mooshimeter.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.mooshim.mooshimeter.MooshimeterApplication
import com.mooshim.mooshimeter.R
import com.mooshim.mooshimeter.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while a meter is connected.
 *
 * Three things need this, and none of them are optional:
 *
 *  - the meter drops the link without a heartbeat roughly every 20 s
 *    (legacy-app MooshimeterDevice.java:538,:550);
 *  - the spoken readout is useless if it stops when the screen does — the Java worked around
 *    this by declining to pause the meter in `onPause` (DeviceActivity.java:167-175), which
 *    only helped while the process happened to survive;
 *  - a log download runs for minutes at 19 payload bytes per packet.
 *
 * `connectedDevice` is the honest service type for all three.
 */
class MeterConnectionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()

        val repository = (application as MooshimeterApplication).repository
        scope.launch {
            repository.sessions.collect { sessions ->
                if (sessions.isEmpty()) {
                    // Nothing left to keep alive. Stopping ourselves is better than lingering
                    // with a notification the user cannot act on.
                    stopSelf()
                } else {
                    notificationManager().notify(NOTIFICATION_ID, buildNotification(sessions.size))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val connected = (application as MooshimeterApplication).repository.sessions.value.size
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(connected),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(connected: Int): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                resources.getQuantityString(R.plurals.meters_connected, connected, connected),
            )
            .setSmallIcon(R.drawable.ic_stat_meter)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_connection),
            // Low: this is a status notification, not something to interrupt for.
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    companion object {
        private const val CHANNEL_ID = "meter_connection"
        private const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MeterConnectionService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MeterConnectionService::class.java))
        }
    }
}
