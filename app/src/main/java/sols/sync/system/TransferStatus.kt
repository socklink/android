package sols.sync.system

import java.util.Locale

/** Snapshot of one running file transfer, shared by the notification and the app UI. */
data class TransferStatus(
    val deviceId: String,
    val filename: String,
    val isUpload: Boolean,
    val bytesDone: Long,
    val totalBytes: Long,
    val bytesPerSec: Long,
    val queued: Int = 0,
    /** True until the file size is known and bytes start moving. */
    val preparing: Boolean = false
) {
    val key: String get() = if (isUpload) "up" else "down:$deviceId"

    val percent: Int
        get() = if (totalBytes > 0) ((bytesDone * 100) / totalBytes).toInt().coerceIn(0, 100) else 0

    val title: String get() = (if (isUpload) "Sending: " else "Receiving: ") + filename

    /** e.g. "45% · 5.2 MB/s · 12s left" */
    fun summary(): String {
        if (preparing) return "Preparing…"
        val parts = mutableListOf("$percent%")
        if (bytesPerSec > 0) {
            parts += "${formatBytes(bytesPerSec)}/s"
            parts += "${formatDuration((totalBytes - bytesDone).coerceAtLeast(0) / bytesPerSec)} left"
        }
        return parts.joinToString(" · ")
    }

    /** e.g. "12.3 MB of 80.0 MB · 2 more in queue" */
    fun detail(): String {
        if (preparing) return queueText()
        val size = "${formatBytes(bytesDone)} of ${formatBytes(totalBytes)}"
        return if (queued > 0) "$size · ${queueText()}" else size
    }

    private fun queueText() = if (queued > 0) "$queued more in queue" else ""

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            var value = bytes / 1024.0
            var unit = 0
            val units = arrayOf("KB", "MB", "GB", "TB")
            while (value >= 1024 && unit < units.lastIndex) {
                value /= 1024
                unit++
            }
            return String.format(Locale.US, "%.1f %s", value, units[unit])
        }

        fun formatDuration(seconds: Long): String = when {
            seconds >= 3600 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
            seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
            else -> "${seconds}s"
        }
    }
}

/**
 * Speed over the last few seconds, and a limit on how often the UI is refreshed
 * (Android drops notification updates that arrive too fast).
 */
class TransferMeter(private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val samples = ArrayDeque<Pair<Long, Long>>().apply { add(clock() to 0L) }
    private var lastPublished = 0L
    private var published = false

    /** Returns the current bytes per second when a refresh is due, otherwise null. */
    fun update(bytesDone: Long, totalBytes: Long): Long? {
        val now = clock()
        if (published && bytesDone < totalBytes && now - lastPublished < REFRESH_MS) return null
        published = true
        lastPublished = now
        samples.addLast(now to bytesDone)
        while (samples.size > 2 && now - samples.first().first > WINDOW_MS) samples.removeFirst()
        val (startTime, startBytes) = samples.first()
        val elapsed = now - startTime
        return if (elapsed > 0) (bytesDone - startBytes) * 1000 / elapsed else 0L
    }

    private companion object {
        const val REFRESH_MS = 500L
        const val WINDOW_MS = 3000L
    }
}
