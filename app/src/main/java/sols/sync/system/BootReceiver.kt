package sols.sync.system

import sols.sync.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Brings the connection service back after a reboot or an app update, so a paired
 * desktop reconnects without opening the app. Does nothing until a desktop is paired.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        try {
            if (TrustedPeersStore(context).all().isEmpty()) return
            ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java))
        } catch (e: Exception) {
            // Starting a foreground service from the background can be refused; the next
            // time the app is opened the service starts normally.
            AppLog.w("BootReceiver", "Could not start the sync service", e)
        }
    }
}
