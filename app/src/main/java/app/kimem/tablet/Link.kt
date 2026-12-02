package app.kimem.tablet

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * A staff tablet's one link to the main tablet, over whichever path works (docs/TABLET.md → How the
 * devices talk): the restaurant Wi-Fi first; if that's been down for a few seconds (router off, power
 * cut), Direct; back to Wi-Fi as soon as it answers again. The web app sees one connection that
 * drops for a moment on a switch, says hello again and carries on; its outbox covers the gap.
 */
class Link(private val nearby: Nearby, private val emit: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var hub: String? = null
    @Volatile private var active: String? = null // "wifi" | "direct" | null
    @Volatile private var directEndpoint: String? = null

    private val lan = LanClient(object : LanClient.Listener {
        override fun up() {
            main.post { lanUp() }
        }
        override fun down() {
            main.post { lanDown() }
        }
        override fun message(text: String) {
            if (active == "wifi") emit(JSONObject().put("t", "peer-msg").put("data", text))
        }
    })

    private val direct = object : Nearby.Listener {
        override fun opened(endpoint: String) {
            main.post { directUp(endpoint) }
        }
        override fun message(endpoint: String, text: String) {
            if (active == "direct" && endpoint == directEndpoint) emit(JSONObject().put("t", "peer-msg").put("data", text))
        }
        override fun closed(endpoint: String) {
            main.post { directDown(endpoint) }
        }
    }

    /**
     * While neither Wi-Fi nor Direct is up: a fresh search for the main tablet now, and again every
     * RETRY until one of them is (a failed attempt never comes back by itself).
     */
    private val tryDirect: Runnable = object : Runnable {
        override fun run() {
            val h = hub ?: return
            if (active != null) return
            nearby.findAgain(h, direct)
            main.postDelayed(this, RETRY)
        }
    }

    fun connect(hubId: String, host: String, port: Int) {
        hub = hubId
        lan.connect(host, port)
        // A page reload asks again: tell it what's up now.
        if (active != null) emit(state(true))
        else {
            main.removeCallbacks(tryDirect)
            main.postDelayed(tryDirect, WIFI_GRACE)
        }
    }

    fun send(text: String) {
        when (active) {
            "wifi" -> lan.send(text)
            "direct" -> directEndpoint?.let { nearby.send(it, text) }
        }
    }

    private fun state(up: Boolean) = JSONObject().put("t", "peer-state").put("up", up).apply { if (up) put("via", active) }

    private fun lanUp() {
        main.removeCallbacks(tryDirect)
        nearby.stopFinding()
        if (active == "direct") {
            // Wi-Fi is back: move over, then let Direct go.
            emit(state(false))
            directEndpoint?.let { nearby.disconnect(it) }
            directEndpoint = null
        }
        active = "wifi"
        emit(state(true))
    }

    private fun lanDown() {
        if (active != "wifi") return
        active = null
        emit(state(false))
        main.removeCallbacks(tryDirect)
        main.postDelayed(tryDirect, WIFI_GRACE)
    }

    private fun directUp(endpoint: String) {
        if (lan.isOpen) {
            nearby.disconnect(endpoint)
            return
        }
        main.removeCallbacks(tryDirect)
        directEndpoint = endpoint
        active = "direct"
        emit(state(true))
    }

    private fun directDown(endpoint: String) {
        if (endpoint != directEndpoint) return
        directEndpoint = null
        if (active == "direct") {
            active = null
            emit(state(false))
        }
        main.removeCallbacks(tryDirect)
        main.postDelayed(tryDirect, 2_000)
    }

    companion object {
        /** How long Wi-Fi may be gone before trying Direct (a router restart or a busy moment is often shorter). */
        const val WIFI_GRACE = 6_000L
        /** How often to search again for the main tablet while not connected. */
        const val RETRY = 20_000L
    }
}
