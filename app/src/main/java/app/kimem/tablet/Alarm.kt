package app.kimem.tablet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * Loud enough for a bar or a kitchen: new orders ring on the alarm volume (not the media volume a
 * phone keeps low), vibrate, and pop up over other apps when Kimem isn't on screen. Tapping the pop-up
 * opens Kimem. "Closed" says loudly that orders can't reach the device any more.
 */
object Alarm {
    const val ORDERS = "orders"
    private const val CLOSED_ID = 7
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastRing = 0L

    private fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(ORDERS) != null) return
        val c = NotificationChannel(ORDERS, ctx.getString(R.string.channel_orders), NotificationManager.IMPORTANCE_HIGH).apply {
            description = ctx.getString(R.string.channel_orders_about)
            // The sound is played by ring() on the alarm volume; the pop-up itself stays silent.
            setSound(null, null)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 400, 150, 400)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setBypassDnd(true)
        }
        nm.createNotificationChannel(c)
    }

    /** Three loud beeps on the alarm volume and a buzz. Twice in two seconds is one ring. */
    fun ring(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastRing < 2000) return
        lastRing = now
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // A phone's alarm volume is often low or off: bring it to at least 80% for the orders.
        runCatching {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val want = (max * 0.8).toInt().coerceAtLeast(1)
            if (am.getStreamVolume(AudioManager.STREAM_ALARM) < want) am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0)
        }
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1600)
            main.postDelayed({ runCatching { tone.release() } }, 2000)
        }
        runCatching {
            val v = ctx.getSystemService(Vibrator::class.java)
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            @Suppress("DEPRECATION")
            v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 150, 400), -1), attrs)
        }
    }

    private fun open(ctx: Context) = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** A new order: ring, and when Kimem isn't on screen, a pop-up that opens it. */
    fun order(ctx: Context, tag: String, title: String, body: String, visible: Boolean) {
        ring(ctx)
        if (visible) return
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        channel(ctx)
        val n = Notification.Builder(ctx, ORDERS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open(ctx))
            .setFullScreenIntent(open(ctx), true)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(tag, 2, n)
    }

    /** The order was started or the screen opened: its pop-up goes. */
    fun clear(ctx: Context, tag: String?) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (tag == null) nm.activeNotifications.filter { it.id == 2 }.forEach { nm.cancel(it.tag, 2) } else nm.cancel(tag, 2)
    }

    /** Kimem was swiped away: nothing reaches this device until it's opened again. Say so, loudly. */
    fun closed(ctx: Context, hub: Boolean) {
        channel(ctx)
        ring(ctx)
        val n = Notification.Builder(ctx, ORDERS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(ctx.getString(R.string.closed_title))
            .setContentText(ctx.getString(if (hub) R.string.closed_hub else R.string.closed_peer))
            .setStyle(Notification.BigTextStyle().bigText(ctx.getString(if (hub) R.string.closed_hub else R.string.closed_peer)))
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open(ctx))
            .setOngoing(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(CLOSED_ID, n)
    }

    fun opened(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java).cancel(CLOSED_ID)
    }
}
