package app.kimem.tablet

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Finding the main tablet on the Wi-Fi without typing addresses: it announces "_kimem._tcp" with its
 * branch id and name (NSD, the same mDNS printers use); staff tablets look for it.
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
    }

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
    }
}
