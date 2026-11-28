package app.kimem.tablet

import android.content.Context
import android.util.Log
import android.webkit.WebResourceResponse
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Which copy of the web app the screen runs: the one inside the APK, or a newer signed bundle from
 * kimem.app (files/web/<build>). A new bundle is "pending" until the app says it started fine
 * (ready()); if it fails to start twice the tablet goes back to the one before, by itself.
 */
class Bundles(private val context: Context) {
    private val prefs = context.getSharedPreferences("bundles", Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "web")

    /** What the screen serves now: a build number (0 = the copy inside the APK) and its folder. */
    var serving = 0
        private set
    private var servingDir: File? = null

    val active get() = prefs.getInt("active", 0)
    val pending get() = prefs.getInt("pending", 0)
    val bad get() = prefs.getInt("bad", 0)

    /** The newest build this tablet has, served or waiting. */
    val newest get() = maxOf(BuildConfig.WEB_BUILD, active, pending)

    fun versionOf(build: Int): String =
        if (build == 0) BuildConfig.WEB_VERSION else prefs.getString("v$build", null) ?: "$build"

    /** The build number of what's served (the APK's own copy counts as the APK's build). */
    val servingBuild get() = if (serving == 0) BuildConfig.WEB_BUILD else serving

    /** Pick what to serve for the next page load. */
    fun choose() {
        var p = pending
        if (p > 0) {
            val tries = prefs.getInt("tries", 0)
            if (tries >= 2 || !File(root, "$p").exists()) {
                Log.w(TAG, "bundle $p failed to start, going back")
                prefs.edit().putInt("bad", p).putInt("pending", 0).putInt("tries", 0).apply()
                File(root, "$p").deleteRecursively()
                p = 0
            } else {
                prefs.edit().putInt("tries", tries + 1).apply()
                return serve(p)
            }
        }
        val a = active
        // A newer APK brings a newer copy inside it than the last download: use that.
        if (a > BuildConfig.WEB_BUILD && File(root, "$a").exists()) serve(a) else serve(0)
    }

    private fun serve(build: Int) {
        serving = build
        servingDir = if (build == 0) null else File(root, "$build")
    }

    /** The page started on what we serve: keep it. */
    fun ready() {
        val s = serving
        if (s == 0 || s != pending) return
        prefs.edit().putInt("previous", active).putInt("active", s).putInt("pending", 0).putInt("tries", 0).apply()
        // Keep this one and the one before; delete older.
        val keep = setOf("$s", "${prefs.getInt("previous", 0)}")
        root.listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
    }

    /** A downloaded bundle whose signature checked out: unpack it and wait for a quiet moment. */
    fun install(zip: File, build: Int, version: String) {
        val tmp = File(root, "$build.tmp").apply { deleteRecursively(); mkdirs() }
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val out = File(tmp, e.name).canonicalFile
                // Never write outside the folder (a "../" name).
                if (!out.path.startsWith(tmp.canonicalPath + File.separator)) continue
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                }
            }
        }
        if (!File(tmp, "index.html").exists()) {
            tmp.deleteRecursively()
            throw IllegalStateException("bundle has no index.html")
        }
        val dir = File(root, "$build")
        dir.deleteRecursively()
        tmp.renameTo(dir)
        prefs.edit().putInt("pending", build).putInt("tries", 0).putString("v$build", version).apply()
    }

    /** One file of the app for the WebView. */
    fun open(path: String): WebResourceResponse? {
        val clean = path.trimStart('/').ifEmpty { "index.html" }
        if (clean.contains("..")) return null
        val stream: InputStream = try {
            val dir = servingDir
            if (dir != null) File(dir, clean).takeIf { it.isFile }?.inputStream() ?: return notFound()
            else context.assets.open("web/$clean")
        } catch (e: Exception) {
            return notFound()
        }
        val res = WebResourceResponse(mime(clean), if (mime(clean).startsWith("text/") || clean.endsWith(".js")) "utf-8" else null, stream)
        res.responseHeaders = mapOf("Cache-Control" to "no-cache", "Access-Control-Allow-Origin" to "*")
        return res
    }

    private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), "".byteInputStream())

    private fun mime(p: String) = when (p.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "json", "map" -> "application/json"
        "wasm" -> "application/wasm"
        "woff2" -> "font/woff2"
        "png" -> "image/png"
        "svg" -> "image/svg+xml"
        "gz", "tgz" -> "application/gzip"
        else -> "application/octet-stream"
    }

    companion object {
        const val TAG = "KimemBundles"
    }
}
