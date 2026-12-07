package app.kimem.tablet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

/**
 * Which network a request goes over. A phone on the Main's hotspot (or on a router whose internet is
 * down) has Wi-Fi without internet, and Android then sends everything over mobile data, where the
 * Main's address (192.168.x.x) leads nowhere: the Main "can't be found" though it is right there.
 * So: the Main's addresses always go over Wi-Fi, kimem.app over whatever has internet.
 */
object Net {
    private var cm: ConnectivityManager? = null

    fun init(context: Context) {
        cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    @Suppress("DEPRECATION")
    private fun all(): List<Pair<Network, NetworkCapabilities>> {
        val c = cm ?: return emptyList()
        return runCatching { c.allNetworks.mapNotNull { n -> c.getNetworkCapabilities(n)?.let { n to it } } }.getOrDefault(emptyList())
    }

    /** The Wi-Fi this device is on (the restaurant's, or the Main's hotspot), internet or not. */
    fun wifi(): Network? = all().firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }?.first

    /** A network that really reaches the internet (Android checked it), for kimem.app. */
    fun internet(): Network? = all().firstOrNull { it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }?.first

    /** 10.x, 172.16-31.x, 192.168.x, 169.254.x: an address on the local network, never the internet. */
    fun isLocal(host: String?): Boolean {
        val p = host?.split('.')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 4 } ?: return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168) || (p[0] == 169 && p[1] == 254)
    }

    fun open(url: String): HttpURLConnection {
        val u = URL(url)
        val n = if (isLocal(u.host)) wifi() else internet()
        return ((n?.let { runCatching { it.openConnection(u) }.getOrNull() }) ?: u.openConnection()) as HttpURLConnection
    }

    /**
     * The pages themselves (WebView) follow the app's network: on the Wi-Fi while they come from the
     * Main, the phone's normal choice while they come from kimem.app.
     */
    fun pagesOnWifi(on: Boolean) {
        val c = cm ?: return
        val want = if (on) wifi() else null
        if (c.boundNetworkForProcess != want) runCatching { c.bindProcessToNetwork(want) }
    }
}
