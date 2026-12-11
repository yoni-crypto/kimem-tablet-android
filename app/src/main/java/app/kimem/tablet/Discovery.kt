package app.kimem.tablet

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finding the Main on the Wi-Fi without typing addresses, all at once:
 * - like a LAN game: the Main calls out "Kimem is here" every 2 s (a UDP broadcast on port 3301 on
 *   each of its networks, its own hotspot too) and joining devices listen. Found in about 2 s;
 * - the hotspot's own address is asked first: on the Main's hotspot, the Main is the hotspot;
 * - it announces "_kimem._tcp" with its id and name (NSD, the same mDNS printers use);
 * - many routers and phone hotspots drop those announcements, so the device also asks every address
 *   on its own network (and the hotspot's) whether Kimem answers on port 3300 (a few seconds).
 * Every request to the Main goes over Wi-Fi even when that Wi-Fi has no internet (Net).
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
    private val pool = Executors.newFixedThreadPool(8)
    /**
     * The whole-network sweep knocks on 254 addresses, so it goes 3 at a time. Up to 1.64 it was 48
     * at a time, on up to 3 networks, every 15 s: at Summit (11 Dec) the Samsung tablet's network
     * monitor overflowed (ENOBUFS) and the Wi-Fi dropped 8-12 s after every connect, for as long as
     * "Find the Main" was open. It looks like a network scan to routers too.
     */
    private val sweepPool = Executors.newFixedThreadPool(3)
    @Volatile private var lookingSince = 0L
    @Volatile private var lastSweep = 0L
    @Volatile private var sweeping = false
    @Volatile private var calling: Thread? = null
    /** Addresses already checked from a broadcast, and when (asked again after a minute). */
    private val heard = ConcurrentHashMap<String, Long>()

    /** The Main: "Kimem is here" every 2 s on every network it has, until stopCalling(). */
    fun startCalling(id: String, name: String, port: Int) {
        stopCalling()
        val msg = JSONObject().put("kimem", 1).put("id", id).put("name", name).put("port", port).toString().toByteArray()
        calling = Thread {
            while (!Thread.currentThread().isInterrupted) {
                for (to in broadcasts()) runCatching {
                    DatagramSocket().use { s ->
                        s.broadcast = true
                        s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(to), BEACON))
                    }
                }
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
    }

    fun stopCalling() {
        calling?.interrupt()
        calling = null
    }

    @Volatile private var listener: Thread? = null

    /**
     * Joining: hears the Main's call; the address is checked (status) before it's listed. One listener
     * for the app's whole life, opened once: before 1.43 each search opened its own, and a new search
     * right after the last (the Wi-Fi changed) found the port still taken, gave up without a word and
     * heard nothing until the app was closed and opened again.
     */
    private fun listenLoop() {
        if (listener?.isAlive == true) return
        listener = Thread {
            var sock: DatagramSocket? = null
            while (sock == null) {
                sock = runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 1000
                        bind(InetSocketAddress(BEACON))
                    }
                }.getOrElse { Log.w(TAG, "listen: $it, again in 2 s"); null }
                if (sock == null) try { Thread.sleep(2000) } catch (_: InterruptedException) { return@Thread }
            }
            sock.use {
                val buf = ByteArray(1024)
                while (true) {
                    val p = DatagramPacket(buf, buf.size)
                    try { it.receive(p) } catch (_: Exception) { continue }
                    // Heard while not looking: nothing to do with it.
                    if (synchronized(this) { discovery == null }) continue
                    val j = runCatching { JSONObject(String(p.data, 0, p.length)) }.getOrNull() ?: continue
                    if (j.optInt("kimem") != 1) continue
                    val host = p.address?.hostAddress ?: continue
                    val port = j.optInt("port", PORT_DEFAULT)
                    val key = "$host:$port"
                    if (System.currentTimeMillis() - (heard[key] ?: 0) < 60_000) continue
                    heard[key] = System.currentTimeMillis()
                    val name = j.optString("name").takeIf { it.isNotBlank() && it != "null" }
                    pool.submit { checkHeard(host, port, name) }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * The Wi-Fi changed (the router went, the Main's hotspot came): look again from scratch, at once.
     * Addresses heard on the old network mean nothing on the new one.
     */
    fun restart() {
        synchronized(this) {
            if (discovery == null) return
            look(false)
            found.clear()
            blocked.clear()
            look(true)
        }
    }

    /**
     * A Main announced itself (its call, or its name on the Wi-Fi), so it's there: if it still doesn't
     * answer after two more tries, the Wi-Fi is passing its "hello" but not the traffic between devices
     * (some routers keep devices apart: "client isolation"). Seen on a home router in Dec 2026, where
     * the search spun forever. The start page then says so and points at the Main's hotspot.
     */
    private fun checkHeard(host: String, port: Int, name: String?) {
        repeat(3) { i ->
            if (check(host, port)) {
                blocked.remove(host)
                return
            }
            if (synchronized(this) { discovery == null }) return
            if (i < 2) Thread.sleep(3000)
        }
        // Not on the list under another address (IPv4 and IPv6 of the same Main): then it's blocked.
        if (found.values.any { it.optString("name") == name && name != null }) return
        blocked[host] = name ?: ""
        emit(JSONObject().put("t", "blocked").put("name", name ?: ""))
    }

    private val blocked = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Kimem answers at this address: it goes on the list. */
    private fun check(host: String, port: Int): Boolean {
        // This device's own Kimem (it hears its own call): never a Main to join. Tapping it on the Main
        // switched the Main to Join, stopping Kimem on it, and it then looked for itself (Dec 2026).
        if (isSelf(host)) return true
        val st = status(host, port) ?: return false
        val id = idOf(st)
        val dial = Net.withZone(host)
        found[id] = JSONObject().put("id", id).put("name", nameOf(st).ifBlank { "Kimem" }).put("host", dial).put("port", port)
        send()
        return true
    }

    @Suppress("DEPRECATION")
    private fun gateway(): String? = wifi.dhcpInfo?.gateway?.takeIf { it != 0 }?.let { g -> "${g and 0xff}.${g shr 8 and 0xff}.${g shr 16 and 0xff}.${g shr 24 and 0xff}" }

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
        heard.clear()
        runCatching { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
        listenLoop()
        sweepLoop()
    }

    /**
     * While looking: the hotspot's own address every 3 s. The whole network only as a last resort:
     * after 10 s with nothing heard, and then at most every 2 minutes.
     */
    @Volatile private var round = 0

    private fun sweepLoop() {
        // One loop per search: a restart ends the old loop instead of running two side by side.
        val mine = ++round
        lookingSince = System.currentTimeMillis()
        Thread {
            while (synchronized(this) { discovery != null } && round == mine) {
                val now = System.currentTimeMillis()
                if (found.isEmpty() && now - lookingSince >= 10_000 && now - lastSweep >= 120_000) {
                    lastSweep = now
                    sweep()
                } else gateway()?.let { check(it, PORT_DEFAULT) }
                Thread.sleep(3000)
            }
        }.start()
    }

    private fun sweep() {
        if (sweeping) return
        sweeping = true
        try {
            // The hotspot itself first: on the Main's hotspot, it is the Main.
            gateway()?.let { check(it, PORT_DEFAULT) }
            val prefixes = LinkedHashSet<String>()
            // The hotspot's own address (when this device joined a phone's hotspot, the Main may be that phone).
            @Suppress("DEPRECATION")
            wifi.dhcpInfo?.gateway?.takeIf { it != 0 }?.let { g -> prefixes += "${g and 0xff}.${g shr 8 and 0xff}.${g shr 16 and 0xff}" }
            for (a in localAddresses()) prefixes += a.substringBeforeLast('.')
            val mine = localAddresses().toSet()
            // This Wi-Fi only (the hotspot's or this device's own network), not every network it has.
            val jobs = prefixes.take(1).flatMap { p -> (1..254).map { "$p.$it" } }.filter { it !in mine }.map { host ->
                sweepPool.submit {
                    // Found by its announcement meanwhile, or the search stopped: no more knocking.
                    if (found.isNotEmpty() || synchronized(this@Discovery) { discovery == null }) return@submit
                    val st = status(host, PORT_DEFAULT) ?: return@submit
                    val name = nameOf(st)
                    val id = idOf(st)
                    found[id] = JSONObject().put("id", id).put("name", name.ifBlank { "Kimem" }).put("host", host).put("port", PORT_DEFAULT)
                    send()
                }
            }
            for (j in jobs) runCatching { j.get(60, TimeUnit.SECONDS) }
        } finally {
            sweeping = false
        }
    }

    private fun status(host: String, port: Int): JSONObject? = runCatching {
        val c = Net.open("${Net.base(Net.withZone(host), port)}/api/box/local/status")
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
                // A name on the Wi-Fi is not a Main that answers: verify it like a broadcast, or the list
                // offers a dead address and tapping it says "No Kimem at that address". (The announce can
                // be stale for a moment while the Main's Wi-Fi wakes up.) Android also lists the same
                // Main over IPv4 and IPv6; whichever answers is the one kept.
                val name = info.attributes["name"]?.toString(Charsets.UTF_8)
                if (id != null && host != null) pool.submit { checkHeard(host, info.port, name) }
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
        stopCalling()
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    companion object {
        const val TAG = "KimemNsd"
        const val TYPE = "_kimem._tcp."
        private const val PORT_DEFAULT = 3300
        /** The Main's "Kimem is here" call (UDP). */
        const val BEACON = 3301

        /** Where to call out: each network's broadcast address (Wi-Fi, Ethernet, the device's own hotspot). */
        fun broadcasts(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !Regex("^(rmnet|ccmni|dummy|tun|p2p)").containsMatchIn(it.name) }
                .flatMap { i -> i.interfaceAddresses.filter { it.address is Inet4Address && it.address.isSiteLocalAddress }.mapNotNull { it.broadcast?.hostAddress } }
                .distinct() + "255.255.255.255"
        }.getOrDefault(listOf("255.255.255.255"))

        /** "org · branch"; a Kimem still starting says null for both (optString would give "null"). */
        fun nameOf(st: JSONObject) = listOf("org", "branch").map { if (st.isNull(it)) "" else st.optString(it) }.filter { it.isNotBlank() && it != "null" }.joinToString(" · ")

        /** The Main's id: its box id, or (Kimem before 7 Dec doesn't say it) a stand-in from its names. */
        fun idOf(st: JSONObject) = st.optString("boxId").ifEmpty { "n-" + Integer.toHexString(nameOf(st).hashCode()) }

        /** This device's IPv4 addresses on Wi-Fi, Ethernet or its own hotspot (not mobile data). */
        /** An address of this very device (any of its Wi-Fi/hotspot addresses, or loopback). */
        fun isSelf(host: String): Boolean {
            val h = host.substringBefore('%').removeSurrounding("[", "]")
            if (h == "127.0.0.1" || h == "::1" || h == "localhost") return true
            return runCatching {
                NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                    .any { (it.hostAddress ?: "").substringBefore('%').equals(h, ignoreCase = true) }
            }.getOrDefault(false)
        }

        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !Regex("^(rmnet|ccmni|dummy|tun|p2p)").containsMatchIn(it.name) }
                .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { it.hostAddress ?: "" } }
                .filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }
}
