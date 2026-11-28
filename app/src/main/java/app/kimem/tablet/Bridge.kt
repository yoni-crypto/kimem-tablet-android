package app.kimem.tablet

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * What the web app can ask of Android (window.KimemNative). Plain strings in and out; the matching
 * TypeScript is tablet/src/net/native.ts.
 */
class Bridge(private val activity: MainActivity) {
    private val ctx: Context get() = activity.applicationContext

    @JavascriptInterface
    fun info(): String {
        val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pending = JSONArray()
        val b = activity.bundles
        if (b.pending > 0 && b.pending != b.serving) pending.put(JSONObject().put("kind", "bundle").put("build", b.pending).put("version", b.versionOf(b.pending)))
        val apk = activity.updater.pendingApk
        if (apk > 0) pending.put(JSONObject().put("kind", "apk").put("build", apk).put("version", activity.updater.pendingApkVersion))
        return JSONObject()
            .put("shell", BuildConfig.VERSION_NAME)
            .put("shellBuild", BuildConfig.VERSION_CODE)
            .put("bundle", b.servingBuild)
            .put("bundleVersion", b.versionOf(b.serving))
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("sdk", Build.VERSION.SDK_INT)
            .put("battery", if (level >= 0 && scale > 0) level * 100 / scale else JSONObject.NULL)
            .put("charging", plugged)
            .put("ip", ip() ?: JSONObject.NULL)
            .put("pending", pending)
            .put("direct", activity.nearby.available)
            .toString()
    }

    @JavascriptInterface
    fun ready() = activity.runOnUiThread { activity.started() }

    /** A new order on this kitchen or bar screen: loud ring, and a pop-up when Kimem isn't on screen. */
    @JavascriptInterface
    fun orderAlarm(tag: String, title: String, body: String) = Alarm.order(ctx, tag, title, body, activity.onScreen)

    /** Started (or seen): its pop-up goes. Empty tag: all of them. */
    @JavascriptInterface
    fun clearAlarm(tag: String) = Alarm.clear(ctx, tag.ifEmpty { null })

    @JavascriptInterface
    fun listen(id: String, name: String) = activity.runOnUiThread { activity.listen(id, name) }

    @JavascriptInterface
    fun hubSend(conn: String, text: String) = activity.hubSend(conn, text)

    @JavascriptInterface
    fun hubClose(conn: String) = activity.hubClose(conn)

    @JavascriptInterface
    fun discover(on: Boolean) {
        activity.discovery.look(on)
    }

    @JavascriptInterface
    fun connect(hub: String, host: String, port: Int) = activity.runOnUiThread { activity.connect(hub, host, port) }

    @JavascriptInterface
    fun peerSend(text: String) {
        activity.link.send(text)
    }

    @JavascriptInterface
    fun keepAwake(on: Boolean) = activity.runOnUiThread { activity.keepAwake(on) }

    @JavascriptInterface
    fun checkUpdate() = activity.updater.checkSoon()

    @JavascriptInterface
    fun applyUpdate() = activity.runOnUiThread { activity.applyUpdate() }

    @JavascriptInterface
    fun installApk() = activity.runOnUiThread { activity.installApk() }

    /** A kimem.app page in the app's kimem.app window (CloudActivity); anything else is ignored. */
    @JavascriptInterface
    fun openCloud(url: String, back: String) {
        val u = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return
        if (!CloudActivity.allowed(u)) return
        activity.runOnUiThread {
            activity.startActivity(android.content.Intent(activity, CloudActivity::class.java).putExtra(CloudActivity.EXTRA_URL, url).putExtra(CloudActivity.EXTRA_BACK, back.take(40)))
        }
    }

    private fun ip(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()
}
