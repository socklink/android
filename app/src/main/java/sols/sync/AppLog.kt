package sols.sync

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logcat plus a small on-device file of warnings, errors and crashes, so they can be
 * emailed later. Never pass clipboard text, passwords or tokens in a message.
 */
object AppLog {
    private const val MAX_BYTES = 256 * 1024

    @Volatile
    private var dir: File? = null

    fun init(context: Context) {
        dir = File(context.filesDir, "logs").apply { mkdirs() }
    }

    fun logFile(): File? = dir?.let { File(it, "errors.log") }

    private fun crashMarker(): File? = dir?.let { File(it, "crash_pending") }

    fun hasPendingCrash(): Boolean = crashMarker()?.exists() == true

    fun clearPendingCrash() {
        crashMarker()?.delete()
    }

    fun w(tag: String, message: String, error: Throwable? = null): Int {
        save("W", tag, message, error)
        return Log.w(tag, message, error)
    }

    fun e(tag: String, message: String, error: Throwable? = null): Int {
        save("E", tag, message, error)
        return Log.e(tag, message, error)
    }

    fun crash(thread: Thread, error: Throwable) {
        e("Crash", "Uncaught exception in thread ${thread.name}", error)
        runCatching { crashMarker()?.createNewFile() }
    }

    @Synchronized
    private fun save(level: String, tag: String, message: String, error: Throwable?) {
        // Logging must never take the app down, so failures here are ignored.
        runCatching {
            val file = logFile() ?: return
            if (file.length() > MAX_BYTES) {
                file.writeText(file.readText().takeLast(MAX_BYTES / 2))
            }
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val trace = error?.let { "\n" + Log.getStackTraceString(it).trimEnd() }.orEmpty()
            file.appendText("$time $level/$tag: $message$trace\n")
        }
    }
}
