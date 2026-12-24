package sols.sync

import android.app.Presentation
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.FrameMetrics
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.test.filters.SdkSuppress
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.live.GelMood
import sols.sync.agent.live.GelView
import sols.sync.agent.session.Approval
import sols.sync.agent.session.LiveState
import sols.sync.agent.session.Phase
import sols.sync.agent.session.words
import java.io.File

/**
 * Draws every state of the Live screen into files with the phone's graphics chip. Nothing appears
 * on the display, so the phone stays usable. LiveScreenPictures shows the real screen instead.
 */
@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
class GelPictures {
    private val tool = InstrumentationRegistry.getInstrumentation()
    private val folder = File(tool.targetContext.getExternalFilesDir(null), "gel").apply { mkdirs() }

    private val states = listOf(
        LiveState(Phase.LISTENING, hearing = true) to 0f,
        LiveState(Phase.LISTENING, "Open Files and create a folder named", hearing = true) to .9f,
        LiveState(Phase.THINKING, "Thinking…", "Open Files and create a folder named Trips", working = true) to 0f,
        LiveState(Phase.ACTING, "Clicking New Folder", "Opened Files", 2, 1, working = true) to 0f,
        LiveState(
            Phase.APPROVING, "find ~/Downloads -name '*.iso' -size +1G -delete", "Run a command",
            approval = Approval("Run a command", ""), hearing = true, working = true
        ) to .2f,
        LiveState(Phase.SPEAKING, "The folder Trips is ready in your home folder.", "Pressed Enter") to .8f,
        LiveState(Phase.PAUSED, "Paused", "Tap the microphone to go on") to 0f,
        LiveState(Phase.PROBLEM, "Terminal access is turned off for this phone in the desktop app.") to 0f,
    )

    private fun context(sideways: Boolean, text: Float): Context {
        val base = tool.targetContext
        val c = Configuration(base.resources.configuration).apply {
            fontScale = text
            orientation = if (sideways) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        }
        return ContextThemeWrapper(base.createConfigurationContext(c), R.style.Theme_Sync_Live)
    }

    private fun screen(context: Context, state: LiveState, sound: Float, simple: Boolean): View {
        val view = LayoutInflater.from(context).inflate(R.layout.activity_live, null)
        val mood = GelMood.of(state.phase)
        val words = state.words()
        fun text(id: Int, value: String) = view.findViewById<TextView>(id).apply { text = value; isVisible = value.isNotEmpty() }
        text(R.id.title, "My-PC")
        text(R.id.status, words.state).setTextColor(mood.accent)
        text(R.id.headline, words.headline)
        text(R.id.caption, words.caption)
        view.findViewById<View>(R.id.approve).isVisible = state.approval != null
        val tint = ColorStateList.valueOf(mood.accent)
        view.findViewById<MaterialButton>(R.id.btn_allow).backgroundTintList = tint
        view.findViewById<MaterialButton>(R.id.btn_mic).apply {
            backgroundTintList = tint
            val on = state.phase != Phase.PAUSED && state.phase != Phase.PROBLEM
            setIconResource(if (on) R.drawable.ic_pause else R.drawable.ic_mic)
        }
        view.findViewById<GelView>(R.id.gel).apply {
            this.simple = simple
            show(mood, 0)
            repeat(170) { body.advance(1 / 60f, sound) }
        }
        return view
    }

    private fun draw(view: View, width: Int, height: Int): Bitmap {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 1, HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).use { reader ->
            val node = RenderNode("screen").apply { setPosition(0, 0, width, height) }
            view.draw(node.beginRecording())
            node.endRecording()
            val renderer = HardwareRenderer().apply { setSurface(reader.surface); setContentRoot(node) }
            try {
                renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
                return reader.acquireNextImage().use { image ->
                    image.hardwareBuffer!!.use { Bitmap.wrapHardwareBuffer(it, null)!!.copy(Bitmap.Config.ARGB_8888, false) }
                }
            } finally {
                renderer.destroy()
            }
        }
    }

    private fun sheet(name: String, sideways: Boolean = false, text: Float = 1f, simple: Boolean = false, only: List<Int> = states.indices.toList()) {
        val context = context(sideways, text)
        val (w, h) = if (sideways) 2310 to 1010 else 1080 to 2250
        val small = if (sideways) .4f else .42f
        val columns = if (sideways) 2 else 4
        val (cw, ch) = (w * small).toInt() to (h * small).toInt()
        val all = Bitmap.createBitmap(cw * columns, ch * ((only.size + columns - 1) / columns), Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(all)
        only.forEachIndexed { i, state ->
            tool.runOnMainSync {
                val view = screen(context, states[state].first, states[state].second, simple)
                val picture = draw(view, w, h)
                if (!simple) assertFalse("the shader didn't compile", view.findViewById<GelView>(R.id.gel).simple)
                canvas.drawBitmap(Bitmap.createScaledBitmap(picture, cw, ch, true), (i % columns * cw).toFloat(), (i / columns * ch).toFloat(), null)
            }
        }
        File(folder, "$name.png").outputStream().use { all.compress(Bitmap.CompressFormat.PNG, 90, it) }
        Log.i("GelPictures", "$name done")
    }

    /** In a real window on a display nobody sees: with icons and movement, and how long a frame takes. */
    @Test
    fun window() {
        val (w, h) = 1080 to 2250
        val context = context(false, 1f)
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val display = context.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("gel", w, h, context.resources.configuration.densityDpi, reader.surface, 0)
        val gpu = java.util.Collections.synchronizedList(ArrayList<Long>())
        val whole = java.util.Collections.synchronizedList(ArrayList<Long>())
        val all = Bitmap.createBitmap(w / 2 * 4, h, Bitmap.Config.ARGB_8888)
        lateinit var shown: Presentation
        for ((i, state) in states.indices.withIndex()) {
            tool.runOnMainSync {
                val view = screen(context, states[state].first, states[state].second, false)
                view.findViewById<GelView>(R.id.gel).level = states[state].second
                shown = Presentation(context, display.display, R.style.Theme_Sync_Live)
                shown.setContentView(view)
                shown.window!!.addOnFrameMetricsAvailableListener({ _, m, _ ->
                    gpu += m.getMetric(FrameMetrics.GPU_DURATION); whole += m.getMetric(FrameMetrics.TOTAL_DURATION)
                }, Handler(Looper.getMainLooper()))
                shown.show()
            }
            // Keeps the display's queue moving.
            val until = System.currentTimeMillis() + 1800
            var last: Bitmap? = null
            while (System.currentTimeMillis() < until) {
                reader.acquireLatestImage()?.use { image ->
                    if (until - System.currentTimeMillis() < 400 || state == 6) {
                        val plane = image.planes[0]
                        last = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(plane.buffer) }
                    }
                }
                Thread.sleep(8)
            }
            last?.let { android.graphics.Canvas(all).drawBitmap(Bitmap.createScaledBitmap(it, w / 2, h / 2, true), (i % 4 * w / 2).toFloat(), (i / 4 * h / 2).toFloat(), null) }
            fun List<Long>.ms(part: Float) = if (isEmpty()) "-" else "%.1f".format(sorted()[((size - 1) * part).toInt()] / 1e6)
            Log.i("GelPictures", "${states[state].first.phase}: ${gpu.size} frames in 1.8 s, gpu ${gpu.ms(.5f)} ms (95%: ${gpu.ms(.95f)}), whole ${whole.ms(.5f)} ms (95%: ${whole.ms(.95f)})")
            gpu.clear(); whole.clear()
            tool.runOnMainSync { shown.dismiss() }
        }
        display.release()
        reader.close()
        File(folder, "window.png").outputStream().use { all.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Test fun upright() = sheet("upright")
    @Test fun sideways() = sheet("sideways", sideways = true, only = listOf(0, 3, 4, 7))
    @Test fun largeText() = sheet("large", text = 2f, only = listOf(1, 3, 4, 7))
    @Test fun olderPhones() = sheet("older", simple = true)
}
