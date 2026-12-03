package app.kimem.tablet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * "Kimem is running": keeps the app (and the main tablet's Wi-Fi server) alive with the screen off,
 * and keeps the Wi-Fi awake so staff tablets can reach it.
 */
class KeepAliveService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var hub = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val hub = intent?.getBooleanExtra("hub", false) ?: false
        this.hub = hub
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.running))
            .setContentText(getString(if (hub) R.string.running_hub else R.string.running_peer))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1, n)

        if (wake == null) {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kimem:running").apply { setReferenceCounted(false); acquire() }
        }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(mode, "kimem:wifi").apply { setReferenceCounted(false); acquire() }
        }
        // Android may stop the app and start this service again by itself: Kimem on this tablet with it.
        if (LocalServer.chosen(this)) LocalServer.start(this)
        return START_STICKY
    }

    /** Swiped away from the recent apps: the screens are gone, so orders can't reach this device. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Alarm.closed(this, hub)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        wake?.release()
        wifiLock?.release()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "running"

        fun start(context: Context, hub: Boolean) {
            val i = Intent(context, KeepAliveService::class.java).putExtra("hub", hub)
            context.startForegroundService(i)
        }
    }
}
