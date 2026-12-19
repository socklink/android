package sols.sync.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.OpenableColumns
import android.system.Os
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import sols.sync.SyncApp
import sols.sync.system.SyncService
import sols.sync.system.TrustedPeersStore
import java.io.File

class ShareActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val incomingIntent = intent
        if (incomingIntent == null || (Intent.ACTION_SEND != incomingIntent.action && Intent.ACTION_SEND_MULTIPLE != incomingIntent.action)) {
            finish()
            return
        }

        val rawUris = getSharedUris(incomingIntent)
        if (rawUris.isEmpty()) {
            Toast.makeText(this, "No files shared", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val safeUris = rawUris.filter { isSafeExternalShareUri(this, incomingIntent, it) }
        if (safeUris.size != rawUris.size || safeUris.isEmpty()) {
            Toast.makeText(this, "Cannot share untrusted or inaccessible file URI", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val store = TrustedPeersStore(applicationContext)
        val peers = store.all()

        if (peers.isEmpty()) {
            Toast.makeText(this, "No paired devices found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val deviceStates = (applicationContext as SyncApp).deviceStates
        val names = safeUris.map { resolveDisplayName(it) }
        val dialogTitle = if (names.size == 1) {
            "Send \"${names[0]}\" to…"
        } else {
            val preview = names.take(2).joinToString(", ")
            val suffix = if (names.size > 2) ", …" else ""
            "Send ${names.size} files ($preview$suffix) to…"
        }

        // Build items list
        val itemTexts = peers.map { peer ->
            val state = deviceStates[peer.deviceId] ?: "Disconnected"
            val displayState = if (state == "Connected") "Online" else "Offline"
            "${peer.name} ($displayState)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(dialogTitle)
            .setItems(itemTexts) { _, which ->
                val selectedPeer = peers[which]
                val state = deviceStates[selectedPeer.deviceId] ?: "Disconnected"
                if (state == "Connected") {
                    for (uri in safeUris) {
                        val sendIntent = Intent(this, SyncService::class.java).apply {
                            action = SyncService.ACTION_SEND_FILE
                            putExtra(SyncService.EXTRA_DEVICE_ID, selectedPeer.deviceId)
                            putExtra(SyncService.EXTRA_FILE_URI, uri.toString())
                            clipData = ClipData.newRawUri(null, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startService(sendIntent)
                    }
                    Toast.makeText(this, "Sending file(s) to ${selectedPeer.name}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "${selectedPeer.name} is offline", Toast.LENGTH_SHORT).show()
                }
                finish()
            }
            .setOnCancelListener {
                finish()
            }
            .setOnDismissListener {
                if (!isFinishing) finish()
            }
            .show()
    }

    private fun resolveDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment ?: "file"
    }

    private fun getSharedUris(intent: Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        if (Intent.ACTION_SEND == intent.action) {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) {
                uris.add(uri)
            }
        } else if (Intent.ACTION_SEND_MULTIPLE == intent.action) {
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (list != null) {
                uris.addAll(list)
            }
        }
        return uris
    }

    companion object {
        /**
         * Rejects confused-deputy URI shares:
         * 1. Only `content://` URIs are accepted (blocks `file://` and symlink paths).
         * 2. Blocks URIs belonging to this app's own ContentProviders.
         * 3. Requires `FLAG_GRANT_READ_URI_PERMISSION` (so Android's UriGrantsManagerService
         *    validated caller access) or explicit caller read permission on API 34+.
         * 4. Verifies the opened file descriptor does not resolve inside our private app dirs.
         */
        fun isSafeExternalShareUri(activity: AppCompatActivity, intent: Intent, uri: Uri): Boolean {
            if (!"content".equals(uri.scheme, ignoreCase = true)) {
                return false
            }
            val pkg = activity.packageName.lowercase()
            val authority = uri.authority?.lowercase() ?: return false
            if (authority == pkg || authority.startsWith("$pkg.")) {
                return false
            }

            val hasReadGrantFlag = (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val callerUid = activity.launchedFromUid
                if (callerUid != Process.myUid()) {
                    val callerPermitted = hasReadGrantFlag || activity.checkUriPermission(
                        uri,
                        0,
                        callerUid,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!callerPermitted) return false
                }
            } else if (!hasReadGrantFlag) {
                return false
            }

            return isFdOutsidePrivateAppDirs(activity, uri)
        }

        fun isFdOutsidePrivateAppDirs(context: Context, uri: Uri): Boolean {
            if (!"content".equals(uri.scheme, ignoreCase = true)) {
                return false
            }
            val privateRoots = buildList<String> {
                add(runCatching { File(context.applicationInfo.dataDir).canonicalPath }.getOrDefault(context.applicationInfo.dataDir))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val deDir = context.createDeviceProtectedStorageContext().dataDir
                    if (deDir != null) {
                        add(runCatching { deDir.canonicalPath }.getOrDefault(deDir.absolutePath))
                    }
                }
                add("/data/data/${context.packageName}")
                add("/proc/")
                add("/sys/")
            }
            return try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val realPath = runCatching { Os.readlink("/proc/self/fd/${pfd.fd}") }.getOrNull()
                    if (realPath != null) {
                        val normalized = runCatching { File(realPath).canonicalPath }.getOrDefault(realPath)
                        val pointsToPrivate = privateRoots.any { root ->
                            normalized == root.trimEnd('/') || normalized.startsWith(root.trimEnd('/') + "/")
                        } || normalized.contains("/${context.packageName}/")
                        !pointsToPrivate
                    } else {
                        true
                    }
                } ?: false
            } catch (_: Exception) {
                false
            }
        }
    }
}
