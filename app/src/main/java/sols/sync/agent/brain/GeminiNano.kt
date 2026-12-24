package sols.sync.agent.brain

import sols.sync.AppLog
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.decision.BooleanQuestion
import com.google.mlkit.genai.decision.ChoiceQuestion
import com.google.mlkit.genai.decision.DecisionMaker
import com.google.mlkit.genai.decision.DecisionMaking
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerateContentResponse
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerationConfig
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.ModelConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The Gemini Nano variants AICore can serve. Which ones a phone offers has to be asked. */
enum class NanoModel(val title: String, val description: String, internal val preview: Boolean, internal val fast: Boolean) {
    FULL("Gemini Nano Full", "Reads text and images. The released version.", false, false),
    FAST("Gemini Nano Fast", "Quicker answers, less careful.", false, true),
    FULL_PREVIEW("Gemini Nano Full (preview)", "The most capable upcoming version.", true, false),
    FAST_PREVIEW("Gemini Nano Fast (preview)", "The quickest upcoming version, less careful.", true, true);

    companion object {
        fun named(name: String?) = entries.firstOrNull { it.name == name } ?: FULL
    }
}

/**
 * On-device Gemini Nano, served by the system AICore app.
 *
 * AICore decides where the model runs. On Pixel phones with a Tensor chip it runs on the
 * on-chip TPU/NPU automatically; there is no app-side switch for that. We only report which
 * chip we are on so the setup screen can tell the user what to expect.
 */
class GeminiNano(context: Context) {

    sealed interface Availability {
        /** Device/OS can't run Gemini Nano (or AICore hasn't synced its config yet). */
        data class Unsupported(val reason: String) : Availability
        data object Downloadable : Availability
        data object Downloading : Availability
        data object Ready : Availability
    }

    sealed interface Download {
        data class Started(val totalBytes: Long) : Download
        data class Progress(val bytes: Long) : Download
        data object Done : Download
        data class Failed(val message: String) : Download
    }

    private val prefs = context.applicationContext.getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)

    /** The variant in use: the user's choice, or [NanoModel.FULL] when that isn't offered any more. */
    var selected = NanoModel.named(prefs.getString(KEY_MODEL, null))
        private set
    private var model: GenerativeModel? = client(selected)
    private var imageFailures = 0

    private fun client(variant: NanoModel): GenerativeModel? {
        if (Build.VERSION.SDK_INT < 26) return null
        return runCatching {
            Generation.getClient(GenerationConfig.Builder().apply {
                modelConfig = ModelConfig.Builder().apply {
                    releaseStage = if (variant.preview) ModelReleaseStage.PREVIEW else ModelReleaseStage.STABLE
                    preference = if (variant.fast) ModelPreference.FAST else ModelPreference.FULL
                }.build()
            }.build())
        }.getOrNull()
    }

    private fun use(variant: NanoModel) {
        if (variant == selected) return
        model?.close()
        selected = variant
        model = client(variant)
        acceptsImages = true
        imageFailures = 0
    }

    /** Switches to [variant], which should be ready, and remembers it. */
    fun select(variant: NanoModel) {
        use(variant)
        prefs.edit().putString(KEY_MODEL, variant.name).apply()
    }

    /** The variants this phone offers, with whether each still needs downloading. */
    suspend fun offered(): List<Pair<NanoModel, Availability>> = NanoModel.entries.mapNotNull { variant ->
        val own = variant == selected
        val m = (if (own) model else client(variant)) ?: return@mapNotNull null
        try {
            status(m).takeIf { it !is Availability.Unsupported }?.let { variant to it }
        } finally {
            if (!own) m.close()
        }
    }

    suspend fun availability(): Availability {
        val m = model ?: return Availability.Unsupported(
            "Gemini Nano needs Android 8.0 or newer with the AICore system app."
        )
        val state = status(m)
        if (state !is Availability.Unsupported || selected == NanoModel.FULL) return state
        use(NanoModel.FULL)
        return availability()
    }

    /** AICore's own name for the model in use, such as "nano-v3". */
    suspend fun baseName(): String? = runCatching { model?.getBaseModelName() }.getOrNull()

    private suspend fun status(m: GenerativeModel): Availability {
        return try {
            val status = m.checkStatus()
            Log.i(TAG, "checkStatus=$status")
            when (status) {
                FeatureStatus.AVAILABLE -> Availability.Ready
                FeatureStatus.DOWNLOADABLE -> Availability.Downloadable
                FeatureStatus.DOWNLOADING -> Availability.Downloading
                else -> Availability.Unsupported(
                    "This device doesn't support Gemini Nano yet. It works on recent Pixel phones " +
                        "and other flagships with AICore, and needs a locked bootloader."
                )
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "checkStatus failed", e)
            Availability.Unsupported(e.localizedMessage ?: "AICore is not ready on this device.")
        }
    }

    /** Downloads [variant] without switching to it. */
    fun download(variant: NanoModel = selected): Flow<Download> {
        val m = (if (variant == selected) model else client(variant)) ?: error("Gemini Nano unavailable")
        return m.download().map { s ->
            when (s) {
                is DownloadStatus.DownloadStarted -> Download.Started(s.bytesToDownload)
                is DownloadStatus.DownloadProgress -> Download.Progress(s.totalBytesDownloaded)
                DownloadStatus.DownloadCompleted -> Download.Done
                is DownloadStatus.DownloadFailed -> Download.Failed(s.e.localizedMessage ?: "Download failed")
            }
        }
    }

    /** Loads the model into memory so the first spoken command isn't slow. */
    suspend fun warmup() {
        runCatching { model?.warmup() }
    }

    /** Set when the model answers without an image but not with one, so later steps don't keep trying. */
    var acceptsImages = true
        private set

    /** Like [generate], but fails rather than answering without having seen [image]. */
    suspend fun describe(prompt: String, image: Bitmap): String {
        val m = model ?: error("Gemini Nano is not available")
        check(acceptsImages) { "This phone's model can't see images" }
        return m.generateContent(generateContentRequest(ImagePart(image), TextPart(prompt)) { tune() }).text()
    }

    /**
     * One low-temperature completion. [image] is dropped when this device's model is text-only.
     */
    suspend fun generate(prompt: String, image: Bitmap? = null): String {
        val m = model ?: error("Gemini Nano is not available")
        if (image != null && acceptsImages) {
            try {
                return m.generateContent(generateContentRequest(ImagePart(image), TextPart(prompt)) { tune() }).text()
                    .also { imageFailures = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "image input failed, trying text only", e)
                // If this fails too (app in the background, model busy) the image wasn't the problem.
                val reply = m.generateContent(generateContentRequest(TextPart(prompt)) { tune() }).text()
                if (++imageFailures >= 2) acceptsImages = false
                return reply
            }
        }
        return m.generateContent(generateContentRequest(TextPart(prompt)) { tune() }).text()
    }

    // ── Decisions ────────────────────────────────────────────────────────────

    private val decider: DecisionMaker? by lazy { if (Build.VERSION.SDK_INT < 26) null else runCatching { DecisionMaking.getClient() }.getOrNull() }
    private var decides: Boolean? = null

    /** Whether this phone can choose between options without writing, which needs a recent Gemini Nano. */
    suspend fun decides(): Boolean = decides ?: (runCatching { decider?.checkStatus() }.getOrNull() == FeatureStatus.AVAILABLE).also { decides = it }

    /** How likely each of [options] answers [question], going by [state]. The rest to 1 is "none". */
    suspend fun weigh(state: String, question: String, options: List<String>): List<Double> {
        val listed = options.mapIndexed { i, o -> ChoiceQuestion.Option("${i + 1}", o) } + ChoiceQuestion.Option(NONE, "none of these")
        val answer = checkNotNull(decider).decide(state, ChoiceQuestion("choice", question, listed))
        return options.indices.map { answer.probabilities["${it + 1}"]?.toDouble() ?: 0.0 }
    }

    /** How likely [statement] is true, going by [state]. */
    suspend fun likelihood(state: String, statement: String): Double =
        checkNotNull(decider).decide(state, BooleanQuestion("statement", statement)).probabilityTrue.toDouble()

    // ── Planning ─────────────────────────────────────────────────────────────

    private var planner: GenerativeModel? = null
    private var plansWith: NanoModel? = null

    /**
     * Like [generate], but with the full model when the chosen one is the fast one and the full one is
     * on the phone already. Used for plans: they are few, and a wrong one costs more than a second.
     */
    suspend fun generateCarefully(prompt: String): String {
        if (!selected.fast) return generate(prompt)
        if (plansWith != selected) {
            planner?.close()
            planner = listOf(NanoModel.FULL_PREVIEW, NanoModel.FULL).firstNotNullOfOrNull { variant ->
                client(variant)?.let { m -> if (status(m) == Availability.Ready) m else null.also { m.close() } }
            }
            plansWith = selected
        }
        val m = planner ?: return generate(prompt)
        return try {
            m.generateContent(generateContentRequest(TextPart(prompt)) { tune() }).text()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "the full model couldn't answer, using the chosen one", e)
            generate(prompt)
        }
    }

    private fun GenerateContentRequest.Builder.tune() {
        temperature = 0.1f
        topK = 10
        maxOutputTokens = 256
    }

    private fun GenerateContentResponse.text() = candidates.firstOrNull()?.text.orEmpty()

    companion object {
        private const val TAG = "GeminiNano"

        private const val KEY_MODEL = "model"
        private const val NONE = "none"

        /** e.g. "Google Tensor G4" on a Pixel 9, or null when the SoC isn't reported. */
        fun chipName(): String? {
            if (Build.VERSION.SDK_INT < 31) return null
            val soc = Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: return null
            return "${Build.SOC_MANUFACTURER} $soc".trim()
        }

        fun isPixel(): Boolean = Build.MANUFACTURER.equals("Google", ignoreCase = true)
    }
}
