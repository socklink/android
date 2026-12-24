package sols.sync.agent

import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.speech.NoiseFilter
import sols.sync.agent.speech.NoiseFilter.Companion.HOP
import sols.sync.agent.speech.NoiseFilter.Companion.RATE
import sols.sync.agent.speech.VoiceGate
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/** The noise filter and the voice detector on made-up sound: a buzzing voice in syllables, and a fan. */
class NoiseTest {
    private val random = Random(7)

    /** Silent for [before] seconds, then syllables for [long] seconds. */
    private fun voice(seconds: Float, before: Float, long: Float, loud: Float = 6000f) = FloatArray((seconds * RATE).toInt()) { i ->
        val t = i.toFloat() / RATE - before
        if (t < 0 || t > long) 0f
        else {
            val syllable = max(0.0, sin(2 * PI * 3.2 * t)).toFloat()
            // 125 Hz, going up and down a little.
            val turns = 125 * t - 18 * cos(2 * PI * .7 * t) / (2 * PI * .7)
            loud * syllable * (1..14).sumOf { h -> sin(2 * PI * h * turns) / (1 + .35 * h) }.toFloat() / 3
        }
    }

    /** Low rumble, hiss and mains hum. */
    private fun fan(samples: Int, loud: Float): FloatArray {
        var low = 0f
        return FloatArray(samples) { i ->
            val white = random.nextFloat() * 2 - 1
            low += (white - low) * .12f
            loud * (low * 1.6f + white * .35f + .25f * sin(2 * PI * 100 * i / RATE).toFloat())
        }
    }

    private fun blocks(sound: FloatArray) = (0 until sound.size / HOP).map { b -> ShortArray(HOP) { sound[b * HOP + it].coerceIn(-32768f, 32767f).toInt().toShort() } }
    private fun clean(sound: FloatArray): FloatArray {
        val filter = NoiseFilter()
        return blocks(sound).flatMap { filter.clean(it); it.map(Short::toFloat) }.toFloatArray()
    }

    private fun power(x: FloatArray, from: Float, to: Float) =
        ((from * RATE).toInt() until (to * RATE).toInt()).sumOf { x[it].toDouble() * x[it] } / ((to - from) * RATE)

    private fun db(ratio: Double) = 10 * log10(ratio)

    @Test
    fun aFanGetsMuchQuieter() {
        val noise = fan(4 * RATE, 1500f)
        val less = db(power(noise, 1f, 3.8f) / power(clean(noise), 1f, 3.8f))
        println("fan alone: $less dB quieter")
        assertTrue("$less dB", less > 11)
    }

    @Test
    fun speechStandsOutMoreAfterwards() {
        val speech = voice(6f, 1.5f, 4f)
        val noisy = fan(speech.size, 1500f).let { n -> FloatArray(n.size) { n[it] + speech[it] } }
        val cleaned = clean(noisy)
        // The difference to the clean voice, which comes out one block late.
        fun wrong(x: FloatArray, late: Int) = FloatArray(x.size) { if (it < late) 0f else x[it] - speech[it - late] }
        val before = db(power(speech, 1.6f, 5.4f) / power(wrong(noisy, 0), 1.6f, 5.4f))
        val after = db(power(speech, 1.6f, 5.4f) / power(wrong(cleaned, HOP), 1.6f, 5.4f))
        println("speech over noise: $before dB before, $after dB after")
        assertTrue("$before -> $after", after > before + 4)
    }

    @Test
    fun quietRoomsLeaveSpeechAlone() {
        val speech = voice(6f, 1f, 4.5f)
        val still = fan(speech.size, 8f).let { n -> FloatArray(n.size) { n[it] + speech[it] } }
        val change = db(power(clean(still), 1.2f, 5.4f) / power(still, 1.2f, 5.4f))
        println("speech in a quiet room: $change dB")
        assertEquals(0.0, change, 1.0)
    }

    private fun listen(sound: FloatArray): Triple<VoiceGate, VoiceGate.End?, Float> {
        val gate = VoiceGate()
        val filter = NoiseFilter()
        blocks(sound).forEachIndexed { i, b -> filter.clean(b); gate.hear(b)?.let { return Triple(gate, it, (i + 1f) * HOP / RATE) } }
        return Triple(gate, null, sound.size.toFloat() / RATE)
    }

    @Test
    fun listeningEndsSoonAfterSpeechInQuietAndInNoise() {
        for (noise in listOf(8f, 400f, 1500f)) {
            val speech = voice(9f, 1f, 3f)
            val sound = fan(speech.size, noise).let { n -> FloatArray(n.size) { n[it] + speech[it] } }
            val (_, end, at) = listen(sound)
            println("noise $noise: $end at $at s")
            assertEquals("noise $noise", VoiceGate.End.SPOKEN, end)
            assertTrue("noise $noise: $at", at in 5f..6.2f)
        }
    }

    @Test
    fun noiseAloneIsNotSpeech() {
        for (noise in listOf(8f, 400f, 1500f, 4000f)) {
            val (gate, end, _) = listen(fan(9 * RATE, noise))
            assertEquals("noise $noise", VoiceGate.End.NOTHING, end)
            assertFalse(gate.spoke)
            assertTrue("noise $noise moves nothing: ${gate.level}", gate.level < .15f)
        }
    }

    @Test
    fun aShortYesCounts() {
        // One syllable of a sixth of a second.
        val speech = voice(4f, 1f, .3f)
        val sound = fan(speech.size, 300f).let { n -> FloatArray(n.size) { n[it] + speech[it] } }
        assertEquals(VoiceGate.End.SPOKEN, listen(sound).second)
    }

    @Test
    fun aKnockIsNotSpeech() {
        val sound = fan(8 * RATE, 100f)
        for (i in RATE * 2 until RATE * 2 + RATE / 20) sound[i] = (random.nextFloat() * 2 - 1) * 20000
        assertEquals(VoiceGate.End.NOTHING, listen(sound).second)
    }

    /** A microphone gives nothing at all for its first moments. */
    @Test
    fun aMicrophoneThatStartsSilentDoesNotKeepListening() {
        for (noise in listOf(100f, 400f, 1500f)) {
            val speech = voice(20f, 1.5f, 3.5f)
            val sound = fan(speech.size, noise).let { n -> FloatArray(n.size) { if (it < RATE * 3 / 10) 0f else n[it] + speech[it] } }
            val (_, end, at) = listen(sound)
            println("silent start, noise $noise: $end at $at s")
            assertTrue("noise $noise: $end at $at", end == VoiceGate.End.SPOKEN && at in 5.5f..7f)
        }
    }

    /** Someone turns on a fan, or music starts, while the user speaks. */
    @Test
    fun noiseThatStartsMeanwhileDoesNotKeepListening() {
        for (noise in listOf(200f, 800f)) {
            val speech = voice(20f, 1f, 3f)
            val sound = fan(speech.size, noise).let { n -> FloatArray(n.size) { n[it] * (if (it < 2 * RATE) .03f else 1f) + speech[it] } }
            val (_, end, at) = listen(sound)
            println("noise $noise starts at 2 s: $end at $at s")
            assertTrue("noise $noise: $end at $at", end == VoiceGate.End.SPOKEN && at in 5f..8f)
        }
    }
}
