package com.team.smartwatch

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

internal object SosNotification {
    const val OPEN_SOS = "com.team.smartwatch.OPEN_SOS"
    private const val OPEN_LIVE_SOS = "com.team.smartwatch.OPEN_LIVE_SOS"
    private const val LIVE_CHANNEL = "watch-sos-alerts"
    private val liveOpenToken = java.util.UUID.randomUUID().toString()
    private const val CHANNEL_ID = "sos-alerts"
    private const val NOTIFICATION_ID = 1

    fun isEnabled(context: Context, live: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < 26) return true
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(if (live) LIVE_CHANNEL else CHANNEL_ID)
        return channel?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun isLiveOpen(intent: Intent): Boolean =
        intent.action == OPEN_LIVE_SOS && intent.getStringExtra("live_sos_token") == liveOpenToken

    fun updateLive(context: Context, uid: String, epoch: Long, eventId: Long, active: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = "watch-sos-$uid-$epoch-$eventId"
        if (!active) {
            manager.cancel(tag, NOTIFICATION_ID)
            return
        }
        if (!isEnabled(context, live = true)) return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(LIVE_CHANNEL, "手表 SOS 提醒",
                NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            })
        }
        val open = Intent(context, MainActivity::class.java).setAction(OPEN_LIVE_SOS)
            .setData(android.net.Uri.fromParts("smartwatch-sos", tag, null))
            .putExtra("live_sos_token", liveOpenToken)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(context, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, LIVE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("手表 SOS 求助")
            .setContentText("手机已收到手表求助，解锁后点此查看")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        try {
            manager.notify(tag, NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // The event is still recorded when notification permission changes.
        }
    }

    fun show(context: Context, eventId: Long) {
        if (!isEnabled(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "SOS 求助提醒", NotificationManager.IMPORTANCE_HIGH,
            ).apply { enableVibration(true) })
        }
        val openSos = Intent(context, MainActivity::class.java).setAction(OPEN_SOS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentIntent = PendingIntent.getActivity(context, 0, openSos, PendingIntent.FLAG_IMMUTABLE)
        // 锁屏内容只显示提醒，不携带联系人、号码或短信正文。
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("SOS 求助提醒（模拟）")
            .setContentText("手表已发起求助，点此查看处理状态")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        try {
            manager.notify("sos-$eventId", NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // 权限可能在检查后被撤销，仍保留求助记录及其他处理。
        }
    }
}
