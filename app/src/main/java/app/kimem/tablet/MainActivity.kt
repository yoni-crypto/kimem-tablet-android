package app.kimem.tablet

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebSettings
import android.webkit.WebViewClient
import androidx.core.content.FileProvider
import org.json.JSONObject

/**
 * The whole screen is the web app (tablet/src/app), served from inside the APK or from a newer signed
 * bundle (Bundles). This class only wires Android's parts to it: the Wi-Fi server or client, finding
 * the main tablet, staying awake, updates.
 */
class MainActivity : Activity() {
    lateinit var bundles: Bundles
    lateinit var updater: Updater
    lateinit var discovery: Discovery
    lateinit var nearby: Nearby
    lateinit var link: Link
    var server: LanServer? = null
    /** Phones' browsers get the app from here (http://<this tablet>:8738), no install. */
    private var http: LanHttp? = null
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    /**
     * kimem.app itself, over the offline screens, while kimem.app runs the restaurant (the web app
     * decides: showCloud / showLocal). No KimemNative bridge on it: kimem.app pages only.
     */
    private var cloud: WebView? = null
    private var files: ValueCallback<Array<Uri>>? = null
    private val main = Handler(Looper.getMainLooper())
    private var watchdog: Runnable? = null
    /** On screen right now (a new order then rings without a pop-up). */
    @Volatile var onScreen = false
    /** "Kimem on this tablet" (LocalServer): the screen is this tablet's own Kimem, not the offline screens. */
    private var here = false
    private var starting: View? = null

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bundles = Bundles(this)
        bundles.choose()
        updater = Updater(this, bundles, ::emit)
        discovery = Discovery(this, ::emit)
        nearby = Nearby(this)
        link = Link(nearby, ::emit)

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.textZoom = 100
            // Keep the screens running behind other apps: a new order must still ring.
            if (Build.VERSION.SDK_INT >= 26) setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            // Debug builds talk to a kimem.app on the laptop (http://localhost over adb reverse).
            if (BuildConfig.DEBUG) settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            overScrollMode = View.OVER_SCROLL_NEVER
            addJavascriptInterface(Bridge(this@MainActivity), "KimemNative")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                    if (req.url.host == HOST) bundles.open(req.url.path ?: "/") else null

                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    if (req.url.host == HOST) return false
                    // Links out (kimem.app pages) open in the browser, not over the app.
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, req.url)) }
                    return true
                }

                /**
                 * The web engine crashed (most often out of memory while the main tablet's database
                 * starts). Without this Android closes the whole app. Start the screen again; after
                 * two crashes in five minutes the app opens with ?crashed=N so it can explain and
                 * offer another way (use as a staff tablet).
                 */
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    Log.w(TAG, "web engine gone, crashed=${detail.didCrash()}")
                    val prefs = getSharedPreferences("app", MODE_PRIVATE)
                    val now = System.currentTimeMillis()
                    val recent = if (now - prefs.getLong("goneAt", 0) < 5 * 60_000) prefs.getInt("gone", 0) + 1 else 1
                    prefs.edit().putInt("gone", recent).putLong("goneAt", now).apply()
                    main.post { if (!isDestroyed) recreate() }
                    return true
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    // A fresh page has no connections: let the staff tablets reconnect to it.
                    server?.closeAll()
                    if (server != null) nearby.stopAll()
                }
            }
        }
        // The page sits between the system bars, never under them (Android 15 draws apps edge to edge
        // whatever the theme says). The bars take the app's background with dark icons, so the clock
        // and battery stay readable.
        root = FrameLayout(this).apply {
            setBackgroundColor(BG)
            addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        barColors()
        immersive()
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        devOptions()
        if (LocalServer.chosen(this) && LocalServer.available(this)) {
            runHere()
        } else {
            val gone = if (System.currentTimeMillis() - prefs.getLong("goneAt", 0) < 5 * 60_000) prefs.getInt("gone", 0) else 0
            web.loadUrl(if (gone > 0) "$start${if (start.contains('?')) "&" else "?"}crashed=$gone" else start)
            armWatchdog()
        }
        updater.start()

        askPermissions()
    }

    /**
     * Debug builds only, testing a real tablet against a kimem.app on the laptop (adb reverse tcp:3101 tcp:3101):
     * adb shell am start -n app.kimem.tablet.debug/app.kimem.tablet.MainActivity --es cloud http://localhost:3101
     * Only localhost, and the web app reads it only while setting up (before pairing).
     */
    private val start: String
        get() {
            if (!BuildConfig.DEBUG) return START
            val c = intent?.getStringExtra("cloud") ?: return START
            if (!Regex("^http://(localhost|127\\.0\\.0\\.1):\\d{2,5}$").matches(c)) return START
            return "$START?cloud=" + Uri.encode(c)
        }

    /**
     * Debug builds, testing against a kimem.app on the laptop (adb reverse tcp:3102 tcp:3102):
     * adb shell am start -n app.kimem.tablet.debug/app.kimem.tablet.MainActivity --es cloud http://localhost:3102 --ez runHere true
     */
    private fun devOptions() {
        if (!BuildConfig.DEBUG) return
        val c = intent?.getStringExtra("cloud")
        if (c != null && Regex("^http://(localhost|127\\.0\\.0\\.1):\\d{2,5}$").matches(c)) getSharedPreferences("app", MODE_PRIVATE).edit().putString("devCloud", c).apply()
        if (intent?.getBooleanExtra("runHere", false) == true) LocalServer.choose(this)
        // Test settings for Kimem on this tablet, e.g. --es env KIMEM_TAKEOVER_MS=10000 ("" clears them).
        intent?.getStringExtra("env")?.let { getSharedPreferences("app", MODE_PRIVATE).edit().putString("devEnv", it).apply() }
    }

    // Debug: "--ez die true" ends the app's process the way Android's low-memory killer does (tests).
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("die", false)) android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** This tablet runs Kimem itself from now on (the web app's setup, or a debug start). */
    fun runHere() {
        if (!LocalServer.available(this)) return
        LocalServer.choose(this)
        here = true
        watchdog?.let { main.removeCallbacks(it) }
        // The offline screens aren't used on this tablet: their memory goes to Kimem.
        web.stopLoading()
        web.loadUrl("about:blank")
        LocalServer.start(this)
        KeepAliveService.start(this, hub = true)
        showStarting()
        waitForKimem()
    }

    /** Kimem's logo and a spinner while it starts (seconds; the first start also unpacks it). */
    private fun showStarting() {
        if (starting != null) return
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(BG)
            addView(android.widget.ImageView(context).apply { setImageDrawable(packageManager.getApplicationIcon(packageName)) }, android.widget.LinearLayout.LayoutParams(dp(72), dp(72)))
            addView(android.widget.ProgressBar(context).apply { isIndeterminate = true }, android.widget.LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(28) })
        }
        root.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        starting = box
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private var waiting = false
    private fun waitForKimem() {
        if (waiting) return
        waiting = true
        Thread {
            while (!isDestroyed && !LocalServer.answers()) Thread.sleep(500)
            main.post {
                waiting = false
                if (isDestroyed) return@post
                showCloud(LocalServer.URL_HOME)
                starting?.let { root.removeView(it) }
                starting = null
            }
        }.start()
    }

    /** Native → web app: one JSON event (see NativeEvent in tablet/src/net/native.ts). */
    fun emit(e: JSONObject) {
        // No offline screens on a tablet that runs Kimem: a downloaded app update asks to install now.
        if (here && e.optString("t") == "update" && e.optString("kind") == "apk") main.post { installApk() }
        val js = "window.__kimemNative&&window.__kimemNative(${JSONObject.quote(e.toString())})"
        main.post { if (!isDestroyed) web.evaluateJavascript(js, null) }
    }

    /** A new bundle has 90 seconds to say it started (Bundles.ready); otherwise go back to the last good one. */
    private fun armWatchdog() {
        watchdog?.let { main.removeCallbacks(it) }
        if (bundles.serving == 0 || bundles.serving != bundles.pending) return
        val w = Runnable {
            Log.w(TAG, "bundle ${bundles.serving} didn't start in time")
            bundles.choose() // counts the failed try; after two it goes back
            web.loadUrl(start)
            armWatchdog()
        }
        watchdog = w
        main.postDelayed(w, 90_000)
    }

    fun started() {
        watchdog?.let { main.removeCallbacks(it) }
        bundles.ready()
        getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("started", true).apply()
    }

    fun listen(id: String, name: String) {
        if (server == null) {
            server = LanServer(LanServer.PORT, ::emit).also { it.start() }
        }
        if (http == null) http = runCatching { LanHttp(bundles).also { it.start() } }.onFailure { Log.w("KimemHttp", "can't serve the app: ${it.message}") }.getOrNull()
        discovery.announce(id, name, LanServer.PORT)
        // Direct too, for when the router is off: staff tablets switch to it by themselves.
        nearby.advertise(id, object : Nearby.Listener {
            override fun opened(endpoint: String) {
                emit(JSONObject().put("t", "hub-open").put("conn", DIRECT + endpoint).put("via", "direct"))
            }
            override fun message(endpoint: String, text: String) {
                emit(JSONObject().put("t", "hub-msg").put("conn", DIRECT + endpoint).put("data", text))
            }
            override fun closed(endpoint: String) {
                emit(JSONObject().put("t", "hub-close").put("conn", DIRECT + endpoint))
            }
        })
        KeepAliveService.start(this, hub = true)
    }

    fun hubSend(conn: String, text: String) {
        if (conn.startsWith(DIRECT)) nearby.send(conn.removePrefix(DIRECT), text) else server?.send(conn, text)
    }

    fun hubClose(conn: String) {
        if (conn.startsWith(DIRECT)) nearby.disconnect(conn.removePrefix(DIRECT)) else server?.close(conn)
    }

    fun connect(hub: String, host: String, port: Int) {
        link.connect(hub, host, port)
        KeepAliveService.start(this, hub = false)
    }

    /** What Direct needs: Bluetooth and nearby Wi-Fi, or location on older Androids. */
    fun directPermissions(): List<String> {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.NEARBY_WIFI_DEVICES
        if (Build.VERSION.SDK_INT >= 31) want += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT <= 32) want += Manifest.permission.ACCESS_FINE_LOCATION
        return want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    /** Notifications ("Kimem is running") and what Direct needs. */
    private fun askPermissions() {
        val missing = directPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) missing += Manifest.permission.POST_NOTIFICATIONS
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    /**
     * Ask for what Direct is missing. Android shows its "Allow" box only until it's refused twice; after
     * that, Kimem's page in Settings is the only place to allow it.
     */
    fun askDirectPermissions() {
        val missing = directPermissions()
        if (missing.isEmpty()) return
        if (missing.any { shouldShowRequestPermissionRationale(it) } || !asked) {
            asked = true
            requestPermissions(missing.toTypedArray(), 2)
        } else {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        }
    }
    private var asked = false

    /** kimem.app over the offline screens (they keep running underneath: the main tablet's copy, alarms). */
    @SuppressLint("SetJavaScriptEnabled")
    fun showCloud(url: String) {
        val u = runCatching { Uri.parse(url) }.getOrNull() ?: return
        if (!CloudActivity.allowed(u)) return
        val existing = cloud
        if (existing != null) {
            existing.visibility = View.VISIBLE
            emitLayer(true)
            return
        }
        val v = WebView(this)
        v.setBackgroundColor(BG)
        v.settings.javaScriptEnabled = true
        v.settings.domStorageEnabled = true
        v.settings.mediaPlaybackRequiresUserGesture = false
        v.settings.textZoom = 100
        v.settings.allowFileAccess = false
        v.settings.allowContentAccess = false
        if (BuildConfig.DEBUG) v.settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        v.overScrollMode = View.OVER_SCROLL_NEVER
        v.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                if (CloudActivity.allowed(req.url)) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, req.url)) }
                return true
            }

            // kimem.app can't be reached (the internet went): the offline screens at once.
            override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
                if (req.isForMainFrame) main.post { cloudGone(failed = true) }
            }

            override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, res: WebResourceResponse) {
                if (req.isForMainFrame && res.statusCode >= 500) main.post { cloudGone(failed = true) }
            }

            // Its web engine crashed: drop it (Android would close the app otherwise).
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                main.post { cloudGone(failed = true) }
                return true
            }
        }
        // Photo uploads (menu pictures, receipts): the tablet's file and camera picker.
        v.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                files?.onReceiveValue(null)
                files = cb
                val ok = runCatching { startActivityForResult(params.createIntent(), PICK) }.isSuccess
                if (!ok) files = null
                return ok
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        root.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        cloud = v
        v.loadUrl(url)
        emitLayer(true)
    }

    /** Back to the offline screens (the restaurant runs on the main tablet now). */
    fun showLocal() {
        if (!here) cloudGone(failed = false)
    }

    /** kimem.app's window goes (freeing its memory: 2 GB tablets) and the web app hears why. */
    private fun cloudGone(failed: Boolean, held: Boolean = false) {
        if (here) {
            // This tablet's own Kimem stopped answering (it is starting again): wait for it.
            val c = cloud
            cloud = null
            if (c != null) {
                root.removeView(c)
                c.destroy()
            }
            showStarting()
            waitForKimem()
            return
        }
        val c = cloud
        cloud = null
        if (c != null) {
            CookieManager.getInstance().flush()
            root.removeView(c)
            c.destroy()
        }
        emitLayer(false, failed, held)
    }

    private fun emitLayer(on: Boolean, failed: Boolean = false, held: Boolean = false) {
        emit(JSONObject().put("t", "layer").put("cloud", on).put("failed", failed).put("held", held))
    }

    @Deprecated("Activity result API needs AndroidX Activity; this is a plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == PICK) {
            files?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            files = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    fun keepAwake(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** The web app chose a quiet moment: restart it on the new bundle. */
    fun applyUpdate() {
        if (bundles.pending == 0 || bundles.pending == bundles.serving) return
        bundles.choose()
        web.loadUrl(start)
        armWatchdog()
    }

    fun installApk() {
        if (updater.pendingApk == 0) return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            // Android asks once: "Allow from this source".
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", updater.apkFile)
        startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Before Android 15 the bars have a colour of their own: the app's background. */
    @Suppress("DEPRECATION")
    private fun barColors() {
        window.statusBarColor = BG
        window.navigationBarColor = BG
    }

    /**
     * Status bar stays (time, battery, Wi-Fi) with dark icons; the navigation bar hides until a swipe
     * from the edge, so staff stay in Kimem. (The old flags cleared the dark-icons flag: white clock on
     * a white bar.)
     */
    private fun immersive() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.isAppearanceLightStatusBars = true
        c.isAppearanceLightNavigationBars = true
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.navigationBars())
    }

    override fun onResume() {
        super.onResume()
        onScreen = true
        Alarm.opened(this)
    }

    override fun onPause() {
        onScreen = false
        if (cloud != null) CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    @Deprecated("Back is the web app's: it closes a dialog or goes back a screen; it never leaves Kimem.")
    override fun onBackPressed() {
        // On kimem.app: its pages go back first; at its first page Back shows the offline screens
        // (the tablet's own settings live there), and they say how to get back to kimem.app.
        val c = cloud
        if (c != null) {
            if (c.canGoBack()) c.goBack() else if (!here) cloudGone(failed = false, held = true)
            return
        }
        emit(JSONObject().put("t", "back"))
    }

    override fun onDestroy() {
        discovery.stop()
        nearby.stopAll()
        runCatching { server?.stop(500) }
        runCatching { http?.stop() }
        cloud?.destroy()
        cloud = null
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Kimem"
        const val HOST = "appassets.androidplatform.net"
        /** The app's background (--color-bg in src/app/globals.css). */
        val BG = Color.parseColor("#FAFAF8")
        const val START = "https://$HOST/index.html"
        const val DIRECT = "n:"
        private const val PICK = 42
    }
}
