package app.kimem.tablet

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.content.res.ResourcesCompat
import androidx.webkit.WebViewAssetLoader
import com.google.zxing.client.android.Intents
import com.google.zxing.integration.android.IntentIntegrator
import org.json.JSONObject

/**
 * Kimem on a phone, tablet or the Main. The screen is always kimem.app's own pages, from one of:
 *
 * - **join**: the Main on the restaurant's Wi-Fi (http://<main>:3300), found by NSD or typed in;
 * - **main**: this device runs Kimem itself (LocalServer) and the others join it;
 * - **cloud**: kimem.app over the internet, no Main.
 *
 * Before one is chosen, and after Back at Kimem's first page, the app's own start page (assets/start)
 * asks which. Nothing switches by itself: when the Main stops answering a bar says so and the app
 * keeps looking for it (by its id, so a new address is found too) until it's back.
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var bar: TextView
    private lateinit var discovery: Discovery
    lateinit var updater: Updater
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val assets by lazy { WebViewAssetLoader.Builder().addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this)).build() }
    private var files: ValueCallback<Array<Uri>>? = null
    private var starting: View? = null

    /** The page on screen now (the start page's bridge only answers the start page). */
    @Volatile private var current = ""
    /** Where Kimem's pages come from, or null on the start page. */
    @Volatile private var origin: String? = null
    private var health: Runnable? = null
    private var misses = 0
    private var lost = false
    private var updateReady = false

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Net.init(this)
        Proxy.ensure(this)
        watchNetwork()
        discovery = Discovery(this, ::onDiscovery)
        updater = Updater(this) { main.post { if (!fullBusy) { updateReady = true; showBar() } } }

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        web = WebView(this).apply {
            setBackgroundColor(BG)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setGeolocationEnabled(true)
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.textZoom = 100
            // kimem.app's pages know they're inside the app (no service worker here, see pwa.tsx).
            settings.userAgentString = settings.userAgentString + " KimemApp/" + BuildConfig.VERSION_NAME
            // The Main is plain http on the Wi-Fi; kimem.app is https. Nothing else loads (see allowed()).
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Keep the screen running behind other apps: a new order must still ring.
            if (Build.VERSION.SDK_INT >= 26) setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            overScrollMode = View.OVER_SCROLL_NEVER
            addJavascriptInterface(Shell(), "KimemShell")
            webViewClient = Client()
            // A download of the Kimem app inside Kimem goes to this app's own updater, not to Downloads.
            setDownloadListener { url, _, _, mime, _ ->
                if (mime == "application/vnd.android.package-archive" || url.substringBefore('?').endsWith(".apk")) {
                    if (updater.pendingApk > 0) installApk() else checkUpdateNow()
                }
            }
            webChromeClient = Chrome()
        }
        CookieManager.getInstance().setAcceptCookie(true)
        forgetPhoneLang()

        bar = TextView(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(14), dp(18), dp(14))
            minHeight = dp(52)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            elevation = dp(4).toFloat()
            setOnClickListener { barTapped() }
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(BG)
            addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })
        }
        // Between the system bars, never under them (Android 15 draws apps edge to edge).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            // The navigation strip is hidden but still Android's: a tap there only brings it back. The bar
            // sits above it, or "Tap to…" does nothing (it did on the Galaxy Tab, 7 Dec).
            val nav = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.systemGestures()).bottom
            (bar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = maxOf(0, nav - b.bottom) + dp(20)
                bar.layoutParams = lp
            }
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        barColors()
        immersive()
        devOptions()
        // "Make this the Main" on the small app, and now the full one is installed: it becomes the Main.
        if (!BuildConfig.LITE && prefs.contains("afterFull")) {
            val asked = runCatching { prefs.getLong("afterFull", 0) }.getOrDefault(0)
            prefs.edit().remove("afterFull").apply()
            // Only right after asking (an old, forgotten try never turns a device into the Main).
            if (System.currentTimeMillis() - asked < 24 * 3_600_000L && canBeMain()) {
                prefs.edit().putString("mode", "main").apply()
                LocalServer.choose(this)
            }
        }
        openChosen()
        main.post { openLink(intent); openAlert(intent); openInstall(intent) }
        updater.start()
    }

    /** "A Kimem update is ready" tapped (Updater.notifyReady): straight to installing (or fetch it again if it's gone). */
    private fun openInstall(i: Intent?) {
        if (i?.getBooleanExtra(Updater.INSTALL, false) != true) return
        i.removeExtra(Updater.INSTALL)
        if (updater.pendingApk > 0) installApk() else checkUpdateNow()
    }

    /** A notification tapped (AlertService): its page, on the Kimem the alert came from (the Main or kimem.app). */
    private fun openAlert(i: Intent?) {
        val href = i?.getStringExtra(AlertService.HREF) ?: return
        i.removeExtra(AlertService.HREF)
        val base = AlertService.base(this)
        if (!href.startsWith("/") || href.startsWith("//") || origin != base) return
        open("$base$href")
    }

    /**
     * New orders and alerts with Kimem closed (AlertService): started once someone is signed in here
     * (on the Main, or on kimem.app). Android 13 and later ask once whether Kimem may show notifications.
     */
    private var alertsAt = 0L
    private fun startAlerts() {
        val now = System.currentTimeMillis()
        if (now - alertsAt < 60_000) return
        alertsAt = now
        AlertService.start(this)
        PrintService.start(this)
        Watchdog.arm(this)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("askedNotify", false) && CookieManager.getInstance().getCookie(AlertService.base(this))?.contains("=") == true) {
            prefs.edit().putBoolean("askedNotify", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 43)
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        if (installAfterAllow && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) {
            installAfterAllow = false
            installApk()
        }
        startAlerts()
    }

    // ------------------------------------------------------------------------------------------------
    // Where the pages come from

    private val mode get() = prefs.getString("mode", "") ?: ""

    private fun openChosen() {
        LocalServer.chosen(this) // moves an older app's "runs here" to mode=main
        when (mode) {
            "join" -> openJoin()
            "main" -> openMain()
            "cloud" -> openCloud()
            else -> openStart()
        }
    }

    private fun openStart(resume: Boolean = false, go: String = "") {
        stopHealth()
        hideStarting()
        origin = null
        pageFailed = false
        hideBar()
        discovery.look(false)
        // The start page asks Shell.info() for "Back to …" when Kimem was already running.
        this.resume = resume
        freshHistory = true
        web.loadUrl(if (go.isEmpty()) START else "$START?go=$go")
    }
    private var resume = false

    private fun openJoin() {
        val m = joinOrigin() ?: return openStart()
        // From 1.67 a joined device's pages come through Kimem on the device itself (Proxy): the
        // sign-ins made on the Main's Wi-Fi address come along, once.
        if (!prefs.getBoolean("proxyCookies", false)) {
            mainOrigin()?.let { carryCookies(it, Proxy.ORIGIN) }
            prefs.edit().putBoolean("proxyCookies", true).apply()
        }
        // A fresh start: the search that found it stops, the old "can't reach" bar goes.
        discovery.look(false)
        pageFailed = false
        // The Main only as the backup (kimem.app runs the restaurant): these pages come from kimem.app
        // until the Main takes over. The health check moves between the two (joinTarget).
        origin = if (prefs.getBoolean("mainActive", true)) m else BuildConfig.CLOUD
        // The proxy picks the network for the Main itself (the Wi-Fi, or kimem.app over any internet).
        Net.pagesOnWifi(false)
        keepAwake(tablet())
        open("$origin/app")
        startHealth()
        hideBar()
    }

    /**
     * The Main came back at a new address (its Wi-Fi gave it another one, or it moved to its hotspot):
     * the staff stay signed in. Cookies belong to an address, so before 1.47 everyone on that device had
     * to sign in again.
     */
    /** Cookies from one origin to another; `only`: just these names (a sign-in on the other side is kept). */
    private fun carryCookies(from: String, to: String, only: Set<String>? = null) {
        if (from == to) return
        val cm = CookieManager.getInstance()
        val all = cm.getCookie(from) ?: return
        for (c in all.split(";").map { it.trim() }.filter { it.contains('=') && (only == null || it.substringBefore('=') in only) }) cm.setCookie(to, "$c; Path=/; Max-Age=31536000")
        cm.flush()
    }

    private fun mainOrigin(): String? = prefs.getString("mainHost", null)?.let { Net.base(it, prefs.getInt("mainPort", LocalServer.PORT)) }

    /** A joined device's pages went through kimem.app lately (the Wi-Fi keeps it from the Main). */
    private fun relaying() = mode == "join" && System.currentTimeMillis() - Proxy.relayedAt < 120_000

    /** Where a joined device's pages come from: Kimem on this device, which passes them to the Main (Proxy). */
    private fun joinOrigin(): String? = prefs.getString("mainHost", null)?.let { Proxy.ORIGIN }

    /**
     * Joined: where the pages should come from now. The Main decides, so two places never take orders
     * at once: running the restaurant ("active") → the Main; only the backup → kimem.app, over the
     * phone's own internet (Wi-Fi or mobile data). Can't hear the Main: as it last said.
     * Null: stay where we are.
     */
    private fun joinTarget(o: String, okHere: Boolean): String? {
        val m = joinOrigin() ?: return null
        val cloud = BuildConfig.CLOUD
        val st = if (o == m && !okHere) null else get("$m/api/box/local/status", 3000)?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.optBoolean("box") }
        // Two Mains at the branch (docs/TABLET.md): this one is the spare now. Follow the one running
        // the restaurant, on this Wi-Fi, by itself; staff sign in once there.
        if (st != null && st.optString("mode") != "active") {
            val other = st.optJSONObject("main")
            val at = other?.let { reachableMain(it) }
            if (other != null && at != null) {
                prefs.edit().putString("mainHost", at.first).putInt("mainPort", at.second).putString("mainId", other.optString("id")).putBoolean("mainActive", true).apply()
                if (o == m) main.post { tell("Kimem moved to the restaurant's other Main tablet. Sign in again if asked."); reloadPage() }
                return m
            }
        }
        if (st != null) prefs.edit().putBoolean("mainActive", st.optString("mode") == "active").apply()
        val active = prefs.getBoolean("mainActive", true)
        return when {
            // The Main can't be reached and kimem.app runs the branch meanwhile (the Main has been silent
            // 3 minutes: a power cut took the router, the Main has no internet): work there until the
            // Main is back, instead of waiting for it.
            st == null && Proxy.covered() && ((o == cloud && okHere) || get("$cloud/api/ready", 4000) != null) -> cloud
            active -> m
            o == cloud && okHere -> cloud
            get("$cloud/api/ready", 4000) != null -> cloud
            // kimem.app is gone and the Main is still only the backup: it takes over within about two
            // minutes; meanwhile the Main's pages say so.
            else -> m
        }
    }

    /**
     * The branch's running Main, from what kimem.app told the spare ({ id, addresses, port }): the
     * first address that answers as that Main, running the restaurant. Null: not reachable now.
     */
    private fun reachableMain(m: JSONObject): Pair<String, Int>? {
        val id = m.optString("id")
        val port = m.optInt("port", LocalServer.PORT)
        val list = m.optJSONArray("addresses") ?: return null
        val mine = Discovery.localAddresses().toSet()
        for (i in 0 until list.length()) {
            val host = list.optString(i)
            if (host.isEmpty() || host in mine) continue
            val st = get("${Net.base(host, port)}/api/box/local/status", 2500)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
            if (st.optBoolean("box") && st.optString("mode") == "active" && (id.isEmpty() || st.optString("boxId") == id)) return host to port
        }
        return null
    }

    /** Checks in a row that the running Main couldn't be reached, while this tablet is the spare. */
    private var spareMisses = 0

    /**
     * Two Mains (docs/TABLET.md): while this tablet is the spare, its screen shows the running Main's
     * pages (through Proxy, like a joined device), so it works like any other tablet; when it runs the
     * restaurant again, its own. Kimem keeps running here either way (a full copy, ready to swap).
     * Null: stay where we are.
     */
    private fun mainTarget(o: String): String? {
        val local = LocalServer.ORIGIN
        val st = get("$local/api/box/local/status", 3000)?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.optBoolean("box") && it.optBoolean("paired") } ?: return null
        val spare = st.optString("duty") == "spare" && st.optString("mode") != "active" && st.optString("mode") != "activating"
        if (!spare) {
            spareMisses = 0
            return local
        }
        val other = st.optJSONObject("main")
        val at = other?.let { reachableMain(it) }
        if (other == null || at == null) {
            // A blip isn't a reason to change screens: back to this tablet's own pages after ~30 s.
            if (o == local) return null
            return if (++spareMisses >= 4) local else null
        }
        spareMisses = 0
        prefs.edit().putString("mainHost", at.first).putInt("mainPort", at.second).putString("mainId", other.optString("id")).apply()
        return Proxy.ORIGIN
    }

    /** A Main tablet moving between its own pages and the running Main's (it became the spare, or the Main again). */
    private fun mainUse(to: String) {
        val from = origin
        val path = from?.takeIf { current.startsWith(it) }?.let { current.removePrefix(it) }?.takeIf { it.startsWith("/app") } ?: "/app"
        // The tablet's "shared" setting (kimem_device) lives in its cookies: it comes along both ways.
        if (from != null && from != to) carryCookies(from, to, setOf("kimem_device", "kimem-lang"))
        origin = to
        misses = 0
        lost = false
        hideBar()
        rememberLang()
        if (from != null && from != to) tell(if (to == Proxy.ORIGIN) "This tablet is the spare now. It shows the Main's screens; sign in again if asked." else "This tablet is the Main now.")
        open(to + path)
    }

    /** On kimem.app because it covered for a silent Main (says "The Main is back" when it returns). */
    private var coveredBefore = false

    /** Same page, from the other place (both have the same pages; staff sign in once on each). */
    private fun joinUse(to: String) {
        val from = origin
        val path = from?.takeIf { current.startsWith(it) }?.let { current.removePrefix(it) }?.takeIf { it.startsWith("/app") } ?: "/app"
        origin = to
        Net.pagesOnWifi(false)
        misses = 0
        if (lost) {
            lost = false
            discovery.look(false)
        }
        hideBar()
        // Say it in plain words: staff see the screen change and need to know nothing is wrong.
        // The language comes along: open() puts this device's language on the other place too.
        rememberLang()
        if (from != null && from != to) tell(when {
            to == BuildConfig.CLOUD && Proxy.covered() -> "Can't reach the Main. Working on kimem.app for now; nothing is lost."
            to == BuildConfig.CLOUD -> "Internet is back. Working on kimem.app again."
            prefs.getBoolean("mainActive", true) && !Proxy.covered() && from == BuildConfig.CLOUD && coveredBefore -> "The Main is back. Working on it again."
            else -> "No internet. Working on the restaurant's Main tablet now; nothing is lost."
        })
        coveredBefore = to == BuildConfig.CLOUD && Proxy.covered()
        open(to + path)
    }

    /**
     * A Main must keep answering with its screen off. Android's battery saver may still put it to sleep
     * unless Kimem is allowed to run in the background: Android asks once ("Let app always run in
     * background?"), never again after a yes.
     */
    @android.annotation.SuppressLint("BatteryLife")
    private fun alwaysOn() {
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
        }
    }

    private fun openMain() {
        if (!LocalServer.available(this)) return openStart()
        origin = LocalServer.ORIGIN
        Net.pagesOnWifi(false)
        keepAwake(true)
        LocalServer.start(this)
        // Also calls out "Kimem is here" on the Wi-Fi once Kimem is paired (KeepAliveService.announce).
        KeepAliveService.start(this)
        alwaysOn()
        showStarting()
        val opening = ++mainOpens
        Thread {
            // Normally seconds (the first start unpacks Kimem: up to a minute or so). Past 90 s the page is
            // opened anyway: it fails, and the bar says "starting again" while the health check waits.
            val until = System.currentTimeMillis() + 90_000
            while (!isDestroyed && !LocalServer.answers() && System.currentTimeMillis() < until) Thread.sleep(500)
            main.post {
                // Left for the start page (Back) or opened again meanwhile: nothing to do here.
                if (isDestroyed || mode != "main" || opening != mainOpens || origin != LocalServer.ORIGIN) return@post
                hideStarting()
                open("${LocalServer.ORIGIN}/${if (intent?.getBooleanExtra(KeepAliveService.OPEN_BOX, false) == true) "box" else "app"}")
                startHealth()
            }
        }.start()
    }
    private var mainOpens = 0

    /**
     * Leaving the Main stops Kimem here and every other device loses it: asked first, in plain words.
     * (On 9 Dec the A32, the restaurant's Main, was switched to Join by one tap on its own name.)
     */
    private fun confirmLeaveMain(go: () -> Unit, cancel: () -> Unit = {}) {
        if (mode != "main") return go()
        android.app.AlertDialog.Builder(this)
            .setTitle(s("Stop the Main on this device?"))
            .setMessage(s("The other phones and tablets work through this device. If you change it, they stop working until a device is made the Main again."))
            .setPositiveButton(s("Keep it the Main")) { _, _ -> cancel() }
            .setNegativeButton(s("Stop the Main")) { _, _ -> go() }
            .setOnCancelListener { cancel() }
            .show()
    }

    /** No longer the Main: Kimem here, its notification and its call on the Wi-Fi all stop. */
    private fun leaveMain() {
        LocalServer.stop()
        KeepAliveService.stop(this)
    }

    private fun openCloud() {
        stopHealth()
        Net.pagesOnWifi(false)
        origin = BuildConfig.CLOUD
        keepAwake(tablet())
        open("${BuildConfig.CLOUD}/app")
        // Watched like the Main: before 1.49 nothing did, and a page lost to a Wi-Fi switch stayed a spinner.
        startHealth()
    }

    /**
     * Opens one of Kimem's pages in this device's language: one just tapped on the start page, else the
     * one this device last had in Kimem (it follows the device to the Main, kimem.app and back), else
     * none, so the branch's own language shows. Before 1.70 the phone's language (English) was written
     * wherever Kimem had none yet: new devices showed English at an Amharic branch, and devices changed
     * language after an update or a move between the Main and kimem.app (12 Dec, Goro).
     */
    private fun open(url: String) {
        val o = origin ?: return web.loadUrl(url)
        val picked = prefs.getBoolean("langPicked", false)
        val want = (if (picked) prefs.getString("lang", "") else prefs.getString("kimemLang", "")) ?: ""
        if (want in KIMEM_LANGS && langAt(o) != want) {
            CookieManager.getInstance().setCookie(o, "kimem-lang=$want; Path=/; Max-Age=31536000")
            CookieManager.getInstance().flush()
        }
        if (picked) prefs.edit().putBoolean("langPicked", false).putString("kimemLang", want).apply()
        lastGood = null
        freshHistory = true
        web.loadUrl(url)
    }

    /**
     * A new start (start page, Join, Main, kimem.app): once its first page loads, Back forgets what came
     * before. Without it Back walked into the old connection's pages (a Main that is gone showed its
     * cached sign-in page, or Android's "Web page not available").
     */
    private var freshHistory = false

    /** The last of Kimem's pages that loaded, to go back to when the Main answers again. */
    private var lastGood: String? = null

    // ------------------------------------------------------------------------------------------------
    // Is the Main there?

    private fun startHealth() {
        stopHealth()
        misses = 0
        val r = object : Runnable {
            override fun run() {
                val o = origin ?: return
                Thread {
                    if (mode == "join") Net.pagesOnWifi(false)
                    val ok = get("$o/api/ready", 4000) != null
                    val to = if (mode == "join") joinTarget(o, ok) else if (mode == "main") mainTarget(o) else null
                    val lan = mode != "main" || Discovery.localAddresses().isNotEmpty()
                    main.post {
                        if (origin != o) return@post
                        if (to != null && to != o) return@post if (mode == "main") mainUse(to) else joinUse(to)
                        if (noLan == lan) {
                            noLan = !lan
                            if (noLan) showBar() else hideBar()
                        }
                        healthResult(ok)
                        // Still lost: the words follow the Wi-Fi (off it, back on it).
                        if (lost) showBar()
                        if (waitingShown) updateWaiting()
                    }
                }.start()
                main.postDelayed(this, if (lost || misses > 0) 3000 else 8000)
            }
        }
        health = r
        main.postDelayed(r, 4000)
    }

    /** Look now instead of at the next beat (a page failed, the Wi-Fi changed). */
    private fun checkNow() {
        val r = health ?: return
        main.removeCallbacks(r)
        main.post(r)
    }

    /**
     * The Wi-Fi changed: the router went, the Main's hotspot came, the internet came back. Act at once,
     * as if the app had just been opened: the pages follow the new network, the search for the Main
     * starts again from scratch on it, and the health check runs now rather than in 8 s. Before 1.43
     * the app kept looking on the old network until it was closed and opened again.
     */
    private val netChanged = Runnable {
        if (isDestroyed) return@Runnable
        if (mode == "join") {
            Net.pagesOnWifi(false)
            // Connections opened on the old network would hold the screen until they time out.
            Thread { Proxy.networkChanged() }.start()
        }
        apart = false
        guessApart = false
        discovery.restart()
        if (current.startsWith(START_ORIGIN)) sendWifi()
        if (lost || pageFailed) showBar()
        checkNow()
    }

    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        private fun changed() {
            // Android reports a switch as several events in a row: act once they settle.
            main.removeCallbacks(netChanged)
            main.postDelayed(netChanged, 1200)
        }
        override fun onAvailable(network: android.net.Network) = changed()
        override fun onLost(network: android.net.Network) = changed()
        override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
            // Only "has internet now / not anymore", not every signal-strength change.
            val v = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated[network] != v) {
                validated[network] = v
                changed()
            }
        }
        override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) = changed()
    }
    private val validated = java.util.concurrent.ConcurrentHashMap<android.net.Network, Boolean>()

    private fun watchNetwork() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val req = android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, netCallback) }
    }

    private fun stopHealth() {
        health?.let { main.removeCallbacks(it) }
        health = null
        lost = false
    }

    private fun healthResult(ok: Boolean) {
        if (ok) {
            misses = 0
            apart = false
            guessApart = false
            if (lost) {
                lost = false
                discovery.look(false)
                hideBar()
            }
            // The page failed while the connection was away, even for a moment: load it again where it
            // was. (Before 1.49 only after two missed checks, so a Wi-Fi switch of a few seconds left
            // the spinner up until the app was closed.)
            if (pageFailed) reloadPage()
            return
        }
        misses++
        // Still stuck on Wi-Fi: do by itself what staff did by hand (Wi-Fi off and on, close and open
        // the app). After ~45 s every connection and the search start again from scratch; after ~2
        // minutes the screen starts again too, as if the app had just been opened.
        if (mode == "join" && !offWifi()) {
            if (misses == 15) {
                Thread { Proxy.networkChanged() }.start()
                discovery.restart()
                reloadPage()
            }
            if (misses == 40) {
                misses = 0
                recreate()
                return
            }
        }
        if (misses >= 2 && !lost) {
            lost = true
            showBar()
            // A Main that came back on another address: look for it by its id.
            if (mode == "join") discovery.look(true)
        }
        // The Main's address is on this very Wi-Fi and still nothing answers after ~30 s: the router
        // keeps devices apart (on 10 Dec "Zuuuu" passed the tablet's call to the Main but never the
        // Main's answer back, and blocked its announcements too, so "blocked" never came). Say so and
        // offer the Main's hotspot, instead of "Looking for it…" forever.
        // Only a guess: a Main that is simply off looks the same. Said as "check it's on, else the hotspot".
        if (mode == "join" && misses >= 4 && !apart && !guessApart && !offWifi() && origin != BuildConfig.CLOUD && sameWifi()) {
            guessApart = true
            showBar()
        }
    }

    /** The Main's last address is on this device's own Wi-Fi (the same x.y.z.* network). */
    private fun sameWifi(): Boolean {
        val m = prefs.getString("mainHost", null) ?: return false
        val net = m.substringBeforeLast('.', "")
        return net.isNotEmpty() && Discovery.localAddresses().any { it.substringBeforeLast('.') == net }
    }

    private var pageFailed = false

    /** The page again, where it was. */
    private fun reloadPage() {
        val o = origin ?: return
        // Not in a tight loop when the place answers but the page keeps failing: the next check tries again.
        val now = System.currentTimeMillis()
        if (now - lastReload < 3000) return
        lastReload = now
        pageFailed = false
        web.loadUrl(lastGood ?: "$o/app")
    }

    private var lastReload = 0L

    /** "Try again" (the waiting screen's button, the bar): now, not at the next check. */
    private fun retryNow() {
        if (origin == null) return openChosen()
        if (mode == "join") discovery.look(true)
        reloadPage()
        if (health == null) startHealth()
        checkNow()
    }
    /** Discovery heard the Main on this Wi-Fi but could never reach it (the router keeps devices apart). */
    private var apart = false
    /** The Main's address is on this Wi-Fi and nothing answers for ~30 s: off, or the router keeps devices apart. */
    private var guessApart = false
    /** The Main has no Wi-Fi and no hotspot: nobody can reach it. */
    private var noLan = false

    private fun onDiscovery(e: JSONObject) {
        // To the start page (its list), and while lost: the same Main at a new address.
        val js = "window.__shell&&window.__shell(${JSONObject.quote(e.toString())})"
        main.post {
            if (isDestroyed) return@post
            if (current.startsWith(START_ORIGIN)) web.evaluateJavascript(js, null)
            // The Main is on this Wi-Fi but the router won't pass traffic between devices: say so.
            if (e.optString("t") == "blocked") {
                apart = true
                if (lost) showBar()
            }
            if (lost && mode == "join" && e.optString("t") == "found") {
                val id = prefs.getString("mainId", "") ?: ""
                val hubs = e.optJSONArray("hubs") ?: return@post
                for (i in 0 until hubs.length()) {
                    val h = hubs.getJSONObject(i)
                    // The same Main at a new address: by its id, or by "org · branch". The name matters
                    // too: a Main that updated Kimem goes from a stand-in id to its real box id.
                    val name = prefs.getString("mainName", "") ?: ""
                    val same = (id.isNotEmpty() && h.optString("id") == id) || (name.isNotEmpty() && h.optString("name") == name)
                    if (same && h.optString("host") != prefs.getString("mainHost", "")) {
                        val old = mainOrigin()
                        val new = Net.base(h.getString("host"), h.optInt("port", LocalServer.PORT))
                        if (old != null) carryCookies(old, new)
                        prefs.edit().putString("mainHost", h.getString("host")).putInt("mainPort", h.optInt("port", LocalServer.PORT))
                            .putString("mainId", h.optString("id").ifBlank { id }).apply()
                        openJoin()
                        return@post
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // The bar at the bottom: the Main is gone, or an update is ready. Never covers a whole page.

    /** A few seconds of "what just happened" after the app moved between kimem.app and the Main. */
    private var notice: Pair<String, Long>? = null

    private fun tell(en: String) {
        notice = en to System.currentTimeMillis() + 7000
        showBar()
        main.postDelayed({ if ((notice?.second ?: 0) <= System.currentTimeMillis()) { notice = null; hideBar() } }, 7100)
    }

    private fun showBar() {
        // The full "can't connect" screen already says it, with its buttons: no second red strip under it.
        if (waitingShown) {
            updateWaiting()
            bar.visibility = View.GONE
            return
        }
        // The start page says where the device stands itself (its Wi-Fi line, the search).
        if (current.startsWith(START_ORIGIN) && !updateReady) {
            bar.visibility = View.GONE
            return
        }
        val n = notice?.takeIf { it.second > System.currentTimeMillis() }
        val (text, fg, bg) = when {
            n != null && !lost -> Triple(s(n.first), INK, ACCENT_SOFT)
            lost && mode == "main" -> Triple(s("Kimem on this device is starting again…"), INK, WARN_SOFT)
            lost && mode == "cloud" && !offWifi() -> Triple(s("No internet. Kimem opens again by itself when it's back. Tap to try now."), BAD, BAD_SOFT)
            lost && mode == "join" && origin == BuildConfig.CLOUD && !offWifi() -> Triple(s("No internet. Looking for the restaurant's Main tablet… If the Wi-Fi is off, tap here and join the Main's hotspot."), BAD, BAD_SOFT)
            lost && offWifi() -> Triple(s("This device isn't on Wi-Fi. Tap here, then join the restaurant's Wi-Fi or the Main's hotspot."), BAD, BAD_SOFT)
            lost -> Triple(s("Can't reach the Main. Looking for it… Tap to try now."), BAD, BAD_SOFT)
            noLan && mode == "main" -> Triple(s("No Wi-Fi: the other devices can't reach this Main. Tap to turn on its hotspot."), INK, WARN_SOFT)
            updateReady -> Triple(s("A Kimem update is ready. Tap to install."), ACCENT, ACCENT_SOFT)
            else -> return hideBar()
        }
        bar.text = text
        // Kimem's own letters, not the phone's (Samsung phones may have a handwriting font set).
        bar.typeface = runCatching { ResourcesCompat.getFont(this, if (barLang() in listOf("am", "ti")) R.font.noto_ethiopic else R.font.geist) }.getOrNull()
        bar.setTextColor(fg)
        bar.background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(bg) }
        bar.visibility = View.VISIBLE
    }

    private fun hideBar() {
        if (notice?.let { it.second > System.currentTimeMillis() } == true && !lost) return showBar()
        if ((updateReady || noLan) && !lost) return showBar()
        bar.visibility = View.GONE
    }

    private fun barTapped() {
        when {
            // Off Wi-Fi is the one thing only a person can fix. A Main that doesn't answer is Kimem's job:
            // it keeps trying over the Wi-Fi and through kimem.app (Proxy), so a tap just tries again now.
            lost && mode != "main" && offWifi() -> openWifi()
            // Try again now, on the spot. (Before 1.49 this opened "Find the Main", one more searching
            // screen staff didn't know how to leave.) Finding a Main at a new address is automatic.
            lost && mode != "main" -> { bar.text = s("Trying again…"); retryNow() }
            noLan && mode == "main" -> openHotspot()
            updateReady && !lost -> installApk()
            pageFailed -> retryNow()
        }
    }

    /**
     * The Wi-Fi went (the router lost power): the others can still reach this Main through its own
     * hotspot. Android lets no app switch it on, so this opens the switch. Staff phones that saved the
     * hotspot once at setup move to it by themselves and find the Main (Discovery's search).
     */
    /** No Wi-Fi network at all on this device (not on the router, not on the Main's hotspot). */
    private fun offWifi() = Discovery.localAddresses().isEmpty()

    /** Android's Wi-Fi list (a panel over Kimem on Android 10+). Back returns here and the search goes on. */
    private fun openWifi() {
        val tries = listOfNotNull(
            if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else null,
            Intent(Settings.ACTION_WIFI_SETTINGS),
        )
        for (i in tries) if (runCatching { startActivity(i) }.isSuccess) return
    }

    private fun openHotspot() {
        val tries = listOf(
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent().setClassName("com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
        for (i in tries) if (runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }

    /** The bar's words, in the language the device is set to (the pages have their own). */
    private fun s(en: String): String = BAR[barLang()]?.get(en) ?: en

    /** The "can't connect" screen is up (not one of Kimem's pages). */
    private var waitingShown = false
    /** The page now loading has shown something (its first paint), or ended. */
    private var painted = true

    /**
     * A page from a Main that went silent: Android waits about 20 s before it gives up, and the screen
     * stays white all that time (Summit, 11 Dec, when the Main dropped off the Wi-Fi). After 5 s with
     * nothing on screen, one quick look: no answer, and the waiting screen says so at once.
     */
    private val slowPage = Runnable {
        val o = origin ?: return@Runnable
        if (painted || waitingShown || !current.startsWith(o)) return@Runnable
        Thread {
            // Through kimem.app (Proxy) pages take a few seconds longer: that isn't the Main gone.
            val ok = get("$o/api/ready", if (relaying()) 8000 else 2500) != null
            main.post {
                if (ok || painted || waitingShown || origin != o) return@post
                showWaiting(web)
                misses = 1
                healthResult(false)
            }
        }.start()
    }

    private fun showWaiting(view: WebView) {
        pageFailed = true
        waitingShown = true
        bar.visibility = View.GONE
        view.loadDataWithBaseURL(null, waiting(), "text/html", "utf-8", null)
    }

    /**
     * Shown instead of a page that couldn't load, until it answers again: what's wrong in plain words,
     * what to do about it (Wi-Fi settings, Try again, kimem.app when it can help), and always a way out
     * to the start page. Kept current while it's up (updateWaiting). Before 1.55 a near-blank page with
     * a red strip under it, and Back looped onto the failed page again.
     */
    private fun waiting(): String {
        val ethiopic = barLang() in listOf("am", "ti")
        val font = if (ethiopic) "'Noto Sans Ethiopic',sans-serif" else "sans-serif"
        return "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'><style>" +
            "html,body{margin:0;height:100%;background:#fafaf8;color:#181816;font:16px/1.45 $font}" +
            "main{position:fixed;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:14px;padding:24px;text-align:center}" +
            ".s{width:22px;height:22px;border-radius:50%;border:2px solid #d6d3cc;border-top-color:#1f6f54;animation:s .8s linear infinite;margin-bottom:6px}" +
            "@keyframes s{to{transform:rotate(360deg)}}h1{margin:0;font-size:21px;line-height:1.3;font-weight:650;max-width:340px}" +
            "p{margin:0;max-width:340px;color:#5c5a54}p.n{font-size:13px;color:#8a877f}" +
            "a.b,a.c{display:block;box-sizing:border-box;width:100%;max-width:300px;padding:13px 20px;border-radius:12px;text-decoration:none;font-weight:600}" +
            "a.b{background:#181816;color:#fff;margin-top:8px}a.c{background:#fff;color:#181816;border:1px solid #d6d3cc}" +
            "a.l{color:#1f6f54;font-size:15px;margin-top:6px}</style><main id=m>${waitBody()}</main>"
    }

    private fun waitBody(): String {
        fun h(x: String) = android.text.TextUtils.htmlEncode(s(x))
        val internet = Net.internet() != null
        val retry = "Try again" to RETRY
        val wifi = "Open Wi-Fi settings" to WIFI
        // kimem.app only helps while it runs the restaurant (the Main is the backup); otherwise it would
        // hand the device straight back to the Main it can't reach.
        val cloud = ("Use kimem.app instead" to CLOUDGO).takeIf { internet && mode == "join" && !prefs.getBoolean("mainActive", true) }
        val (title, detail, buttons) = when {
            mode == "main" -> Triple("Kimem on this device is starting…", "It opens by itself in a few seconds.", listOf(retry))
            mode == "join" && offWifi() -> Triple("This device isn't on Wi-Fi", "The Main is reached over the restaurant's Wi-Fi or the Main's hotspot. Join one of them and Kimem opens by itself.", listOfNotNull(wifi, retry, cloud))
            mode == "join" && lost -> Triple("Can't reach the Main", "Check that the Main is on and on the same Wi-Fi as this device. Kimem keeps looking and opens by itself when it answers.", listOfNotNull(retry, wifi, cloud))
            mode == "cloud" && !internet -> Triple("No internet", "Kimem opens again by itself when the internet is back.", listOf(wifi, retry))
            mode == "cloud" && lost -> Triple("kimem.app isn't answering", "It's usually back within a minute. This page opens by itself.", listOf(retry))
            else -> Triple("Connecting…", "This page opens by itself when the connection is back.", listOf(retry))
        }
        val b = buttons.mapIndexed { i, (label, href) -> "<a class=${if (i == 0) "b" else "c"} href='$href'>${h(label)}</a>" }.joinToString("")
        return "<div class=s></div><h1>${h(title)}</h1><p>${h(detail)}</p>$b" +
            "<a class=l href='$CHOOSE'>${h("Change how this device connects")}</a>" +
            "<p class=n>${h("Trying again by itself every few seconds.")}</p>"
    }

    /** The screen follows what's going on (Wi-Fi off, then on; the Main found but not answering). */
    private fun updateWaiting() {
        if (!waitingShown) return
        web.evaluateJavascript("(function(m){if(m)m.innerHTML=${JSONObject.quote(waitBody())}})(document.getElementById('m'))", null)
    }

    private val KIMEM_LANGS = listOf("en", "am", "om", "ti")

    private fun langAt(o: String): String? =
        CookieManager.getInstance().getCookie(o)?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("kimem-lang=") }?.substringAfter("=")

    /** The language Kimem shows on this device, remembered for the other places its pages come from. */
    private fun rememberLang() {
        val o = origin ?: return
        if (!current.startsWith(o)) return
        val l = langAt(o) ?: return
        if (l in KIMEM_LANGS && l != prefs.getString("kimemLang", "")) prefs.edit().putString("kimemLang", l).apply()
    }

    /**
     * Once, on 1.70: an English that only came from the phone's language (written by the app before 1.70,
     * never picked) goes, so the branch's language shows. Someone who really wanted English picks it once more.
     */
    private fun forgetPhoneLang() {
        if (prefs.getBoolean("langFix170", false)) return
        val cm = CookieManager.getInstance()
        if (prefs.getString("lang", "") == "en") {
            for (o in listOfNotNull(BuildConfig.CLOUD, Proxy.ORIGIN, LocalServer.ORIGIN, mainOrigin())) {
                if (langAt(o) == "en") cm.setCookie(o, "kimem-lang=; Path=/; Max-Age=0")
            }
            cm.flush()
        }
        prefs.edit().putBoolean("langFix170", true).apply()
    }

    private fun barLang(): String {
        val fromKimem = origin?.let { CookieManager.getInstance().getCookie(it) }
            ?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("kimem-lang=") }?.substringAfter("=")
        return fromKimem ?: prefs.getString("kimemLang", "")?.ifEmpty { null } ?: prefs.getString("lang", "")?.ifEmpty { null } ?: resources.configuration.locales[0].language
    }

    // ------------------------------------------------------------------------------------------------
    // The start page's bridge

    private val btFound = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    /** Pairing in progress: which PIN was tried (0 = 0000, 1 = 1234). */
    private val btPins = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var btScanning = false
    private val wifiFound = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    @Volatile private var wifiScanning = false
    private var btReceiver: android.content.BroadcastReceiver? = null

    @SuppressLint("MissingPermission")
    private fun btSeen(d: android.bluetooth.BluetoothDevice) {
        val name = runCatching { d.name }.getOrNull() ?: ""
        val major = runCatching { d.bluetoothClass?.majorDeviceClass }.getOrNull()
        val printer = major == android.bluetooth.BluetoothClass.Device.Major.IMAGING || Regex("print|pos|xp-|rpp|mtp|thermal|yps|bt-?p", RegexOption.IGNORE_CASE).containsMatchIn(name)
        // Unnamed phones, headphones, TVs: only printers and named devices are worth showing.
        if (name.isEmpty() && !printer) return
        if (!printer && major != null && major != android.bluetooth.BluetoothClass.Device.Major.UNCATEGORIZED && major != android.bluetooth.BluetoothClass.Device.Major.MISC) return
        btFound[d.address] = JSONObject().put("name", name).put("address", d.address).put("printer", printer).put("paired", d.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED)
    }

    @SuppressLint("MissingPermission")
    private fun listenBluetooth() {
        if (btReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d: android.bluetooth.BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                when (i.action) {
                    android.bluetooth.BluetoothDevice.ACTION_FOUND -> d?.let { btSeen(it) }
                    android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> btScanning = false
                    android.bluetooth.BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                        // Receipt printers use a fixed PIN: 0000 on most, 1234 on the rest.
                        if (d != null && btPins.containsKey(d.address) && i.getIntExtra(android.bluetooth.BluetoothDevice.EXTRA_PAIRING_VARIANT, -1) == android.bluetooth.BluetoothDevice.PAIRING_VARIANT_PIN) {
                            runCatching { d.setPin((if ((btPins[d.address] ?: 0) == 0) "0000" else "1234").toByteArray()) }
                        }
                    }
                    android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        if (d == null || !btPins.containsKey(d.address)) return
                        val now = i.getIntExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, -1)
                        val before = i.getIntExtra(android.bluetooth.BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                        if (now == android.bluetooth.BluetoothDevice.BOND_BONDED) {
                            btPins.remove(d.address)
                            btSeen(d)
                        } else if (now == android.bluetooth.BluetoothDevice.BOND_NONE && before == android.bluetooth.BluetoothDevice.BOND_BONDING) {
                            // 0000 didn't work: try 1234 once, then give up (the page says so).
                            if ((btPins[d.address] ?: 0) == 0) {
                                btPins[d.address] = 1
                                main.postDelayed({ runCatching { d.createBond() } }, 600)
                            } else btPins.remove(d.address)
                        }
                    }
                }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(android.bluetooth.BluetoothDevice.ACTION_FOUND)
            addAction(android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(android.bluetooth.BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
        btReceiver = r
    }

    inner class Shell {
        private fun ok() = current.startsWith(START_ORIGIN)

        /**
         * Bluetooth printers paired with this device, for an `app` printer in Settings → Receipts &
         * printers (src/components/settings/app-printer.tsx). Asks for the Bluetooth permission first.
         */
        @android.webkit.JavascriptInterface
        @SuppressLint("MissingPermission")
        fun printerList(): String {
            if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                main.post { requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), BT_ASK) }
                return JSONObject().put("ok", false).put("why", "permission").toString()
            }
            val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                ?: return JSONObject().put("ok", false).put("why", "no_bluetooth").toString()
            if (!bt.isEnabled) {
                main.post { runCatching { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) } }
                return JSONObject().put("ok", false).put("why", "bluetooth_off").toString()
            }
            val list = org.json.JSONArray()
            for (d in runCatching { bt.bondedDevices }.getOrDefault(emptySet())) list.put(JSONObject().put("name", d.name ?: "").put("address", d.address))
            return JSONObject().put("ok", true).put("devices", list).toString()
        }

        /**
         * "Find Bluetooth printers": looks for printers nearby (about 12 s), the paired ones included,
         * so nobody has to go to Android's Bluetooth settings. Results come from [printerFound].
         */
        @android.webkit.JavascriptInterface
        @SuppressLint("MissingPermission")
        fun printerScan(): String {
            val need = if (Build.VERSION.SDK_INT >= 31) arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
            val missing = need.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) {
                main.post { requestPermissions(missing.toTypedArray(), BT_ASK) }
                return JSONObject().put("ok", false).put("why", "permission").toString()
            }
            val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                ?: return JSONObject().put("ok", false).put("why", "no_bluetooth").toString()
            if (!bt.isEnabled) {
                main.post { runCatching { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) } }
                return JSONObject().put("ok", false).put("why", "bluetooth_off").toString()
            }
            listenBluetooth()
            btFound.clear()
            for (d in runCatching { bt.bondedDevices }.getOrDefault(emptySet())) btSeen(d)
            runCatching { bt.cancelDiscovery() }
            btScanning = runCatching { bt.startDiscovery() }.getOrDefault(false)
            return JSONObject().put("ok", true).toString()
        }

        /**
         * "Find Wi-Fi printers": this phone tries every address on its Wi-Fi for a receipt printer
         * (port 9100), about 5 s. Works with no Main; results from [printerWifiFound].
         */
        @android.webkit.JavascriptInterface
        fun printerWifiScan(): String {
            if (wifiScanning) return JSONObject().put("ok", true).toString()
            val mine = runCatching { java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()) }.getOrDefault(emptyList())
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .flatMap { java.util.Collections.list(it.inetAddresses) }
                .filterIsInstance<java.net.Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .map { it.hostAddress ?: "" }
                .filter { it.isNotEmpty() }
            if (mine.isEmpty()) return JSONObject().put("ok", false).put("why", "no_wifi").toString()
            wifiFound.clear()
            wifiScanning = true
            Thread {
                val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
                for (base in mine.map { it.substringBeforeLast('.') }.distinct()) for (i in 1..254) {
                    val ip = "$base.$i"
                    if (ip in mine) continue
                    pool.submit {
                        runCatching {
                            java.net.Socket().use { it.connect(java.net.InetSocketAddress(ip, 9100), 700) }
                            wifiFound[ip] = JSONObject().put("name", ip).put("address", ip).put("printer", true).put("paired", true)
                        }
                    }
                }
                pool.shutdown()
                runCatching { pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) }
                wifiScanning = false
            }.start()
            return JSONObject().put("ok", true).put("wifi", org.json.JSONArray(mine.map { it.substringBeforeLast('.') + ".x" }.distinct())).toString()
        }

        @android.webkit.JavascriptInterface
        fun printerWifiFound(): String = JSONObject().put("scanning", wifiScanning).put("devices", org.json.JSONArray(wifiFound.values.sortedBy { it.optString("address") })).toString()

        /** What the scan found so far: printers first, and whether it's still looking. */
        @android.webkit.JavascriptInterface
        fun printerFound(): String {
            val list = btFound.values.sortedWith(compareByDescending<JSONObject> { it.optBoolean("printer") }.thenByDescending { it.optBoolean("paired") }.thenBy { it.optString("name") })
            return JSONObject().put("scanning", btScanning).put("devices", org.json.JSONArray(list)).toString()
        }

        /** Pair with a printer from the scan, in the app. The PIN (0000, then 1234) is given by itself. */
        @android.webkit.JavascriptInterface
        @SuppressLint("MissingPermission")
        fun printerPair(address: String): String {
            val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return "no_bluetooth"
            val d = runCatching { bt.getRemoteDevice(address) }.getOrNull() ?: return "bad"
            if (d.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED) return "paired"
            listenBluetooth()
            runCatching { bt.cancelDiscovery() }
            btPins[address] = 0
            return if (runCatching { d.createBond() }.getOrDefault(false)) "pairing" else "failed"
        }

        /** "paired", "pairing" or "none" for one printer. */
        @android.webkit.JavascriptInterface
        @SuppressLint("MissingPermission")
        fun printerBond(address: String): String {
            val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return "none"
            return when (runCatching { bt.getRemoteDevice(address).bondState }.getOrDefault(0)) {
                android.bluetooth.BluetoothDevice.BOND_BONDED -> "paired"
                android.bluetooth.BluetoothDevice.BOND_BONDING -> "pairing"
                else -> if (btPins.containsKey(address)) "pairing" else "none"
            }
        }

        /** This device prints for that printer from now on (also with the screen off, after a restart). */
        @android.webkit.JavascriptInterface
        fun printerAttach(json: String): String {
            val p = runCatching { JSONObject(json) }.getOrNull() ?: return "bad"
            if (!p.optString("printerId").matches(Regex("[0-9a-f-]{36}")) || p.optString("address").isEmpty()) return "bad"
            PrintService.attach(this@MainActivity, p.put("origin", AlertService.base(this@MainActivity)))
            return "ok"
        }

        @android.webkit.JavascriptInterface
        fun printerAttached(): String = org.json.JSONArray(PrintService.attached(this@MainActivity)).toString()

        @android.webkit.JavascriptInterface
        fun printerDetach(printerId: String) {
            PrintService.detach(this@MainActivity, printerId)
        }

        /** kimem.app's Notifications panel: "on" when this app may show alerts (AlertService), else "off". */
        @android.webkit.JavascriptInterface
        fun alerts(): String = if (getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) "on" else "off"

        /** Notifications are off for Kimem: Android's own switch for them. */
        @android.webkit.JavascriptInterface
        fun openAlerts() {
            main.post {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("askedNotify2", false)) {
                    prefs.edit().putBoolean("askedNotify2", true).apply()
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 43)
                } else runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
                }
                alertsAt = 0L
                startAlerts()
            }
        }

        @android.webkit.JavascriptInterface
        fun checkUpdate() {
            main.post { if (ok()) checkUpdateNow() }
        }

        @android.webkit.JavascriptInterface
        fun info(): String {
            if (!ok()) return "{}"
            val o = JSONObject()
                .put("canMain", canBeMain())
                .put("mode", mode)
                .put("wifi", wifiName())
                .put("version", BuildConfig.VERSION_NAME)
                .put("lite", BuildConfig.LITE)
            if (resume && mode.isNotEmpty()) o.put("resume", JSONObject().put("mode", mode).put("name", if (mode == "join") prefs.getString("mainName", "") else ""))
            return o.toString()
        }

        @android.webkit.JavascriptInterface
        fun look(on: Boolean) {
            if (ok()) discovery.look(on)
        }

        /**
         * Try the address; only a Kimem that answers is kept. Three tries: a Main on a busy Wi-Fi (or
         * one that just woke its radio) drops the first packet often enough that one probe gave "No
         * Kimem at that address" for a Main that was right there.
         */
        @android.webkit.JavascriptInterface
        fun join(host0: String, port: Int, id: String, name: String) {
            val host = host0.removeSurrounding("[", "]").replace("%25", "%")
            if (!ok() || !Net.validHost(host) || port !in 1..65535) return fail("address")
            // This device itself: joining it would stop Kimem here and leave it looking for itself.
            if (Discovery.isSelf(host)) return fail("self")
            Thread {
                var st: JSONObject? = null
                for (attempt in 0 until 3) {
                    st = get("${Net.base(host, port)}/api/box/local/status", 5000)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (st?.optBoolean("box") == true) break
                    if (attempt < 2) runCatching { Thread.sleep(700) }
                }
                val found = st?.takeIf { it.optBoolean("box") } ?: return@Thread fail("unreachable")
                val label = name.ifBlank { Discovery.nameOf(found) }
                main.post {
                    confirmLeaveMain({
                        prefs.edit().putString("mode", "join").putString("mainHost", host).putInt("mainPort", port)
                            .putBoolean("mainActive", found.optString("mode", "active") == "active")
                            .putString("mainId", id.ifBlank { Discovery.idOf(found) }).putString("mainName", label).apply()
                        discovery.look(false)
                        leaveMain()
                        openJoin()
                    }, { fail("cancel") })
                }
            }.start()
        }

        /** Opens the camera to scan the QR code on the Main's screen; the answer comes back as "scanned". */
        /** "Join the Main's hotspot": Android's Wi-Fi list, the search goes on underneath. */
        @android.webkit.JavascriptInterface
        fun wifiList() {
            if (!ok()) return
            main.post { openWifi() }
        }

        /**
         * Where this device is, for clock-in's premises check. The page asks with locate() and reads
         * location() until it's "ok" or a final state. Pages from the Main come over plain http, where the
         * web view never gives out the location, so the app finds it itself (17 Dec).
         */
        @android.webkit.JavascriptInterface
        fun locate() {
            if (!allowed(Uri.parse(current))) return
            main.post { startLocate() }
        }

        /** {"state": "ok" | "pending" | "asking" | "denied" | "off" | "timeout" | "none", lat, lng, acc} */
        @android.webkit.JavascriptInterface
        fun location(): String = if (allowed(Uri.parse(current))) loc.toString() else "{\"state\":\"none\"}"

        @android.webkit.JavascriptInterface
        fun scan() {
            if (!ok()) return
            main.post {
                IntentIntegrator(this@MainActivity)
                    .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                    .setPrompt("")
                    .setBeepEnabled(false)
                    .setOrientationLocked(false)
                    .addExtra(Intents.Scan.SCAN_TYPE, Intents.Scan.MIXED_SCAN)
                    .initiateScan()
            }
        }

        /** "address" (not something the app can dial) or "unreachable" (a good address, no answer). */
        private fun fail(reason: String = "") {
            val why = JSONObject.quote(reason)
            main.post { web.evaluateJavascript("window.__shell&&window.__shell({t:'join-failed',why:$why})", null) }
        }

        @android.webkit.JavascriptInterface
        fun makeMain() {
            if (!ok() || !canBeMain()) return
            // The small app has no Kimem inside: the full one first. Once it's installed and opened,
            // this device becomes the Main by itself (onCreate, "afterFull").
            if (BuildConfig.LITE) {
                main.post { getFull() }
                return
            }
            prefs.edit().putString("mode", "main").apply()
            LocalServer.choose(this@MainActivity)
            main.post { openMain() }
        }

        @android.webkit.JavascriptInterface
        fun useCloud() {
            if (!ok()) return
            main.post {
                confirmLeaveMain({
                    prefs.edit().putString("mode", "cloud").apply()
                    leaveMain()
                    openCloud()
                })
            }
        }

        /** The language picked on the start page (picked = tapped now, not just remembered). */
        @android.webkit.JavascriptInterface
        fun lang(code: String, picked: Boolean) {
            if (!ok() || code !in listOf("en", "am", "om", "ti")) return
            prefs.edit().putString("lang", code).apply { if (picked) putBoolean("langPicked", true) }.apply()
        }

        @android.webkit.JavascriptInterface
        fun resume() {
            if (ok()) main.post { openChosen() }
        }

        /** Kimem's own pages (Me → This device, the sign-in page) may ask how this device works… */
        @android.webkit.JavascriptInterface
        fun appMode(): String {
            if (!kimemPage()) return "{}"
            return JSONObject().put("mode", mode).put("name", if (mode == "join") prefs.getString("mainName", "") else "").toString()
        }

        /** …and open the start page to change it ("Back to …" returns). */
        @android.webkit.JavascriptInterface
        fun changeMode() {
            if (kimemPage()) main.post { openStart(resume = true) }
        }

        private fun kimemPage() = !current.startsWith(START_ORIGIN) && runCatching { allowed(Uri.parse(current)) }.getOrDefault(false)
    }

    private var fullBusy = false
    /** Waiting for Android's "Allow from this source" to come back, then installing by itself. */
    private var installAfterAllow = false

    private var updateBusy = false

    /** "Check for updates" on the start page: the answer and the download's progress on that page. */
    private fun checkUpdateNow() {
        if (updateBusy || fullBusy) return
        updateBusy = true
        // On the Main, Kimem itself updates too: a version downloaded ahead goes in even without internet.
        if (mode == "main") runCatching { java.io.File(filesDir, "kimem/data/update-now").writeText(System.currentTimeMillis().toString()) }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val say = { e: JSONObject -> if (current.startsWith(START_ORIGIN)) web.evaluateJavascript("window.__shell&&window.__shell(${JSONObject.quote(e.put("t", "update").toString())})", null) }
        say(JSONObject().put("state", "checking"))
        updater.checkNow(
            { done, total -> main.post { say(JSONObject().put("state", "downloading").put("done", done).put("total", total)) } },
            { result ->
                main.post {
                    updateBusy = false
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    say(JSONObject().put("state", result))
                    if (result == "ready") installApk()
                }
            },
        )
    }

    private fun getFull() {
        if (fullBusy) return
        fullBusy = true
        // Someone is watching the bar: the screen stays on until it's done.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs.edit().putLong("afterFull", System.currentTimeMillis()).apply()
        val say = { e: JSONObject -> if (current.startsWith(START_ORIGIN)) web.evaluateJavascript("window.__shell&&window.__shell(${JSONObject.quote(e.put("t", "full").toString())})", null) }
        say(JSONObject().put("state", "downloading").put("done", 0).put("total", 0))
        updater.fetchFull(
            { done, total -> main.post { say(JSONObject().put("state", "downloading").put("done", done).put("total", total)) } },
            { ok ->
                main.post {
                    fullBusy = false
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    say(JSONObject().put("state", if (ok) "ready" else "failed"))
                    if (ok) installApk()
                }
            },
        )
    }

    /** 64-bit with the runtime inside (or the small app, which gets it), and memory for the database and the server (3 GB, a little less is reported). */
    private fun canBeMain(): Boolean {
        // The Main's runtime and database need Android 8 or newer; older phones can still join.
        if (Build.VERSION.SDK_INT < 26) return false
        val m = ActivityManager.MemoryInfo().also { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        // A "3 GB" device reports about 2.6-2.8 GB (the Galaxy Tab A7 2.64 GB, and it runs the Main fine
        // with ~250 MB); a "2 GB" one about 1.8 GB.
        // The small app: a 64-bit device, asked of the system itself (an app installed in 32-bit mode reads
        // as 32-bit, which made the A32 "unable" to be the Main on 10 Dec).
        val arm64 = Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a") || runCatching { java.io.File("/system/lib64").isDirectory }.getOrDefault(false)
        val runtime = LocalServer.available(this) || (BuildConfig.LITE && arm64)
        return runtime && m.totalMem >= 2_400L * 1024 * 1024
    }

    @Suppress("DEPRECATION")
    private fun sendWifi() {
        val e = JSONObject().put("t", "wifi").put("name", wifiName()).toString()
        web.evaluateJavascript("window.__shell&&window.__shell(${JSONObject.quote(e)})", null)
    }

    private fun wifiName(): String {
        // Any Wi-Fi, not only the default network: a hotspot without internet is a Wi-Fi too.
        if (Net.wifi() == null) return ""
        val ssid = (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid?.trim('"') ?: ""
        // Android hides the name without location permission: "Wi-Fi" is enough to say it's connected.
        return if (ssid.isBlank() || ssid == "<unknown ssid>") "Wi-Fi" else ssid
    }

    // ------------------------------------------------------------------------------------------------
    // The WebView

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
            // The page's own script can ask KimemShell before onPageStarted has run: know the page from its request.
            if (req.isForMainFrame) current = req.url.toString()
            // Only the start page's own files (assets/start) come from inside the app.
            return if (req.url.host == HOST) (if (req.url.path?.startsWith("/start/") == true) assets.shouldInterceptRequest(req.url) else WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, null)) else null
        }

        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            when (req.url.toString()) {
                RETRY -> { retryNow(); return true }
                CHOOSE -> { confirmLeaveMain({ openStart(resume = true) }); return true }
                WIFI -> { openWifi(); return true }
                CLOUDGO -> {
                    prefs.edit().putString("mode", "cloud").apply()
                    openCloud()
                    return true
                }
            }
            if (allowed(req.url)) return false
            // Kimem at an address on this restaurant's network (the Main's Wi-Fi address, e.g. kimem.app
            // handing staff over to the Main): stays in the app. On the Main itself it is this device, at
            // 127.0.0.1, which works on any network (that Wi-Fi address is gone once the Main is on its
            // hotspot). Before 1.39 it opened in Chrome: "can't connect".
            val u = req.url
            if (u.scheme == "http" && Net.isLocal(u.host) && (if (u.port > 0) u.port else 80) == LocalServer.PORT) {
                // Joined: through Kimem on this device (Proxy), which reaches the Main over the Wi-Fi or kimem.app.
                if (mode == "join" && prefs.getString("mainHost", null) != null) {
                    view.loadUrl(Proxy.ORIGIN + (u.encodedPath ?: "/") + (u.encodedQuery?.let { "?$it" } ?: ""))
                    return true
                }
                if (mode != "main") return false
                view.loadUrl(LocalServer.ORIGIN + (u.encodedPath ?: "/") + (u.encodedQuery?.let { "?$it" } ?: ""))
                return true
            }
            // A link to the Kimem app itself: this app updates itself (no copy in Downloads, no "problem parsing").
            if ((u.path ?: "").endsWith(".apk")) {
                if (updater.pendingApk > 0) installApk() else checkUpdateNow()
                return true
            }
            // Anything else (a receipt link, WhatsApp, a map) opens outside Kimem.
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, req.url)) }
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            current = url ?: ""
            main.removeCallbacks(slowPage)
            if (url?.startsWith("http") == true) {
                waitingShown = false
                painted = false
                main.postDelayed(slowPage, if (relaying()) 15_000 else 5000)
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            painted = true
            main.removeCallbacks(slowPage)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            painted = true
            main.removeCallbacks(slowPage)
            // The bar is decided for the page now showing: Back to the start page left the Main's "No Wi-Fi"
            // bar over its "Check for updates" (it was decided while the old page was still up).
            if (!waitingShown) { if (lost) showBar() else hideBar() }
            if (freshHistory && !waitingShown && (url?.startsWith("http") == true)) {
                freshHistory = false
                view.clearHistory()
            }
            // The start page's "On Wi-Fi" line, from what the device says now (not only at load).
            if (url?.startsWith(START_ORIGIN) == true) sendWifi()
            rememberLang()
            // Just signed in (on kimem.app or the Main): alerts start now, not at the next app open.
            if (url?.startsWith(BuildConfig.CLOUD) == true || url?.startsWith(AlertService.base(this@MainActivity)) == true) startAlerts()
            else if (url?.startsWith("http") == true) {
                // A service worker kimem.app put here before 1.43 answers a lost connection with its own
                // "No internet" page: the app saw a page that loaded, not a failure, and stayed on it
                // (no photos, Try again went nowhere) until it was closed. Gone at once, and its page
                // counts as the failure it is.
                view.evaluateJavascript("navigator.serviceWorker&&navigator.serviceWorker.getRegistrations().then(function(r){r.forEach(function(x){x.unregister()})}).catch(function(){})", null)
                if (view.title?.startsWith("Offline") == true && origin != null) {
                    showWaiting(view)
                    misses = 1
                    checkNow()
                    return
                }
            }
            val o = origin
            if (!pageFailed && o != null && url != null && url.startsWith(o)) lastGood = url
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
            if (!req.isForMainFrame) return
            // Nothing chosen is open (the start page was showing): never Android's raw error page.
            if (origin == null) {
                if (req.url.toString().startsWith("http")) main.post { openStart(resume = mode.isNotEmpty()) }
                return
            }
            // Not Android's grey error page, and not a blank one: what's wrong, what to do, and a way out.
            main.post { showWaiting(view) }
            // Check at once rather than at the next beat.
            misses = 1
            main.post { if (origin != null) { val o = origin; Thread { val ok = get("$o/api/ready", 3000) != null; main.post { if (origin == o) healthResult(ok) } }.start() } }
        }

        override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, res: WebResourceResponse) {
            // A server restarting (a deploy) answers 502/503 with an empty page: the same screen as no connection.
            if (req.isForMainFrame && res.statusCode >= 502 && origin != null) main.post { showWaiting(view); checkNow() }
        }

        /** The web engine crashed (most often out of memory): start the screen again instead of closing Kimem. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "web engine gone, crashed=${detail.didCrash()}")
            main.post { if (!isDestroyed) recreate() }
            return true
        }
    }

    /** Kimem's own pages only: the start page, the chosen Main, this device's Kimem, kimem.app. */
    private fun allowed(u: Uri): Boolean {
        if (u.host == HOST) return true
        val o = origin ?: return false
        val here = "${u.scheme}://${u.host}${if (u.port > 0) ":${u.port}" else ""}"
        return here == o || here == BuildConfig.CLOUD
    }

    @Volatile private var loc: JSONObject = JSONObject().put("state", "none")
    private var locAsked = false

    private fun fixOf(l: android.location.Location) =
        JSONObject().put("state", "ok").put("lat", l.latitude).put("lng", l.longitude).put("acc", l.accuracy.toDouble()).put("at", l.time)

    /** Keeps the better of two answers: a fresh fix over an old one, then the more accurate. */
    private fun offer(l: android.location.Location?) {
        if (l == null) return
        val cur = loc
        if (cur.optString("state") == "ok") {
            val fresher = l.time - cur.optLong("at") > 60_000
            if (!fresher && l.accuracy >= cur.optDouble("acc", Double.MAX_VALUE)) return
        }
        loc = fixOf(l)
    }

    @SuppressLint("MissingPermission")
    private fun startLocate() {
        if (!hasLocation()) {
            loc = JSONObject().put("state", "asking")
            locAsked = true
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), LOCATION_ASK)
            return
        }
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        val providers = listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            loc = JSONObject().put("state", "off")
            return
        }
        loc = JSONObject().put("state", "pending")
        // A fix from the last few minutes answers at once; a fresh one replaces it when it comes.
        providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { System.currentTimeMillis() - it.time < 5 * 60_000 }
            .minByOrNull { it.accuracy }
            ?.let { offer(it) }
        for (p in providers) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 30) lm.getCurrentLocation(p, null, mainExecutor) { offer(it) }
                else @Suppress("DEPRECATION") lm.requestSingleUpdate(p, { l: android.location.Location -> offer(l) }, Looper.getMainLooper())
            }
        }
        main.postDelayed({ if (loc.optString("state") == "pending") loc = JSONObject().put("state", "timeout") }, 25_000)
    }

    private var geoOrigin: String? = null
    private var geoCallback: GeolocationPermissions.Callback? = null

    private fun hasLocation() =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Photo uploads (menu pictures, receipts): the device's file and camera picker. */
    private inner class Chrome : WebChromeClient() {
        /**
         * Clock-in asks where the phone is (the restaurant's premises check). Without this the web view
         * said no without asking, and nobody could clock in from the app (17 Dec). Only Kimem's own pages
         * get the location; Android asks the person once.
         */
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            if (!allowed(Uri.parse(origin))) {
                callback.invoke(origin, false, false)
                return
            }
            if (hasLocation()) {
                callback.invoke(origin, true, false)
                return
            }
            geoCallback?.invoke(geoOrigin, false, false)
            geoOrigin = origin
            geoCallback = callback
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), LOCATION_ASK)
        }

        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            files?.onReceiveValue(null)
            files = cb
            pickParams = params
            // "Take a photo" (capture): the camera itself. Android's chooser ignores capture and opened
            // the gallery, so staff had to find the camera from there (13 Dec).
            if (params.isCaptureEnabled) {
                if (checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    if (takePhoto()) return true
                } else {
                    requestPermissions(arrayOf(android.Manifest.permission.CAMERA), CAMERA_ASK)
                    return true
                }
            }
            return openPicker(params)
        }
    }

    private var pickParams: WebChromeClient.FileChooserParams? = null
    private var shotUri: Uri? = null

    private fun openPicker(params: WebChromeClient.FileChooserParams?): Boolean {
        val ok = params != null && runCatching { startActivityForResult(params.createIntent(), PICK) }.isSuccess
        if (!ok) {
            files?.onReceiveValue(null)
            files = null
        }
        return ok
    }

    /** The camera app takes the photo into a file of ours, which goes to the page. */
    private fun takePhoto(): Boolean = runCatching {
        val dir = java.io.File(cacheDir, "shots").apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000L }?.forEach { it.delete() }
        val f = java.io.File(dir, "shot-${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        shotUri = uri
        val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivityForResult(i, SHOT)
        true
    }.getOrDefault(false)

    @Deprecated("Plain Activity")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == BT_ASK) {
            // Allowed: the settings page's "Print from this device" works on the next tap.
            return
        }
        if (requestCode == LOCATION_ASK) {
            // "Approximate" is enough: the premises check allows for it.
            geoCallback?.invoke(geoOrigin, hasLocation(), false)
            geoCallback = null
            geoOrigin = null
            if (locAsked) {
                locAsked = false
                if (hasLocation()) startLocate() else loc = JSONObject().put("state", "denied")
            }
            return
        }
        if (requestCode == CAMERA_ASK) {
            val granted = grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
            // No camera allowed: the photo picker, as before.
            if (!(granted && takePhoto())) openPicker(pickParams)
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    @Deprecated("Activity result API needs AndroidX Activity; this is a plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == IntentIntegrator.REQUEST_CODE) {
            val text = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)?.contents ?: return
            web.evaluateJavascript("window.__shell&&window.__shell({t:'scanned',text:${JSONObject.quote(text)}})", null)
        } else if (requestCode == SHOT) {
            val u = shotUri
            val f = u?.lastPathSegment?.let { java.io.File(java.io.File(cacheDir, "shots"), it) }
            files?.onReceiveValue(if (resultCode == RESULT_OK && u != null && f != null && f.length() > 0) arrayOf(u) else null)
            files = null
            shotUri = null
        } else if (requestCode == PICK) {
            files?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            files = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    /** Back goes back in Kimem's pages; at the first page it opens the start page (with "Back to …"). */
    @Deprecated("Back never leaves Kimem")
    override fun onBackPressed() {
        when {
            // On the "can't connect" screen Back must not go back to the page that failed (it fails again and
            // the screen comes back: no way out). It opens the start page, where the device's choice can change.
            waitingShown || pageFailed -> openStart(resume = true)
            // The start page is the root: behind it are the Main's old pages, which fail when the Main is
            // gone and showed Android's raw "Web page not available". Back from it returns to the device's choice.
            current.startsWith(START_ORIGIN) -> if (mode.isNotEmpty()) openChosen()
            web.canGoBack() -> web.goBack()
            else -> openStart(resume = true)
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Small things

    /** Kimem's mark and a spinner while Kimem here starts (seconds; the first start also unpacks it). */
    private fun showStarting() {
        if (starting != null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BG)
            addView(android.widget.ImageView(context).apply { setImageDrawable(packageManager.getApplicationIcon(packageName)) }, LinearLayout.LayoutParams(dp(72), dp(72)))
            addView(ProgressBar(context).apply { isIndeterminate = true }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(28) })
            addView(TextView(context).apply {
                text = s("Kimem on this device is starting…")
                setTextColor(Color.parseColor("#5c5a54"))
                textSize = 16f
                gravity = Gravity.CENTER
                typeface = runCatching { ResourcesCompat.getFont(context, if (barLang() in listOf("am", "ti")) R.font.noto_ethiopic else R.font.geist) }.getOrNull()
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
            // Stuck for long: a way out, as on every waiting screen.
            val out = TextView(context).apply {
                text = s("Change how this device connects")
                setTextColor(ACCENT)
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                visibility = View.INVISIBLE
                setOnClickListener { confirmLeaveMain({ openStart(resume = true) }) }
            }
            addView(out, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
            main.postDelayed({ out.visibility = View.VISIBLE }, 30_000)
        }
        root.addView(box, 1, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        starting = box
    }

    private fun hideStarting() {
        starting?.let { root.removeView(it) }
        starting = null
    }

    private fun tablet() = resources.configuration.smallestScreenWidthDp >= 600

    private fun keepAwake(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun installApk() {
        if (updater.pendingApk == 0) return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            // Android asks once: "Allow from this source". Some phones (Samsung) open the whole list, so
            // say what to do first. Back here, the install opens by itself (onResume).
            installAfterAllow = true
            android.widget.Toast.makeText(this, s("Turn on Kimem here, then come back."), android.widget.Toast.LENGTH_LONG).show()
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

    /**
     * Debug builds only, testing against a kimem.app on the laptop (adb reverse tcp:3101 tcp:3101):
     * adb shell am start -n app.kimem.tablet.debug/app.kimem.tablet.MainActivity --es cloud http://localhost:3101
     * "--es env KIMEM_…=…" passes test settings to Kimem on this device; "--ez reset true" opens the start page.
     */
    /** "Kimem is running" tapped on the Main: its page with the address and QR code. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(KeepAliveService.OPEN_BOX, false) && mode == "main" && origin == LocalServer.ORIGIN) open("${LocalServer.ORIGIN}/box")
        openLink(intent)
        openAlert(intent)
        openInstall(intent)
    }

    /**
     * kimem.app's "Open the box" on this phone: the Main's page (signed in by the link), inside the app
     * instead of Chrome. Only Kimem on this restaurant's network (http, local address, port 3300). On the
     * Main itself there is nothing to open: it already is the box.
     */
    private fun openLink(i: Intent?) {
        val d = i?.data ?: return
        if (d.scheme != "kimem" || d.host != "open") return
        val u = runCatching { Uri.parse(d.getQueryParameter("url") ?: "") }.getOrNull() ?: return
        if (u.scheme != "http" || !Net.isLocal(u.host) || (if (u.port > 0) u.port else 80) != LocalServer.PORT) return
        i.data = null
        if (mode == "main") return
        web.loadUrl(u.toString())
    }

    private fun devOptions() {
        if (!BuildConfig.DEBUG) return
        val c = intent?.getStringExtra("cloud")
        if (c != null && Regex("^http://(localhost|127\\.0\\.0\\.1):\\d{2,5}$").matches(c)) prefs.edit().putString("devCloud", c).apply()
        intent?.getStringExtra("env")?.let { prefs.edit().putString("devEnv", it).apply() }
        if (intent?.getBooleanExtra("reset", false) == true) prefs.edit().remove("mode").apply()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun barColors() {
        window.statusBarColor = BG
        window.navigationBarColor = BG
    }

    /** Status bar stays (time, battery, Wi-Fi) with dark icons; the navigation bar hides until a swipe. */
    private fun immersive() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.isAppearanceLightStatusBars = true
        c.isAppearanceLightNavigationBars = true
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.navigationBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mode != "main") keepAwake(tablet())
    }

    override fun onPause() {
        visible = false
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        btReceiver?.let { runCatching { unregisterReceiver(it) } }
        btReceiver = null
        runCatching { (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(netCallback) }
        main.removeCallbacks(netChanged)
        stopHealth()
        discovery.look(false)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Kimem"
        /** Kimem is on the screen: its page rings for alerts itself (AlertService stays quiet). */
        @Volatile var visible = false
        const val HOST = "appassets.androidplatform.net"
        const val START_ORIGIN = "https://$HOST/start/"
        const val START = "${START_ORIGIN}index.html"
        private const val PICK = 42
        private const val SHOT = 45
        private const val CAMERA_ASK = 44
        private const val LOCATION_ASK = 46
        private const val BT_ASK = 45

        /** Links on the waiting screen, caught in shouldOverrideUrlLoading. */
        const val RETRY = "kimem-app://retry"
        const val CHOOSE = "kimem-app://choose"
        const val WIFI = "kimem-app://wifi"
        const val CLOUDGO = "kimem-app://cloud"

        // kimem.app's colours (src/app/globals.css).
        val BG = Color.parseColor("#FAFAF8")
        val INK = Color.parseColor("#181816")
        val ACCENT = Color.parseColor("#1F6F54")
        val ACCENT_SOFT = Color.parseColor("#E5F1EC")
        val BAD = Color.parseColor("#C03A1E")
        val BAD_SOFT = Color.parseColor("#FBE7E1")
        val WARN_SOFT = Color.parseColor("#FBF0DC")

        private val BAR = mapOf(
            "am" to mapOf(
                "Can't reach the Main. Check that it's on. If it is, tap here and join the Main's hotspot." to "ዋናውን ማግኘት አልተቻለም። መብራቱን ያረጋግጡ። ከበራ እዚህ ይንኩና የዋናውን ሆትስፖት ይቀላቀሉ።",
                "Check that the Main is on and on this Wi-Fi. If it is, this Wi-Fi may keep devices apart: join the Main's hotspot instead." to "ዋናው መብራቱንና በዚህ ዋይፋይ ላይ መሆኑን ያረጋግጡ። ከሆነ ይህ ዋይፋይ መሣሪያዎችን ሊለያይ ይችላል፤ በምትኩ የዋናውን ሆትስፖት ይቀላቀሉ።",
                "Open Wi-Fi settings" to "የዋይፋይ ቅንብሮችን ክፈት",
                "Use kimem.app instead" to "በምትኩ kimem.app ተጠቀም",
                "Kimem on this device is starting…" to "በዚህ መሣሪያ ያለው ቅመም እየጀመረ ነው…",
                "It opens by itself in a few seconds." to "በጥቂት ሰከንዶች ውስጥ በራሱ ይከፈታል።",
                "This device isn't on Wi-Fi" to "ይህ መሣሪያ ዋይፋይ ላይ አይደለም",
                "The Main is reached over the restaurant's Wi-Fi or the Main's hotspot. Join one of them and Kimem opens by itself." to "ዋናው የሚገኘው በምግብ ቤቱ ዋይፋይ ወይም በዋናው ሆትስፖት ነው። ከአንዱ ጋር ይገናኙ፣ ቅመም በራሱ ይከፈታል።",
                "This Wi-Fi keeps devices apart" to "ይህ ዋይፋይ መሣሪያዎችን ያለያያል",
                "Can't reach the Main on this Wi-Fi. Wait a minute, or turn Wi-Fi off and on on both devices. Tap here to join the Main's hotspot." to "ዋናውን በዚህ ዋይፋይ ማግኘት አልተቻለም። ትንሽ ይጠብቁ፣ ወይም በሁለቱም መሣሪያዎች ላይ ዋይፋይን አጥፍተው ያብሩ። የዋናውን ሆትስፖት ለመቀላቀል እዚህ ይንኩ።",
                "Can't reach the Main on this Wi-Fi" to "ዋናውን በዚህ ዋይፋይ ማግኘት አልተቻለም",
                "Wait a minute: if the Main just reconnected, Kimem finds it by itself. Still nothing? Turn Wi-Fi off and on on both devices, or join the Main's hotspot." to "ትንሽ ይጠብቁ፤ ዋናው እንደገና ከተገናኘ ቅመም በራሱ ያገኘዋል። አሁንም ካልተገኘ በሁለቱም መሣሪያዎች ላይ ዋይፋይን አጥፍተው ያብሩ፣ ወይም የዋናውን ሆትስፖት ይቀላቀሉ።",
                "The router doesn't let devices reach each other. Join the Main's hotspot and Kimem opens by itself." to "ራውተሩ መሣሪያዎች እንዲገናኙ አይፈቅድም። የዋናውን ሆትስፖት ይቀላቀሉ፣ ቅመም በራሱ ይከፈታል።",
                "Can't reach the Main" to "ዋናውን ማግኘት አልተቻለም",
                "Check that the Main is on and on the same Wi-Fi as this device. Kimem keeps looking and opens by itself when it answers." to "ዋናው መብራቱንና ከዚህ መሣሪያ ጋር በአንድ ዋይፋይ ላይ መሆኑን ያረጋግጡ። ቅመም መፈለጉን ይቀጥላል፣ ሲመልስ በራሱ ይከፈታል።",
                "No internet" to "ኢንተርኔት የለም",
                "Kimem opens again by itself when the internet is back." to "ኢንተርኔት ሲመለስ ቅመም በራሱ እንደገና ይከፈታል።",
                "kimem.app isn't answering" to "kimem.app መልስ አይሰጥም",
                "It's usually back within a minute. This page opens by itself." to "ብዙ ጊዜ በአንድ ደቂቃ ውስጥ ይመለሳል። ይህ ገጽ በራሱ ይከፈታል።",
                "Connecting…" to "በመገናኘት ላይ…",
                "This page opens by itself when the connection is back." to "ግንኙነቱ ሲመለስ ይህ ገጽ በራሱ ይከፈታል።",
                "Trying again by itself every few seconds." to "በየጥቂት ሰከንዱ በራሱ እንደገና ይሞክራል።",
                "No internet. Kimem opens again by itself when it's back. Tap to try now." to "ኢንተርኔት የለም። ሲመለስ ቅመም በራሱ እንደገና ይከፈታል። አሁን ለመሞከር ይንኩ።",
                "Can't reach the Main. Looking for it… Tap to try now." to "ዋናውን ማግኘት አልተቻለም። እየፈለግነው ነው… አሁን ለመሞከር ይንኩ።",
                "Trying again…" to "እንደገና እየሞከርን ነው…",
                "Connecting… This page opens by itself when the connection is back." to "በመገናኘት ላይ… ግንኙነቱ ሲመለስ ይህ ገጽ በራሱ ይከፈታል።",
                "Try again" to "እንደገና ሞክር",
                "Change how this device connects" to "ይህ መሣሪያ እንዴት እንደሚገናኝ ቀይር",
                "Stop the Main on this device?" to "በዚህ መሣሪያ ላይ ያለው ዋና ይቁም?",
                "The other phones and tablets work through this device. If you change it, they stop working until a device is made the Main again." to "ሌሎቹ ስልኮችና ታብሌቶች የሚሠሩት በዚህ መሣሪያ በኩል ነው። ከቀየሩት አንድ መሣሪያ እንደገና ዋና እስኪሆን ድረስ መሥራት ያቆማሉ።",
                "Keep it the Main" to "ዋና ሆኖ ይቆይ",
                "Stop the Main" to "ዋናውን አቁም",
                "This Wi-Fi keeps devices apart, so the Main can't be reached on it. Tap here and join the Main's hotspot." to "ይህ ዋይፋይ መሣሪያዎችን ያለያያል፤ በእሱ ዋናውን ማግኘት አይቻልም። እዚህ ይንኩና የዋናውን ሆትስፖት ይቀላቀሉ።",
                "No internet. Working on the restaurant's Main tablet now; nothing is lost." to "ኢንተርኔት የለም። አሁን በምግብ ቤቱ ዋና ታብሌት ላይ እየሠራ ነው፤ ምንም አይጠፋም።",
                "Can't reach the Main. Working on kimem.app for now; nothing is lost." to "ዋናውን ማግኘት አልተቻለም። ለጊዜው በ kimem.app ላይ እየሠራ ነው፤ ምንም አይጠፋም።",
                "The Main is back. Working on it again." to "ዋናው ተመልሷል። እንደገና በእሱ ላይ እየሠራ ነው።",
                "Internet is back. Working on kimem.app again." to "ኢንተርኔት ተመልሷል። እንደገና በ kimem.app ላይ እየሠራ ነው።",
                "Kimem moved to the restaurant's other Main tablet. Sign in again if asked." to "Kimem ወደ ምግብ ቤቱ ሌላኛው ዋና ታብሌት ተዛውሯል። ከተጠየቁ እንደገና ይግቡ።",
                "This tablet is the spare now. It shows the Main's screens; sign in again if asked." to "ይህ ታብሌት አሁን ተጠባባቂ ነው። የዋናውን ስክሪኖች ያሳያል፤ ከተጠየቁ እንደገና ይግቡ።",
                "This tablet is the Main now." to "ይህ ታብሌት አሁን ዋናው ነው።",
                "No internet. Looking for the restaurant's Main tablet… If the Wi-Fi is off, tap here and join the Main's hotspot." to "ኢንተርኔት የለም። የምግብ ቤቱን ዋና ታብሌት እየፈለግን ነው… ዋይፋዩ ከጠፋ እዚህ ይንኩና የዋናውን ሆትስፖት ይቀላቀሉ።",
                "This device isn't on Wi-Fi. Tap here, then join the restaurant's Wi-Fi or the Main's hotspot." to "ይህ መሣሪያ ዋይፋይ ላይ አይደለም። እዚህ ይንኩና የምግብ ቤቱን ዋይፋይ ወይም የዋናውን ሆትስፖት ይቀላቀሉ።",
                "Can't reach the Main. Looking for it on this Wi-Fi… Tap to find it or scan its QR code." to "ዋናውን ማግኘት አልተቻለም። በዚህ ዋይፋይ ላይ እየፈለግነው ነው… ለማግኘት ወይም QR ኮዱን ለመቃኘት ይንኩ።",
                "The Main isn't answering. Searching for it… If the Wi-Fi is down, join the Main's hotspot. Tap to change." to "ዋናው መልስ አይሰጥም። እየፈለግነው ነው… ዋይፋዩ ከጠፋ የዋናውን ሆትስፖት ይቀላቀሉ። ለመቀየር ይንኩ።",
                "No Wi-Fi: the other devices can't reach this Main. Tap to turn on its hotspot." to "ዋይፋይ የለም፤ ሌሎቹ መሣሪያዎች ይህን ዋና ማግኘት አይችሉም። ሆትስፖቱን ለማብራት ይንኩ።",
                "Kimem on this device is starting again…" to "በዚህ መሣሪያ ያለው ቅመም እንደገና እየጀመረ ነው…",
                "Turn on Kimem here, then come back." to "እዚህ ቅመምን ያብሩ፣ ከዚያ ይመለሱ።",
                "A Kimem update is ready. Tap to install." to "አዲስ የቅመም ማሻሻያ ዝግጁ ነው። ለመጫን ይንኩ።",
            ),
            "om" to mapOf(
                "Can't reach the Main. Check that it's on. If it is, tap here and join the Main's hotspot." to "Isa Ijoo argachuun hin danda'amne. Banamuu isaa mirkaneessaa. Yoo banamee jiraate, as tuqiitii hotspot Isa Ijoo seenaa.",
                "Check that the Main is on and on this Wi-Fi. If it is, this Wi-Fi may keep devices apart: join the Main's hotspot instead." to "Isni Ijoo banamuu fi Wi-Fi kana irra jiraachuu isaa mirkaneessaa. Yoo ta'e, Wi-Fi'n kun meeshaalee wal irraa fageessuu danda'a: kanaa mannaa hotspot Isa Ijoo seenaa.",
                "Open Wi-Fi settings" to "Qindaa'ina Wi-Fi bani",
                "Use kimem.app instead" to "Kanaa mannaa kimem.app fayyadami",
                "Kimem on this device is starting…" to "Kimem meeshaa kana irra jiru jalqabaa jira…",
                "It opens by itself in a few seconds." to "Sekondii muraasa keessatti ofumaan ni banama.",
                "This device isn't on Wi-Fi" to "Meeshaan kun Wi-Fi irra hin jiru",
                "The Main is reached over the restaurant's Wi-Fi or the Main's hotspot. Join one of them and Kimem opens by itself." to "Isni Ijoo Wi-Fi mana nyaataa ykn hotspot Isa Ijootiin argama. Tokko isaanii seenaa, Kimem ofumaan ni banama.",
                "This Wi-Fi keeps devices apart" to "Wi-Fi'n kun meeshaalee wal irraa fageessa",
                "Can't reach the Main on this Wi-Fi. Wait a minute, or turn Wi-Fi off and on on both devices. Tap here to join the Main's hotspot." to "Isa Ijoo Wi-Fi kana irratti argachuun hin danda'amne. Daqiiqaa tokko eegaa, yookaan meeshaalee lamaan irratti Wi-Fi cufaatii banaa. Hotspot Isa Ijoo seenuuf asi tuqaa.",
                "Can't reach the Main on this Wi-Fi" to "Isa Ijoo Wi-Fi kana irratti argachuun hin danda'amne",
                "Wait a minute: if the Main just reconnected, Kimem finds it by itself. Still nothing? Turn Wi-Fi off and on on both devices, or join the Main's hotspot." to "Daqiiqaa tokko eegaa: Isa Ijoon irra deebi'ee yoo walitti hidhame, Kimem ofumaan argata. Ammas yoo hin argamne, meeshaalee lamaan irratti Wi-Fi cufaatii banaa, yookaan hotspot Isa Ijoo seenaa.",
                "The router doesn't let devices reach each other. Join the Main's hotspot and Kimem opens by itself." to "Raawuuterichi meeshaaleen wal akka argatan hin hayyamu. Hotspot Isa Ijoo seenaa, Kimem ofumaan ni banama.",
                "Can't reach the Main" to "Isa Ijoo argachuun hin danda'amne",
                "Check that the Main is on and on the same Wi-Fi as this device. Kimem keeps looking and opens by itself when it answers." to "Isni Ijoo banamuu fi Wi-Fi meeshaa kanaa irra jiraachuu isaa mirkaneessaa. Kimem barbaaduu itti fufa, yommuu deebisu ofumaan ni banama.",
                "No internet" to "Interneetiin hin jiru",
                "Kimem opens again by itself when the internet is back." to "Yommuu interneetiin deebi'u Kimem ofumaan irra deebi'ee ni banama.",
                "kimem.app isn't answering" to "kimem.app deebii hin kennu",
                "It's usually back within a minute. This page opens by itself." to "Yeroo baay'ee daqiiqaa tokko keessatti deebi'a. Fuulli kun ofumaan ni banama.",
                "Connecting…" to "Walqunnamaa jira…",
                "This page opens by itself when the connection is back." to "Yommuu walqunnamtiin deebi'u fuulli kun ofumaan ni banama.",
                "Trying again by itself every few seconds." to "Sekondii muraasa hundaan ofumaan irra deebi'ee yaala.",
                "No internet. Kimem opens again by itself when it's back. Tap to try now." to "Interneetiin hin jiru. Yommuu deebi'u Kimem ofumaan ni banama. Amma yaaluuf tuqi.",
                "Can't reach the Main. Looking for it… Tap to try now." to "Isa Ijoo argachuun hin danda'amne. Barbaadaa jirra… Amma yaaluuf tuqi.",
                "Trying again…" to "Irra deebi'amee yaalamaa jira…",
                "Connecting… This page opens by itself when the connection is back." to "Walqunnamaa jira… Yommuu walqunnamtiin deebi'u fuulli kun ofumaan ni banama.",
                "Try again" to "Irra deebi'ii yaali",
                "Change how this device connects" to "Akkaataa meeshaan kun itti walqunnamu jijjiiri",
                "Stop the Main on this device?" to "Isa Ijoo meeshaa kana irraa dhaabuu?",
                "The other phones and tablets work through this device. If you change it, they stop working until a device is made the Main again." to "Bilbilonni fi taabileetonni biroo meeshaa kanaan hojjetu. Yoo jijjiirtan, hanga meeshaan tokko deebi'ee Isa Ijoo ta'utti hojjechuu dhaabu.",
                "Keep it the Main" to "Isa Ijoo haa ta'u",
                "Stop the Main" to "Isa Ijoo dhaabi",
                "This Wi-Fi keeps devices apart, so the Main can't be reached on it. Tap here and join the Main's hotspot." to "Wi-Fi'n kun meeshaalee wal irraa fageessa; isaan Isa Ijoo argachuun hin danda'amu. As tuqiitii hotspot Isa Ijoo seenaa.",
                "No internet. Working on the restaurant's Main tablet now; nothing is lost." to "Interneetiin hin jiru. Amma taabileetii Ijoo mana nyaataa irratti hojjechaa jira; homtuu hin badu.",
                "Can't reach the Main. Working on kimem.app for now; nothing is lost." to "Isa Ijoo argachuun hin danda'amne. Yeroof kimem.app irratti hojjechaa jira; homtuu hin badu.",
                "The Main is back. Working on it again." to "Isni Ijoo deebi'eera. Ammas isa irratti hojjechaa jira.",
                "Internet is back. Working on kimem.app again." to "Interneetiin deebi'eera. Ammas kimem.app irratti hojjechaa jira.",
                "Kimem moved to the restaurant's other Main tablet. Sign in again if asked." to "Kimem gara taabileetii Ijoo biraa mana nyaataa jijjiirameera. Yoo gaafatamte, irra deebi'ii seeni.",
                "This tablet is the spare now. It shows the Main's screens; sign in again if asked." to "Taabileetiin kun amma kan qophaa'aa dha. Iskiriinii Isa Ijoo agarsiisa; yoo gaafatamte, irra deebi'ii seeni.",
                "This tablet is the Main now." to "Taabileetiin kun amma Isa Ijoo dha.",
                "No internet. Looking for the restaurant's Main tablet… If the Wi-Fi is off, tap here and join the Main's hotspot." to "Interneetiin hin jiru. Taabileetii Ijoo mana nyaataa barbaadaa jirra… Wi-Fi'n yoo dhaame, as tuqiitii hotspot Isa Ijoo seenaa.",
                "This device isn't on Wi-Fi. Tap here, then join the restaurant's Wi-Fi or the Main's hotspot." to "Meeshaan kun Wi-Fi irra hin jiru. As tuqiitii Wi-Fi mana nyaataa ykn hotspot Isa Ijoo seenaa.",
                "Can't reach the Main. Looking for it on this Wi-Fi… Tap to find it or scan its QR code." to "Isa Ijoo argachuun hin danda'amne. Wi-Fi kana irratti barbaadaa jirra… Argachuuf ykn QR koodii isaa iskaanii gochuuf tuqi.",
                "The Main isn't answering. Searching for it… If the Wi-Fi is down, join the Main's hotspot. Tap to change." to "Isni Ijoo deebii hin kennu. Barbaadaa jirra… Wi-Fi'n yoo bade, hotspot Isa Ijoo itti makamaa. Jijjiiruuf tuqi.",
                "No Wi-Fi: the other devices can't reach this Main. Tap to turn on its hotspot." to "Wi-Fi hin jiru: meeshaaleen biroo Isa Ijoo kana argachuu hin danda'an. Hotspot isaa banuuf tuqi.",
                "Kimem on this device is starting again…" to "Kimem meeshaa kana irra jiru irra deebi'ee jalqabaa jira…",
                "Turn on Kimem here, then come back." to "Asitti Kimem banaa, achiis deebi'aa.",
                "A Kimem update is ready. Tap to install." to "Fooyya'iinsi Kimem qophaa'eera. Fe'uuf tuqi.",
            ),
            "ti" to mapOf(
                "Can't reach the Main. Check that it's on. If it is, tap here and join the Main's hotspot." to "ነቲ ቀንዲ ክንረኽቦ ኣይከኣልናን። ከም ዝወልዐ ኣረጋግጹ። እንተወሊዑ ኣብዚ ጠውቑ እሞ ሆትስፖት እቲ ቀንዲ ተጸንበሩ።",
                "Check that the Main is on and on this Wi-Fi. If it is, this Wi-Fi may keep devices apart: join the Main's hotspot instead." to "እቲ ቀንዲ ከም ዝወልዐን ኣብዚ ዋይፋይ ከም ዘሎን ኣረጋግጹ። እንተኾይኑ እዚ ዋይፋይ መሳርሒታት ይፈላልዮም ይኸውን፤ ኣብ ክንድኡ ሆትስፖት እቲ ቀንዲ ተጸንበሩ።",
                "Open Wi-Fi settings" to "ምድላው ዋይፋይ ክፈት",
                "Use kimem.app instead" to "ኣብ ክንድኡ kimem.app ተጠቐም",
                "Kimem on this device is starting…" to "ኣብዚ መሳርሒ ዘሎ ቅመም ይጅምር ኣሎ…",
                "It opens by itself in a few seconds." to "ኣብ ውሑዳት ካልኢታት ባዕሉ ይኽፈት።",
                "This device isn't on Wi-Fi" to "እዚ መሳርሒ ኣብ ዋይፋይ የለን",
                "The Main is reached over the restaurant's Wi-Fi or the Main's hotspot. Join one of them and Kimem opens by itself." to "እቲ ቀንዲ ብዋይፋይ ቤት መግቢ ወይ ብሆትስፖት እቲ ቀንዲ እዩ ዝርከብ። ምስ ሓደ ካብኣቶም ተራኸቡ፣ ቅመም ባዕሉ ይኽፈት።",
                "This Wi-Fi keeps devices apart" to "እዚ ዋይፋይ መሳርሒታት ይፈላልዮም",
                "Can't reach the Main on this Wi-Fi. Wait a minute, or turn Wi-Fi off and on on both devices. Tap here to join the Main's hotspot." to "ነቲ ቀንዲ ኣብዚ ዋይፋይ ክርከብ ኣይከኣለን። ቁሩብ ተጸበዩ፣ ወይ ኣብ ክልቲኦም መሳርሒታት ዋይፋይ ኣጥፊእኩም ኣወልዑ። ሆትስፖት ናይቲ ቀንዲ ክትጽንበሩ ኣብዚ ጠውቑ።",
                "Can't reach the Main on this Wi-Fi" to "ነቲ ቀንዲ ኣብዚ ዋይፋይ ክርከብ ኣይከኣለን",
                "Wait a minute: if the Main just reconnected, Kimem finds it by itself. Still nothing? Turn Wi-Fi off and on on both devices, or join the Main's hotspot." to "ቁሩብ ተጸበዩ፤ እቲ ቀንዲ ዳግማይ እንተተራኺቡ ቅመም ባዕሉ ይረኽቦ። ሕጂ'ውን እንተዘይተረኺቡ ኣብ ክልቲኦም መሳርሒታት ዋይፋይ ኣጥፊእኩም ኣወልዑ፣ ወይ ሆትስፖት ናይቲ ቀንዲ ተጸንበሩ።",
                "The router doesn't let devices reach each other. Join the Main's hotspot and Kimem opens by itself." to "እቲ ራውተር መሳርሒታት ክራኸቡ ኣይፈቅድን። ምስ ሆትስፖት እቲ ቀንዲ ተጸንበሩ፣ ቅመም ባዕሉ ይኽፈት።",
                "Can't reach the Main" to "ነቲ ቀንዲ ክንረኽቦ ኣይከኣልናን",
                "Check that the Main is on and on the same Wi-Fi as this device. Kimem keeps looking and opens by itself when it answers." to "እቲ ቀንዲ ከም ዝወልዐን ምስዚ መሳርሒ ኣብ ሓደ ዋይፋይ ከም ዘሎን ኣረጋግጹ። ቅመም ምድላይ ይቕጽል፣ ምስ መለሰ ባዕሉ ይኽፈት።",
                "No internet" to "ኢንተርነት የለን",
                "Kimem opens again by itself when the internet is back." to "ኢንተርነት ምስ ተመልሰ ቅመም ባዕሉ ደጊሙ ይኽፈት።",
                "kimem.app isn't answering" to "kimem.app መልሲ ኣይህብን",
                "It's usually back within a minute. This page opens by itself." to "መብዛሕትኡ ግዜ ኣብ ውሽጢ ደቒቕ ይምለስ። እዚ ገጽ ባዕሉ ይኽፈት።",
                "Connecting…" to "ይራኸብ ኣሎ…",
                "This page opens by itself when the connection is back." to "ርክብ ምስ ተመልሰ እዚ ገጽ ባዕሉ ይኽፈት።",
                "Trying again by itself every few seconds." to "ኣብ ነፍሲ ወከፍ ውሑዳት ካልኢታት ባዕሉ ደጊሙ ይፍትን።",
                "No internet. Kimem opens again by itself when it's back. Tap to try now." to "ኢንተርነት የለን። ምስ ተመልሰ ቅመም ባዕሉ ይኽፈት። ሕጂ ንምፍታን ጠውቑ።",
                "Can't reach the Main. Looking for it… Tap to try now." to "ነቲ ቀንዲ ክንረኽቦ ኣይከኣልናን። ንደልዮ ኣለና… ሕጂ ንምፍታን ጠውቑ።",
                "Trying again…" to "ደጊምና ንፍትን ኣለና…",
                "Connecting… This page opens by itself when the connection is back." to "ይራኸብ ኣሎ… ርክብ ምስ ተመልሰ እዚ ገጽ ባዕሉ ይኽፈት።",
                "Try again" to "ደጊምካ ፈትን",
                "Change how this device connects" to "እዚ መሳርሒ ብኸመይ ከም ዝራኸብ ቀይር",
                "Stop the Main on this device?" to "ኣብዚ መሳርሒ ዘሎ ቀንዲ ይቋረጽ?",
                "The other phones and tablets work through this device. If you change it, they stop working until a device is made the Main again." to "ካልኦት ተሌፎናትን ታብሌታትን ብዚ መሳርሒ እዮም ዝሰርሑ። እንተቐዪርኩምዎ፡ ሓደ መሳርሒ ደጊሙ ቀንዲ ክሳብ ዝኸውን ምስራሕ የቋርጹ።",
                "Keep it the Main" to "ቀንዲ ይጽናሕ",
                "Stop the Main" to "ቀንዲ ኣቋርጽ",
                "This Wi-Fi keeps devices apart, so the Main can't be reached on it. Tap here and join the Main's hotspot." to "እዚ ዋይፋይ መሳርሒታት ይፈላልዮም፤ ብእኡ ነቲ ቀንዲ ምርካብ ኣይከኣልን። ኣብዚ ጠውቑ እሞ ሆትስፖት እቲ ቀንዲ ተጸንበሩ።",
                "No internet. Working on the restaurant's Main tablet now; nothing is lost." to "ኢንተርነት የለን። ሕጂ ኣብቲ ቀንዲ ታብሌት ቤት መግቢ ይሰርሕ ኣሎ፤ ዋላ ሓንቲ ኣይጠፍእን።",
                "Can't reach the Main. Working on kimem.app for now; nothing is lost." to "ነቲ ቀንዲ ምርካብ ኣይተኻእለን። ንሕጂ ኣብ kimem.app ይሰርሕ ኣሎ፤ ዋላ ሓንቲ ኣይጠፍእን።",
                "The Main is back. Working on it again." to "እቲ ቀንዲ ተመሊሱ። ከም ብሓድሽ ኣብኡ ይሰርሕ ኣሎ።",
                "Internet is back. Working on kimem.app again." to "ኢንተርነት ተመሊሱ። ደጊም ኣብ kimem.app ይሰርሕ ኣሎ።",
                "Kimem moved to the restaurant's other Main tablet. Sign in again if asked." to "Kimem ናብቲ ካልኣይ ቀንዲ ታብሌት ቤት መግቢ ተቐይሩ። እንተተሓቲትኩም ደጊምኩም እተዉ።",
                "This tablet is the spare now. It shows the Main's screens; sign in again if asked." to "እዚ ታብሌት ሕጂ ተጠባባቒ እዩ። ስክሪናት እቲ ቀንዲ የርኢ፤ እንተተሓቲትኩም ደጊምኩም እተዉ።",
                "This tablet is the Main now." to "እዚ ታብሌት ሕጂ እቲ ቀንዲ እዩ።",
                "No internet. Looking for the restaurant's Main tablet… If the Wi-Fi is off, tap here and join the Main's hotspot." to "ኢንተርነት የለን። ነቲ ቀንዲ ታብሌት ቤት መግቢ ንደልዮ ኣለና… ዋይፋይ እንተጠፊኡ ኣብዚ ጠውቑ እሞ ሆትስፖት እቲ ቀንዲ ተጸንበሩ።",
                "This device isn't on Wi-Fi. Tap here, then join the restaurant's Wi-Fi or the Main's hotspot." to "እዚ መሳርሒ ኣብ ዋይፋይ የለን። ኣብዚ ጠውቑ፡ ድሕሪኡ ምስ ዋይፋይ ቤት መግቢ ወይ ሆትስፖት እቲ ቀንዲ ተራኸቡ።",
                "Can't reach the Main. Looking for it on this Wi-Fi… Tap to find it or scan its QR code." to "ነቲ ቀንዲ ክንረኽቦ ኣይከኣልናን። ኣብዚ ዋይፋይ ንደልዮ ኣለና… ንምርካቡ ወይ QR ኮዱ ንምንባብ ጠውቑ።",
                "The Main isn't answering. Searching for it… If the Wi-Fi is down, join the Main's hotspot. Tap to change." to "እቲ ቀንዲ መልሲ ኣይህብን። ንደልዮ ኣለና… ዋይፋይ እንተጠፊኡ ምስ ሆትስፖት እቲ ቀንዲ ተራኸቡ። ንምቕያር ጠውቑ።",
                "No Wi-Fi: the other devices can't reach this Main. Tap to turn on its hotspot." to "ዋይፋይ የለን፤ ካልኦት መሳርሒታት ነዚ ቀንዲ ክረኽብዎ ኣይክእሉን። ሆትስፖቱ ንምውላዕ ጠውቑ።",
                "Kimem on this device is starting again…" to "ኣብዚ መሳርሒ ዘሎ ቅመም እንደገና ይጅምር ኣሎ…",
                "Turn on Kimem here, then come back." to "ኣብዚ ቅመም ኣብርሁ፣ ድሕሪኡ ተመለሱ።",
                "A Kimem update is ready. Tap to install." to "ሓድሽ ምምሕያሽ ቅመም ድሉው እዩ። ንምጽዓን ጠውቑ።",
            ),
        )

        /** A small GET; the body, or null when it didn't answer 200. */
        fun get(url: String, timeout: Int): String? = runCatching {
            val c = Net.open(url)
            c.connectTimeout = timeout
            c.readTimeout = timeout
            try {
                if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else null
            } finally {
                c.disconnect()
            }
        }.getOrNull()
    }
}
