package com.miloco.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.miloco.app.HostRuntime
import com.miloco.app.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android 15 (`targetSdk 35`) compliant 7x24 Home Host service:
 * - Uses ONLY `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` (never `dataSync`, avoiding the 6h/24h timeout crash);
 * - Monitors `ACTION_BATTERY_CHANGED` in real time to drive the 3-stage `BatteryManager` thermal ladder
 *   (`<39°C NORMAL`, `39..42°C THROTTLED`, `>42°C CRITICAL` overheat cutoff).
 */
class HostForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var batteryReceiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val tenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val tempC = tenthsC / 10.0f
            serviceScope.launch {
                HostRuntime.engineFlow.value?.updateBatteryThermalState(tempC, charging)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        promoteForegroundSafely()

        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        batteryReceiverRegistered = true

        serviceScope.launch {
            runCatching { HostRuntime.ensureHostEngineStarted() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_FGS_TYPE) {
            promoteForegroundSafely()
        }
        serviceScope.launch {
            runCatching { HostRuntime.ensureHostEngineStarted() }
        }
        return START_STICKY
    }

    private fun promoteForegroundSafely() {
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val wantMic = micGranted && HostRuntime.isHostMicEnabled()
        val roomLabel = HostRuntime.currentHostMicRoomLabel()
        val statusText = if (wantMic) {
            "家庭管家主机运行中 · 临时环境耳（$roomLabel）静默感知中"
        } else {
            "家庭管家主机运行中 · 正在同步全屋多维信号"
        }
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (wantMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            // Android 15 (SDK 35) fail-safe: if background FGS start rejects microphone promotion, fall back cleanly
            // to `connectedDevice` alone so the 7x24 home host service NEVER crashes!
            runCatching {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            }.onFailure {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        if (batteryReceiverRegistered) {
            runCatching { unregisterReceiver(batteryReceiver) }
            batteryReceiverRegistered = false
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Miloco 家庭管家常驻主机",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "维持全屋传感器、米家中枢事件监听与主动管家守护"
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Miloco 3.0 家庭主机在线")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "miloco_host_channel"
        private const val NOTIFICATION_ID = 1830
        const val ACTION_REFRESH_FGS_TYPE = "com.miloco.app.ACTION_REFRESH_FGS_TYPE"

        fun requestRefreshForegroundTypes(context: Context) {
            runCatching {
                val intent = Intent(context, HostForegroundService::class.java).apply {
                    action = ACTION_REFRESH_FGS_TYPE
                }
                context.startService(intent)
            }
        }
    }
}
