package app.kimem.tablet

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Updates without the Play Store (docs/TABLET.md → Updates). When there's internet, every 30 minutes:
 * ask kimem.app for the newest web bundle and app, download what's newer, check its sha256 and
 * signature, then tell the web app. The web app switches to a new bundle at a quiet moment; a new APK
 * waits for a manager to tap Install (Android asks once more).
 */
class Updater(private val context: Context, private val bundles: Bundles, private val emit: (JSONObject) -> Unit) {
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
    val pendingApkVersion get() = prefs.getString("apkVersion", "") ?: ""

    fun start() {
        worker.scheduleWithFixedDelay({ check() }, 20, 30 * 60, TimeUnit.SECONDS)
    }

    fun checkSoon() {
        worker.execute { check() }
    }

    private fun manifest(kind: String): JSONObject? {
        val req = Request.Builder().url("${BuildConfig.CLOUD}/api/tablet/release?kind=$kind").build()
        http.newCall(req).execute().use { r ->
            if (r.code != 200) return null
            return JSONObject(r.body?.string() ?: return null)
        }
    }

    private fun download(url: String, to: File): Boolean {
        val req = Request.Builder().url(if (url.startsWith("http")) url else "${BuildConfig.CLOUD}$url").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return false
            val tmp = File(to.path + ".part")
            r.body?.byteStream()?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: return false
            return tmp.renameTo(to)
        }
    }

    /** Download into `to`, then keep it only if sha256 and signature match the manifest. */
    private fun fetchChecked(m: JSONObject, kind: String, to: File): Boolean {
        if (!download(m.getString("url"), to)) return false
        val ok = Release.sha256(to) == m.getString("sha256") &&
            Release.verify(kind, m.getInt("build"), m.getString("version"), m.getString("sha256"), m.getString("signature"))
        if (!ok) {
            Log.w(TAG, "$kind ${m.optInt("build")} failed the signature check, thrown away")
            to.delete()
        }
        return ok
    }

    @Synchronized
    private fun check() {
        try {
            manifest("bundle")?.let { m ->
                val build = m.getInt("build")
                if (build > bundles.newest && build != bundles.bad) {
                    val zip = File(context.cacheDir, "bundle-$build.zip")
                    if (fetchChecked(m, "bundle", zip)) {
                        bundles.install(zip, build, m.getString("version"))
                        zip.delete()
                        emit(JSONObject().put("t", "update").put("kind", "bundle").put("build", build).put("version", m.getString("version")))
                    }
                }
            }
            manifest("apk")?.let { m ->
                val build = m.getInt("build")
                if (build > BuildConfig.VERSION_CODE && build > pendingApk) {
                    if (fetchChecked(m, "apk", apkFile)) {
                        prefs.edit().putInt("apk", build).putString("apkVersion", m.getString("version")).apply()
                        emit(JSONObject().put("t", "update").put("kind", "apk").put("build", build).put("version", m.getString("version")))
                    }
                }
            }
        } catch (e: Exception) {
            // No internet, kimem.app busy: try again next time.
            Log.i(TAG, "update check: ${e.message}")
        }
    }

    companion object {
        const val TAG = "KimemUpdater"
    }
}
