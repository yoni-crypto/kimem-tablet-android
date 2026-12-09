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
 * App updates without the Play Store, and gentle on the restaurant's internet: kimem.app is asked a few
 * times a day, and a new APK is downloaded only on Wi-Fi while the device is charging (in practice at
 * night). It is kept only if its sha256 and signature check out; then [ready] puts "Update ready" in
 * the app's bar, and Android asks once more before installing. The pages themselves are never
 * downloaded: they come from the Main or kimem.app.
 */
class Updater(private val context: Context, private val ready: () -> Unit) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    val apkFile get() = File(File(context.filesDir, "apk").apply { mkdirs() }, "kimem.apk")

    /** A downloaded, checked APK newer than this one, or 0. */
    val pendingApk: Int
        get() {
            val b = prefs.getInt("apk", 0)
            return if (b > BuildConfig.VERSION_CODE && apkFile.exists()) b else 0
        }

    fun start() {
        if (pendingApk > 0) ready()
        // Every 30 minutes it looks whether it may (Wi-Fi + charging) and whether it's been 6 hours.
        worker.scheduleWithFixedDelay({ check() }, 60, 30 * 60, TimeUnit.SECONDS)
    }

    private fun mayDownload(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return false
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        return battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    @Synchronized
    private fun check() {
        try {
            if (System.currentTimeMillis() - prefs.getLong("checkedAt", 0) < 6 * 3_600_000L) return
            if (!mayDownload()) return
            prefs.edit().putLong("checkedAt", System.currentTimeMillis()).apply()
            // The pages may hold the app on a Wi-Fi without internet (the Main's hotspot): updates go over
            // whatever really reaches kimem.app.
            val http = Net.internet()?.let { n -> this.http.newBuilder().socketFactory(n.socketFactory).build() } ?: this.http
            val m = http.newCall(Request.Builder().url("${BuildConfig.CLOUD}/api/tablet/release?kind=apk").build()).execute().use { r ->
                if (r.code != 200) return
                JSONObject(r.body?.string() ?: return)
            }
            val build = m.getInt("build")
            if (build <= BuildConfig.VERSION_CODE || build <= pendingApk) return
            val url = m.getString("url").let { if (it.startsWith("http")) it else "${BuildConfig.CLOUD}$it" }
            val tmp = File(apkFile.path + ".part")
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return
                r.body?.byteStream()?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: return
            }
            val ok = Release.sha256(tmp) == m.getString("sha256") &&
                Release.verify("apk", build, m.getString("version"), m.getString("sha256"), m.getString("signature"))
            if (!ok) {
                Log.w(TAG, "apk $build failed the signature check, thrown away")
                tmp.delete()
                return
            }
            tmp.renameTo(apkFile)
            prefs.edit().putInt("apk", build).putString("apkVersion", m.getString("version")).apply()
            ready()
        } catch (e: Exception) {
            // No internet, kimem.app busy: next time.
            Log.i(TAG, "update check: ${e.message}")
        }
    }

    companion object {
        const val TAG = "KimemUpdater"
    }
}
