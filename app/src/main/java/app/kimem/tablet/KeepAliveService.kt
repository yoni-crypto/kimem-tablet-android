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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * "Kimem is running" on the Main: keeps Kimem here alive with the screen off, and the Wi-Fi awake so
 * the other devices can reach it.
 */
class KeepAliveService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiAwake: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Compat.channels) nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
        val n = notification(addresses())
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1, n)
        watchAddress()

        if (wake == null) {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kimem:running").apply { setReferenceCounted(false); acquire() }
        }
        if (wifiAwake == null) {
            // The low-latency lock below only holds while the screen is on. With the screen off the
            // Wi-Fi dozes: the chip still answers "who's here" (the others "find" the Main) but Kimem's
            // own traffic doesn't get through, so nobody could list or use the Main until someone
            // touched it (seen on the A32 before 1.44). This one keeps the Wi-Fi fully on, screen off too.
            @Suppress("DEPRECATION")
            wifiAwake = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "kimem:wifi-awake").apply { setReferenceCounted(false); acquire() }
        }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(mode, "kimem:wifi").apply { setReferenceCounted(false); acquire() }
        }
        // Android may stop the app and start this service again by itself: Kimem on this tablet with it.
        if (LocalServer.chosen(this)) {
            LocalServer.start(this)
            Watchdog.arm(this)
            announce()
        } else {
            // Not the Main any more (Android restarted the service after a switch): nothing to keep.
            stopSelf()
        }
        return START_STICKY
    }

    private val handler = Handler(Looper.getMainLooper())
    private var shown: String? = null

    private fun addresses() = Discovery.localAddresses().joinToString("  ") { "http://$it:${LocalServer.PORT}" }

    /**
     * Always in the notifications on the Main: where staff phones join, and a tap opens the page with
     * the QR code (after signing in, Kimem's own pages don't show it). Kept up to date when the address
     * changes (the hotspot went on, another Wi-Fi).
     */
    private fun notification(addr: String): Notification {
        shown = addr
        val tap = Intent(this, MainActivity::class.java).putExtra(OPEN_BOX, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(this, 0, tap, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = if (addr.isEmpty()) t("No Wi-Fi: turn on this device's hotspot so the others can join.") else "${t("Staff join at")} $addr · ${t("Tap for the QR code.")}"
        return Compat.note(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(t("Kimem is running here (the Main)"))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun watchAddress() {
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed(object : Runnable {
            override fun run() {
                Thread {
                    val a = addresses()
                    if (a != shown) getSystemService(NotificationManager::class.java).notify(1, notification(a))
                }.start()
                handler.postDelayed(this, 15_000)
            }
        }, 15_000)
    }

    private fun t(en: String): String {
        val lang = getSharedPreferences("app", Context.MODE_PRIVATE).getString("lang", "")?.ifEmpty { null } ?: resources.configuration.locales[0].language
        return WORDS[lang]?.get(en) ?: en
    }

    private var beacon: Discovery? = null
    @Volatile private var announcing: Thread? = null

    /**
     * Once Kimem here is paired, the other devices find it on the Wi-Fi by its box id and name: "Kimem
     * is here" every 2 s on every network (its hotspot too), and its name announced again whenever its
     * addresses change. Here rather than in the screen: before 1.47 closing the screen stopped both, a
     * second screen started a second copy, and a device switched away from Main kept announcing a Main
     * that no longer answered (the others then said "this Wi-Fi keeps devices apart").
     */
    private fun announce() {
        if (announcing?.isAlive == true) return
        val d = beacon ?: Discovery(this) {}.also { beacon = it }
        announcing = Thread {
            try {
                var called = false
                var seen = ""
                var tries = 0
                while (!Thread.currentThread().isInterrupted && LocalServer.chosen(this)) {
                    val s = MainActivity.get("${LocalServer.ORIGIN}/api/box/local/status", 3000)?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    // Paired, and its names known (a Main still starting says null; a minute at most).
                    if (s != null && s.optBoolean("paired") && (Discovery.nameOf(s).isNotBlank() || ++tries >= 12)) {
                        val id = Discovery.idOf(s)
                        val name = Discovery.nameOf(s).ifBlank { "Kimem" }
                        if (!called) { d.startCalling(id, name, LocalServer.PORT); called = true }
                        val now = Discovery.localAddresses().sorted().joinToString()
                        if (now != seen) { seen = now; d.announce(id, name, LocalServer.PORT) }
                        Thread.sleep(20_000)
                    } else Thread.sleep(5000)
                }
            } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        announcing?.interrupt()
        announcing = null
        beacon?.stop()
        beacon = null
        handler.removeCallbacksAndMessages(null)
        wake?.release()
        wifiLock?.release()
        wifiAwake?.release()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "running"
        const val OPEN_BOX = "openBox"

        private val WORDS = mapOf(
            "am" to mapOf(
                "Kimem is running here (the Main)" to "ቅመም እዚህ እየሠራ ነው (ዋናው)",
                "Staff join at" to "ሠራተኞች የሚገናኙበት፦",
                "Tap for the QR code." to "ለ QR ኮዱ ይንኩ።",
                "No Wi-Fi: turn on this device's hotspot so the others can join." to "ዋይፋይ የለም፤ ሌሎቹ እንዲገናኙ የዚህን መሣሪያ ሆትስፖት ያብሩ።",
            ),
            "om" to mapOf(
                "Kimem is running here (the Main)" to "Kimem asitti hojjechaa jira (Isa Ijoo)",
                "Staff join at" to "Hojjettoonni itti makaman:",
                "Tap for the QR code." to "Koodii QR argachuuf tuqi.",
                "No Wi-Fi: turn on this device's hotspot so the others can join." to "Wi-Fi hin jiru: akka kaan itti makamaniif hotspot meeshaa kanaa bani.",
            ),
            "ti" to mapOf(
                "Kimem is running here (the Main)" to "ቅመም ኣብዚ ይሰርሕ ኣሎ (እቲ ቀንዲ)",
                "Staff join at" to "ሰራሕተኛታት ዝራኸብሉ፦",
                "Tap for the QR code." to "ን QR ኮድ ጠውቑ።",
                "No Wi-Fi: turn on this device's hotspot so the others can join." to "ዋይፋይ የለን፤ ካልኦት ክራኸቡ ሆትስፖት ናይዚ መሳርሒ ወልዑ።",
            ),
        )

        fun start(context: Context) {
            Compat.startService(context, Intent(context, KeepAliveService::class.java))
        }

        /** This device stopped being the Main: no notification, no locks, no announcing. */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
        }
    }
}
