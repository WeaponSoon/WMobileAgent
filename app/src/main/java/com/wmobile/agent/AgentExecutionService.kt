package com.wmobile.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class AgentExecutionService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val taskCount = intent?.getIntExtra(EXTRA_TASK_COUNT, 0) ?: 0
        val waitingAuthCount = intent?.getIntExtra(EXTRA_WAITING_AUTH_COUNT, 0) ?: 0
        if (taskCount <= 0) {
            stopExecution()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification(taskCount, waitingAuthCount))
        acquireWakeLock()
        acquireWifiLock()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        releaseWifiLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopExecution() {
        releaseWakeLock()
        releaseWifiLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "后台任务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "会话在后台继续运行时显示的通知"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(taskCount: Int, waitingAuthCount: Int): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (waitingAuthCount > 0) {
            "WMobileAgent 等待 Git 鉴权"
        } else {
            "WMobileAgent 后台运行中"
        }
        val text = if (waitingAuthCount > 0) {
            "有 $waitingAuthCount 个 Git 鉴权请求等待处理，点击返回应用"
        } else {
            "后台运行中：$taskCount 个任务"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKE_LOCK_TAG,
        ).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        if (lock.isHeld) {
            runCatching { lock.release() }
        }
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifiManager = getSystemService(WifiManager::class.java) ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        } else {
            WifiManager.WIFI_MODE_FULL
        }
        runCatching {
            val lock = wifiLock ?: wifiManager.createWifiLock(mode, WIFI_LOCK_TAG)
            lock.setReferenceCounted(false)
            if (!lock.isHeld) {
                lock.acquire()
            }
            wifiLock = lock
        }
    }

    private fun releaseWifiLock() {
        val lock = wifiLock ?: return
        wifiLock = null
        if (lock.isHeld) {
            runCatching { lock.release() }
        }
    }

    companion object {
        private const val CHANNEL_ID = "agent_execution"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_TASK_COUNT = "task_count"
        private const val EXTRA_WAITING_AUTH_COUNT = "waiting_auth_count"
        private const val WAKE_LOCK_TAG = "WMobileAgent:AgentExecution"
        private const val WIFI_LOCK_TAG = "WMobileAgent:AgentExecution:Wifi"
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L

        fun startOrUpdate(context: Context, taskCount: Int, waitingAuthCount: Int = 0) {
            if (taskCount <= 0) {
                stop(context)
                return
            }
            val intent = Intent(context, AgentExecutionService::class.java)
                .putExtra(EXTRA_TASK_COUNT, taskCount)
                .putExtra(EXTRA_WAITING_AUTH_COUNT, waitingAuthCount)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, AgentExecutionService::class.java))
            }
        }
    }
}
