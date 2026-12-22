package app.kimem.tablet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Notifications with Kimem closed. A phone inside the app can't get web push (Android's web view has
 * none), so this keeps one quiet line open to /api/app/alerts and shows each new notification
 * itself: the barman watching TikTok still hears the new order. The line goes where this device's
 * pages come from: the Main over the restaurant's Wi-Fi on a joined device (its people sign in on
 * the Main, and the internet there may be too weak for anything), this device's own Kimem on the
 * Main, kimem.app otherwise. It runs while someone is signed in there, also after the app is
 * swiped away and after a restart; signing out (the line answers 401) stops it until the app is
 * opened again.
 */
class AlertService : Service() {
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var conn: HttpURLConnection? = null
    private var since: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val n = Compat.note(this, QUIET)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(say(this, "on"))
            .setContentIntent(open(this, null, 0))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        else if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ONGOING, n)
        since = getSharedPreferences("app", MODE_PRIVATE).getString("alertsSince", null)
        if (!running) {
            running = true
            thread = Thread(::loop, "kimem-alerts").apply { isDaemon = true; start() }
            watchNetwork()
        }
        return START_STICKY
    }

    /** A new network (Wi-Fi changed, data came back): reconnect now instead of after the wait. */
    private val net = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runCatching { conn?.disconnect() }
            thread?.interrupt()
        }
    }

    private fun watchNetwork() {
        runCatching { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).registerDefaultNetworkCallback(net) }
    }

    private fun loop() {
        var wait = 3_000L
        while (running) {
            val code = runCatching { listen() }.getOrElse { Log.d(TAG, "alerts: ${it.message}"); -1 }
            if (code == 401 || code == 403) {
                // Nobody signed in on kimem.app here: nothing to listen for until the app is opened.
                Log.i(TAG, "alerts: signed out, stopping")
                running = false
                stopSelf()
                return
            }
            if (code == 200) wait = 3_000L
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                wait = 3_000L
                continue
            }
            wait = (wait * 2).coerceAtMost(60_000L)
        }
    }

    /** One connection: returns its HTTP status once it ends. */
    private fun listen(): Int {
        val base = base(this)
        val cookie = CookieManager.getInstance().getCookie(base) ?: return 401
        val q = since?.let { "?since=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""
        val c = (URL("$base/api/app/alerts$q").openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 70_000 // pings come every 25 s
            setRequestProperty("Cookie", cookie)
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("User-Agent", "KimemApp/${BuildConfig.VERSION_NAME} (alerts)")
        }
        conn = c
        try {
            val code = c.responseCode
            if (code != 200) return code
            c.inputStream.bufferedReader().use { r ->
                while (running) {
                    val line = r.readLine() ?: break
                    if (line.startsWith("data: ")) handle(line.substring(6))
                }
            }
            return 200
        } finally {
            conn = null
            runCatching { c.disconnect() }
        }
    }

    private fun handle(data: String) {
        val j = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (j.optBoolean("hello")) return
        val at = j.optString("at")
        if (at.isNotEmpty()) {
            since = at
            getSharedPreferences("app", MODE_PRIVATE).edit().putString("alertsSince", at).apply()
        }
        // Kimem open on the screen: the page rings and shows it itself.
        if (MainActivity.visible) return
        val tag = j.optString("tag")
        val id = tag.hashCode() and 0x7fffffff
        val href = j.optString("href").takeIf { it.startsWith("/") }
        val n = Compat.note(this, ALERTS, high = true)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(j.optString("title"))
            .setContentText(j.optString("body"))
            .setStyle(Notification.BigTextStyle().bigText(j.optString("body")))
            .setContentIntent(open(this, href, id))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setWhen(System.currentTimeMillis())
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(tag, 7, n) }
        // Wake the screen for a moment, as a call would: a phone face down on the bar still lights up.
        runCatching {
            @Suppress("DEPRECATION")
            (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "kimem:alert")
                .acquire(3_000)
        }
    }

    override fun onDestroy() {
        running = false
        runCatching { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(net) }
        runCatching { conn?.disconnect() }
        thread?.interrupt()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Kimem"
        private const val ALERTS = "alerts"
        private const val QUIET = "alerts-on"
        private const val ONGOING = 2
        const val HREF = "alertHref"

        fun start(ctx: Context) {
            if (CookieManager.getInstance().getCookie(base(ctx)).isNullOrEmpty()) return
            runCatching { Compat.startService(ctx, Intent(ctx, AlertService::class.java)) }
                .onFailure { Log.w(TAG, "alerts: could not start: ${it.message}") }
        }

        /** Where this device's people are signed in: the Main (joined), this device's Kimem (the Main), or kimem.app. */
        fun base(ctx: Context): String {
            val p = ctx.getSharedPreferences("app", MODE_PRIVATE)
            return when (p.getString("mode", "")) {
                "main" -> LocalServer.ORIGIN
                "join" -> p.getString("mainHost", null)?.let { Proxy.ensure(ctx); Proxy.ORIGIN } ?: cloud(ctx)
                else -> cloud(ctx)
            }
        }

        private fun cloud(ctx: Context) =
            if (BuildConfig.DEBUG) ctx.getSharedPreferences("app", MODE_PRIVATE).getString("devCloud", null) ?: BuildConfig.CLOUD else BuildConfig.CLOUD

        private fun open(ctx: Context, href: String?, req: Int): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (href != null) i.putExtra(HREF, href)
            return PendingIntent.getActivity(ctx, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        fun channels(ctx: Context) {
            if (!Compat.channels) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(ALERTS, say(ctx, "channel"), NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 200, 400)
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                )
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
            nm.createNotificationChannel(NotificationChannel(QUIET, say(ctx, "quiet"), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        }

        /** The screen language kimem.app set on this device (its kimem-lang cookie). */
        private fun lang(ctx: Context): String {
            val c = CookieManager.getInstance().getCookie(base(ctx)) ?: return "en"
            return Regex("(?:^|;\\s*)kimem-lang=(am|om|ti|en)").find(c)?.groupValues?.get(1) ?: "en"
        }

        private val TEXT = mapOf(
            "on" to mapOf("en" to "Kimem: you'll get new orders here", "am" to "ቅመም: አዲስ ትዕዛዞች እዚህ ይደርስዎታል", "om" to "Kimem: ajajni haaraan asitti isin ga'a", "ti" to "ቅመም: ሓደሽቲ ትእዛዛት ኣብዚ ይበጽሑኹም"),
            "channel" to mapOf("en" to "Orders and alerts", "am" to "ትዕዛዞች እና ማሳወቂያዎች", "om" to "Ajajaa fi beeksisa", "ti" to "ትእዛዛትን መተሓሳሰብታትን"),
            "quiet" to mapOf("en" to "Kimem listening", "am" to "ቅመም እየጠበቀ ነው", "om" to "Kimem dhaggeeffachaa jira", "ti" to "ቅመም ይጽበ ኣሎ"),
            "updates" to mapOf("en" to "App updates", "am" to "የመተግበሪያ ማሻሻያዎች", "om" to "Fooyya'iinsa appii", "ti" to "ምምሕያሽ ኣፕ"),
            "update" to mapOf("en" to "A Kimem update is ready", "am" to "አዲስ የቅመም ማሻሻያ ዝግጁ ነው", "om" to "Fooyya'iinsi Kimem qophaa'eera", "ti" to "ሓድሽ ምምሕያሽ ቅመም ድሉው እዩ"),
            "updateBody" to mapOf("en" to "Tap to install.", "am" to "ለመጫን ይንኩ።", "om" to "Fe'uuf tuqi.", "ti" to "ንምጽዓን ጠውቑ።"),
            "updateMain" to mapOf(
                "en" to "Tap to install. This is the Main: installing restarts Kimem here and the other devices wait about a minute. Best after closing.",
                "am" to "ለመጫን ይንኩ። ይህ ዋናው መሣሪያ ነው፤ መጫን ቅመምን እዚህ እንደገና ያስጀምራል፣ ሌሎቹ መሣሪያዎች አንድ ደቂቃ ያህል ይጠብቃሉ። ከተዘጋ በኋላ ቢሆን ይሻላል።",
                "om" to "Fe'uuf tuqi. Kun Meeshaa Ijoo dha: fe'uun Kimem asitti irra deebisee jalqaba, meeshaaleen biroo daqiiqaa tokko eeggatu. Erga cufamee booda yoo ta'e wayya.",
                "ti" to "ንምጽዓን ጠውቑ። እዚ ቀንዲ መሳርሒ እዩ፤ ምጽዓን ቅመም ኣብዚ ዳግማይ የበግሶ፣ እቶም ካልኦት መሳርሒታት ሓደ ደቒቕ ዝኣክል ይጽበዩ። ድሕሪ ምዕጻው እንተኾነ ይበልጽ።",
            ),
        )

        fun say(ctx: Context, key: String) = TEXT[key]?.let { it[lang(ctx)] ?: it["en"] } ?: key
    }
}
