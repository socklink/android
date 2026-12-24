package sols.sync.agent.brain

import android.graphics.Bitmap
import com.google.mlkit.genai.common.GenAiException
import kotlinx.coroutines.delay
import sols.sync.AppLog
import sols.sync.agent.core.Agent
import sols.sync.agent.core.Brain
import sols.sync.agent.core.DecisionRequest
import sols.sync.agent.core.PromptTooLong
import sols.sync.agent.core.ScreenImage
import sols.sync.agent.core.ToolCall
import sols.sync.agent.desktop.Shot

/** The model can't be used now; the message says what helps. */
class BrainProblem(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Gemini Nano on the phone. Uses its function calling when the model has it, else JSON. */
class NanoBrain(private val nano: GeminiNano) : Brain {
    private var tokens = 0

    /** Set once function calling failed, which Google still calls experimental. */
    private var plainJson = false

    private suspend fun callsTools() = !plainJson && nano.callsTools()

    override suspend fun room(agent: Agent, picture: Boolean): Int {
        if (tokens == 0) tokens = nano.tokenLimit()
        val left = tokens - REPLY_TOKENS - if (picture) PICTURE_TOKENS else 0
        return (left * CHARS_PER_TOKEN - ActionJson.instructions(agent).length).toInt().coerceIn(1200, 9000)
    }

    override suspend fun decide(request: DecisionRequest): ToolCall? {
        val image = request.image?.small()
        if (callsTools()) {
            try {
                guarded { nano.call(NanoTools.instructions(request.agent), NanoTools.declare(request.agent.tools), request.prompt, image) }
                    ?.let(NanoTools::read)?.let { return it }
                // It answered in words. Asking for JSON gets an action out of it.
            } catch (e: GenAiException) {
                if (e.errorCode !in setOf(GenAiException.ErrorCode.NOT_SUPPORTED, GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR, GenAiException.ErrorCode.FEATURE_NOT_FOUND)) throw e
                AppLog.w(TAG, "function calling failed, using JSON", e)
                plainJson = true
            }
        }
        return ActionJson.parse(guarded { nano.generate(ActionJson.instructions(request.agent) + "\n\n" + request.prompt + " (JSON)", image) })
    }

    override suspend fun write(prompt: String, image: ScreenImage?): String = guarded {
        val picture = image?.small()
        if (picture != null) nano.describe(prompt, picture) else nano.generate(prompt)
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
        const val REPLY_TOKENS = 256
        const val PICTURE_TOKENS = 600

        /** English is nearer 4; element lists with numbers and quotes are denser. */
        const val CHARS_PER_TOKEN = 2.8
    }
}
