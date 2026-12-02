package app.kimem.tablet

import android.content.Context
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.Nearby as GmsNearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct: tablet to tablet with no router (Google Nearby Connections: Bluetooth and Wi-Fi Direct,
 * chosen by Android). Star: the main tablet in the middle. Used when the Wi-Fi path fails (router
 * off, power cut). Frames are the same encrypted text as over Wi-Fi; Nearby's own limit per message
 * is 32 KB, so longer ones go in pieces.
 */
class Nearby(context: Context) {
    private val client = GmsNearby.getConnectionsClient(context)
    val available = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    private val partial = ConcurrentHashMap<String, ByteArrayOutputStream>()

    interface Listener {
        fun opened(endpoint: String)
        fun message(endpoint: String, text: String)
        fun closed(endpoint: String)
    }

    private fun payloads(listener: Listener) = object : PayloadCallback() {
        override fun onPayloadReceived(endpoint: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            if (bytes.isEmpty()) return
            val buf = partial.getOrPut(endpoint) { ByteArrayOutputStream() }
            buf.write(bytes, 1, bytes.size - 1)
            if (bytes[0] == LAST) {
                partial.remove(endpoint)
                listener.message(endpoint, buf.toString(Charsets.UTF_8.name()))
            }
        }

        override fun onPayloadTransferUpdate(endpoint: String, update: PayloadTransferUpdate) {}
    }

    private fun lifecycle(listener: Listener, accept: (ConnectionInfo) -> Boolean) = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpoint: String, info: ConnectionInfo) {
            // Anyone may open a connection; only a joined tablet gets past the encryption (net/secure.ts).
            if (accept(info)) client.acceptConnection(endpoint, payloads(listener)) else client.rejectConnection(endpoint)
        }

        override fun onConnectionResult(endpoint: String, result: ConnectionResolution) {
            if (result.status.isSuccess) listener.opened(endpoint)
            else {
                // A refused or broken attempt: say so, or the finder waits for this one forever.
                Log.i(TAG, "connect: ${result.status.statusCode}")
                listener.closed(endpoint)
            }
        }

        override fun onDisconnected(endpoint: String) {
            partial.remove(endpoint)
            listener.closed(endpoint)
        }
    }

    fun send(endpoint: String, text: String) {
        val data = text.toByteArray(Charsets.UTF_8)
        var at = 0
        do {
            val n = minOf(CHUNK, data.size - at)
            val piece = ByteArray(n + 1)
            piece[0] = if (at + n >= data.size) LAST else MORE
            System.arraycopy(data, at, piece, 1, n)
            client.sendPayload(endpoint, Payload.fromBytes(piece))
            at += n
        } while (at < data.size)
    }

    fun disconnect(endpoint: String) = client.disconnectFromEndpoint(endpoint)

    // Main tablet

    private var advertising = false

    fun advertise(hubId: String, listener: Listener) {
        if (!available || advertising) return
        advertising = true
        client.startAdvertising(NAME_PREFIX + hubId, SERVICE, lifecycle(listener) { true }, AdvertisingOptions.Builder().setStrategy(Strategy.P2P_STAR).build())
            .addOnFailureListener {
                advertising = false
                Log.w(TAG, "advertise: ${it.message}")
            }
    }

    // Staff tablet

    private var discovering = false
    private var connecting = false

    /** Look for the main tablet `hubId` and connect to it; stops looking once connected. */
    fun find(hubId: String, listener: Listener) {
        if (!available || discovering) return
        discovering = true
        val life = lifecycle(object : Listener {
            override fun opened(endpoint: String) {
                connecting = false
                stopFinding()
                listener.opened(endpoint)
            }
            override fun message(endpoint: String, text: String) = listener.message(endpoint, text)
            override fun closed(endpoint: String) {
                connecting = false
                listener.closed(endpoint)
            }
        }) { it.endpointName == NAME_PREFIX + hubId }
        client.startDiscovery(SERVICE, object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(endpoint: String, info: DiscoveredEndpointInfo) {
                if (info.endpointName != NAME_PREFIX + hubId || connecting) return
                connecting = true
                client.requestConnection("kimem-tablet", endpoint, life).addOnFailureListener {
                    connecting = false
                    Log.i(TAG, "request: ${it.message}")
                }
            }

            override fun onEndpointLost(endpoint: String) {}
        }, DiscoveryOptions.Builder().setStrategy(Strategy.P2P_STAR).build())
            .addOnFailureListener {
                discovering = false
                Log.w(TAG, "discover: ${it.message}")
            }
    }

    fun stopFinding() {
        connecting = false
        if (!discovering) return
        discovering = false
        client.stopDiscovery()
    }

    /**
     * Look again from scratch. Nearby reports a tablet once per search: after a failed attempt the
     * same search never offers it again, so a fresh search is the only way to retry.
     */
    fun findAgain(hubId: String, listener: Listener) {
        stopFinding()
        find(hubId, listener)
    }

    fun stopAll() {
        client.stopAllEndpoints()
        client.stopAdvertising()
        client.stopDiscovery()
        advertising = false
        discovering = false
    }

    companion object {
        const val TAG = "KimemDirect"
        const val SERVICE = "app.kimem.tablet"
        const val NAME_PREFIX = "kimem:"
        const val CHUNK = 30_000
        const val LAST: Byte = 1
        const val MORE: Byte = 0
    }
}
