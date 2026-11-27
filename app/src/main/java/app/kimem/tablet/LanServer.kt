package app.kimem.tablet

import android.util.Log
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Main tablet: a WebSocket server on the restaurant Wi-Fi. Each connection is handed to the web app
 * as an id; text frames go through untouched. Who may stay connected is decided in the web app
 * (tablet/src/net/native.ts: join code, then a token).
 */
class LanServer(port: Int, private val emit: (JSONObject) -> Unit) : WebSocketServer(InetSocketAddress(port)) {
    private val conns = ConcurrentHashMap<String, WebSocket>()

    init {
        isReuseAddr = true
        // Drop a tablet that walked away without closing (no pong for 20 s).
        connectionLostTimeout = 20
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val id = UUID.randomUUID().toString()
        conn.setAttachment(id)
        conns[id] = conn
        emit(JSONObject().put("t", "hub-open").put("conn", id).put("addr", conn.remoteSocketAddress?.address?.hostAddress ?: ""))
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        val id = conn.getAttachment<String>() ?: return
        conns.remove(id)
        emit(JSONObject().put("t", "hub-close").put("conn", id))
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val id = conn.getAttachment<String>() ?: return
        emit(JSONObject().put("t", "hub-msg").put("conn", id).put("data", message))
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w(TAG, "lan server: ${ex.message}")
    }

    override fun onStart() {
        Log.i(TAG, "listening on $port")
    }

    fun send(id: String, text: String) {
        conns[id]?.takeIf { it.isOpen }?.send(text)
    }

    fun close(id: String) {
        conns[id]?.close()
    }

    /** The page reloaded (an update): it lost its connections, so the tablets reconnect. */
    fun closeAll() {
        for (c in conns.values) c.close()
    }

    companion object {
        const val TAG = "KimemLan"
        const val PORT = 8737
    }
}
