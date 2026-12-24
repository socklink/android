package sols.sync.agent.live

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * A circle of bars that moves with the voice, around a ring with one part for every step.
 *
 * Sound enters at the top and travels down both sides, so the circle shows the last second and a
 * half. Each finished step sends out a wave. The look is that of Tencount's Live mode.
 */
class VoiceOrbView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Loudness from 0 to 1. */
    var level = 0f
        set(value) { field = value; run() }

    /** Whether the bars follow [level]. */
    var active = false
        set(value) { field = value; run() }

    /** A slow, quiet glow while there is nothing to hear. */
    var thinking = false
        set(value) { field = value; run() }

    private var steps = 0
    private var stepRunning = false
    private var pulses = -1
    private var symbol: Drawable? = null
    private var symbolId = 0

    private val track = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHighest)
    private val quiet = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutline)
    private val off = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
    private val onPage = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
    private var target = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private var color = target

    // The moving state.
    private val bars = FloatArray(BARS + 1)
    private val ring = FloatArray(PARTS)
    private val waves = ArrayList<Float>()
    private var glow = 0f
    private var shift = 0f
    private var clock = 0f
    private var kick = 0f
    private var last = 0L
    private var running = false

    private val still: Boolean
        get() = if (Build.VERSION.SDK_INT >= 26) !ValueAnimator.areAnimatorsEnabled()
        else Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
        letterSpacing = -.04f
    }
    private val mix = ArgbEvaluator()

    /** [icon] is shown instead of the number of steps; 0 for the number. */
    fun show(steps: Int, running: Boolean, pulses: Int, colorAttr: Int, icon: Int) {
        if (steps != this.steps && steps > 0 && !still) kick = 1f
        this.steps = steps
        stepRunning = running
        if (this.pulses in 0 until pulses && !still) waves += 0f
        this.pulses = pulses
        target = MaterialColors.getColor(this, colorAttr)
        if (icon != symbolId) {
            symbolId = icon
            symbol = if (icon == 0) null else ContextCompat.getDrawable(context, icon)?.mutate()
        }
        if (still) settle()
        run()
        invalidate()
    }

    private fun settle() {
        color = target
        for (i in ring.indices) ring[i] = goal(i)
        waves.clear()
        bars.fill(0f)
        glow = 0f
        kick = 0f
    }

    private fun goal(part: Int) = if (part < steps) 1f else 0f

    private fun run() {
        if (running || still || !isAttachedToWindow) return
        running = true
        last = 0L
        postInvalidateOnAnimation()
    }

    /** Moves on by the time since the last frame. False when nothing moves any more. */
    private fun advance(): Boolean {
        val now = System.nanoTime()
        val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceIn(0f, .1f)
        last = now
        clock += dt
        val heard = if (active) level else if (thinking) .16f + .12f * sin(clock * 2.2f) else 0f
        glow += (heard - glow) * (1 - exp(-dt * if (heard > glow) (if (thinking) 4 else 18) else 5))
        shift += dt * SHIFTS_PER_SECOND
        while (shift >= 1) {
            shift--
            System.arraycopy(bars, 0, bars, 1, BARS)
            bars[0] = if (active) glow else 0f
        }
        for (i in waves.indices) waves[i] += dt / .9f
        waves.removeAll { it >= 1 }
        for (i in ring.indices) ring[i] += (goal(i) - ring[i]) * (1 - exp(-dt * 11))
        color = mix.evaluate(1 - exp(-dt * 7), color, target) as Int
        kick *= exp(-dt * 11)
        return active || thinking || stepRunning || waves.isNotEmpty() || glow > .01f || kick > .01f || color.farFrom(target) ||
            bars.any { it > .01f } || ring.indices.any { kotlin.math.abs(goal(it) - ring[it]) > .01f }
    }

    private fun Int.farFrom(o: Int) = intArrayOf(0, 8, 16).any { kotlin.math.abs((this shr it and 255) - (o shr it and 255)) > 3 }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        run()
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (running) {
            running = advance() && !still
            if (running) postInvalidateOnAnimation() else if (!active) color = target
        }
        val outer = min(min(width, height).toFloat(), 460 * resources.displayMetrics.density) / 2
        if (outer <= 0) return
        val cx = width / 2f
        val cy = height / 2f
        val base = outer * .74f

        // Light behind the number, brighter with the voice.
        val far = base * (1 + glow * .3f)
        light.shader = RadialGradient(
            cx, cy, far,
            intArrayOf(alpha(color, .10f + glow * .30f), alpha(color, .04f + glow * .12f), alpha(color, 0f)),
            floatArrayOf(0f, .6f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, far, light)

        for (p in waves) {
            line.strokeWidth = outer * .035f * (1 - p)
            line.color = alpha(color, .7f * (1 - p))
            canvas.drawCircle(cx, cy, base * (.85f + easeOut(p) * .75f), line)
        }

        val idle = if (active) quiet else off
        line.strokeWidth = maxOf(2f, outer * .018f)
        for (i in 0 until BARS) {
            // The wave dies down on its way to the bottom.
            val value = (bars[i + 1] + (bars[i] - bars[i + 1]) * shift) * (1 - .55f * i / BARS)
            line.color = ColorUtils.blendARGB(idle, color, (value * 4).coerceIn(0f, 1f))
            val angle = PI * (i + .5) / BARS
            val dx = sin(angle).toFloat()
            val dy = -cos(angle).toFloat()
            val end = base + outer * .012f + outer * .24f * value
            canvas.drawLine(cx + dx * base, cy + dy * base, cx + dx * end, cy + dy * end, line)
            canvas.drawLine(cx - dx * base, cy + dy * base, cx - dx * end, cy + dy * end, line)
        }

        drawRing(canvas, cx, cy, outer)
        drawCentre(canvas, cx, cy, outer)
    }

    private fun drawRing(canvas: Canvas, cx: Float, cy: Float, outer: Float) {
        val stroke = outer * .044f
        val radius = (outer * 1.32f - stroke) / 2
        val slot = 360f / PARTS
        // Round caps add half a stroke at each end; leave a gap beyond them.
        val gap = Math.toDegrees(stroke * 1.5 / radius).toFloat()
        line.strokeWidth = stroke
        for (i in 0 until PARTS) {
            val start = -90 + slot * i + gap / 2
            line.color = track
            canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, start, slot - gap, false, line)
            if (ring[i] <= .01f) continue
            val now = stepRunning && i == steps - 1 && !still
            line.color = alpha(color, min(1f, ring[i] * 6) * if (now) .65f + .35f * sin(clock * 5) else 1f)
            canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, start, (slot - gap) * ring[i], false, line)
        }
    }

    private fun drawCentre(canvas: Canvas, cx: Float, cy: Float, outer: Float) {
        symbol?.let {
            val half = (outer * .2f).toInt()
            it.setTint(color)
            it.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
            it.draw(canvas)
            return
        }
        // A small kick upwards when the number grows.
        number.textSize = outer * .54f * (1 + .05f * kick)
        number.color = onPage
        val middle = (number.descent() + number.ascent()) / 2
        canvas.drawText(steps.toString(), cx, cy - middle + kick * outer * .054f, number)
    }

    private fun alpha(color: Int, a: Float) = ColorUtils.setAlphaComponent(color, (a.coerceIn(0f, 1f) * 255).toInt())
    private fun easeOut(t: Float) = 1 - (1 - t) * (1 - t) * (1 - t)

    companion object {
        /** As many as [sols.sync.agent.core.LoopGuard] allows steps. */
        const val PARTS = 12
        private const val BARS = 48
        private const val SHIFTS_PER_SECOND = 32f
    }
}
