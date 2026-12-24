package sols.sync.agent.desktop

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A word on the desktop screen, in screenshot pixels. */
data class Word(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Readable text on the desktop screen, with positions precise enough to click. */
class Screen(val width: Int, val height: Int, val lines: List<List<Word>>) {

    /** Changes when visible text changes; used to notice actions without effect. */
    val fingerprint: Int = lines.map { l -> l.map { it.text } }.hashCode()

    /**
     * Centre of the text best matching [target], or null. [where] is a hint such as "top left".
     * A label on its own beats the same words inside a sentence.
     */
    fun find(target: String, where: String = ""): Pair<Int, Int>? {
        val wanted = target.split(Regex("\\s+")).map(::normalize).filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return null
        var best: List<Word>? = null
        var bestScore = 0.0
        for (line in lines) {
            for (start in 0..line.size - wanted.size) {
                val span = line.subList(start, start + wanted.size)
                val similarity = span.indices.minOf { similarity(normalize(span[it].text), wanted[it]) }
                if (similarity == 0.0) continue
                val score = similarity * 10 +
                    wanted.size.toDouble() / line.size +
                    if (where.isNotBlank() && inRegion(span, where)) 4.0 else 0.0
                if (score > bestScore) {
                    bestScore = score
                    best = span
                }
            }
        }
        return best?.let { s ->
            (s.minOf { it.left } + s.maxOf { it.right }) / 2 to (s.minOf { it.top } + s.maxOf { it.bottom }) / 2
        }
    }

    /** Every line with its centre. */
    val labels: List<Pair<String, Point>> by lazy {
        lines.filter { it.isNotEmpty() }.map { l ->
            l.joinToString(" ") { it.text } to Point((l.minOf { it.left } + l.maxOf { it.right }) / 2, (l.minOf { it.top } + l.maxOf { it.bottom }) / 2)
        }
    }

    /** Centres of every place [target] can be read as a label of its own, or else anywhere, exactly. */
    fun findAll(target: String): List<Point> {
        val wanted = target.split(Regex("\\s+")).map(::normalize).filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return emptyList()
        val spans = lines.flatMap { line ->
            (0..line.size - wanted.size).map { line.subList(it, it + wanted.size) }
                .filter { span -> span.map { normalize(it.text) } == wanted }
                .map { it to (line.size == wanted.size) }
        }
        val own = spans.filter { it.second }.ifEmpty { spans }
        return own.map { (s, _) ->
            Point((s.minOf { it.left } + s.maxOf { it.right }) / 2, (s.minOf { it.top } + s.maxOf { it.bottom }) / 2)
        }
    }

    private fun inRegion(span: List<Word>, where: String): Boolean {
        val x = span.map { (it.left + it.right) / 2 }.average() / width
        val y = span.map { (it.top + it.bottom) / 2 }.average() / height
        val w = where.lowercase()
        return (!w.contains("top") || y < 0.35) && (!w.contains("bottom") || y > 0.65) &&
            (!w.contains("left") || x < 0.4) && (!w.contains("right") || x > 0.6)
    }

    /**
     * Compact listing for the prompt, top to bottom. Lines sharing words with [goal] are kept
     * first when there isn't room for everything.
     */
    fun describe(goal: String, maxChars: Int, window: Box?): String {
        if (window == null) return describe(goal, maxChars)
        val (front, rest) = lines.filter { it.isNotEmpty() }.partition { window.contains(it.first().left, it.first().top) }
        if (front.isEmpty()) return describe(goal, maxChars)
        val inside = Screen(width, height, front).describe(goal, maxChars * 3 / 4)
        val outside = Screen(width, height, rest).describe(goal, maxChars / 4)
        return "In the front window:\n$inside\nBehind it:\n$outside"
    }

    fun describe(goal: String, maxChars: Int): String {
        val goalWords = goal.split(Regex("\\W+")).map(::normalize).filter { it.length > 2 }.toSet()
        val rendered = lines.filter { it.isNotEmpty() }.map { line ->
            val text = line.joinToString(" ") { it.text }.take(70)
            val relevant = line.any { normalize(it.text) in goalWords }
            Triple(line.first().top, relevant, "[${region(line)}] $text")
        }
        var left = maxChars
        val kept = rendered.sortedWith(compareByDescending<Triple<Int, Boolean, String>> { it.second }.thenBy { it.first })
            .takeWhile { left -= it.third.length + 1; left >= 0 }
        return kept.sortedBy { it.first }.joinToString("\n") { it.third }
    }

    private fun region(line: List<Word>): String {
        val x = line.first().left.toDouble() / width
        val y = line.first().top.toDouble() / height
        val v = if (y < 0.33) "top" else if (y < 0.67) "middle" else "bottom"
        val h = if (x < 0.33) "left" else if (x < 0.67) "center" else "right"
        return "$v $h"
    }

    companion object {
        fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

        /** 1 for equal, less for a prefix or a one-letter OCR slip, 0 for no match. */
        private fun similarity(a: String, b: String): Double = when {
            a == b -> 1.0
            a.isEmpty() || b.isEmpty() -> 0.0
            b.length >= 4 && a.startsWith(b) -> 0.8
            b.length >= 4 && withinOneEdit(a, b) -> 0.7
            else -> 0.0
        }

        private fun withinOneEdit(a: String, b: String): Boolean {
            if (kotlin.math.abs(a.length - b.length) > 1) return false
            val prefix = a.commonPrefixWith(b).length
            val suffix = a.drop(prefix).commonSuffixWith(b.drop(prefix)).length
            return maxOf(a.length, b.length) - prefix - suffix <= 1
        }
    }
}

/** On-device OCR of desktop screenshots. */
class ScreenReader {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun read(bitmap: Bitmap): Screen = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                val lines = result.textBlocks.flatMap { it.lines }.map { line ->
                    line.elements.mapNotNull { e ->
                        e.boundingBox?.let { Word(e.text, it.left, it.top, it.right, it.bottom) }
                    }
                }
                cont.resume(Screen(bitmap.width, bitmap.height, lines))
            }
            .addOnFailureListener { cont.resumeWithException(it) }
    }

    fun close() = recognizer.close()
}
