package app.kimem.tablet

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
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

    /** This tablet can run Kimem itself (LocalServer): 64-bit, with the runtime inside the app. */
    @JavascriptInterface
    fun canRunHere(): Boolean = LocalServer.available(ctx)

    /** From now on this tablet runs Kimem itself; Kimem's own first screen asks for the code. */
    @JavascriptInterface
    fun runHere() = activity.runOnUiThread { activity.runHere() }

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

    /** App 1.16+: kimem.app over the offline screens while kimem.app runs the restaurant. */
    @JavascriptInterface
    fun showCloud(url: String) = activity.runOnUiThread { activity.showCloud(url) }

    /** The offline screens again (the main tablet runs the restaurant). */
    @JavascriptInterface
    fun showLocal() = activity.runOnUiThread { activity.showLocal() }

    /**
     * What the direct link to the main tablet needs, and whether it's on: Bluetooth, Wi-Fi, location
     * (only Android 12 and older need it for finding nearby tablets), and Kimem being allowed to use them.
     * null: not needed or not on this device.
     */
    @JavascriptInterface
    fun radios(): String {
        val bt = runCatching { (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled }.getOrNull()
        val wifi = runCatching { (ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled }.getOrNull()
        val loc = if (Build.VERSION.SDK_INT > 32) null else runCatching {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (Build.VERSION.SDK_INT >= 28) lm?.isLocationEnabled else lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true || lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
        }.getOrNull()
        return JSONObject()
            .put("bluetooth", bt ?: JSONObject.NULL)
            .put("wifi", wifi ?: JSONObject.NULL)
            .put("location", loc ?: JSONObject.NULL)
            .put("allowed", activity.directPermissions().isEmpty())
            .toString()
    }

    /** Android's own switch for one of them: "bluetooth", "wifi", "location" or "allow". */
    @JavascriptInterface
    fun turnOn(what: String) = activity.runOnUiThread {
        val go = { i: Intent -> runCatching { activity.startActivity(i) }.isSuccess }
        when (what) {
            "bluetooth" -> {
                // Asking needs permission to use Bluetooth first (Android 12+).
                if (activity.directPermissions().isNotEmpty()) activity.askDirectPermissions()
                else if (!go(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))) go(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            "wifi" -> if (Build.VERSION.SDK_INT >= 29) go(Intent(Settings.Panel.ACTION_WIFI)) else go(Intent(Settings.ACTION_WIFI_SETTINGS))
            "location" -> go(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            "allow" -> activity.askDirectPermissions()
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
