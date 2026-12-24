package sols.sync.agent.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow

/** Android's text-to-speech. Other sound gets quieter while it talks. Main thread only. */
class AndroidSpeechOutput(context: Context) : SpeechOutput {
    override val level = MutableStateFlow(0f)
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = if (Build.VERSION.SDK_INT >= 26) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes).build()
    } else null

    private var ready: Boolean? = null
    private var number = 0
    private var waiting: (() -> Unit)? = null
    private var unsaid: String? = null

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        main.post {
            ready = status == TextToSpeech.SUCCESS
            unsaid?.let { unsaid = null; speak(it) }
        }
    }

    init {
        tts.setAudioAttributes(attributes)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) = onMain(id) { level.value = 0.6f }
            // No loudness is reported, so every word makes the bars jump.
            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) =
                onMain(id) { level.value = 0.45f + minOf(end - start, 10) * 0.05f + (start % 3) * 0.01f }
            override fun onDone(id: String) = onMain(id) { finished() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = onMain(id) { finished() }
            override fun onError(id: String, errorCode: Int) = onMain(id) { finished() }
        })
    }

    private fun onMain(id: String, block: () -> Unit) {
        main.post { if (id == number.toString() && waiting != null) block() }
    }

    override fun say(text: String, onDone: () -> Unit) {
        stop()
        waiting = onDone
        if (ready == null) unsaid = text else speak(text)
    }

    private fun speak(text: String) {
        if (waiting == null) return
        if (Build.VERSION.SDK_INT >= 26) audio.requestAudioFocus(focus!!)
        val result = if (ready == true) tts.speak(text.take(LONGEST), TextToSpeech.QUEUE_FLUSH, null, (++number).toString()) else TextToSpeech.ERROR
        // Without a voice the reply is still on the screen; leave time to read it.
        if (result != TextToSpeech.SUCCESS) main.postDelayed(readTime, 1500L + text.length * 50L)
    }

    private val readTime = Runnable { finished() }

    private fun finished() {
        val done = waiting ?: return
        quiet()
        done()
    }

    private fun quiet() {
        waiting = null
        unsaid = null
        level.value = 0f
        main.removeCallbacks(readTime)
        if (Build.VERSION.SDK_INT >= 26) audio.abandonAudioFocusRequest(focus!!)
    }

    override fun stop() {
        if (waiting == null) return
        quiet()
        tts.stop()
    }

    override fun close() {
        stop()
        tts.shutdown()
    }

    private companion object {
        /** The whole reply is on the screen; nobody wants a long one read out. */
        const val LONGEST = 320
    }
}
