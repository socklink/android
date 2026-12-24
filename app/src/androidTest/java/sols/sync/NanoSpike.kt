package sols.sync

import android.content.Intent
import android.graphics.BitmapFactory
import android.util.Log
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.brain.ActionJson
import sols.sync.agent.brain.NanoTools
import sols.sync.agent.core.Agents
import sols.sync.agent.core.ContextBuilder
import sols.sync.agent.core.Element
import sols.sync.agent.core.Observation
import sols.sync.agent.core.Task
import sols.sync.ui.MainActivity
import sols.sync.agent.brain.GeminiNano
import java.io.File
import kotlin.system.measureTimeMillis

/**
 * What the model on this phone can do: function calling against plain JSON, with and without a
 * picture. Run by hand; the results are in the log under NanoSpike.
 */
@RunWith(AndroidJUnit4::class)
class NanoSpike {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun log(text: String) = text.lines().forEach { Log.i("NanoSpike", it) }

    private val elements = listOf(
        Element(3, "button", "Back"), Element(7, "button", "New Folder"), Element(9, "entry", "Search"),
        Element(12, "list item", "Documents"), Element(13, "list item", "Downloads"), Element(20, "button", "Close"),
    )

    private val cases = listOf(
        Triple(Agents.SCREEN, Task("create a folder named Trips").apply { seen = Observation("Files", "Home", elements) }, "click 7"),
        Triple(Agents.SCREEN, Task("open the Downloads folder").apply { seen = Observation("Files", "Home", elements) }, "click 13"),
        Triple(Agents.SCREEN, Task("create a folder named Trips").apply {
            seen = Observation("Files", "New Folder", listOf(Element(2, "entry", "Folder name", focused = true), Element(3, "button", "Create")))
            steps += "Clicked New Folder → ok"
        }, "type Trips"),
        Triple(Agents.SYSTEM, Task("which files in my Downloads are bigger than 100 MB?"), "run_command"),
        Triple(Agents.SYSTEM, Task("how many files are in my Downloads?").apply { steps += "Ran ls ~/Downloads | wc -l → 42"; info = "42" }, "finish 42"),
    )

    @Test
    fun compare() = runBlocking {
        val main = InstrumentationRegistry.getInstrumentation().startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        main.runOnUiThread { main.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val nano = GeminiNano(context)
        val chosen = nano.selected
        val picture = File(context.getExternalFilesDir(null), "flame.png").takeIf { it.exists() }
            ?.let { BitmapFactory.decodeFile(it.path) }
            ?.let { android.graphics.Bitmap.createScaledBitmap(it, 1024, it.height * 1024 / it.width, true) }
        try {
            for ((variant, state) in nano.offered()) {
                if (state !is GeminiNano.Availability.Ready) { log("$variant: $state"); continue }
                nano.select(variant)
                nano.warmup()
                log("$variant: ${nano.baseName()}, tools=${nano.callsTools()}, limit=${nano.tokenLimit()}")
                for ((agent, task, wanted) in cases) {
                    val prompt = ContextBuilder.next(task, "Ubuntu Linux", agent.sees, 12, 6000)
                    if (nano.callsTools()) attempt("tools  [$wanted]") {
                        nano.call(NanoTools.instructions(agent), NanoTools.declare(agent.tools), prompt, null)?.let { "${it.name} ${NanoTools.read(it)?.args}" }
                    }
                    attempt("json   [$wanted]") { nano.generate(ActionJson.instructions(agent) + "\n\n" + prompt + " (JSON)") }
                }
                if (picture != null && nano.callsTools()) attempt("tools+picture") {
                    val task = Task("close this window").apply { seen = Observation(text = { _, _ -> "File Edit View" }) }
                    nano.call(NanoTools.instructions(Agents.SCREEN), NanoTools.declare(Agents.SCREEN.tools), ContextBuilder.next(task, "Ubuntu", true, 12, 4000), picture)
                        ?.let { "${it.name} ${NanoTools.read(it)?.args}" }
                }
            }
        } finally {
            nano.select(chosen)
        }
    }

    private suspend fun attempt(name: String, block: suspend () -> String?) {
        var said: String?
        val ms = measureTimeMillis { said = runCatching { block() }.getOrElse { "ERROR $it" } }
        log("  $name ${ms} ms → ${said?.replace("\n", " ")?.take(200)}")
    }
}
