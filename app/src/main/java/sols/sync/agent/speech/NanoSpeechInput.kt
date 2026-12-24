package sols.sync.agent.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import sols.sync.agent.speech.SpeechInput.Result
import java.util.Locale

/**
 * Speech recognition by Gemini Nano, which hears the sound itself instead of getting text that may
 * already be wrong. [backup] listens while Nano isn't ready, and on phones without it. Main thread only.
 */
class NanoSpeechInput(
    private val context: Context,
    private val backup: SpeechInput,
    private val filter: NoiseFilter? = NoiseFilter(NoiseFilter.GENTLE),
    /** Tried in this order. */
    private val languages: List<Locale> = languages(Locale.getDefault()),
    private val sound: () -> SoundSource = ::PhoneMicrophone,
) : SpeechInput {
    override val level = MutableStateFlow(0f)
    private val scope = MainScope()
    private val main = Handler(Looper.getMainLooper())

    /** Null until Nano is known to work here. */
    private var recognizer: SpeechRecognizer? = null
    private val preparing = scope.launch { recognizer = prepare() }

    /** Kept between rounds, because the noise in the room stays the same. */
    private val detector = NoiseFilter()

    /** Failures in a row; after a few, Nano is left alone. */
    private var failures = 0

    /** The round whose results count; anything older is late. */
    private var round: Round? = null

    init {
        scope.launch { backup.level.collect { if (round == null) level.value = it } }
    }

    /** Waits until it is known whether Nano listens here. */
    suspend fun ready(): Boolean {
        preparing.join()
        return recognizer != null
    }

    private suspend fun prepare(): SpeechRecognizer? {
        if (Build.VERSION.SDK_INT < 31) return null
        for (language in languages) {
            var client: SpeechRecognizer? = null
            try {
                client = SpeechRecognition.getClient(speechRecognizerOptions {
                    locale = language
                    preferredMode = SpeechRecognizerOptions.Mode.MODE_ADVANCED
                })
                var status = client.checkStatus()
                Log.i(TAG, "Nano speech in ${language.toLanguageTag()}: status $status")
                if (status == FeatureStatus.DOWNLOADABLE || status == FeatureStatus.DOWNLOADING) {
                    client.download().collect {
                        if (it is DownloadStatus.DownloadStarted) Log.i(TAG, "Nano speech download: ${it.bytesToDownload} bytes")
                        if (it is DownloadStatus.DownloadFailed) Log.w(TAG, "Nano speech download failed", it.e)
                    }
                    status = client.checkStatus()
                }
                if (status == FeatureStatus.AVAILABLE) {
                    runCatching { client.warmup() }.onFailure { if (it is CancellationException) throw it }
                    return client
                }
            } catch (e: CancellationException) {
                client?.close()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "no Nano speech in ${language.toLanguageTag()}", e)
            }
            client?.close()
        }
        return null
    }

    override fun listen(onResult: (Result) -> Unit) {
        stop()
        val nano = recognizer
        // Without permission, the backup says so.
        val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (nano == null || !allowed) return backup.listen(onResult)
        val mine = Round(nano, onResult)
        round = mine
        mine.start()
    }

    override fun stop() {
        round?.close()
        round = null
        backup.stop()
        level.value = 0f
    }

    override fun close() {
        stop()
        scope.cancel()
        recognizer?.close()
        recognizer = null
        backup.close()
    }

    private inner class Round(private val nano: SpeechRecognizer, private val onResult: (Result) -> Unit) {
        private val current get() = round === this
        private var microphone: CleanMicrophone? = null
        private var job: Job? = null

        /** Sentences that won't change any more, and the one that still may. */
        private var settled = ""
        private var open = ""
        private var shown = ""
        private var finishing = false
        private val said get() = "$settled $open".trim()

        private val wordsOver = Runnable { finish() }
        private val overdue = Runnable {
            if (!current) return@Runnable
            Log.w(TAG, "Nano doesn't answer")
            complete()
        }

        fun start() {
            val microphone = try {
                CleanMicrophone(sound(), filter, detector, { if (current) level.value = it }, { finish() })
            } catch (e: Exception) {
                Log.w(TAG, "no sound for Nano", e)
                return useBackup()
            }
            this.microphone = microphone
            main.postDelayed(wordsOver, FIRST_WORD_MS)
            job = scope.launch {
                try {
                    // Without a format this is 16-bit mono at 16 kHz, which is what the microphone gives.
                    val request = speechRecognizerRequest { audioSource = AudioSource.fromPfd(microphone.pipe, AudioSource.Mode.STREAMING) }
                    nano.startRecognition(request).collect(::take)
                    complete()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(e)
                }
            }
        }

        private fun take(response: SpeechRecognizerResponse) {
            if (!current) return
            when (response) {
                is SpeechRecognizerResponse.PartialTextResponse -> open = response.text.trim()
                is SpeechRecognizerResponse.FinalTextResponse -> {
                    settled = "$settled ${response.text.trim()}".trim()
                    open = ""
                }
                is SpeechRecognizerResponse.ErrorResponse -> return fail(response.e)
                is SpeechRecognizerResponse.CompletedResponse -> return complete()
                else -> return
            }
            if (said == shown || said.isEmpty()) return
            shown = said
            if (!finishing) {
                main.removeCallbacks(wordsOver)
                main.postDelayed(wordsOver, PAUSE_MS)
            }
            onResult(Result.Partial(said))
        }

        /** No more sound; Nano still gets time for what it has heard. */
        private fun finish() {
            if (!current || finishing) return
            finishing = true
            main.removeCallbacks(wordsOver)
            microphone?.finish()
            main.postDelayed(overdue, ANSWER_MS)
        }

        private fun complete() {
            if (!current) return
            failures = 0
            val text = spoken(said)
            end()
            onResult(if (text.isEmpty()) Result.Silence else Result.Final(text))
        }

        private fun fail(e: Exception) {
            if (!current) return
            Log.w(TAG, "Nano couldn't listen", e)
            if (said.isNotEmpty()) return complete()
            if (++failures >= 3) {
                recognizer = null
                nano.close()
            }
            useBackup()
        }

        private fun useBackup() {
            end()
            backup.listen(onResult)
        }

        private fun end() {
            close()
            round = null
            level.value = 0f
        }

        fun close() {
            main.removeCallbacks(wordsOver)
            main.removeCallbacks(overdue)
            microphone?.close()
            job?.cancel()
        }
    }

    companion object {
        private const val TAG = "SpeechInput"

        /** Without a new word for this long, the user has finished. [VoiceGate] usually notices sooner. */
        private const val PAUSE_MS = 2500L
        private const val FIRST_WORD_MS = 10_000L
        private const val ANSWER_MS = 4000L

        /** Nano writes sentences, but "type hello" shouldn't type a full stop. */
        internal fun spoken(text: String) = text.trim().let { if (it.endsWith("..")) it else it.removeSuffix(".") }

        /** The phone's language, then American English for other kinds of English, which Nano knows best. */
        fun languages(phone: Locale) = listOfNotNull(phone, Locale.US.takeIf { phone.language == "en" }).distinct()
    }
}
