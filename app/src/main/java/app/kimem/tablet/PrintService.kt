package app.kimem.tablet

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Prints kitchen tickets and receipts on Bluetooth printers next to this phone or tablet (an `app`
 * printer in Settings → Receipts & printers, docs/PRINTING.md). Every couple of seconds it asks
 * wherever this device's pages come from (the Main, or kimem.app) for that printer's jobs, draws
 * each one as a picture, so Amharic, Tigrinya and Oromo print as they look, and sends it to the
 * printer as ESC/POS raster. It keeps going with the screen off and after a restart.
 */
class PrintService : Service() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val sockets = HashMap<String, BluetoothSocket>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Compat.channels) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Printer", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        val names = attached(this).joinToString(", ") { it.optString("printerName") }
        val n = Compat.note(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Kimem prints here")
            .setContentText(names)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(ONGOING, n)
        if (attached(this).isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            thread = Thread(::loop, "kimem-print").apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    private fun loop() {
        while (running) {
            val list = attached(this)
            if (list.isEmpty()) break
            var busy = false
            for (p in list) {
                busy = runCatching { round(p) }.onFailure { Log.d(TAG, "print: ${it.message}") }.getOrDefault(false) || busy
            }
            try {
                Thread.sleep(if (busy) 300L else 2_000L)
            } catch (_: InterruptedException) {
            }
        }
        running = false
        stopSelf()
    }

    /** One printer: takes its waiting jobs and prints them. True when there was something. */
    private fun round(p: JSONObject): Boolean {
        val id = p.getString("printerId")
        val base = AlertService.base(this)
        val cookie = CookieManager.getInstance().getCookie(base) ?: return false.also { status(id, "error", "Sign in on this device") }
        val org = p.getString("org")
        val c = (URL("$base/api/print/jobs?org=${enc(org)}&printer=${enc(id)}").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Cookie", cookie)
            setRequestProperty("User-Agent", "KimemApp/${BuildConfig.VERSION_NAME} (print)")
        }
        val code = c.responseCode
        if (code == 404) {
            // The printer was removed or changed to another kind in Settings: stop printing it here.
            detach(this, id)
            return false
        }
        if (code != 200) {
            status(id, "error", if (code == 401) "Sign in on this device" else "Can't reach Kimem ($code)")
            return false
        }
        val body = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val jobs = body.optJSONArray("jobs") ?: JSONArray()
        if (jobs.length() == 0) return false
        val paperMm = body.optJSONObject("printer")?.optInt("paperMm", p.optInt("paperMm", 58)) ?: 58
        for (i in 0 until jobs.length()) {
            val j = jobs.getJSONObject(i)
            val err = runCatching { send(p.getString("address"), render(j.getJSONArray("lines"), paperMm, base)) }.exceptionOrNull()
            if (err == null) status(id, "ok", null) else status(id, "error", why(err))
            finish(base, cookie, org, j.getString("id"), err == null, err?.let(::why))
            if (err != null) break // printer off or out of reach: try the rest on the next round
        }
        return true
    }

    private fun why(e: Throwable): String {
        val m = e.message ?: ""
        return when {
            e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException -> "The printer didn't answer over Wi-Fi. Is it on, with paper, on the same Wi-Fi as this device?"
            e is SecurityException -> "Kimem may not use Bluetooth. Open Kimem and allow it."
            m.contains("bluetooth off", true) -> "Bluetooth is off on the device that prints"
            else -> "The printer didn't answer. Is it on, with paper, and near the device?"
        }
    }

    private fun finish(base: String, cookie: String, org: String, id: String, ok: Boolean, error: String?) {
        runCatching {
            val c = (URL("$base/api/print/jobs?org=${enc(org)}").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Cookie", cookie)
                setRequestProperty("Content-Type", "application/json")
            }
            c.outputStream.use { it.write(JSONObject().put("id", id).put("ok", ok).put("error", error ?: JSONObject.NULL).toString().toByteArray()) }
            c.responseCode
            c.disconnect()
        }
    }

    @SuppressLint("MissingPermission")
    private fun send(address: String, bytes: ByteArray) {
        // A Wi-Fi printer (its IP address): raw on port 9100, the same picture as over Bluetooth.
        if (IP.matches(address)) {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress(address, 9100), 5_000)
                s.soTimeout = 10_000
                write(s.getOutputStream(), bytes)
            }
            return
        }
        val bt = getSystemService(BluetoothManager::class.java)?.adapter ?: error("no bluetooth")
        if (!bt.isEnabled) error("bluetooth off")
        var s = sockets[address]
        if (s == null || !s.isConnected) {
            runCatching { s?.close() }
            val d = bt.getRemoteDevice(address)
            runCatching { bt.cancelDiscovery() }
            s = runCatching { d.createRfcommSocketToServiceRecord(SPP).also { it.connect() } }.getOrElse {
                // Some cheap printers only take the insecure channel.
                d.createInsecureRfcommSocketToServiceRecord(SPP).also { it.connect() }
            }
            sockets[address] = s!!
        }
        try {
            write(s!!.outputStream, bytes)
        } catch (e: Exception) {
            runCatching { s?.close() }
            sockets.remove(address)
            throw e
        }
    }

    /** Small pieces: cheap Bluetooth printers drop data sent faster than they print. */
    private fun write(out: OutputStream, bytes: ByteArray) {
        var i = 0
        while (i < bytes.size) {
            val n = minOf(512, bytes.size - i)
            out.write(bytes, i, n)
            out.flush()
            i += n
            Thread.sleep(12)
        }
    }

    private fun status(id: String, status: String, message: String?) {
        val list = attached(this)
        for (i in 0 until list.size) if (list[i].optString("printerId") == id) {
            list[i].put("status", status).put("message", message ?: JSONObject.NULL).put("at", System.currentTimeMillis())
        }
        save(this, list)
    }

    override fun onDestroy() {
        running = false
        thread?.interrupt()
        sockets.values.forEach { runCatching { it.close() } }
        sockets.clear()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Kimem"
        val IP = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private const val CHANNEL = "printer"
        private const val ONGOING = 3
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

        fun attached(ctx: Context): MutableList<JSONObject> {
            val raw = ctx.getSharedPreferences("app", MODE_PRIVATE).getString("printers", "[]") ?: "[]"
            val a = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
            return MutableList(a.length()) { a.getJSONObject(it) }
        }

        @Synchronized
        fun save(ctx: Context, list: List<JSONObject>) {
            ctx.getSharedPreferences("app", MODE_PRIVATE).edit().putString("printers", JSONArray(list).toString()).apply()
        }

        fun attach(ctx: Context, p: JSONObject) {
            val list = attached(ctx).filter { it.optString("printerId") != p.optString("printerId") }.toMutableList()
            list.add(p.put("status", "idle"))
            save(ctx, list)
            start(ctx)
        }

        fun detach(ctx: Context, printerId: String) {
            save(ctx, attached(ctx).filter { it.optString("printerId") != printerId })
        }

        fun start(ctx: Context) {
            if (attached(ctx).isEmpty()) return
            runCatching { Compat.startService(ctx, Intent(ctx, PrintService::class.java)) }
                .onFailure { Log.w(TAG, "print: could not start: ${it.message}") }
        }

        /**
         * A printout (src/lib/print-doc.ts PrintLine[]) drawn as a picture as wide as the paper:
         * 384 dots on 58 mm, 576 on 80 mm. Then GS v 0 raster, a little paper, and the cut.
         */
        fun render(lines: JSONArray, paperMm: Int, site: String? = null): ByteArray {
            val w = if (paperMm <= 58) 384 else 576
            val pad = 4f
            val base = if (paperMm <= 58) 22f else 26f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
            data class Row(val text: String, val right: String?, val center: Boolean, val bold: Boolean, val size: Float, val rule: Boolean, val img: Bitmap? = null, val beside: List<Pair<String, Boolean>> = emptyList())
            val rows = ArrayList<Row>()
            var i = -1
            while (++i < lines.length()) {
                val l = lines.getJSONObject(i)
                val qr = l.optString("qr")
                if (qr.isNotEmpty()) {
                    // The check QR, small on the left, with the closing lines (number, time, thanks)
                    // beside it, so it costs almost no paper.
                    val beside = ArrayList<Pair<String, Boolean>>()
                    while (i + 1 < lines.length()) {
                        val n = lines.getJSONObject(i + 1)
                        if (n.optBoolean("rule") || n.optString("image").isNotEmpty() || n.optString("qr").isNotEmpty()) break
                        val right = if (n.isNull("right")) "" else n.optString("right")
                        beside.add((n.optString("text") + if (right.isNotEmpty()) "  $right" else "") to (n.optBoolean("bold") || n.optBoolean("big")))
                        i++
                    }
                    val code = runCatching { qrBitmap(qr, if (paperMm <= 58) 5 else 6) }.getOrNull()
                    if (code != null) {
                        val textH = beside.size * base * 1.3f
                        rows.add(Row("", null, false, false, maxOf(code.height.toFloat(), textH) / 1.3f + 6f, false, code, beside))
                    } else {
                        for ((t, b) in beside) rows.add(Row(t, null, false, b, base, false))
                    }
                    continue
                }
                val image = l.optString("image")
                if (image.isNotEmpty()) {
                    // The logo, small on the left, with the header lines after it (name, branch,
                    // address) beside it. No logo (offline, removed) prints the lines without it.
                    val beside = ArrayList<Pair<String, Boolean>>()
                    while (i + 1 < lines.length()) {
                        val n = lines.getJSONObject(i + 1)
                        if (n.optBoolean("rule") || n.optString("image").isNotEmpty() || (!n.isNull("right") && n.optString("right").isNotEmpty())) break
                        beside.add(n.optString("text") to (n.optBoolean("bold") || n.optBoolean("big")))
                        i++
                    }
                    val side = if (paperMm <= 58) 88 else 112
                    val src = runCatching {
                        val url = if (image.startsWith("http")) image else (site ?: "").trimEnd('/') + image
                        java.net.URL(url).openStream().use { android.graphics.BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                    if (src != null) {
                        val k = minOf(side.toFloat() / src.width, side.toFloat() / src.height)
                        val sc = Bitmap.createScaledBitmap(src, maxOf(1, (src.width * k).toInt()), maxOf(1, (src.height * k).toInt()), true)
                        val textH = beside.size * base * 1.3f
                        rows.add(Row("", null, false, false, maxOf(sc.height.toFloat(), textH) / 1.3f + 6f, false, sc, beside))
                    } else {
                        for ((t, b) in beside) rows.add(Row(t, null, true, b, base, false))
                    }
                    continue
                }
                val size = if (l.optBoolean("big")) base * 1.7f else base
                val bold = l.optBoolean("bold") || l.optBoolean("big")
                if (l.optBoolean("rule")) {
                    rows.add(Row("", null, false, false, base * 0.6f, true))
                    continue
                }
                paint.textSize = size
                paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                val right = if (l.isNull("right")) null else l.optString("right").takeIf { it.isNotEmpty() }
                val room = w - 2 * pad - (right?.let { paint.measureText(it) + 12f } ?: 0f)
                val parts = wrap(l.optString("text"), paint, room)
                parts.forEachIndexed { k, t -> rows.add(Row(t, if (k == parts.size - 1) right else null, l.optBoolean("center"), bold, size, false)) }
            }
            val height = rows.sumOf { (it.size * 1.3f).toDouble() }.toInt() + 8
            val bmp = Bitmap.createBitmap(w, height, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp)
            cv.drawColor(Color.WHITE)
            var y = 2f
            for (r in rows) {
                val h = r.size * 1.3f
                if (r.img != null) {
                    // Transparent logos print on white, not black.
                    val bg = Bitmap.createBitmap(r.img.width, r.img.height, Bitmap.Config.ARGB_8888)
                    Canvas(bg).apply { drawColor(Color.WHITE); drawBitmap(r.img, 0f, 0f, null) }
                    cv.drawBitmap(bg, pad, y + (h - 6f * 1.3f - bg.height) / 2f, null)
                    val tx = pad + bg.width + 16f
                    var ty = y + (h - 6f * 1.3f - r.beside.size * base * 1.3f) / 2f
                    for ((t, b) in r.beside) {
                        paint.textSize = base
                        paint.typeface = if (b) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        cv.drawText(t, tx, ty + base, paint)
                        ty += base * 1.3f
                    }
                } else if (r.rule) {
                    val dash = Paint().apply { color = Color.BLACK; strokeWidth = 2f; pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f) }
                    cv.drawLine(pad, y + h / 2, w - pad, y + h / 2, dash)
                } else {
                    paint.textSize = r.size
                    paint.typeface = if (r.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    val baseline = y + r.size
                    val x = if (r.center) (w - paint.measureText(r.text)) / 2 else pad
                    cv.drawText(r.text, x, baseline, paint)
                    r.right?.let { cv.drawText(it, w - pad - paint.measureText(it), baseline, paint) }
                }
                y += h
            }
            return raster(bmp) + byteArrayOf(0x1D, 0x56, 0x42, 0) // the printer feeds exactly to its cutter, then cuts
        }

        /** A QR code with `k` dots per square (about 0.7 mm), black on white, with a 2-square margin. */
        private fun qrBitmap(text: String, k: Int): Bitmap {
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, mapOf(com.google.zxing.EncodeHintType.MARGIN to 2, com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M))
            val bmp = Bitmap.createBitmap(m.width * k, m.height * k, Bitmap.Config.ARGB_8888)
            for (y in 0 until bmp.height) for (x in 0 until bmp.width) bmp.setPixel(x, y, if (m.get(x / k, y / k)) Color.BLACK else Color.WHITE)
            return bmp
        }

        private fun wrap(text: String, paint: Paint, room: Float): List<String> {
            if (text.isEmpty()) return listOf("")
            val out = ArrayList<String>()
            for (para in text.split("\n")) {
                var line = ""
                for (word in para.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                    val next = if (line.isEmpty()) word else "$line $word"
                    if (paint.measureText(next) <= room) line = next
                    else {
                        if (line.isNotEmpty()) out.add(line)
                        line = word
                        while (paint.measureText(line) > room && line.length > 1) {
                            var n = line.length - 1
                            while (n > 1 && paint.measureText(line, 0, n) > room) n--
                            out.add(line.substring(0, n))
                            line = line.substring(n)
                        }
                    }
                }
                out.add(line)
            }
            return out
        }

        /** ESC @, then the picture as GS v 0 in bands of 128 rows (some printers choke on one big image). */
        private fun raster(bmp: Bitmap): ByteArray {
            val w = bmp.width
            val bw = (w + 7) / 8
            val out = java.io.ByteArrayOutputStream()
            out.write(byteArrayOf(0x1B, 0x40))
            val px = IntArray(w)
            var top = 0
            while (top < bmp.height) {
                val h = minOf(128, bmp.height - top)
                out.write(byteArrayOf(0x1D, 0x76, 0x30, 0, (bw and 0xFF).toByte(), (bw shr 8).toByte(), (h and 0xFF).toByte(), (h shr 8).toByte()))
                for (y in top until top + h) {
                    bmp.getPixels(px, 0, w, 0, y, w, 1)
                    val row = ByteArray(bw)
                    for (x in 0 until w) {
                        val c = px[x]
                        val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                        if (lum < 140) row[x shr 3] = (row[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
                    }
                    out.write(row)
                }
                top += h
            }
            bmp.recycle()
            return out.toByteArray()
        }
    }
}
