package app.kimem.tablet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After a power cut or an app update the tablet opens Kimem by itself. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
        // Only once it's set up (the web app has started at least once).
        if (!prefs.getBoolean("started", false) && !LocalServer.chosen(context)) return
        // Kimem on this tablet starts at once, even before the screen is unlocked.
        if (LocalServer.chosen(context)) runCatching { KeepAliveService.start(context, hub = true) }
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
