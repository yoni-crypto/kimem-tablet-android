package app.kimem.tablet

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Waiter and kitchen phones on Android 7 (no notification channels, no startForegroundService).
 * A Main still needs Android 8 or newer.
 */
object Compat {
    val channels get() = Build.VERSION.SDK_INT >= 26

    @Suppress("DEPRECATION")
    fun note(ctx: Context, channel: String, high: Boolean = false): Notification.Builder =
        if (channels) Notification.Builder(ctx, channel)
        else Notification.Builder(ctx).setPriority(if (high) Notification.PRIORITY_HIGH else Notification.PRIORITY_LOW)

    fun startService(ctx: Context, i: Intent) {
        if (channels) ctx.startForegroundService(i) else ctx.startService(i)
    }
}
