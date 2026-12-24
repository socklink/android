package sols.sync.agent.speech

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Takes steady noise, such as a fan, traffic or hum, out of speech. For every pitch it follows how
 * loud the quiet moments are, and turns down whatever isn't clearly louder than that.
 *
 * [least] is what is always left of a sound. It can't remove other people's voices. Mono, 16-bit,
 * [RATE] samples a second.
 */
class NoiseFilter(private val least: Float = STRONG) {
    private val window = FloatArray(SIZE) { sqrt(.5f - .5f * cos(2 * PI * it / SIZE).toFloat()) }
    private val input = FloatArray(SIZE)
    private val tail = FloatArray(HOP)
    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)

    private val smooth = FloatArray(BINS)
    private val noise = FloatArray(BINS)
    private val cleaned = FloatArray(BINS)
    private var frames = 0

    /** Cleans [block] of [HOP] samples in place. The result is [HOP] samples late. */
    fun clean(block: ShortArray) {
        require(block.size == HOP)
        System.arraycopy(input, HOP, input, 0, HOP)
        for (i in 0 until HOP) input[HOP + i] = block[i].toFloat()
        for (i in 0 until SIZE) { re[i] = input[i] * window[i]; im[i] = 0f }
        fourier(re, im)
        for (k in 0 until BINS) {
            val gain = gain(k, re[k] * re[k] + im[k] * im[k])
            re[k] *= gain; im[k] *= gain
            // The upper half mirrors the lower one.
            if (k in 1 until BINS - 1) { re[SIZE - k] *= gain; im[SIZE - k] *= gain }
        }
        frames++
        // The inverse is the same transform with the imaginary part turned around.
        for (i in 0 until SIZE) im[i] = -im[i]
        fourier(re, im)
        for (i in 0 until HOP) {
            block[i] = (tail[i] + re[i] / SIZE * window[i]).coerceIn(-32768f, 32767f).toInt().toShort()
            tail[i] = re[HOP + i] / SIZE * window[HOP + i]
        }
    }

    private fun gain(k: Int, power: Float): Float {
        // Nobody speaks below 80 Hz.
        if (k * RATE / SIZE < 80) return 0f
        if (frames < START) {
            // The first moments are taken for noise; if they weren't, the next pause corrects it.
            smooth[k] = if (frames == 0) power else smooth[k] + (power - smooth[k]) / (frames + 1)
            noise[k] = smooth[k]
        } else {
            smooth[k] += (power - smooth[k]) * .3f
            noise[k] = if (smooth[k] < noise[k]) noise[k] + (smooth[k] - noise[k]) * .25f else noise[k] * RISE
        }
        val floor = noise[k] * BIAS + 1f
        // Leaning on the last frame keeps the rest of the noise from twittering.
        val ratio = .85f * cleaned[k] / floor + .15f * max(power / floor - 1, 0f)
        val gain = max(ratio / (1 + ratio), least)
        cleaned[k] = gain * gain * power
        return gain
    }

    companion object {
        const val RATE = 16_000
        const val HOP = 256
        private const val SIZE = 2 * HOP
        private const val BINS = HOP + 1
        private const val START = 6

        /** The lowest moments lie below the average noise. */
        private const val BIAS = 1.6f

        /** About 1.6 dB a second, slow enough not to take a long vowel for noise. */
        private const val RISE = 1.006f

        /** -14 dB, for telling whether somebody speaks. */
        const val STRONG = .2f

        /**
         * -6 dB, for speech recognition. It is trained on noisy sound and misses what a strong filter
         * takes away: of 86 words in loud noise a Pixel 10 got 71 this way and 64 without a filter,
         * and a strong one made it worse. See NoisySpeech in the device tests.
         */
        const val GENTLE = .5f

        private val turns = FloatArray(SIZE) { i -> (if (i < HOP) cos(2 * PI * i / SIZE) else -sin(2 * PI * (i - HOP) / SIZE)).toFloat() }

        /** Fast Fourier transform in place. */
        internal fun fourier(re: FloatArray, im: FloatArray) {
            var j = 0
            for (i in 1 until SIZE) {
                var bit = SIZE shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j or bit
                if (i < j) {
                    val a = re[i]; re[i] = re[j]; re[j] = a
                    val b = im[i]; im[i] = im[j]; im[j] = b
                }
            }
            var length = 2
            while (length <= SIZE) {
                val half = length / 2
                val stride = SIZE / length
                for (start in 0 until SIZE step length) for (k in 0 until half) {
                    val c = turns[k * stride]
                    val s = turns[HOP + k * stride]
                    val x = start + k
                    val y = x + half
                    val r = re[y] * c - im[y] * s
                    val i = re[y] * s + im[y] * c
                    re[y] = re[x] - r; im[y] = im[x] - i
                    re[x] += r; im[x] += i
                }
                length *= 2
            }
        }
    }
}
