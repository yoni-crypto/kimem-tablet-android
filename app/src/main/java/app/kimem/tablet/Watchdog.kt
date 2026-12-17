package app.kimem.tablet

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Brings Kimem back after Android closes it. A phone short of memory closes the whole app (seen on
 * the A32 Main in a rush and while updating), and Android then waits longer each time before it
 * starts the app's service again: 70 s, then 4 minutes, while every device in the restaurant waits.
 * An alarm is kept by Android itself, not by the app, so it still goes off after the app is gone:
 * every minute on the Main (Kimem here starts again within a minute), every few minutes elsewhere
 * (new-order alerts come back). Starting what already runs does nothing.
 */
class Watchdog : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        check(context)
    }

    companion object {
        private const val TAG = "Kimem"

        /** The alarm went off: start what should be running (nothing, if it runs), then the next look. */
        fun check(ctx: Context) {
            if (!setUp(ctx)) return
            if (LocalServer.chosen(ctx)) runCatching { KeepAliveService.start(ctx) }.onFailure { Log.w(TAG, "watchdog: main: ${it.message}") }
            runCatching { AlertService.start(ctx) }
            runCatching { PrintService.start(ctx) }
            arm(ctx)
        }

        /** Sets the next look (the app and the Main's service call this; it never starts anything). */
        fun arm(ctx: Context) {
            if (!setUp(ctx)) return
            schedule(ctx, if (LocalServer.chosen(ctx)) 60_000L else 5 * 60_000L)
        }

        private fun setUp(ctx: Context) = !ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getString("mode", "").isNullOrEmpty()

        private fun schedule(ctx: Context, inMs: Long) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, Watchdog::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val at = SystemClock.elapsedRealtime() + inMs
            // An exact alarm may start the app's services from the background; a plain one only when the
            // app is exempt from battery saving (the Main asks for that).
            runCatching {
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }.onFailure { Log.w(TAG, "watchdog: ${it.message}") }
        }
    }
}
