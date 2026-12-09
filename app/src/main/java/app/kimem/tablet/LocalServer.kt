package app.kimem.tablet

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The Main: Kimem itself runs here, the same app as kimem.app (box mode, like a Kimem Box
 * on a PC), so every page works with no internet and other phones and tablets on the Wi-Fi use it.
 *
 * The APK carries node (libnode.so and its libraries, unpacked into the app's native folder, the only
 * place Android runs programs from), the database (PGlite) and server/launch.mjs. The launcher does
 * the rest: on the first start a page on [PORT] asks for the 6-digit code from kimem.app and downloads
 * Kimem with it; then it runs the database, the server and the sync worker. This class only keeps the
 * launcher running. Everything lives in files/kimem (data/ is the restaurant's database).
 */
object LocalServer {
    const val PORT = 3300
    const val ORIGIN = "http://127.0.0.1:$PORT"
    private const val TAG = "KimemLocal"

    @Volatile private var thread: Thread? = null
    @Volatile private var proc: Process? = null
    @Volatile private var wanted = false

    /** A 64-bit tablet with the runtime inside this APK (older 32-bit tablets can't run it). */
    fun available(ctx: Context): Boolean =
        Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a") && File(ctx.applicationInfo.nativeLibraryDir, "libnode.so").exists()

    /** This device is the Main ("runsHere" is how apps before 1.30 said so). */
    fun chosen(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
        if (p.getBoolean("runsHere", false) && !p.contains("mode")) p.edit().putString("mode", "main").apply()
        return p.getString("mode", "") == "main"
    }

    fun choose(ctx: Context) {
        ctx.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString("mode", "main").apply()
    }

    @Synchronized
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!available(app)) return
        // Wanted first: a launcher thread still winding down from stop() (or waiting to retry) sees it
        // and starts Kimem again. Before 1.47 Main → Join → Main left it stopped, the spinner forever.
        wanted = true
        if (thread?.isAlive == true) return
        thread = Thread({ keep(app) }, "kimem-local").apply { isDaemon = true; start() }
    }

    fun stop() {
        wanted = false
        proc?.destroy()
    }

    /** Kimem answers on its port (the setup page counts: it is Kimem's first screen). */
    fun answers(): Boolean = runCatching {
        val c = URL("$ORIGIN/__kimem/state").openConnection() as HttpURLConnection
        c.connectTimeout = 800
        c.readTimeout = 2000
        try { c.responseCode in 200..499 } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun keep(ctx: Context) {
        var wait = 1000L
        while (wanted) {
            val started = System.currentTimeMillis()
            val code = runCatching { launch(ctx).waitFor() }.onFailure { Log.w(TAG, "launcher failed: ${it.message}") }.getOrDefault(-1)
            proc = null
            if (!wanted) break
            // A launcher that ran a while starts again at once; one that keeps failing waits longer.
            wait = if (System.currentTimeMillis() - started > 60_000) 1000L else (wait * 2).coerceAtMost(30_000L)
            Log.w(TAG, "launcher stopped ($code); again in ${wait / 1000}s")
            Thread.sleep(wait)
        }
    }

    private fun launch(ctx: Context): Process {
        val home = File(ctx.filesDir, "kimem")
        val rt = runtime(ctx, home)
        val data = File(home, "data").apply { mkdirs() }
        val log = File(data, "launch.log")
        if (log.length() > 2 shl 20) log.renameTo(File(data, "launch.log.old"))
        val native = ctx.applicationInfo.nativeLibraryDir
        val pb = ProcessBuilder(File(native, "libnode.so").path, File(rt, "launch.mjs").path)
            .directory(rt)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        pb.environment().apply {
            put("LD_LIBRARY_PATH", native)
            put("KIMEM_NATIVE_DIR", native)
            put("KIMEM_HOME", home.path)
            put("KIMEM_PORT", PORT.toString())
            put("KIMEM_CLOUD_URL", cloud(ctx))
            put("HOME", home.path)
            put("TMPDIR", ctx.cacheDir.path)
            // Android has no /etc/localtime: node takes the tablet's time zone from here (night updates).
            put("TZ", java.util.TimeZone.getDefault().id)
            if (BuildConfig.DEBUG) {
                ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getString("devEnv", null)?.split(' ', '\n')?.forEach {
                    val (k, v) = it.split('=', limit = 2).takeIf { kv -> kv.size == 2 && kv[0].startsWith("KIMEM_") } ?: return@forEach
                    put(k, v)
                }
            }
        }
        return pb.start().also { proc = it }
    }

    /** kimem.app; a debug build can be pointed at a kimem.app on the laptop (MainActivity's "cloud"). */
    fun cloud(ctx: Context): String {
        if (BuildConfig.DEBUG) ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getString("devCloud", null)?.let { return it }
        return BuildConfig.CLOUD
    }

    /** The launcher and the database's files, copied out of the APK once per install. */
    private fun runtime(ctx: Context, home: File): File {
        val rt = File(home, "rt")
        val stamp = File(rt, ".app-build")
        // Every install of the APK (an update, or the same version again) brings its own copy.
        val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        val want = "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}:$installed"
        if (stamp.exists() && stamp.readText() == want) return rt
        val tmp = File(home, "rt.new")
        tmp.deleteRecursively()
        copy(ctx, "server", tmp)
        File(tmp, ".app-build").writeText(want)
        rt.deleteRecursively()
        if (!tmp.renameTo(rt)) throw IllegalStateException("can't place the runtime")
        return rt
    }

    private fun copy(ctx: Context, asset: String, to: File) {
        val list = ctx.assets.list(asset) ?: emptyArray()
        if (list.isEmpty()) {
            to.parentFile?.mkdirs()
            ctx.assets.open(asset).use { i -> to.outputStream().use { o -> i.copyTo(o, 64 shl 10) } }
            return
        }
        to.mkdirs()
        for (name in list) copy(ctx, "$asset/$name", File(to, name))
    }
}
