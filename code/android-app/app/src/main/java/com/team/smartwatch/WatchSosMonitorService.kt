package com.team.smartwatch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Keeps this app process available while it is monitoring an existing BLE link. */
class WatchSosMonitorService : Service() {
    private var instanceOwner: String? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owner = intent?.getStringExtra(EXTRA_OWNER)
        if (owner == null || owner != requestedOwner) {
            if (instanceOwner != activeOwner || activeOwner == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        instanceOwner = owner
        try {
            val manager = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "手表连接", NotificationManager.IMPORTANCE_LOW))
            }
            val home = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("正在监听手表 SOS")
                .setContentText("断开手表连接后停止监听")
                .setOngoing(true)
                .setContentIntent(home)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartWatch:ConnectedSOS")
                    .apply { setReferenceCounted(false); acquire() }
            }
            activeOwner = owner
        } catch (_: RuntimeException) {
            if (requestedOwner == owner) requestedOwner = null
            if (activeOwner == owner) activeOwner = null
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        if (activeOwner == instanceOwner) activeOwner = null
        if (requestedOwner == instanceOwner) requestedOwner = null
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "watch-sos-connected"
        private const val NOTIFICATION_ID = 710
        private const val EXTRA_OWNER = "watch_monitor_owner"
        private var activeOwner by mutableStateOf<String?>(null)
        private var requestedOwner: String? = null

        fun isActive(owner: String): Boolean = activeOwner == owner

        fun start(context: Context, owner: String) {
            if (requestedOwner == owner) return
            requestedOwner = owner
            try {
                ContextCompat.startForegroundService(context,
                    Intent(context, WatchSosMonitorService::class.java).putExtra(EXTRA_OWNER, owner))
            } catch (_: RuntimeException) {
                if (requestedOwner == owner) requestedOwner = null
            }
        }

        fun stop(context: Context, owner: String) {
            if (requestedOwner != owner) return
            requestedOwner = null
            if (activeOwner == owner) activeOwner = null
            context.stopService(Intent(context, WatchSosMonitorService::class.java))
        }
    }
}
