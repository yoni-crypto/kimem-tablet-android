package app.kimem.tablet

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finding the Main on the Wi-Fi without typing addresses, two ways at once:
 * - it announces "_kimem._tcp" with its id and name (NSD, the same mDNS printers use);
 * - many routers and phone hotspots drop those announcements, so the device also asks every address
 *   on its own network (and the hotspot's) whether Kimem answers on port 3300 (a few seconds).
 */
class Discovery(context: Context, private val emit: (JSONObject) -> Unit) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val multicast = wifi.createMulticastLock("kimem-nsd").apply { setReferenceCounted(false) }
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val found = ConcurrentHashMap<String, JSONObject>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private val pool = Executors.newFixedThreadPool(48)
    @Volatile private var sweeping = false

    fun announce(id: String, name: String, port: Int) {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        val info = NsdServiceInfo().apply {
            serviceName = "Kimem ${name.take(40)}"
            serviceType = TYPE
            setPort(port)
            setAttribute("id", id)
            setAttribute("name", name.take(60))
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "announced ${info.serviceName}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "announce failed $code")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
        }
        registration = l
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
    }

    @Synchronized
    fun look(on: Boolean) {
        if (on == (discovery != null)) {
            if (on) send()
            return
        }
        if (!on) {
            discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
            discovery = null
            multicast.release()
            return
        }
        multicast.acquire()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                Log.w(TAG, "discovery failed $code")
                synchronized(this@Discovery) { discovery = null }
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                // Keep the last address: a lost announcement often comes back with the same one.
            }
        }
        discovery = l
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        sweepLoop()
    }

    /** While looking: asks the whole network every 15 s. */
    private fun sweepLoop() {
        Thread {
            while (synchronized(this) { discovery != null }) {
                sweep()
                Thread.sleep(15_000)
            }
        }.start()
    }

    private fun sweep() {
        if (sweeping) return
        sweeping = true
        try {
            val prefixes = LinkedHashSet<String>()
            // The hotspot's own address (when this device joined a phone's hotspot, the Main may be that phone).
            @Suppress("DEPRECATION")
            wifi.dhcpInfo?.gateway?.takeIf { it != 0 }?.let { g -> prefixes += "${g and 0xff}.${g shr 8 and 0xff}.${g shr 16 and 0xff}" }
            for (a in localAddresses()) prefixes += a.substringBeforeLast('.')
            val mine = localAddresses().toSet()
            val jobs = prefixes.take(3).flatMap { p -> (1..254).map { "$p.$it" } }.filter { it !in mine }.map { host ->
                pool.submit {
                    val st = status(host, PORT_DEFAULT) ?: return@submit
                    val name = nameOf(st)
                    val id = idOf(st)
                    found[id] = JSONObject().put("id", id).put("name", name.ifBlank { "Kimem" }).put("host", host).put("port", PORT_DEFAULT)
                    send()
                }
            }
            for (j in jobs) runCatching { j.get(5, TimeUnit.SECONDS) }
        } finally {
            sweeping = false
        }
    }

    private fun status(host: String, port: Int): JSONObject? = runCatching {
        val c = URL("http://$host:$port/api/box/local/status").openConnection() as HttpURLConnection
        c.connectTimeout = 700
        c.readTimeout = 2500
        try {
            if (c.responseCode != 200) return null
            JSONObject(c.inputStream.bufferedReader().readText()).takeIf { it.optBoolean("box") && it.optBoolean("paired") }
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    // Older Androids resolve one service at a time.
    @Synchronized
    private fun resolve(info: NsdServiceInfo) {
        queue.addLast(info)
        next()
    }

    @Synchronized
    private fun next() {
        if (resolving) return
        val info = queue.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) = done()
            override fun onServiceResolved(info: NsdServiceInfo) {
                val id = info.attributes["id"]?.toString(Charsets.UTF_8)
                @Suppress("DEPRECATION")
                val host = info.host?.hostAddress
                if (id != null && host != null) {
                    found[id] = JSONObject()
                        .put("id", id)
                        .put("name", info.attributes["name"]?.toString(Charsets.UTF_8) ?: info.serviceName)
                        .put("host", host)
                        .put("port", info.port)
                    send()
                }
                done()
            }
        })
    }

    private fun done() {
        synchronized(this) { resolving = false }
        next()
    }

    private fun send() {
        emit(JSONObject().put("t", "found").put("hubs", JSONArray(found.values.toList())))
    }

    fun stop() {
        look(false)
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    companion object {
        const val TAG = "KimemNsd"
        const val TYPE = "_kimem._tcp."
        private const val PORT_DEFAULT = 3300

        fun nameOf(st: JSONObject) = listOf(st.optString("org"), st.optString("branch")).filter { it.isNotBlank() }.joinToString(" · ")

        /** The Main's id: its box id, or (Kimem before 7 Dec doesn't say it) a stand-in from its names. */
        fun idOf(st: JSONObject) = st.optString("boxId").ifEmpty { "n-" + Integer.toHexString(nameOf(st).hashCode()) }

        /** This device's IPv4 addresses on Wi-Fi, Ethernet or its own hotspot (not mobile data). */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !Regex("^(rmnet|ccmni|dummy|tun|p2p)").containsMatchIn(it.name) }
                .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { it.hostAddress ?: "" } }
                .filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }
}
