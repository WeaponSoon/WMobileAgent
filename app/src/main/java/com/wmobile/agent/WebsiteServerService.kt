package com.wmobile.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 目录作为网站打开时的常驻前台服务：仅负责保活应用进程并展示访问地址通知，
 * 真正的静态服务由 H5BrowserActivity 持有，在退出 H5 调试页面时关闭并停止本服务。
 */
class WebsiteServerService : Service() {
    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val localUrl = intent?.getStringExtra(EXTRA_LOCAL_URL)?.takeIf { it.isNotBlank() }
        if (localUrl == null) {
            stopServerForeground()
            return START_NOT_STICKY
        }
        val lanUrls = intent.getStringArrayListExtra(EXTRA_LAN_URLS).orEmpty()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(localUrl, lanUrls),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopServerForeground() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "H5 网站后台服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "目录作为网站打开时保持本地静态服务运行"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(localUrl: String, lanUrls: List<String>): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val summary = if (lanUrls.isNotEmpty()) {
            "局域网访问：${lanUrls.first()}"
        } else {
            "本机访问：$localUrl"
        }
        val detail = buildString {
            append("本机访问：").append(localUrl)
            if (lanUrls.isNotEmpty()) {
                append('\n').append("局域网访问：").append(lanUrls.joinToString(" / "))
            }
            append('\n').append("退出 H5 调试页面后自动停止")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("H5 目录网站服务运行中")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "h5_website_server"
        private const val NOTIFICATION_ID = 1002
        private const val EXTRA_LOCAL_URL = "local_url"
        private const val EXTRA_LAN_URLS = "lan_urls"

        fun startOrUpdate(context: Context, localUrl: String, lanUrls: List<String>) {
            val intent = Intent(context, WebsiteServerService::class.java)
                .putExtra(EXTRA_LOCAL_URL, localUrl)
                .putStringArrayListExtra(EXTRA_LAN_URLS, ArrayList(lanUrls))
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, WebsiteServerService::class.java)) }
        }
    }
}
