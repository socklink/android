package sols.sync.agent.brain

import android.graphics.Bitmap
import com.google.mlkit.genai.common.GenAiException
import kotlinx.coroutines.delay
import sols.sync.AppLog
import sols.sync.agent.core.Brain
import sols.sync.agent.core.PromptTooLong
import sols.sync.agent.core.Question
import sols.sync.agent.core.ScreenImage
import sols.sync.agent.desktop.Shot

/** The model can't be used now; the message says what helps. */
class BrainProblem(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Gemini Nano on the phone. Choices go to ML Kit's Decision API where the phone has it: it answers in
 * a fraction of a second with real probabilities. Elsewhere the model is asked for a number or a word.
 */
class NanoBrain(private val nano: GeminiNano) : Brain {
    /** Set once a decision failed for good, so that the next ones don't try again. */
    private var plainText = false

    override suspend fun weigh(question: Question): List<Double> {
        decided { nano.weigh(question.evidence, question.ask, question.options) }?.let { return it }
        val list = question.options.withIndex().joinToString("\n") { "${it.index + 1}. ${it.value}" }
        val reply = write("${question.evidence}\n$list\n0. none of these\n${question.ask} Reply with its number only.")
        return Choices.fromNumber(reply, question.options.size)
    }

    override suspend fun judge(evidence: String, statement: String): Double =
        decided { nano.likelihood(evidence, statement) }
            ?: Choices.fromYesOrNo(write("$evidence\n\nIs this true? $statement\nReply with yes or no only."))

    /** Null when the phone can't decide this way. */
    private suspend fun <T> decided(block: suspend () -> T): T? {
        if (plainText || !nano.decides()) return null
        return try {
            guarded(block)
        } catch (e: PromptTooLong) {
            null
        } catch (e: GenAiException) {
            AppLog.w(TAG, "the Decision API failed, asking in words", e)
            plainText = true
            null
        }
    }

    override suspend fun write(prompt: String, image: ScreenImage?, careful: Boolean): String = guarded {
        val picture = image?.small()
        when {
            picture != null -> nano.describe(prompt, picture)
            careful -> nano.generateCarefully(prompt)
            else -> nano.generate(prompt)
        }
    }

    /** Waits a moment when the model is busy, and puts the other failures into words. */
    private suspend fun <T> guarded(block: suspend () -> T): T {
        var pause = 500L
        while (true) {
            try {
                return block()
            } catch (e: GenAiException) {
                when (e.errorCode) {
                    GenAiException.ErrorCode.BUSY -> {
                        if (pause > 8000) throw BrainProblem("Gemini Nano is busy. Try again in a moment.", e)
                        delay(pause)
                        pause *= 2
                    }
                    GenAiException.ErrorCode.REQUEST_TOO_LARGE -> throw PromptTooLong(e)
                    GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED ->
                        throw BrainProblem("Gemini Nano has reached its limit for now, to save battery. Try again later.", e)
                    GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED ->
                        throw BrainProblem("Gemini Nano only works while SockLink is open.", e)
                    GenAiException.ErrorCode.NOT_AVAILABLE, GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE, GenAiException.ErrorCode.AICORE_INCOMPATIBLE ->
                        throw BrainProblem("Gemini Nano isn't available on this phone right now.", e)
                    else -> throw e
                }
            }
        }
    }

    private fun ScreenImage.small(): Bitmap? = (this as? Shot)?.bitmap?.let {
        if (it.width <= MODEL_WIDTH) it else Bitmap.createScaledBitmap(it, MODEL_WIDTH, it.height * MODEL_WIDTH / it.width, true)
    }

    private companion object {
        const val TAG = "NanoBrain"
        const val MODEL_WIDTH = 1024
    }
}

/** Reads choices out of plain answers, for phones without the Decision API. */
object Choices {
    /** A model that can't say how sure it is gets the benefit of the doubt, but not full trust. */
    private const val SAID_SO = 0.7

    fun fromNumber(reply: String, options: Int): List<Double> {
        val picked = Regex("\\d+").find(reply)?.value?.toIntOrNull() ?: 0
        return List(options) { if (it == picked - 1) SAID_SO else 0.0 }
    }

    fun fromYesOrNo(reply: String): Double = if (reply.trim().startsWith("y", ignoreCase = true)) SAID_SO else 1 - SAID_SO
}
