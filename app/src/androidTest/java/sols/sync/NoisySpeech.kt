package sols.sync

import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.speech.AndroidSpeechInput
import sols.sync.agent.speech.NanoSpeechInput
import sols.sync.agent.speech.NoiseFilter
import sols.sync.agent.speech.SoundSource
import sols.sync.agent.speech.SpeechInput
import sols.sync.ui.MainActivity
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

    private fun speak(text: String, language: Locale = Locale.US): FloatArray {
        val ready = CountDownLatch(1)
        val done = CountDownLatch(1)
        val file = File(context.cacheDir, "voice.wav")
        val tts = TextToSpeech(context) { ready.countDown() }
        assertTrue(ready.await(15, TimeUnit.SECONDS))
        tts.language = language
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

    private class Recording(private val sound: ShortArray, private val pace: Long = 500) : SoundSource {
        private var at = 0
        private val start = System.nanoTime()
        override fun read(block: ShortArray): Boolean {
            if (at + block.size > sound.size) return false
            sound.copyInto(block, 0, at, at + block.size)
            at += block.size
            // Usually twice as fast as a microphone, to save time.
            val wait = at * pace / NoiseFilter.RATE - (System.nanoTime() - start) / 1_000_000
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

    /**
     * Android's recogniser against Gemini Nano's, on things people ask for, in an American and an
     * Indian voice. Gemini Nano only answers an app that is on the screen. The sound plays at normal
     * speed, so pick a part with the arguments voices, db, kinds and count to keep it short.
     */
    @Test
    fun nanoAgainstAndroid() {
        val main = tool.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        main.runOnUiThread { main.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val india = Locale.forLanguageTag("en-IN")
        fun list(name: String, default: String) = (InstrumentationRegistry.getArguments().getString(name) ?: default).split(",")
        val kinds = list("kinds", "android,nano en-IN,nano en-US")
        try {
            for (voice in list("voices", "en-US,en-IN").map(Locale::forLanguageTag)) {
                val sounds = SAID.take(list("count", "8")[0].toInt()).map { it to speak(it, voice) }
                for (db in list("db", "quiet,8").map { it.toFloatOrNull() }) for (kind in kinds) {
                    var right = 0
                    var all = 0
                    var slow = 0f
                    for ((said, sound) in sounds) {
                        val heard = hearWith(kind, room(sound, db, 3), if ("IN" in kind) india else Locale.US)
                        val words = plain(said)
                        val left = plain(heard.text).toMutableList()
                        right += words.count { left.remove(it) }
                        all += words.size
                        slow += heard.seconds - 1 - sound.size / NoiseFilter.RATE.toFloat()
                        log("  $kind, $voice voice, $db dB: \"$said\" -> \"${heard.text}\" after ${heard.partials.size} partials")
                    }
                    log("$kind, $voice voice, ${db ?: "quiet"} dB: $right of $all words, ${slow / sounds.size} s after the last word")
                }
            }
            if (list("empty", "no")[0] == "yes") for (kind in kinds) for (loud in listOf(20f, 700f)) {
                val random = Random(9)
                val empty = ShortArray(12 * NoiseFilter.RATE) { ((random.nextFloat() * 2 - 1) * loud).toInt().toShort() }
                log("$kind, nobody speaks, noise $loud: ${hearWith(kind, empty, Locale.US).text}")
            }
        } finally {
            main.finish()
        }
    }

    private fun plain(text: String) = text.lowercase().replace(Regex("[^a-z0-9 ]"), "").split(" ").filter { it.isNotEmpty() }

    private fun hearWith(kind: String, sound: ShortArray, language: Locale): Heard {
        if (kind == "android") return listen(sound)
        lateinit var nano: NanoSpeechInput
        tool.runOnMainSync {
            val nothing = object : SpeechInput {
                override val level = MutableStateFlow(0f)
                override fun listen(onResult: (SpeechInput.Result) -> Unit) = onResult(SpeechInput.Result.Problem("fell back"))
                override fun stop() {}
                override fun close() {}
            }
            nano = NanoSpeechInput(context, nothing, languages = listOf(language)) { Recording(sound, 1000) }
        }
        runBlocking { withTimeoutOrNull(120_000) { nano.ready() } }
        return listen(sound) { nano }
    }

    private class Heard(val text: String, val partials: List<String>, val seconds: Float)

    /** Plays [sound] at normal speed and measures from its start until the answer. */
    private fun listen(sound: ShortArray, with: () -> SpeechInput = { AndroidSpeechInput(context) { Recording(sound, 1000) } }): Heard {
        val done = CountDownLatch(1)
        val partials = java.util.Collections.synchronizedList(ArrayList<String>())
        var text = "(stuck)"
        lateinit var input: SpeechInput
        val start = System.nanoTime()
        tool.runOnMainSync {
            input = with()
            input.listen {
                when (it) {
                    is SpeechInput.Result.Partial -> { partials += it.text; return@listen }
                    is SpeechInput.Result.Final -> text = it.text
                    SpeechInput.Result.Silence -> text = "(silence)"
                    is SpeechInput.Result.Problem -> text = "(problem: ${it.message})"
                }
                done.countDown()
            }
        }
        done.await(16, TimeUnit.SECONDS)
        val seconds = (System.nanoTime() - start) / 1e9f
        tool.runOnMainSync { input.close() }
        return Heard(text, partials.toList(), seconds)
    }

    /** Listening has to end by itself soon after the last word, in every kind of room. */
    @Test
    fun neverStuck() = endsInTime("android")

    @Test
    fun nanoNeverStuck() {
        val main = tool.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        main.runOnUiThread { main.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        try { endsInTime("nano en-US") } finally { main.finish() }
    }

    private fun endsInTime(kind: String) {
        val one = speak("Open files and create a folder")
        val two = speak("named summer trips")
        fun at(seconds: Float, vararg parts: Pair<Float, FloatArray>) = FloatArray((seconds * NoiseFilter.RATE).toInt()).also { all ->
            for ((from, part) in parts) part.forEachIndexed { i, v -> val x = (from * NoiseFilter.RATE).toInt() + i; if (x < all.size) all[x] += v * .5f }
        }
        val random = Random(5)
        fun hiss(sound: FloatArray, loud: (Float) -> Float) = ShortArray(sound.size) {
            (sound[it] + (random.nextFloat() * 2 - 1) * loud(it / NoiseFilter.RATE.toFloat())).coerceIn(-32768f, 32767f).toInt().toShort()
        }
        val length = one.size / NoiseFilter.RATE.toFloat()
        val tests = mapOf(
            "quiet room" to (hiss(at(18f, 1f to one)) { 20f } to 1 + length),
            "microphone starts silent, loud room" to (hiss(at(18f, 1f to one)) { if (it < .4f) 0f else 500f } to 1 + length),
            "noise starts while speaking" to (hiss(at(18f, 1f to one)) { if (it < 2) 20f else 700f } to 1 + length),
            // The sound never gets quiet, as with a machine that hammers: only the words tell.
            "loud knocking that never stops" to (hiss(at(18f, 1f to one)) { if (it * 3 % 1 < .4f) 2500f else 20f } to 1 + length),
            "a pause of 1 second" to (hiss(at(18f, 1f to one, 2 + length to two)) { 20f } to 2 + length + two.size / NoiseFilter.RATE.toFloat()),
        )
        val late = ArrayList<String>()
        for ((name, test) in tests) {
            val heard = hearWith(kind, test.first, Locale.US)
            val after = heard.seconds - test.second
            log("$name: \"${heard.text}\", $after s after the last word; ${heard.partials.takeLast(4)}")
            if (after !in 0f..4f || heard.text.startsWith("(")) late += name
            if ("pause" in name && !("open" in heard.text.lowercase() && "trip" in heard.text.lowercase())) late += "$name: words lost"
        }
        assertTrue("stuck or not understood: $late", late.isEmpty())
    }

    private companion object {
        val SAID = listOf(
            "Open files and create a folder named summer trips",
            "Which files in my downloads are bigger than 100 megabytes",
            "Close this window and open Firefox",
            "Turn the volume down a little",
            "Search for the invoice from last week",
            "Take a screenshot and send it to my phone",
            "Install the updates and restart the computer",
            "Open the terminal and check the disk space",
        )
    }
}
