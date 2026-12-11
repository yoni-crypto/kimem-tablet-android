package app.kimem.tablet

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * App updates without the Play Store, and gentle on the restaurant's internet: kimem.app is asked every
 * 30 minutes (a few hundred bytes), and a new APK comes down on Wi-Fi (the Main's big one only while
 * charging, which it always is). It is kept only if its sha256 and signature check out; then [ready]
 * puts "Update ready" in the app's bar, a notification says so outside the app, and Android asks once
 * more before installing. The pages themselves are never downloaded: they come from the Main or
 * kimem.app.
 */
class Updater(private val context: Context, private val ready: () -> Unit) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    val apkFile get() = File(File(context.filesDir, "apk").apply { mkdirs() }, "kimem.apk")

    /**
     * A downloaded, checked APK newer than this one, or 0. Also the full app at this same version on the
     * small one ("Make this the Main": [fetchFull]).
     */
    val pendingApk: Int
        get() {
            val b = prefs.getInt("apk", 0)
            val kind = prefs.getString("apkKind", "apk")
            val full = BuildConfig.LITE && kind == "apk"
            // Made the Main since the small one came down: never install it there (no Kimem in it).
            if (kind == "apk-lite" && wanted() == "apk") return 0
            return if ((b > BuildConfig.VERSION_CODE || (full && b >= BuildConfig.VERSION_CODE)) && apkFile.exists()) b else 0
        }

    /**
     * Which app this device updates to. Only the Main runs Kimem itself and needs the full app (node and
     * the database, ~53 MB); every other device takes the small one (a few MB), also when it has the full
     * one now. Before 1.50 there was only the full app.
     */
    private fun wanted(): String {
        val app = context.getSharedPreferences("app", Context.MODE_PRIVATE)
        return if (app.getString("mode", "") == "main" || becomingMain()) "apk" else "apk-lite"
    }

    /** "Make this the Main" tapped on the small app in the last 24 h (afterFull). */
    private fun becomingMain() =
        System.currentTimeMillis() - context.getSharedPreferences("app", Context.MODE_PRIVATE).getLong("afterFull", 0) < 24 * 3_600_000L

    fun start() {
        if (pendingApk > 0) ready()
        // Every 30 minutes it looks whether it may (Wi-Fi + charging) and whether it's been 6 hours.
        worker.scheduleWithFixedDelay({ check() }, 60, 30 * 60, TimeUnit.SECONDS)
    }

    /** Wi-Fi; the full app (~53 MB, the Main's) also only while charging. The small one is a few MB. */
    private fun mayDownload(kind: String): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return false
        if (kind == "apk-lite") return true
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        return battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    /**
     * The screen of whoever is waiting on "Check for updates". A download the background check already
     * started (it holds the lock) reports here too, so the person sees it move instead of nothing.
     */
    @Volatile private var watcher: ((Long, Long) -> Unit)? = null

    @Synchronized
    private fun check() {
        try {
            // Being made the Main: the full app comes down in front of them (fetchFull, with the bar), not here.
            if (BuildConfig.LITE && becomingMain()) return
            if (!mayDownload(wanted())) return
            prefs.edit().putLong("checkedAt", System.currentTimeMillis()).apply()
            // The pages may hold the app on a Wi-Fi without internet (the Main's hotspot): updates go over
            // whatever really reaches kimem.app.
            val http = Net.internet()?.let { n -> this.http.newBuilder().socketFactory(n.socketFactory).build() } ?: this.http
            val kind = wanted()
            // kimem.app doesn't have the small one (yet): the full one, as before.
            val m = manifest(http, kind) ?: (if (kind == "apk-lite") manifest(http, "apk") else null) ?: return
            val build = m.getInt("build")
            if (build <= BuildConfig.VERSION_CODE || build <= pendingApk) return
            download(http, m, watcher)
        } catch (e: Exception) {
            // No internet, kimem.app busy: next time.
            Log.i(TAG, "update check: ${e.message}")
        }
    }

    private fun manifest(http: OkHttpClient, kind: String): JSONObject? =
        http.newCall(Request.Builder().url("${BuildConfig.CLOUD}/api/tablet/release?kind=$kind").build()).execute().use { r ->
            if (r.code != 200) null else runCatching { JSONObject(r.body?.string() ?: "") }.getOrNull()
        }

    /**
     * "Make this the Main" on the small app: the full one now, over any connection (someone is waiting
     * for it). [progress] gets bytes so far and the total (to draw the bar); a dropped connection is
     * picked up where it stopped, a few times, before giving up. [done] gets true once it's downloaded
     * and checked; then [ready] offers the install.
     */
    fun fetchFull(progress: (Long, Long) -> Unit, done: (Boolean) -> Unit) {
        // Its own thread: never queued behind the background check.
        Thread {
            val ok = synchronized(this) {
                runCatching {
                    // Already here from an earlier try: straight to installing.
                    if (pendingApk > 0 && prefs.getString("apkKind", "") == "apk") return@runCatching true
                    // The connection now (it can change mid-download: Wi-Fi drops, mobile data takes over);
                    // a stalled one is given up on after 20 s, not 60.
                    val client = {
                        val b = this.http.newBuilder().readTimeout(20, TimeUnit.SECONDS)
                        Net.internet()?.let { n -> b.socketFactory(n.socketFactory) }
                        b.build()
                    }
                    val m = manifest(client(), "apk") ?: return@runCatching false
                    if (m.getInt("build") < BuildConfig.VERSION_CODE) return@runCatching false
                    var got = false
                    for (attempt in 1..8) {
                        got = runCatching { download(client(), m, progress) }.getOrDefault(false)
                        if (got || lastFailFinal) break
                        // On the screen: "Connection lost, trying again…" (total -1).
                        progress(-1, -1)
                        Thread.sleep(minOf(3_000L * attempt, 15_000L))
                    }
                    got
                }.getOrElse { Log.i(TAG, "full app: ${it.message}"); false }
            }
            done(ok)
        }.start()
    }

    /**
     * "Check for updates" tapped on the start page: someone is waiting, so now and over any connection
     * (not only Wi-Fi while charging, every 6 hours). [progress] as in [fetchFull]; [done] gets "latest"
     * (nothing newer), "ready" (downloaded and checked: install it), "offline" (kimem.app can't be reached)
     * or "failed".
     */
    fun checkNow(progress: (Long, Long) -> Unit, done: (String) -> Unit) {
        Thread {
            watcher = progress
            val result = synchronized(this) {
                runCatching {
                    if (pendingApk > 0) return@runCatching "ready"
                    val client = {
                        val b = this.http.newBuilder().readTimeout(20, TimeUnit.SECONDS)
                        Net.internet()?.let { n -> b.socketFactory(n.socketFactory) }
                        b.build()
                    }
                    val kind = wanted()
                    val m = runCatching { manifest(client(), kind) ?: (if (kind == "apk-lite") manifest(client(), "apk") else null) }
                        .getOrElse { return@runCatching "offline" } ?: return@runCatching "failed"
                    if (m.getInt("build") <= BuildConfig.VERSION_CODE) return@runCatching "latest"
                    prefs.edit().putLong("checkedAt", System.currentTimeMillis()).apply()
                    var got = false
                    for (attempt in 1..8) {
                        got = runCatching { download(client(), m, progress) }.getOrDefault(false)
                        if (got || lastFailFinal) break
                        progress(-1, -1)
                        Thread.sleep(minOf(3_000L * attempt, 15_000L))
                    }
                    if (got) "ready" else "failed"
                }.getOrElse { Log.i(TAG, "update now: ${it.message}"); "failed" }
            }
            watcher = null
            done(result)
        }.start()
    }

    /** The last failure can't be fixed by trying again (a bad file, not a dropped connection). */
    @Volatile private var lastFailFinal = false

    /**
     * Downloads (resuming a part already here for the same file), checks the sha256 and the signature,
     * keeps it as the pending APK.
     */
    private fun download(http: OkHttpClient, m: JSONObject, progress: ((Long, Long) -> Unit)? = null): Boolean {
        lastFailFinal = false
        try {
            val build = m.getInt("build")
            val kind = m.optString("kind", "apk")
            val sha = m.getString("sha256")
            val url = m.getString("url").let { if (it.startsWith("http")) it else "${BuildConfig.CLOUD}$it" }
            val tmp = File(apkFile.path + ".part")
            // A part of another file: start again.
            if (prefs.getString("partSha", "") != sha) {
                tmp.delete()
                prefs.edit().putString("partSha", sha).apply()
            }
            val have = if (tmp.exists()) tmp.length() else 0L
            val req = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return false
                val body = r.body ?: return false
                val resumed = r.code == 206 && have > 0
                val start = if (resumed) have else 0L
                val total = (if (body.contentLength() > 0) body.contentLength() + start else m.optLong("size", -1L))
                var done = start
                var told = 0L
                (progress ?: watcher)?.invoke(done, total)
                body.byteStream().use { input ->
                    java.io.FileOutputStream(tmp, resumed).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - told > 300) {
                                told = now
                                (progress ?: watcher)?.invoke(done, total)
                            }
                        }
                    }
                }
                progress?.invoke(done, total)
            }
            val ok = (kind == "apk" || kind == "apk-lite") && Release.sha256(tmp) == sha &&
                Release.verify(kind, build, m.getString("version"), sha, m.getString("signature"))
            if (!ok) {
                Log.w(TAG, "$kind $build failed the signature check, thrown away")
                tmp.delete()
                lastFailFinal = true
                return false
            }
            tmp.renameTo(apkFile)
            prefs.edit().putInt("apk", build).putString("apkVersion", m.getString("version")).putString("apkKind", kind).remove("partSha").apply()
            ready()
            notifyReady(context)
            return true
        } catch (e: Exception) {
            // Dropped connection: the part stays, the next try carries on from it.
            Log.i(TAG, "download: ${e.message}")
            return false
        }
    }

    companion object {
        const val TAG = "KimemUpdater"
        const val INSTALL = "installUpdate"
        private const val CHANNEL = "updates"

        /** "A Kimem update is ready", outside the app too; a tap opens Kimem and its install. */
        fun notifyReady(ctx: Context) {
            runCatching {
                val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
                nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, AlertService.say(ctx, "updates"), android.app.NotificationManager.IMPORTANCE_DEFAULT))
                val main = ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getString("mode", "") == "main"
                val open = android.app.PendingIntent.getActivity(
                    ctx, 9,
                    Intent(ctx, MainActivity::class.java).putExtra(INSTALL, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                )
                val body = AlertService.say(ctx, if (main) "updateMain" else "updateBody")
                val n = android.app.Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notify)
                    .setContentTitle(AlertService.say(ctx, "update"))
                    .setContentText(body)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(body))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
                nm.notify("update", 9, n)
            }.onFailure { Log.w(TAG, "update notification: ${it.message}") }
        }
    }
}
