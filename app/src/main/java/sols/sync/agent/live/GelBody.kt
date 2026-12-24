package sols.sync.agent.live

import sols.sync.agent.session.Phase
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * How the gel looks and moves in one state. Every state differs in shape and movement as well as
 * colour, so it can be told apart without seeing colours.
 */
internal class GelMood(
    val deep: Int,
    val main: Int,
    val bright: Int,
    /** 1 is the normal size. */
    val size: Float = 1f,
    /** How far the surface rolls by itself. */
    val wobble: Float = .05f,
    /** From one body (0) to three that circle each other (1). */
    val split: Float = 0f,
    /** From round to a soft cube. */
    val square: Float = 0f,
    /** Wider (above 0) or taller (below). */
    val stretch: Float = 0f,
    /** Slumped, as if on a table. */
    val sag: Float = 0f,
    /** Rings that go in (below 0) or out (above). */
    val rings: Float = 0f,
    val glow: Float = 1f,
    /** How far a drop reaches out of the body. */
    val reach: Float = 0f,
    /** How much sound moves it. */
    val voice: Float = 0f,
    val beat: Float = 0f,
    /** Speed of the colours inside, and of the circling. */
    val flow: Float = .8f,
    val spin: Float = 0f,
) {
    /** For words and buttons next to the gel: light enough to read on black, and under black. */
    val accent = blend(main, bright, if (glow < .5f) .7f else .3f)

    val shape = floatArrayOf(size, wobble, split, square, stretch, sag, rings, glow, reach, voice, beat, flow, spin)

    companion object {
        /** Open and calm: takes sound in. */
        val LISTENING = GelMood(0xFF0636B4.toInt(), 0xFF00B2EE.toInt(), 0xFFB4FFF1.toInt(), wobble = .055f, rings = -1f, voice = 1f, flow = .9f)

        /** Comes apart into thoughts that circle and melt together again. */
        val THINKING = GelMood(0xFF2C0FA8.toInt(), 0xFF8A55FF.toInt(), 0xFFFFB0F2.toInt(), size = .96f, wobble = .05f, split = 1f, flow = 1.7f, spin = 1.5f)

        /** Reaches out to do something. */
        val ACTING = GelMood(0xFF00684A.toInt(), 0xFF1ED97E.toInt(), 0xFFEFFF8A.toInt(), size = .92f, wobble = .08f, reach = 1f, flow = 2f, spin = 1.1f)

        /** Holds its shape and waits, with a slow beat. */
        val APPROVING = GelMood(0xFFA63C00.toInt(), 0xFFFFA21A.toInt(), 0xFFFFF0A0.toInt(), size = .88f, wobble = .008f, square = 1f, voice = .5f, beat = 1f, flow = .45f)

        /** Wide like a mouth: sends sound out. */
        val SPEAKING = GelMood(0xFFA8145F.toInt(), 0xFFFF6A8E.toInt(), 0xFFFFE2BF.toInt(), wobble = .05f, stretch = .13f, rings = 1f, voice = 1f, flow = 1.3f)

        /** Small, grey and at rest. */
        val PAUSED = GelMood(0xFF1E2634.toInt(), 0xFF5E6B84.toInt(), 0xFFC4D0E4.toInt(), size = .74f, wobble = .02f, glow = .3f, flow = 0f)

        /** Slumped. */
        val PROBLEM = GelMood(0xFF64000F.toInt(), 0xFFE8283C.toInt(), 0xFFFF9E82.toInt(), size = .9f, wobble = .03f, sag = 1f, stretch = .16f, glow = .7f, flow = .3f)

        private fun blend(a: Int, b: Int, part: Float) = intArrayOf(24, 16, 8, 0).fold(0) { all, at ->
            val x = a ushr at and 255
            all or ((x + ((b ushr at and 255) - x) * part).toInt() shl at)
        }

        fun of(phase: Phase) = when (phase) {
            Phase.LISTENING -> LISTENING
            Phase.THINKING -> THINKING
            Phase.ACTING -> ACTING
            Phase.APPROVING -> APPROVING
            Phase.SPEAKING -> SPEAKING
            Phase.PAUSED -> PAUSED
            Phase.PROBLEM -> PROBLEM
        }
    }
}

/**
 * The gel's movement. Everything follows its goal like a spring, from wherever it is, so a change
 * of state in the middle of another one bends into it instead of jumping. No Android in here.
 */
internal class GelBody {
    private var mood = GelMood.PAUSED
    private val now = mood.shape.copyOf()
    private val speed = FloatArray(now.size)

    /** Deep, main and bright, three parts each from 0 to 1. */
    val colors = FloatArray(9).also { goalColors(mood, it) }
    private val goal = colors.copyOf()

    var flow = 0f; private set
    var spin = 0f; private set
    var level = 0f; private set

    /** From 0 to 1 while a ring runs outwards; 0 when there is none. */
    var wave = 0f; private set

    var pokeX = 0f; private set
    var pokeY = 0f; private set
    var poke = 0f; private set
    private var pokeSpeed = 0f
    private var pressed = false

    private var clock = 0f

    val size get() = now[SIZE] * (1 + now[BEAT] * .035f * beat() + .10f * level)
    val wobble get() = now[WOBBLE]
    val split get() = now[SPLIT].coerceIn(0f, 1.2f)
    val square get() = now[SQUARE].coerceIn(0f, 1f)
    val stretch get() = now[STRETCH] + now[STRETCH].coerceAtLeast(0f) * level * .9f
    val sag get() = now[SAG].coerceAtLeast(0f)
    val rings get() = now[RINGS]
    val glow get() = now[GLOW] * (1 + .5f * level)

    /** The drop that reaches out: where, and how big. It dips back into the body between two reaches. */
    private val out get() = .52f + .62f * sin(clock * 2.6f)
    val dropX get() = now[REACH] * out * cos(spin)
    val dropY get() = now[REACH] * out * sin(spin)
    val drop get() = now[REACH].coerceIn(0f, 1f) * .36f

    /** Whether anything still moves. Resting saves the battery while Live mode is paused. */
    val moving: Boolean
        get() = mood.flow > 0f || pressed || wave > 0f || level > .01f || abs(poke) > .004f || abs(pokeSpeed) > .01f ||
            now.indices.any { abs(now[it] - mood.shape[it]) > .004f || abs(speed[it]) > .01f } ||
            colors.indices.any { abs(colors[it] - goal[it]) > .004f }

    fun become(next: GelMood) {
        mood = next
        goalColors(next, goal)
    }

    /** Without movement: the shape and colours of the state, at once. */
    fun settle() {
        mood.shape.copyInto(now)
        goal.copyInto(colors)
        speed.fill(0f)
        level = 0f; wave = 0f; poke = 0f; pokeSpeed = 0f
        spin = REST_SPIN; clock = REST_CLOCK
    }

    /** A step worked: a small jump and a ring. */
    fun celebrate() {
        speed[SIZE] += 1.6f
        wave = .001f
    }

    /** A finger at [x], [y], with 1 as the body's radius. */
    fun press(x: Float, y: Float) { pokeX = x; pokeY = y; pressed = true }
    fun release() { pressed = false }

    fun advance(seconds: Float, heard: Float) {
        // Springs stay stable in small steps, also after a late frame.
        var left = seconds.coerceIn(0f, .1f)
        while (left > 0f) {
            val dt = minOf(left, STEP)
            left -= dt
            step(dt, heard)
        }
    }

    private fun step(dt: Float, heard: Float) {
        clock += dt
        flow += dt * now[FLOW] * (1 + level * 1.5f)
        spin += dt * now[SPIN]
        for (i in now.indices) {
            // Shapes overshoot a little, like jelly; the rest doesn't.
            val damping = if (i in JELLY) .5f else 1f
            speed[i] += ((mood.shape[i] - now[i]) * STIFF * STIFF - 2 * damping * STIFF * speed[i]) * dt
            now[i] += speed[i] * dt
        }
        for (i in colors.indices) colors[i] += (goal[i] - colors[i]) * (1 - exp(-dt * 6))
        val loud = (heard * now[VOICE]).coerceIn(0f, 1f)
        level += (loud - level) * (1 - exp(-dt * if (loud > level) 22 else 7))
        if (wave > 0f) wave = (wave + dt / .9f).let { if (it >= 1f) 0f else it }
        pokeSpeed += (((if (pressed) 1f else 0f) - poke) * 380f - 11f * pokeSpeed) * dt
        poke += pokeSpeed * dt
    }

    /** Two quick beats and a rest, like a heart. */
    private fun beat(): Float {
        val t = clock % 1.6f
        fun bump(at: Float) = exp(-((t - at) / .09f).let { it * it })
        return bump(.2f) + .6f * bump(.48f)
    }

    private fun goalColors(mood: GelMood, into: FloatArray) {
        intArrayOf(mood.deep, mood.main, mood.bright).forEachIndexed { i, c ->
            for (part in 0..2) into[i * 3 + part] = (c shr (16 - 8 * part) and 255) / 255f
        }
    }

    private companion object {
        const val SIZE = 0; const val WOBBLE = 1; const val SPLIT = 2; const val SQUARE = 3; const val STRETCH = 4; const val SAG = 5
        const val RINGS = 6; const val GLOW = 7; const val REACH = 8; const val VOICE = 9; const val BEAT = 10; const val FLOW = 11
        const val SPIN = 12
        val JELLY = setOf(SIZE, SPLIT, SQUARE, STRETCH, SAG, REACH)
        const val STEP = 1 / 120f

        /** Reaches the goal in about .45 seconds. */
        const val STIFF = (2 * PI / .55).toFloat()

        /** A pose that shows each shape well when nothing may move. */
        const val REST_SPIN = -.9f
        const val REST_CLOCK = .6f
    }
}
