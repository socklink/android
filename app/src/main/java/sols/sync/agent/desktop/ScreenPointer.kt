package sols.sync.agent.desktop

import sols.sync.AppLog
import sols.sync.agent.brain.GeminiNano
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

/** A position in screenshot pixels. */
data class Point(val x: Int, val y: Int) {
    fun distanceTo(o: Point) = kotlin.math.hypot((x - o.x).toDouble(), (y - o.y).toDouble())
}

/**
 * Turns "the gear icon" into screenshot coordinates by showing Gemini Nano the image.
 *
 * Nano's first answer is in the right area but often tens of pixels off, so it looks again at
 * an enlarged crop around that point. When the target is also readable text, its exact position
 * from OCR is used, and the model's point only decides between several matches.
 */
class ScreenPointer(private val nano: GeminiNano) {

    /** Where [target] can be read as it is, in [window] rather than elsewhere. Null when it isn't clear which place is meant. */
    fun read(screen: Screen?, target: String, window: Box? = null): Point? {
        val everywhere = screen?.findAll(target).orEmpty()
        return everywhere.singleOrNull() ?: everywhere.filter { window?.contains(it.x, it.y) == true }.singleOrNull()
    }

    /** [window] is the part of the screen the user is working in, tried before the rest. */
    suspend fun locate(image: Bitmap, screen: Screen?, target: String, where: String = "", window: Box? = null): Point? {
        val everywhere = screen?.findAll(target).orEmpty()
        val labels = everywhere.filter { window?.contains(it.x, it.y) == true }.ifEmpty { everywhere }
        if (labels.size == 1) return labels.single()
        val description = "${target.take(80)} ${where.take(30)}".trim()
        val rough = window?.let { lookInside(image, it, description) } ?: look(image, description)
        if (labels.isNotEmpty()) {
            return if (rough != null) labels.minBy { it.distanceTo(rough) }
            else screen?.find(target, where)?.let { Point(it.first, it.second) }
        }
        return rough?.let { refine(image, it, description) ?: it }
    }

    /** One look at the whole [image]. */
    suspend fun look(image: Bitmap, description: String): Point? {
        val small = if (image.width <= LOOK_WIDTH) image
        else Bitmap.createScaledBitmap(image, LOOK_WIDTH, image.height * LOOK_WIDTH / image.width, true)
        return ask(small, description)?.let { (x, y) -> inside(image, x * image.width, y * image.height) }
    }

    private suspend fun lookInside(image: Bitmap, box: Box, description: String): Point? {
        val part = Bitmap.createBitmap(image, box.left, box.top, box.width, box.height)
        return look(part, description)?.let { Point(box.left + it.x, box.top + it.y) }
    }

    /** Looks again at an enlarged part of the screen around [near]. */
    suspend fun refine(image: Bitmap, near: Point, description: String): Point? {
        val w = minOf(CROP_WIDTH, image.width)
        val h = minOf(w * 9 / 16, image.height)
        val left = (near.x - w / 2).coerceIn(0, image.width - w)
        val top = (near.y - h / 2).coerceIn(0, image.height - h)
        val crop = Bitmap.createScaledBitmap(
            Bitmap.createBitmap(image, left, top, w, h), LOOK_WIDTH, h * LOOK_WIDTH / w, true
        )
        return ask(crop, description)?.let { (x, y) -> inside(image, left + x * w, top + y * h) }
    }

    private fun inside(image: Bitmap, x: Double, y: Double) =
        Point(x.roundToInt().coerceIn(0, image.width - 1), y.roundToInt().coerceIn(0, image.height - 1))

    private suspend fun ask(image: Bitmap, description: String): Pair<Double, Double>? {
        val reply = try {
            nano.describe(
                "Point to this in the screenshot: $description\n" +
                    "Reply with only [y, x] on a 0-1000 scale, or [] if it is not visible.",
                image
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "couldn't look at the image", e)
            return null
        }
        Log.i(TAG, "'$description' → $reply")
        return parse(reply)
    }

    companion object {
        private const val TAG = "ScreenPointer"
        private const val LOOK_WIDTH = 1024
        private const val CROP_WIDTH = 640

        /** `[y, x]` or `[ymin, xmin, ymax, xmax]` on a 0–1000 grid, as an x/y fraction of the image. */
        fun parse(reply: String): Pair<Double, Double>? {
            val n = Regex("\\[([^\\[\\]]*)]").find(reply)?.groupValues?.get(1).orEmpty()
                .split(',').map { it.trim().toDoubleOrNull() ?: return null }
            if (n.any { it !in 0.0..1000.0 }) return null
            return when (n.size) {
                2 -> n[1] / 1000 to n[0] / 1000
                4 -> (n[1] + n[3]) / 2000 to (n[0] + n[2]) / 2000
                else -> null
            }
        }
    }
}
