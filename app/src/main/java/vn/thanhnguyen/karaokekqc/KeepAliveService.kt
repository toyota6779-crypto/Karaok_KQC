package vn.thanhnguyen.karaokekqc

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

/**
 * ForegroundService that keeps Karaoke KQC, Wi-Fi radio (LOW_LATENCY mode on Android 10+),
 * and LAN/WebSocket ports (8080/8443) active while SmartTube plays in the foreground.
 */
class KeepAliveService : Service() {

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        acquireLocks()
        startForegroundSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundSafe()
        return START_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafe() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Karaoke KQC LAN Server",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                    description = "Giữ kết nối WebSocket độ trễ thấp với điện thoại & laptop"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(this, 0, openIntent, piFlags)
            val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_kqc)
                .setContentTitle("Karaoke KQC đang chạy nền")
                .setContentText("Đang giữ kết nối WebSocket 2 chiều (8080 / 8443)")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build()
            startForeground(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val wl = wm.createWifiLock(mode, "KaraokeKQC:ServiceWifi")
            wl.setReferenceCounted(false)
            if (!wl.isHeld) wl.acquire()
            wifiLock = wl
        } catch (_: Exception) {
        }
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            val kl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KaraokeKQC:ServiceCpu")
            kl.setReferenceCounted(false)
            if (!kl.isHeld) kl.acquire()
            wakeLock = kl
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wifiLock = null
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "kqc_lan_keepalive"
        private const val NOTIF_ID = 1001
        private const val ACTION_STOP = "vn.thanhnguyen.karaokekqc.STOP_KEEPALIVE"

        fun start(context: Context) {
            try {
                val intent = Intent(context, KeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            try {
                val intent = Intent(context, KeepAliveService::class.java).apply { action = ACTION_STOP }
                context.stopService(intent)
            } catch (_: Exception) {
            }
        }
    }
}
