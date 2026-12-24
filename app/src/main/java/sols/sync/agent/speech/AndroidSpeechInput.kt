package sols.sync.agent.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow

import sols.sync.agent.speech.SpeechInput.Result

/** Android's speech recognition, on the phone itself where that is offered. Main thread only. */
class AndroidSpeechInput(private val context: Context) : SpeechInput {
    override val level = MutableStateFlow(0f)
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** The round whose results count; anything older is late. */
    private var round: Round? = null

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
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        )
    }

    private fun create() = if (Build.VERSION.SDK_INT >= 31 && onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    else SpeechRecognizer.createSpeechRecognizer(context)

    override fun stop() {
        if (round != null) recognizer?.cancel()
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

        private fun end(result: Result) {
            if (!current) return
            round = null
            level.value = 0f
            onResult(result)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        // Recognisers report about -2 dB for a quiet room and 10 dB for speech close by.
        override fun onRmsChanged(rmsdB: Float) {
            if (current) level.value = ((rmsdB + 2) / 12).coerceIn(0f, 1f)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (current) partialResults.text()?.let { onResult(Result.Partial(it)) }
        }

        override fun onResults(results: Bundle?) = end(results.text()?.let { Result.Final(it) } ?: Result.Silence)

        override fun onError(error: Int) {
            if (!current) return
            Log.i(TAG, "speech error $error, on device: $onDevice")
            when {
                error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> end(Result.Silence)
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> end(Result.Problem(NO_PERMISSION))
                // The language isn't on the phone: the phone's usual recogniser may still have it.
                onDevice && error in MISSING_LANGUAGE && SpeechRecognizer.isRecognitionAvailable(context) -> {
                    onDevice = false
                    val again = onResult
                    close()
                    listen(again)
                }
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

        /** ERROR_LANGUAGE_NOT_SUPPORTED and ERROR_LANGUAGE_UNAVAILABLE. */
        private val MISSING_LANGUAGE = setOf(12, 13)
    }
}
