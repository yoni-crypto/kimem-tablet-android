package app.kimem.tablet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.NetworkInterface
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

    /**
     * The Wi-Fi this device is on (the restaurant's, or the Main's hotspot), internet or not. Never the
     * phone's Wi-Fi Direct link: Samsung keeps an empty one up for Quick Share / Smart View, it also counts
     * as Wi-Fi, and when it came first every request to the Main went nowhere ("Summit isn't answering"
     * on an A50 at Summit, 25 Dec, while the phone itself reached the Main fine). The one with an address wins.
     */
    fun wifi(): Network? {
        val c = cm ?: return null
        val wifis = all().filter {
            (it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                !it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P)
        }
        return (wifis.firstOrNull { n -> runCatching { c.getLinkProperties(n.first)?.linkAddresses?.isNotEmpty() == true }.getOrDefault(false) } ?: wifis.firstOrNull())?.first
    }

    /** A network that really reaches the internet (Android checked it), for kimem.app. */
    fun internet(): Network? = all().firstOrNull { it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }?.first

    /** 10.x, 172.16-31.x, 192.168.x, 169.254.x, a link-local or private IPv6: on this network, never the internet. */
    fun isLocal(host: String?): Boolean {
        val h = host?.removeSurrounding("[", "]") ?: return false
        if (h.contains(':')) {
            val l = h.lowercase()
            return l == "::1" || l.startsWith("fe8") || l.startsWith("fe9") || l.startsWith("fea") || l.startsWith("feb") || l.startsWith("fc") || l.startsWith("fd")
        }
        val p = h.split('.').mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 4 } ?: return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168) || (p[0] == 169 && p[1] == 254)
    }

    /** A host this app can dial: an IPv4 address, a name, or an IPv6 address (with its %zone, if any). */
    fun validHost(host: String): Boolean {
        val h = host.removeSurrounding("[", "]")
        if (h.isEmpty() || h.length > 253) return false
        return if (h.contains(':')) Regex("^[0-9a-fA-F:.%]+$").matches(h) else Regex("^[\\w.-]{1,253}$").matches(h)
    }

    /**
     * http://host:port — an IPv6 address in brackets, its zone as %25 (fe80::1%wlan0 →
     * [fe80::1%25wlan0]). Android's own discovery hands back IPv6 link-local addresses (kimem.app's
     * Main announces both), and "http://fe80::1:3300" is not a URL.
     */
    fun base(host: String, port: Int): String {
        // %25 is how a zone id is written in a URL; accept either spelling and write it once.
        val h = host.removeSurrounding("[", "]").replace("%25", "%")
        return if (h.contains(':')) "http://[${h.replace("%", "%25")}]:$port" else "http://$h:$port"
    }

    /**
     * A link-local IPv6 address needs the interface it is reached over (fe80::1%wlan0). Android's
     * discovery hands it over without one, and without it the address can't be dialed. The same Main
     * announces over IPv4 as well, so an address with no interface found is left alone and that copy
     * is used instead.
     */
    @Suppress("DEPRECATION")
    fun withZone(host: String): String {
        val h = host.removeSurrounding("[", "]")
        if (!h.contains(':') || h.contains('%') || !Regex("^fe[89ab]", RegexOption.IGNORE_CASE).containsMatchIn(h)) return h
        val zone = runCatching { wifi()?.let { cm?.getLinkProperties(it)?.interfaceName } }.getOrNull() ?: runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .firstOrNull { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
                ?.name
        }.getOrNull()
        return if (zone != null) "$h%$zone" else h
    }

    fun open(url: String): HttpURLConnection {
        val u = URL(url)
        // Kimem on this device (the Main's server, the joined device's proxy): no network involved.
        if (u.host == "127.0.0.1" || u.host == "localhost") return u.openConnection() as HttpURLConnection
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
