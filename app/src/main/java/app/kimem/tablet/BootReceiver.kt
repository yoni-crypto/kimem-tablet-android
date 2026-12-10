package app.kimem.tablet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After a power cut or an app update Kimem opens by itself, once the device has been set up. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val main = LocalServer.chosen(context)
        if ((context.getSharedPreferences("app", Context.MODE_PRIVATE).getString("mode", "") ?: "").isEmpty()) return
        // The Main starts Kimem at once, even before the screen is unlocked: the others are waiting for it.
        if (main) runCatching { KeepAliveService.start(context) }
        // New orders still buzz the phone before anyone opens Kimem again.
        runCatching { AlertService.start(context) }
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
