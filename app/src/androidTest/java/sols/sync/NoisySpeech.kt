package sols.sync

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.speech.AndroidSpeechInput
import sols.sync.agent.speech.NoiseFilter
import sols.sync.agent.speech.SoundSource
import sols.sync.agent.speech.SpeechInput
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * What the phone's speech recognition makes of a voice in a noisy room. The voice is the phone's
 * own text-to-speech, mixed with noise here, so neither microphone nor screen is used.
 */
@RunWith(AndroidJUnit4::class)
class NoisySpeech {
    private val tool = InstrumentationRegistry.getInstrumentation()
    private val context = tool.targetContext
    private fun log(text: String) { Log.i("NoisySpeech", text) }

    private fun speak(text: String): FloatArray {
        val ready = CountDownLatch(1)
        val done = CountDownLatch(1)
        val file = File(context.cacheDir, "voice.wav")
        val tts = TextToSpeech(context) { ready.countDown() }
        assertTrue(ready.await(15, TimeUnit.SECONDS))
        tts.language = Locale.US
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = done.countDown()
            @Deprecated("Deprecated in Java") override fun onError(id: String) = done.countDown()
        })
        tts.synthesizeToFile(text, Bundle(), file, "1")
        assertTrue(done.await(20, TimeUnit.SECONDS))
        tts.shutdown()
        val bytes = file.readBytes()
        file.delete()
        fun int(at: Int, size: Int) = (0 until size).sumOf { (bytes[at + it].toInt() and 255) shl (8 * it) }
        val rate = int(24, 4)
        var at = 12
        while (String(bytes, at, 4) != "data") at += 8 + int(at + 4, 4)
        at += 8
        val samples = FloatArray((bytes.size - at) / 2) { int(at + 2 * it, 2).toShort().toFloat() }
        // To 16 kHz.
        return FloatArray((samples.size.toLong() * NoiseFilter.RATE / rate).toInt()) { i ->
            val x = i.toDouble() * rate / NoiseFilter.RATE
            val a = x.toInt().coerceAtMost(samples.size - 2)
            (samples[a] + (samples[a + 1] - samples[a]) * (x - a)).toFloat()
        }
    }

    /** One second of the room, the voice, and the room again; [ratio] is how many dB the voice is louder. */
    private fun room(voice: FloatArray, ratio: Float?, seed: Int): ShortArray {
        val random = Random(seed)
        var low = 0f
        val noise = FloatArray(voice.size + 9 * NoiseFilter.RATE) {
            val white = random.nextFloat() * 2 - 1
            low += (white - low) * .12f
            low * 1.6f + white * .35f + .25f * sin(2 * PI * 100 * it / NoiseFilter.RATE).toFloat()
        }
        fun power(x: FloatArray) = x.sumOf { it.toDouble() * it } / x.size
        val loud = if (ratio == null) 0.0 else Math.sqrt(power(voice) / power(noise) / Math.pow(10.0, ratio / 10.0))
        return ShortArray(noise.size) { i ->
            val v = voice.getOrElse(i - NoiseFilter.RATE) { 0f }
            (v * .6f + noise[i] * loud.toFloat() * .6f).coerceIn(-32768f, 32767f).toInt().toShort()
        }
    }

    private class Recording(private val sound: ShortArray) : SoundSource {
        private var at = 0
        private val start = System.nanoTime()
        override fun read(block: ShortArray): Boolean {
            if (at + block.size > sound.size) return false
            sound.copyInto(block, 0, at, at + block.size)
            at += block.size
            // Twice as fast as a microphone, to save time.
            val wait = at * 500L / NoiseFilter.RATE - (System.nanoTime() - start) / 1_000_000
            if (wait > 0) Thread.sleep(wait)
            return true
        }
        override fun close() {}
    }

    private fun recognise(sound: ShortArray, filter: NoiseFilter?): String {
        val done = CountDownLatch(1)
        var heard = "(no answer)"
        lateinit var input: AndroidSpeechInput
        val start = System.currentTimeMillis()
        tool.runOnMainSync {
            input = AndroidSpeechInput(context, filter) { Recording(sound) }
            input.listen {
                when (it) {
                    is SpeechInput.Result.Partial -> return@listen
                    is SpeechInput.Result.Final -> heard = it.text
                    SpeechInput.Result.Silence -> heard = "(silence)"
                    is SpeechInput.Result.Problem -> heard = "(problem: ${it.message})"
                }
                done.countDown()
            }
        }
        done.await(25, TimeUnit.SECONDS)
        tool.runOnMainSync { input.close() }
        return "$heard   [${(System.currentTimeMillis() - start) / 100 / 10f} s]"
    }

    @Test
    fun compare() {
        val said = InstrumentationRegistry.getArguments().getString("say") ?: "Open files and create a folder named trips"
        val voice = speak(said)
        log("said: $said (${voice.size / 1600 / 10f} s, loudest ${voice.max()})")
        fun list(name: String, default: String) = (InstrumentationRegistry.getArguments().getString(name) ?: default).split(",")
        val words = said.lowercase().split(" ")
        for (least in list("least", "off,.2,.5,.7")) {
            var right = 0
            val results = list("db", "8,6").flatMap { db ->
                list("seeds", "3,4").map { seed ->
                    val heard = recognise(room(voice, db.toFloatOrNull(), seed.toInt()), least.toFloatOrNull()?.let { NoiseFilter(it) })
                    right += words.count { it in heard.lowercase().split(" ") }
                    "$db dB: $heard"
                }
            }
            log("least $least: $right of ${words.size * results.size} words | ${results.joinToString(" | ")}")
        }
    }
}
