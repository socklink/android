package sols.sync

import android.content.Intent
import android.util.Log
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.brain.GeminiNano
import sols.sync.agent.brain.NanoBrain
import sols.sync.agent.core.Element
import sols.sync.agent.core.Observation
import sols.sync.agent.core.Prompts
import sols.sync.agent.core.Question
import sols.sync.ui.MainActivity
import kotlin.system.measureTimeMillis

/**
 * What the models on this phone make of the three things the agent asks of them: choosing, judging
 * and planning. Run by hand; the results are in the log under NanoSpike.
 */
@RunWith(AndroidJUnit4::class)
class NanoSpike {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun log(text: String) = text.lines().forEach { Log.i("NanoSpike", it) }

    private val files = Observation(
        "Files", "Home", listOf("cell" to "Documents. Folder", "cell" to "report.txt. File", "button" to "Back", "toggle button" to "View Options", "toggle button" to "Main Menu")
            .mapIndexed { i, (role, name) -> Element(i + 1, role, name) }
    )

    @Test
    fun compare() = runBlocking {
        val main = InstrumentationRegistry.getInstrumentation().startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        main.runOnUiThread { main.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val nano = GeminiNano(context)
        val chosen = nano.selected
        try {
            log("decides: ${nano.decides()}")
            val brain = NanoBrain(nano)
            attempt("way to the sorting [View Options]") {
                brain.weigh(Question("Window in front: Files", "Which control has to be clicked first to get to \"sort by size\"?", files.elements.map { it.name })).toString()
            }
            attempt("done [high]") { brain.judge(Prompts.state(files, listOf("Opened Files"), "open the file manager"), "The request \"open the file manager\" has been carried out.").toString() }
            attempt("not done [low]") { brain.judge(Prompts.state(files, listOf("Opened Files"), "empty the trash"), "The request \"empty the trash\" has been carried out.").toString() }
            for ((variant, state) in nano.offered()) {
                if (state !is GeminiNano.Availability.Ready) { log("$variant: $state"); continue }
                nano.select(variant)
                nano.warmup()
                log("$variant: ${nano.baseName()}")
                for (request in listOf("chuck out the report", "I need a place for my bills", "put the biggest files on top", "go somewhere I can watch cat videos"))
                    attempt("plan [$request]") { nano.generate(Prompts.plan(request, files, emptyList(), emptyList(), null)) }
            }
        } finally {
            nano.select(chosen)
        }
    }

    private suspend fun attempt(name: String, block: suspend () -> String?) {
        var said: String?
        val ms = measureTimeMillis { said = runCatching { block() }.getOrElse { "ERROR $it" } }
        log("  $name ${ms} ms → ${said?.replace("\n", " / ")?.take(200)}")
    }
}
