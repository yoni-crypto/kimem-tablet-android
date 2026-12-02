package app.kimem.tablet

import android.util.Log
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Main tablet: hands out the Kimem app itself over plain http on the restaurant Wi-Fi (port 8738), so
 * a phone opens http://<this tablet>:8738 in its browser and needs nothing installed. The files are the
 * ones this tablet runs (Bundles.open), so a phone always gets the same version as the main tablet.
 * The page then talks to LanServer (8737); everything on it is encrypted in the web app (net/link.ts).
 *
 * Only GET/HEAD of the app's own files: no listing, nothing outside the bundle, small requests only.
 */
class LanHttp(private val bundles: Bundles) {
    private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(6)

    fun start() {
        if (socket != null) return
        val s = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(PORT), 32)
        }
        socket = s
        Thread({
            Log.i(TAG, "serving the app on $PORT")
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: SocketException) { break }
                pool.execute { serve(c) }
            }
        }, "kimem-http").apply { isDaemon = true }.start()
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun serve(c: Socket) {
        c.use { sock ->
            sock.soTimeout = 15_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val line = readLine(input) ?: return
            // Skip the headers: nothing in them changes the answer.
            var n = 0
            while (true) {
                val h = readLine(input) ?: return
                if (h.isEmpty()) break
                if (++n > 100) return
            }
            val parts = line.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            if (method != "GET" && method != "HEAD") return reply(out, 405, "text/plain", "Kimem: GET only".toByteArray())
            val path = try { URLDecoder.decode(parts[1].substringBefore('?'), "UTF-8") } catch (e: Exception) { return reply(out, 400, "text/plain", ByteArray(0)) }
            if (path.contains("..") || path.contains('\\')) return reply(out, 404, "text/plain", "Not found".toByteArray())
            val res = bundles.open(path) ?: return reply(out, 404, "text/plain", "Not found".toByteArray())
            if (res.statusCode == 404 || res.data == null) return reply(out, 404, "text/plain", "Not found".toByteArray())
            val type = res.mimeType + if (res.mimeType.startsWith("text/") || res.mimeType == "application/json") "; charset=utf-8" else ""
            // No length up front (the bundle may be inside the APK): the body ends when the connection closes.
            out.write(head(200, type, null))
            if (method == "GET") res.data.use { it.copyTo(out, 64 * 1024) }
            out.flush()
        }
    }

    private fun reply(out: OutputStream, code: Int, type: String, body: ByteArray) {
        out.write(head(code, type, body.size.toLong()))
        out.write(body)
        out.flush()
    }

    private fun head(code: Int, type: String, length: Long?): ByteArray {
        val status = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found"; else -> "Method Not Allowed" }
        val sb = StringBuilder("HTTP/1.1 $code $status\r\n")
            .append("Content-Type: $type\r\n")
            // Every file is asked again: the main tablet may have updated, and a phone must not mix versions.
            .append("Cache-Control: no-cache\r\n")
            .append("X-Content-Type-Options: nosniff\r\n")
            .append("Connection: close\r\n")
        if (length != null) sb.append("Content-Length: $length\r\n")
        return sb.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1)
    }

    /** One header line (CRLF or LF), at most 8 KB. */
    private fun readLine(input: BufferedInputStream): String? {
        val b = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch == -1) return if (b.isEmpty()) null else b.toString()
            if (ch == '\n'.code) return b.toString().trimEnd('\r')
            if (b.length >= 8192) return null
            b.append(ch.toChar())
        }
    }

    companion object {
        const val TAG = "KimemHttp"
        const val PORT = 8738
    }
}
