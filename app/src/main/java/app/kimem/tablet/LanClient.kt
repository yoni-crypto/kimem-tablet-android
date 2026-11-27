package app.kimem.tablet

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Staff tablet: one connection to the main tablet, kept open. When it drops (out of range, the main
 * tablet restarting) it tries again by itself, every few seconds; the web app keeps working from its
 * own copy meanwhile and sends its outbox when it's back.
 */
class LanClient(private val emit: (JSONObject) -> Unit) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        // Notice a main tablet that vanished without closing.
        .pingInterval(10, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private var target: String? = null
    private var socket: WebSocket? = null
    private var open = false
    private var attempt = 0
    private var generation = 0

    @Synchronized
    fun connect(host: String, port: Int) {
        val url = "ws://$host:$port/"
        if (url == target && socket != null) {
            // Same main tablet: the page may have reloaded and needs to hear the state again.
            if (open) emit(JSONObject().put("t", "peer-state").put("up", true))
            return
        }
        target = url
        socket?.cancel()
        attempt = 0
        dial()
    }

    @Synchronized
    fun send(text: String) {
        if (open) socket?.send(text)
    }

    @Synchronized
    private fun dial() {
        val url = target ?: return
        val gen = ++generation
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@LanClient) {
                    if (gen != generation) return
                    open = true
                    attempt = 0
                }
                emit(JSONObject().put("t", "peer-state").put("up", true).put("addr", url))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen == generation) emit(JSONObject().put("t", "peer-msg").put("data", text))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                lost(gen)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lost(gen)
            }
        })
    }

    private fun lost(gen: Int) {
        val was: Boolean
        val delay: Long
        synchronized(this) {
            if (gen != generation) return
            was = open
            open = false
            socket = null
            // 1 s, 2 s, then every 4 s.
            delay = longArrayOf(1000, 2000, 4000)[minOf(attempt++, 2)]
        }
        if (was) emit(JSONObject().put("t", "peer-state").put("up", false))
        main.postDelayed({
            synchronized(this) { if (gen == generation && socket == null) dial() }
        }, delay)
    }
}
