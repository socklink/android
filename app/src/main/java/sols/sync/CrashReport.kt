package sols.sync

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import sols.sync.ui.MainActivity

/** Asks the user to email the saved log after a crash. Nothing is sent without them. */
object CrashReport {
    private const val CHANNEL_ID = "crash_report_channel"
    private const val NOTIFICATION_ID = 9001

    /** For crashes in the background, where there is no screen to show a dialog on. */
    fun notifyIfPending(context: Context) {
        if (!AppLog.hasPendingCrash()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Crash reports", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("SockLink crashed")
                .setContentText("Tap to email the error report")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }

    fun askIfPending(activity: Activity) {
        if (!AppLog.hasPendingCrash()) return
        AppLog.clearPendingCrash()
        activity.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        MaterialAlertDialogBuilder(activity)
            .setTitle("SockLink crashed")
            .setMessage("Email the error report? You can read it before sending.")
            .setPositiveButton("Email report") { _, _ -> email(activity) }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun email(activity: Activity) {
        val file = AppLog.logFile()?.takeIf { it.exists() } ?: return
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        val recipient = activity.getString(R.string.crash_report_email)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            if (recipient.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(recipient))
            putExtra(Intent.EXTRA_SUBJECT, "SockLink $version crash report")
            putExtra(
                Intent.EXTRA_TEXT,
                "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n\nWhat were you doing?\n"
            )
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("error log", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // Offer mail apps only.
            selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
        }
        try {
            activity.startActivity(send)
        } catch (e: android.content.ActivityNotFoundException) {
            AppLog.w("CrashReport", "No email app to send the report", e)
            Toast.makeText(activity, "No email app found", Toast.LENGTH_SHORT).show()
        }
    }
}
