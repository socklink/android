package sols.sync.agent.speech

import kotlin.math.log10

/**
 * Tells speech from a steady background by loudness, and notices when someone has finished
 * speaking. In a loud room the bar is higher, so noise doesn't keep the microphone open.
 */
class VoiceGate {
    enum class End { SPOKEN, NOTHING }

    /** Loudness above the background, from 0 to 1. */
    var level = 0f; private set

    /** Whether somebody has spoken. */
    var spoke = false; private set

    /** The loudness of the last two seconds without its quick ups and downs. */
    private val recent = FloatArray(MEMORY_MS / MS) { Float.MAX_VALUE }
    private var steady = Float.NaN
    private var voiced = 0
    private var quiet = 0
    private var blocks = 0

    /** Takes the next [NoiseFilter.HOP] samples. Not null once listening should end. */
    fun hear(block: ShortArray): End? {
        var sum = 0.0
        for (s in block) sum += s.toDouble() * s
        val loud = (10 * log10(sum / block.size + 1)).toFloat()
        blocks++
        // The filter's first blocks are still empty and say nothing about the room.
        if (blocks <= WARM_UP) return null
        steady = if (steady.isNaN()) loud else steady + (loud - steady) * .2f
        recent[blocks % recent.size] = steady
        // Speech has gaps, a room doesn't: the quietest moment is the room. As it is a recent one,
        // noise that starts later is taken for speech for two seconds at most.
        val floor = recent.min().coerceIn(FLOOR_LOW, FLOOR_HIGH)
        val above = loud - floor
        level = ((above - 4) / 32).coerceIn(0f, 1f)
        if (above > ABOVE) {
            voiced++
            quiet = 0
            if (voiced * MS >= SPEECH_MS) spoke = true
        } else {
            quiet++
            // Clicks and knocks are short.
            if (!spoke && quiet * MS > 250) voiced = 0
        }
        return when {
            spoke && quiet * MS >= PAUSE_MS -> End.SPOKEN
            !spoke && blocks * MS >= PATIENCE_MS -> End.NOTHING
            blocks * MS >= LONGEST_MS -> if (spoke) End.SPOKEN else End.NOTHING
            else -> null
        }
    }

    companion object {
        private const val MS = 1000 * NoiseFilter.HOP / NoiseFilter.RATE

        // In dB above one step of the 16-bit scale.
        private const val FLOOR_LOW = 18f
        private const val FLOOR_HIGH = 55f
        private const val ABOVE = 10f
        private const val MEMORY_MS = 2000
        private const val WARM_UP = 3
        const val SPEECH_MS = 160
        const val PAUSE_MS = 1400
        const val PATIENCE_MS = 7000
        const val LONGEST_MS = 30_000
    }
}
