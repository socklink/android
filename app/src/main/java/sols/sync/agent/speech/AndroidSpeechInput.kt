package sols.sync.agent.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow

import sols.sync.agent.speech.SpeechInput.Result

/**
 * Android's speech recognition, on the phone itself where that is offered. From Android 13 it gets
 * sound that was cleaned of noise and echo first. Main thread only.
 */
class AndroidSpeechInput(
    private val context: Context,
    /** For the recogniser; null to pass the sound on as it is. */
    private val filter: NoiseFilter? = NoiseFilter(NoiseFilter.GENTLE),
    private val sound: () -> SoundSource = ::PhoneMicrophone,
) : SpeechInput {
    override val level = MutableStateFlow(0f)
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** Turned off when the recogniser can't work with it; then it uses the microphone itself. */
    private var clean = Build.VERSION.SDK_INT >= 33

    /** One hiccup shouldn't end the cleaning for good, so it is only skipped for one round at first. */
    private var skip = false
    private var troubles = 0

    /** Both filters are kept between rounds, because the noise in the room stays the same. */
    private val detector = NoiseFilter()

    /** Rounds in a row in which somebody clearly spoke and nothing was recognised. */
    private var unheard = 0

    /** The round whose results count; anything older is late. */
    private var round: Round? = null
    private val main = Handler(Looper.getMainLooper())

    override fun listen(onResult: (Result) -> Unit) {
        stop()
        when {
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                return onResult(Result.Problem(NO_PERMISSION))
            !onDevice && !SpeechRecognizer.isRecognitionAvailable(context) ->
                return onResult(Result.Problem("This phone has no speech recognition. Type instead."))
        }
        val r = recognizer ?: create().also { recognizer = it }
        val mine = Round(onResult)
        round = mine
        r.setRecognitionListener(mine)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        if (Build.VERSION.SDK_INT >= 33) mine.openMicrophone()?.let {
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, it.pipe)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, NoiseFilter.RATE)
        }
        r.startListening(intent)
        mine.waitForWords()
    }

    private fun create() = if (Build.VERSION.SDK_INT >= 31 && onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    else SpeechRecognizer.createSpeechRecognizer(context)

    override fun stop() {
        if (round != null) recognizer?.cancel()
        round?.closeMicrophone()
        round = null
        level.value = 0f
    }

    override fun close() {
        stop()
        recognizer?.destroy()
        recognizer = null
    }

    private inner class Round(private val onResult: (Result) -> Unit) : RecognitionListener {
        private val current get() = round === this
        private var microphone: CleanMicrophone? = null

        /** With sound from a pipe, the last result can be empty although the words came before. */
        private var said: String? = null

        /** What was said before the last pause: after one, the recogniser starts anew. */
        private var before = ""
        private var finishing = false

        /** Nothing new was understood for a while, whatever the room still sounds like. */
        private val wordsOver = Runnable { finish() }
        private val overdue = Runnable {
            if (!current) return@Runnable
            Log.w(TAG, "the recogniser doesn't answer")
            // It may still be busy, so the next round gets a new one.
            recognizer?.destroy()
            recognizer = null
            nothing()
        }

        fun waitForWords() {
            if (current && !finishing) main.postDelayed(wordsOver, FIRST_WORD_MS)
        }

        private fun waitForMore() {
            if (finishing) return
            main.removeCallbacks(wordsOver)
            main.postDelayed(wordsOver, PAUSE_MS)
        }

        /** Asks for the result, and doesn't wait for it forever. */
        private fun finish() {
            if (!current || finishing) return
            finishing = true
            main.removeCallbacks(wordsOver)
            val sound = microphone
            if (sound == null) recognizer?.stopListening()
            else {
                // The sound ends by itself. Stopping at once would lose what isn't recognised yet.
                sound.finish()
                main.postDelayed(enough, CATCH_UP_MS)
            }
            main.postDelayed(overdue, ANSWER_MS)
        }
        private val enough = Runnable { if (current) recognizer?.stopListening() }

        /** Null when the recogniser should use the microphone itself. */
        fun openMicrophone(): CleanMicrophone? {
            if (!clean || skip) { skip = false; return null }
            microphone = try {
                CleanMicrophone(sound(), filter, detector, { if (current) level.value = it }, { finish() })
            } catch (e: Exception) {
                Log.w(TAG, "no clean sound", e)
                null
            }
            return microphone
        }

        fun closeMicrophone() {
            main.removeCallbacks(wordsOver)
            main.removeCallbacks(overdue)
            main.removeCallbacks(enough)
            microphone?.close()
        }

        /** Tries once more without cleaning the sound. */
        private fun plain() {
            Log.i(TAG, "cleaned sound didn't work")
            skip = true
            if (++troubles >= 2) clean = false
            val again = onResult
            close()
            listen(again)
        }

        private fun end(result: Result) {
            if (!current) return
            closeMicrophone()
            round = null
            level.value = 0f
            onResult(result)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {
            if (!current) return
            said?.let { before = it }
            if (said != null) waitForMore()
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        // Recognisers report about -2 dB for a quiet room and 10 dB for speech close by.
        override fun onRmsChanged(rmsdB: Float) {
            if (current && microphone == null) level.value = ((rmsdB + 2) / 12).coerceIn(0f, 1f)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = whole(partialResults.text() ?: return)
            if (!current || text == said) return
            said = text
            unheard = 0
            waitForMore()
            onResult(Result.Partial(text))
        }

        override fun onResults(results: Bundle?) {
            val text = results.text()?.let(::whole) ?: said ?: return nothing()
            unheard = 0
            end(Result.Final(text))
        }

        /** Some recognisers repeat what came before the pause, others don't. */
        private fun whole(text: String): String {
            val now = text.trim()
            return if (before.isEmpty() || now.startsWith(before, ignoreCase = true)) now else "$before $now"
        }

        private fun nothing() {
            said?.let { return end(Result.Final(it)) }
            if (current && microphone?.spoke == true && ++unheard >= 2) plain() else end(Result.Silence)
        }

        override fun onError(error: Int) {
            if (!current) return
            Log.i(TAG, "speech error $error, on device: $onDevice")
            when {
                error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> nothing()
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> end(Result.Problem(NO_PERMISSION))
                // The language isn't on the phone: the phone's usual recogniser may still have it.
                onDevice && error in MISSING_LANGUAGE && SpeechRecognizer.isRecognitionAvailable(context) -> {
                    onDevice = false
                    val again = onResult
                    close()
                    listen(again)
                }
                finishing -> nothing()
                microphone != null -> plain()
                else -> {
                    recognizer?.destroy()
                    recognizer = null
                    end(Result.Problem("Speech recognition stopped. Tap the microphone to try again, or type."))
                }
            }
        }

        private fun Bundle?.text() =
            this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val TAG = "SpeechInput"
        const val NO_PERMISSION = "Allow the microphone to talk, or type instead."

        /** Without a new word for this long, the user has finished. [VoiceGate] usually notices sooner. */
        private const val PAUSE_MS = 2500L
        private const val FIRST_WORD_MS = 10_000L
        private const val CATCH_UP_MS = 700L
        private const val ANSWER_MS = 2500L

        /** ERROR_LANGUAGE_NOT_SUPPORTED and ERROR_LANGUAGE_UNAVAILABLE. */
        private val MISSING_LANGUAGE = setOf(12, 13)
    }
}
