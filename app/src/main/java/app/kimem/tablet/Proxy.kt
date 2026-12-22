package app.kimem.tablet

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * A joined device's pages come from here, on the device itself (http://127.0.0.1:3310), and this
 * passes every request on to the Main: over the Wi-Fi when the Main answers there, otherwise through
 * kimem.app, which hands it to the Main over the Main's own line (src/server/box/relay.ts). Some
 * routers silently stop passing traffic between two devices while both stay on the Wi-Fi (seen
 * 11 Dec, both ways, Wi-Fi off and on didn't help); with this, staff don't notice: the page keeps
 * working, a little slower, and goes back to the Wi-Fi by itself.
 *
 * The address never changes either, so a Main that moves to another address (or its hotspot) keeps
 * everyone signed in without moving cookies around.
 */
object Proxy {
    private const val TAG = "Kimem"
    const val PORT = 3310
    const val ORIGIN = "http://127.0.0.1:$PORT"

    /** The Main answered on the Wi-Fi (or nobody knows otherwise yet). */
    @Volatile var lanOk = true
        private set
    /** When kimem.app last said it runs the branch itself (the Main silent 3 minutes: power cut, no internet). */
    @Volatile var coveredAt = 0L
        private set
    fun covered() = System.currentTimeMillis() - coveredAt < 45_000

    /** When a request last had to go through kimem.app (0: never this run). */
    @Volatile var relayedAt = 0L
        private set

    private var started = false
    private lateinit var prefs: SharedPreferences
    private val pool = Executors.newCachedThreadPool()

    fun ensure(ctx: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        prefs = ctx.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)
        Thread({ serve() }, "kimem-proxy").start()
        Thread({ watch() }, "kimem-proxy-watch").start()
    }

    private fun mainHost(): Pair<String, Int>? {
        val h = prefs.getString("mainHost", null) ?: return null
        return Net.withZone(h).removeSurrounding("[", "]").replace("%25", "%") to prefs.getInt("mainPort", LocalServer.PORT)
    }

    private fun relayAuth(): Pair<String, String>? {
        val b = prefs.getString("relayBox", null) ?: return null
        val k = prefs.getString("relayKey", null) ?: return null
        return b to k
    }

    private fun serve() {
        while (true) {
            try {
                ServerSocket().use { ss ->
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 64)
                    while (true) {
                        val s = ss.accept()
                        pool.execute { runCatching { handle(s) }.onFailure { Log.d(TAG, "proxy: ${it.message}") }; runCatching { s.close() } }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "proxy stopped: ${e.message}")
                Thread.sleep(2000)
            }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // The Main on the Wi-Fi: checked every few seconds while it doesn't answer there, and its relay key
    // (only ever given out on the Wi-Fi) kept fresh.

    private fun watch() {
        var lastKey = 0L
        while (true) {
            try {
                if (prefs.getString("mode", "") == "join") {
                    val now = System.currentTimeMillis()
                    if (!lanOk || now - lastKey > 5 * 60_000) {
                        val st = lanStatus()
                        if (st != null) {
                            lastKey = now
                            if (!lanOk) Log.d(TAG, "proxy: the Main answers on the Wi-Fi again")
                            lanOk = true
                            val key = st.optString("relay").takeIf { it.length == 64 }
                            val box = st.optString("boxId").takeIf { it.length == 36 }
                            if (key != null && box != null && (prefs.getString("relayKey", null) != key || prefs.getString("relayBox", null) != box))
                                prefs.edit().putString("relayKey", key).putString("relayBox", box).apply()
                        } else if (lanOk && now - lastKey > 5 * 60_000) lastKey = now - 4 * 60_000 // try again in a minute
                    }
                }
            } catch (_: Exception) {}
            Thread.sleep(if (lanOk) 15_000 else 4_000)
        }
    }

    private fun lanStatus(): JSONObject? {
        val (host, port) = mainHost() ?: return null
        val s = lanSocket(host, port, 2500) ?: return null
        return s.use {
            it.soTimeout = 4000
            it.getOutputStream().write("GET /api/box/local/status HTTP/1.1\r\nHost: $ORIGIN_HOST\r\nConnection: close\r\n\r\n".toByteArray())
            val r = readResponse(BufferedInputStream(it.getInputStream())) ?: return null
            if (r.first != 200) return null
            runCatching { JSONObject(String(r.second)) }.getOrNull()?.takeIf { j -> j.optBoolean("box") }
        }
    }

    private const val ORIGIN_HOST = "127.0.0.1:$PORT"

    private fun lanSocket(host: String, port: Int, timeout: Int): Socket? {
        val s = Net.wifi()?.socketFactory?.createSocket() ?: Socket()
        return try {
            s.connect(InetSocketAddress(host, port), timeout)
            s.tcpNoDelay = true
            s
        } catch (e: Exception) {
            runCatching { s.close() }
            null
        }
    }

    // ------------------------------------------------------------------------------------------------
    // One request from the web view.

    private class Req(val method: String, val path: String, val headers: List<Pair<String, String>>, val head: ByteArray, val body: ByteArray?)

    private fun handle(s: Socket) {
        s.soTimeout = 30_000
        val input = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        val req = readRequest(input) ?: return
        val main = mainHost() ?: return reply(out, 502, "text/plain", "No Main chosen".toByteArray())
        // The Wi-Fi first while it works; one failed call is enough to go through kimem.app at once.
        if (lanOk || relayAuth() == null) {
            val lan = lanSocket(main.first, main.second, if (lanOk) 3000 else 1500)
            if (lan != null) return lan.use { pipe(req, it, out) }
            if (lanOk) Log.d(TAG, "proxy: the Main doesn't answer on the Wi-Fi; through kimem.app")
            lanOk = false
        }
        relay(req, out)
    }

    /** Connections to the Main in use right now, so a Wi-Fi change can cut them all at once. */
    private val open = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())

    /**
     * The Wi-Fi changed (dropped and came back, the router restarted, the Main's hotspot came): every
     * connection to the Main on the old network is dead but doesn't know it, and each one held a page
     * request until its timeout. The screen opens only a few at a time, so a handful of those left it
     * white until the app was closed (21 Dec, Summit). Cut them now; the next requests open new ones,
     * and the Main is checked again at once.
     */
    fun networkChanged() {
        for (s in open.toList()) runCatching { s.close() }
        open.clear()
        lanOk = false
    }

    /** Over the Wi-Fi: the request as it came (closing after one answer), the answer byte for byte. */
    private fun pipe(req: Req, lan: Socket, out: OutputStream) {
        // The live stream pings every 25 s; a page or a button answers in seconds, so 20 s of silence
        // there means the connection is dead, not slow.
        val live = req.path.startsWith("/api/live/stream")
        lan.soTimeout = if (live) 70_000 else 20_000
        open += lan
        try { pipeBody(req, lan, out, live) } finally { open -= lan }
    }

    private fun pipeBody(req: Req, lan: Socket, out: OutputStream, live: Boolean) {
        val o = lan.getOutputStream()
        o.write(req.head)
        req.body?.let { o.write(it) }
        o.flush()
        val buf = ByteArray(16 * 1024)
        val i = lan.getInputStream()
        var got = false
        while (true) {
            val n = try { i.read(buf) } catch (e: java.net.SocketTimeoutException) {
                // No answer at all: the Main is gone from this Wi-Fi. Say so, so the next request tries
                // kimem.app at once instead of waiting here again.
                if (!got && !live) lanOk = false
                throw e
            }
            if (n < 0) break
            got = true
            out.write(buf, 0, n)
            out.flush()
        }
    }

    /** Through kimem.app: the same request, answered by the Main. */
    private fun relay(req: Req, out: OutputStream) {
        val (box, key) = relayAuth() ?: return reply(out, 502, "text/plain", "The Main can't be reached".toByteArray())
        relayedAt = System.currentTimeMillis()
        if (req.path.startsWith("/api/live/stream")) return relayLive(box, key, out)
        // Notifications with the app closed listen on the Wi-Fi only (AlertService tries again later).
        if (req.path.startsWith("/api/app/alerts")) return reply(out, 503, "text/plain", ByteArray(0))
        val h = JSONArray()
        for ((k, v) in req.headers) h.put(JSONArray().put(k).put(v))
        val payload = JSONObject().put("m", req.method).put("p", req.path).put("h", h)
            .put("b", req.body?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: JSONObject.NULL)
        val c = Net.open("${BuildConfig.CLOUD}/api/box/relay")
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 35_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("x-relay-box", box)
            c.setRequestProperty("x-relay-key", key)
            c.outputStream.use { it.write(payload.toString().toByteArray()) }
            if (c.responseCode == 503 && runCatching { JSONObject(c.errorStream.bufferedReader().readText()).optBoolean("covering") }.getOrDefault(false))
                coveredAt = System.currentTimeMillis()
            if (c.responseCode != 200) {
                Log.d(TAG, "proxy: kimem.app said ${c.responseCode} for ${req.path.take(60)}")
                return reply(out, 502, "text/plain", ByteArray(0))
            }
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            val body = Base64.decode(j.optString("b"), Base64.DEFAULT)
            val sb = StringBuilder("HTTP/1.1 ${j.optInt("s", 502)} ${reason(j.optInt("s", 502))}\r\n")
            val hs = j.optJSONArray("h") ?: JSONArray()
            for (n in 0 until hs.length()) {
                val p = hs.optJSONArray(n) ?: continue
                val k = p.optString(0)
                if (k.isEmpty() || k.equals("content-length", true) || k.equals("connection", true) || k.equals("transfer-encoding", true)) continue
                sb.append(k).append(": ").append(p.optString(1).replace("\r", "").replace("\n", "")).append("\r\n")
            }
            sb.append("Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
            out.write(sb.toString().toByteArray())
            if (req.method != "HEAD") out.write(body)
            out.flush()
        } catch (e: Exception) {
            Log.d(TAG, "proxy: through kimem.app failed: ${e.message}")
            runCatching { reply(out, 502, "text/plain", ByteArray(0)) }
        } finally {
            c.disconnect()
        }
    }

    /** The page's live line, from kimem.app (it hears the Main's changes as they go up). */
    private fun relayLive(box: String, key: String, out: OutputStream) {
        val c = Net.open("${BuildConfig.CLOUD}/api/box/relay/live")
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 70_000
            c.setRequestProperty("x-relay-box", box)
            c.setRequestProperty("x-relay-key", key)
            if (c.responseCode != 200) return reply(out, 502, "text/plain", ByteArray(0))
            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val i = c.inputStream
            val buf = ByteArray(4096)
            val until = System.currentTimeMillis() + 120_000
            // Ends now and then: the page connects again, over the Wi-Fi if it's back.
            while (System.currentTimeMillis() < until && !lanOk) {
                val n = i.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            c.disconnect()
        }
    }

    // ------------------------------------------------------------------------------------------------
    // HTTP/1.1, as much as a web view sends and a Node server answers.

    private fun readHead(i: InputStream): ByteArray? {
        val b = ByteArrayOutputStream()
        var last = 0
        while (true) {
            val c = i.read()
            if (c < 0) return null
            b.write(c)
            last = (last shl 8) or c
            if (last == 0x0d0a0d0a) return b.toByteArray()
            if (b.size() > 64 * 1024) return null
        }
    }

    private fun readRequest(i: InputStream): Req? {
        val raw = readHead(i) ?: return null
        val lines = String(raw, Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
        val first = lines.firstOrNull()?.split(" ") ?: return null
        if (first.size < 3) return null
        val headers = lines.drop(1).mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() } }
        val len = headers.firstOrNull { it.first.equals("content-length", true) }?.second?.toIntOrNull()
        val chunked = headers.any { it.first.equals("transfer-encoding", true) && it.second.contains("chunked", true) }
        val body = when {
            len != null && len > 0 -> readN(i, len)
            chunked -> readChunked(i)
            else -> null
        }
        // Over the Wi-Fi the head goes as it came, with one answer per connection and the body's real length.
        val keep = headers.filterNot { it.first.equals("connection", true) || it.first.equals("keep-alive", true) || it.first.equals("transfer-encoding", true) || it.first.equals("content-length", true) || it.first.equals("proxy-connection", true) }
        val head = StringBuilder("${first[0]} ${first[1]} HTTP/1.1\r\n")
        for ((k, v) in keep) head.append(k).append(": ").append(v).append("\r\n")
        if (body != null) head.append("Content-Length: ${body.size}\r\n")
        head.append("Connection: close\r\n\r\n")
        return Req(first[0], first[1], keep, head.toString().toByteArray(Charsets.ISO_8859_1), body)
    }

    private fun readN(i: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = i.read(b, got, n - got)
            if (r < 0) break
            got += r
        }
        return if (got == n) b else b.copyOf(got)
    }

    private fun readLine(i: InputStream): String {
        val b = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) b.append(c.toChar())
        }
        return b.toString()
    }

    private fun readChunked(i: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(i).substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) {
                while (readLine(i).isNotEmpty()) {}
                break
            }
            out.write(readN(i, size))
            readLine(i)
        }
        return out.toByteArray()
    }

    /** A short answer (status, body): for the status check here and the proxy's own errors. */
    private fun readResponse(i: InputStream): Pair<Int, ByteArray>? {
        val raw = readHead(i) ?: return null
        val lines = String(raw, Charsets.ISO_8859_1).split("\r\n")
        val code = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: return null
        val hs = lines.drop(1).mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()
        val body = when {
            hs["content-length"]?.toIntOrNull() != null -> readN(i, hs["content-length"]!!.toInt())
            hs["transfer-encoding"]?.contains("chunked") == true -> readChunked(i)
            else -> i.readBytes()
        }
        return code to body
    }

    private fun reply(out: OutputStream, code: Int, type: String, body: ByteArray) {
        out.write("HTTP/1.1 $code ${reason(code)}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 301 -> "Moved Permanently"; 302 -> "Found"; 303 -> "See Other"; 304 -> "Not Modified"
        307 -> "Temporary Redirect"; 308 -> "Permanent Redirect"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"; 504 -> "Gateway Timeout"
        else -> "Status"
    }
}
