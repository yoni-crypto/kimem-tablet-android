package app.kimem.tablet

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * kimem.app's own pages inside the app, for the screens the tablet doesn't have offline (reports,
 * team, stock, menu, settings…). A separate screen with a plain WebView: no KimemNative bridge, only
 * kimem.app pages (anything else opens in the browser). The kimem.app sign-in is kept between visits
 * (cookies), like a browser.
 */
class CloudActivity : Activity() {
    private lateinit var web: WebView
    private var files: ValueCallback<Array<Uri>>? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent?.getStringExtra(EXTRA_URL)?.takeIf { allowed(Uri.parse(it)) }
        if (url == null) {
            finish()
            return
        }
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
        val bg = Color.parseColor("#FAFAF8")
        val ink = Color.parseColor("#1A1A19")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        // A bar back to the tablet: kimem.app's pages have their own menus, this only closes the window.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), 0, dp(16f), 0)
            setBackgroundColor(bg)
        }
        val close = TextView(this).apply {
            text = "←  " + (intent.getStringExtra(EXTRA_BACK) ?: "Back to the tablet")
            setTextColor(ink)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "kimem.app"
            setTextColor(Color.parseColor("#6B6B66"))
            textSize = 13f
            gravity = Gravity.END
        }
        bar.addView(close, LinearLayout.LayoutParams(WRAP_CONTENT, dp(52f)).apply { gravity = Gravity.CENTER_VERTICAL })
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val line = android.view.View(this).apply { setBackgroundColor(Color.parseColor("#E6E4DF")) }

        web = WebView(this).apply {
            setBackgroundColor(bg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = 100
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            if (BuildConfig.DEBUG) settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    if (allowed(req.url)) return false
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, req.url)) }
                    return true
                }
            }
            // Photo uploads (menu pictures, receipts): the phone's file and camera picker.
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    files?.onReceiveValue(null)
                    files = cb
                    return runCatching { startActivityForResult(params.createIntent(), PICK) }.isSuccess.also { if (!it) files = null }
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)

        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(line, LinearLayout.LayoutParams(MATCH_PARENT, dp(1f)))
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        // Same as the main screen: nothing under the status bar, navigation bar or keyboard.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        window.statusBarColor = bg
        window.navigationBarColor = bg
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        web.loadUrl(url)
    }

    @Deprecated("Activity result API needs AndroidX Activity; this screen is a plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == PICK) {
            files?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            files = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Back is handled here so kimem.app's pages go back first")
    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_BACK = "back"
        private const val PICK = 41

        /** kimem.app only (and, in debug builds, a kimem.app on the laptop over adb reverse). */
        fun allowed(u: Uri): Boolean =
            (u.scheme == "https" && (u.host == "kimem.app" || u.host == "www.kimem.app")) ||
                // The restaurant's Kimem Box on its own Wi-Fi (kimem.app's offline page sends staff there).
                ((u.scheme == "http" || u.scheme == "https") && onLan(u.host)) ||
                // This tablet's own Kimem (LocalServer).
                (u.scheme == "http" && u.host == "127.0.0.1" && u.port == LocalServer.PORT) ||
                (BuildConfig.DEBUG && u.scheme == "http" && (u.host == "localhost" || u.host == "127.0.0.1"))

        /** A private address (10.x, 172.16-31.x, 192.168.x) or a .local name: only the restaurant's own network. */
        fun onLan(host: String?): Boolean {
            val h = host ?: return false
            if (h.endsWith(".local")) return true
            val p = h.split('.').mapNotNull { it.toIntOrNull() }
            if (p.size != 4 || p.any { it !in 0..255 }) return false
            return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
        }
    }
}
