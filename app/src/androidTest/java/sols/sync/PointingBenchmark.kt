package sols.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.Intent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.core.Agents
import sols.sync.agent.core.ContextBuilder
import sols.sync.agent.core.Wording
import sols.sync.ui.MainActivity
import sols.sync.agent.brain.GeminiNano
import sols.sync.agent.desktop.Point
import sols.sync.agent.desktop.Screen
import sols.sync.agent.desktop.ScreenPointer
import sols.sync.agent.desktop.ScreenReader
import java.io.File
import kotlin.math.hypot

@RunWith(AndroidJUnit4::class)
class PointingBenchmark {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val nano = GeminiNano(inst.targetContext)
    private fun log(s: String) = Log.i("POINTBENCH", s)

    private suspend fun ask(p: String, b: Bitmap): Pair<Double, Double>? =
        ScreenPointer.parse(nano.describe(p, b))
    private fun Bitmap.w(w: Int) = Bitmap.createScaledBitmap(this, w, height * w / width, true)
    private fun box(t: String) = "Find this in the screenshot: $t\nReply with only [ymin, xmin, ymax, xmax] on a 0-1000 scale."
    /** The model only runs while the app is visible, so the screen must not time out either. */
    private fun bringToFront() {
        val activity = inst.startActivitySync(
            Intent(inst.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        inst.runOnMainSync { activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    /** Tasks that are not among the examples in the prompt. */
    @Test
    fun models(): Unit = runBlocking {
        bringToFront()
        val before = nano.selected
        val offered = nano.offered()
        log("offered $offered")
        try {
            for ((model, state) in offered) {
                if (state !is GeminiNano.Availability.Ready) continue
                nano.select(model)
                nano.warmup()
                log("MODEL $model ${nano.baseName()}")
                routes()
                clicks("flame")
                clicks("synth")
            }
        } finally {
            nano.select(before)
        }
        log("FINISHED models")
    }

    private suspend fun clicks(name: String) {
        val dir = inst.targetContext.getExternalFilesDir(null)!!
        val img = BitmapFactory.decodeFile(File(dir, "$name.png").path)
        val screen = ScreenReader().read(img)
        val truth = JSONObject(File(dir, "$name.json").readText())
        val pointer = ScreenPointer(nano)
        var hits = 0; var n = 0; val t0 = System.nanoTime()
        for (t in truth.keys()) {
            val b = truth.getJSONArray(t)
            val p = pointer.locate(img, screen, t)
            val ok = p != null && p.x >= b.getDouble(0) - 3 && p.x <= b.getDouble(2) + 3 && p.y >= b.getDouble(1) - 3 && p.y <= b.getDouble(3) + 3
            n++; if (ok) hits++ else log("click $name '$t' got $p want $b")
        }
        log("SUMMARY click $name $hits/$n ${(System.nanoTime() - t0) / 1_000_000 / n}ms each")
    }

    private suspend fun routes() {
        val tasks = mapOf(
            Agents.SYSTEM to listOf(
                "how much disk space is left", "open files", "what is my ip address", "which process uses the most cpu",
                "create a file notes.txt in documents", "how long has the computer been on", "list my downloads",
                "open chrome", "mute the sound", "which ubuntu version is this",
                "find the biggest file in my home folder", "is the battery charging", "lock the computer",
                "what time is it on the computer", "rename report.txt to final.txt",
                "how hot is the cpu", "copy report.pdf to documents", "restart the bluetooth service",
                "who is logged in", "is firefox installed"
            ),
            Agents.SCREEN to listOf(
                "open the file menu in the terminal app", "click on save", "scroll down", "what is on my screen",
                "type hello world in the text editor", "close this popup", "open youtube and play the first video",
                "press the play button", "open settings and click on wifi", "reply ok in the open chat",
                "search for flights on google", "play some music on spotify", "write an email to the team",
                "go to the next slide", "select the first photo"
            ),
        )
        var ok = 0; var n = 0
        for ((want, list) in tasks) for (t in list) {
            val t0 = System.nanoTime()
            val rule = if (Wording.onlyOpensAnApp(t)) Agents.SYSTEM else if (Wording.needsScreen(t)) Agents.SCREEN else null
            val got = rule ?: ContextBuilder.parseRoute(nano.generate(ContextBuilder.route(t)))
            n++; if (got == want) ok++
            log("route '$t' ${if (rule != null) "rule" else "model"} ${got?.name} ${if (got == want) "OK" else "WRONG"} ${(System.nanoTime() - t0) / 1_000_000}ms")
        }
        log("SUMMARY routes $ok/$n")
    }

    @Test
    fun run(): Unit = runBlocking {
        val ctx = inst.targetContext
        bringToFront()
        log("status ${nano.availability()}")
        val dir = ctx.getExternalFilesDir(null)!!
        val pointer = ScreenPointer(nano)
        val reader = ScreenReader()
        fun Point?.frac(b: Bitmap) = this?.let { it.x.toDouble() / b.width to it.y.toDouble() / b.height }
        val strategies: Map<String, suspend (Bitmap, String, Screen) -> Pair<Double, Double>?> = linkedMapOf(
            "point" to { b, t, _ -> pointer.look(b, t).frac(b) },
            "point+zoom" to { b, t, _ -> pointer.look(b, t)?.let { pointer.refine(b, it, t) ?: it }.frac(b) },
            "box" to { b, t, _ -> ask(box(t), b.w(1024)) },
            "full" to { b, t, s -> pointer.locate(b, s, t).frac(b) },
        )
        for (name in listOf("synth", "flame")) {
            val img = BitmapFactory.decodeFile(File(dir, "$name.png").path)
            val screen = reader.read(img)
            val truth = JSONObject(File(dir, "$name.json").readText())
            for ((s, f) in strategies) {
                var hits = 0; val errs = ArrayList<Double>(); val t0 = System.nanoTime()
                for (t in truth.keys()) {
                    val b: JSONArray = truth.getJSONArray(t)
                    val p = f(img, t, screen)
                    if (p == null) { log("$name $s '$t' none"); errs += 9999.0; continue }
                    val x = p.first * img.width; val y = p.second * img.height
                    val ok = x >= b.getDouble(0) - 3 && x <= b.getDouble(2) + 3 && y >= b.getDouble(1) - 3 && y <= b.getDouble(3) + 3
                    val e = hypot(x - (b.getDouble(0) + b.getDouble(2)) / 2, y - (b.getDouble(1) + b.getDouble(3)) / 2)
                    errs += e; if (ok) hits++
                    log("$name $s '$t' ${x.toInt()},${y.toInt()} err=${e.toInt()} ${if (ok) "HIT" else "miss"}")
                }
                errs.sort()
                log("SUMMARY $name $s hits=$hits/${errs.size} median=${errs[errs.size / 2].toInt()} ms/target=${(System.nanoTime() - t0) / 1_000_000 / errs.size} images=${nano.acceptsImages}")
            }
        }
        log("FINISHED")
    }
}
