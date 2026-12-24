package sols.sync.agent.speech

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

/** Where the sound comes from; a test can put a recording here. */
interface SoundSource : Closeable {
    /** Fills [block] and returns false when there is no more. */
    fun read(block: ShortArray): Boolean
}

/**
 * The phone's microphone, without what its own speaker plays. The phone's noise suppression stays
 * off: it is made for calls, and a second filter on top of [NoiseFilter] costs words.
 */
@SuppressLint("MissingPermission") // Checked by AndroidSpeechInput.
class PhoneMicrophone : SoundSource {
    private val record = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION, NoiseFilter.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        maxOf(AudioRecord.getMinBufferSize(NoiseFilter.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), NoiseFilter.RATE / 2)
    )
    private var echo: AcousticEchoCanceler? = null

    init {
        if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); throw IOException("no microphone") }
        val session = record.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) echo = runCatching { AcousticEchoCanceler.create(session)?.apply { enabled = true } }.getOrNull()
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) { close(); throw IOException("microphone busy") }
        Log.i("SpeechInput", "microphone open, echo cancelling: ${echo?.enabled == true}")
    }

    override fun read(block: ShortArray): Boolean {
        var at = 0
        while (at < block.size) {
            val n = record.read(block, at, block.size - at)
            if (n <= 0) return false
            at += n
        }
        return true
    }

    override fun close() {
        runCatching { echo?.release() }
        runCatching { record.stop() }
        record.release()
    }
}

/**
 * Cleans one round of speech and hands it to the recogniser through a pipe. Create, use and
 * [close] it on the main thread; the callbacks arrive there too.
 */
internal class CleanMicrophone(
    private val source: SoundSource,
    private val filter: NoiseFilter?,
    private val detector: NoiseFilter,
    private val onLevel: (Float) -> Unit,
    private val onEnd: () -> Unit,
) : Closeable {
    /** What the recogniser reads. Stays open until [close], because it is handed over late. */
    val pipe: ParcelFileDescriptor
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var open = true
    @Volatile private var listening = true

    /** Whether somebody clearly spoke. */
    @Volatile var spoke = false
        private set

    init {
        val (read, write) = ParcelFileDescriptor.createPipe()
        pipe = read
        thread(name = "microphone") {
            val gate = VoiceGate()
            val block = ShortArray(NoiseFilter.HOP)
            val plain = ShortArray(NoiseFilter.HOP)
            val bytes = ByteArray(block.size * 2)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    var started = false
                    while (open && listening && source.read(block)) {
                        // At first many microphones give only zeros, which would pass for a very quiet room.
                        started = started || block.any { it !in -1..1 }
                        if (!started) continue
                        block.copyInto(plain)
                        filter?.clean(block)
                        for (i in block.indices) {
                            bytes[2 * i] = block[i].toByte()
                            bytes[2 * i + 1] = (block[i].toInt() shr 8).toByte()
                        }
                        out.write(bytes)
                        detector.clean(plain)
                        val end = gate.hear(plain)
                        spoke = gate.spoke
                        val level = gate.level
                        main.post { if (open) onLevel(level) }
                        if (end != null) break
                    }
                }
            } catch (_: IOException) {
                // The recogniser has heard enough and closed its end.
            } finally {
                runCatching { source.close() }
            }
            main.post { if (open) onEnd() }
        }
    }

    /** No more sound; what the recogniser already has stays readable. */
    fun finish() {
        listening = false
    }

    override fun close() {
        open = false
        runCatching { pipe.close() }
    }
}
