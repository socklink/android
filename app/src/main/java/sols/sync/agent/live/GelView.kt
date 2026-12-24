package sols.sync.agent.live

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The AI as a piece of gel. Its shape, colour and movement show the state, sound ripples through
 * it, and it gives way under a finger. [GelBody] moves it and [GEL_SHADER] draws it; below
 * Android 13 a simpler drawing stands in.
 */
class GelView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Loudness from 0 to 1. */
    var level = 0f
        set(value) { field = value; if (value > 0f) run() }

    internal val body = GelBody()
    private var mood: GelMood? = null
    private var steps = -1
    private var running = false
    private var last = 0L

    /** The drawing for older phones; can be asked for to look at it. */
    internal var simple = Build.VERSION.SDK_INT < 33
    private val gel: Gel by lazy {
        if (Build.VERSION.SDK_INT < 33 || simple) PaintedGel()
        else runCatching<Gel> { ShaderGel() }.getOrElse { Log.e("GelView", "shader", it); simple = true; PaintedGel() }
    }

    private val still: Boolean
        get() = if (Build.VERSION.SDK_INT >= 26) !ValueAnimator.areAnimatorsEnabled()
        else Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    init {
        // Slow and soft: twice the frames would only cost battery.
        if (Build.VERSION.SDK_INT >= 35) requestedFrameRate = 60f
    }

    /** [steps] is how many have worked; each new one sends a ring out. */
    internal fun show(mood: GelMood, steps: Int) {
        val first = this.mood == null
        if (this.mood !== mood) body.become(mood)
        this.mood = mood
        if (first || still) body.settle() else if (this.steps in 0 until steps) body.celebrate()
        this.steps = steps
        run()
        invalidate()
    }

    private fun run() {
        if (running || still || !isAttachedToWindow) return
        running = true
        last = 0L
        postInvalidateOnAnimation()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        run()
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    /** The body's radius at size 1. */
    private val unit get() = min(min(width, height) * .30f, 150 * resources.displayMetrics.density)

    // The view grows and shrinks with the text next to it; the gel glides after it.
    private var drawnUnit = 0f
    private var late = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (oldh > 0 && w == oldw && !still) late += (oldh - h) / 2f else { late = 0f; drawnUnit = unit }
        run()
    }

    private fun glide(seconds: Float) {
        val part = 1 - exp(-seconds.coerceAtMost(.1f) * 9)
        drawnUnit += (unit - drawnUnit) * part
        late -= late * part
    }

    @SuppressLint("ClickableViewAccessibility") // The click itself stays with View.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> if (unit > 0) {
                body.press((event.x - width / 2f) / unit, (event.y - height / 2f) / unit)
                run()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> body.release()
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        if (unit <= 0) return
        if (running) {
            val now = System.nanoTime()
            if (last != 0L) {
                val passed = (now - last) / 1e9f
                body.advance(passed, level)
                glide(passed)
            }
            last = now
            running = (body.moving || abs(late) > .5f || abs(unit - drawnUnit) > .5f) && !still
            if (running) postInvalidateOnAnimation()
        }
        gel.draw(canvas, width / 2f, height / 2f + late, drawnUnit * body.size)
    }

    private interface Gel {
        fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float)
    }

    @RequiresApi(33)
    private inner class ShaderGel : Gel {
        private val shader = RuntimeShader(GEL_SHADER)
        private val paint = Paint().apply { shader = this@ShaderGel.shader }

        override fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
            val c = body.colors
            with(shader) {
                setFloatUniform("view", width.toFloat(), height.toFloat())
                setFloatUniform("center", cx, cy)
                setFloatUniform("radius", radius)
                setFloatUniform("deep", c[0], c[1], c[2])
                setFloatUniform("main_", c[3], c[4], c[5])
                setFloatUniform("bright", c[6], c[7], c[8])
                setFloatUniform("flow", body.flow)
                setFloatUniform("spin", body.spin)
                setFloatUniform("level", body.level)
                setFloatUniform("wobble", body.wobble)
                setFloatUniform("split", body.split)
                setFloatUniform("square", body.square)
                setFloatUniform("stretch", body.stretch)
                setFloatUniform("sag", body.sag)
                setFloatUniform("rings", body.rings)
                setFloatUniform("glow", body.glow)
                setFloatUniform("drop", body.dropX, body.dropY, body.drop)
                setFloatUniform("poke", body.pokeX, body.pokeY, body.poke)
                setFloatUniform("wave", body.wave)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    /** The same shapes as an outline with a few gradients. */
    private inner class PaintedGel : Gel {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = 150 }
        private val path = Path()
        private var blurred = 0f

        private fun color(i: Int) = Color.rgb((body.colors[i * 3] * 255).toInt(), (body.colors[i * 3 + 1] * 255).toInt(), (body.colors[i * 3 + 2] * 255).toInt())

        /** How far the edge is from the middle in this direction. */
        private fun edge(angle: Float): Float {
            val x = cos(angle)
            val y = sin(angle)
            val cube = 1 / (abs(x).pow(4) + abs(y).pow(4)).pow(.25f)
            var r = 1 + (cube * .92f - 1) * body.square
            r += body.split * (.20f * cos(3 * (angle - body.spin)) - .12f)
            r += body.wobble * (sin(2 * angle + body.flow) + .7f * sin(3 * angle - body.flow * 1.3f))
            r += body.level * .05f * sin(6 * angle + body.flow * 2.6f)
            val towards = x * cos(body.spin) + y * sin(body.spin)
            r += body.drop * 1.1f * (body.dropX * cos(body.spin) + body.dropY * sin(body.spin)).coerceAtLeast(0f) * towards.coerceAtLeast(0f).pow(6)
            if (y > 0) r *= 1 - .35f * body.sag * y
            return r
        }

        override fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
            path.rewind()
            for (i in 0 until POINTS) {
                val angle = (2 * PI * i / POINTS).toFloat()
                val r = edge(angle) * radius
                val x = cx + cos(angle) * r * (1 + body.stretch)
                val y = cy + sin(angle) * r / (1 + body.stretch * .7f) + body.sag * radius * .25f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()

            val far = radius * 1.65f
            val near = ColorUtils.setAlphaComponent(color(1), (110 * body.glow).toInt().coerceIn(0, 255))
            paint.shader = RadialGradient(cx, cy, far, intArrayOf(near, near, Color.TRANSPARENT), floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, far, paint)
            if (body.wave > 0) {
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = radius * .05f
                paint.color = ColorUtils.setAlphaComponent(color(1), (180 * (1 - body.wave)).toInt())
                canvas.drawCircle(cx, cy, radius * (1 + body.wave * .6f), paint)
                paint.style = Paint.Style.FILL
                paint.alpha = 255
            }
            paint.shader = RadialGradient(
                cx + radius * .25f, cy + radius * .45f, radius * 1.7f, intArrayOf(color(2), color(1), color(0)), floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawPath(path, paint)
            if (blurred != radius) {
                blurred = radius
                shine.maskFilter = BlurMaskFilter(maxOf(1f, radius * .07f), BlurMaskFilter.Blur.NORMAL)
            }
            canvas.save()
            canvas.rotate(-38f, cx, cy)
            canvas.drawOval(cx - radius * .34f, cy - radius * .76f, cx + radius * .34f, cy - radius * .60f, shine)
            canvas.restore()
        }
    }

    private companion object {
        const val POINTS = 120
    }
}
