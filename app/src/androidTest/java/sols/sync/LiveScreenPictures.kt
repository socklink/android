package sols.sync

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import sols.sync.agent.live.LiveActivity
import sols.sync.agent.live.LiveViewModel
import sols.sync.agent.live.StepsSheet
import sols.sync.agent.live.TypeSheet
import sols.sync.agent.session.Approval
import sols.sync.agent.session.LiveSession
import sols.sync.agent.session.LiveState
import sols.sync.agent.session.LogItem
import sols.sync.agent.session.Phase
import java.io.File

/** Takes a picture of every state of the Live screen, without a computer or the microphone. */
@RunWith(AndroidJUnit4::class)
class LiveScreenPictures {
    private val tool = InstrumentationRegistry.getInstrumentation()
    private val folder = File(tool.targetContext.getExternalFilesDir(null), "live").apply { mkdirs() }

    private val log = listOf(
        LogItem.Said(1, "Open Files and create a folder named Trips"),
        LogItem.Step(2, 1, "Opened Files", "Opened Files", LogItem.Step.State.DONE),
        LogItem.Step(3, 2, "Clicked New Folder", "", LogItem.Step.State.DONE),
        LogItem.Step(4, 3, "Typing “Trips”", "", LogItem.Step.State.RUNNING),
    )
    private val states = mapOf(
        "1-listening" to LiveState(Phase.LISTENING, hearing = true),
        "2-hearing" to LiveState(Phase.LISTENING, "Open Files and create a folder named", hearing = true),
        "3-thinking" to LiveState(Phase.THINKING, "Thinking…", "Open Files and create a folder named Trips", working = true),
        "4-acting" to LiveState(Phase.ACTING, "Typing “Trips”", "Clicked New Folder", 3, 2, log, working = true),
        "5-approving" to LiveState(
            Phase.APPROVING, "find ~/Downloads -name '*.iso' -size +1G -delete", "Run a command", 4, 3, log,
            Approval("Run a command", "find ~/Downloads -name '*.iso' -size +1G -delete"), hearing = true, working = true
        ),
        "6-speaking" to LiveState(Phase.SPEAKING, "The folder Trips is ready in your home folder.", "Pressed Enter", 5, 4, log),
        "7-paused" to LiveState(Phase.PAUSED, "Paused", "Tap the microphone to go on"),
        "8-problem" to LiveState(Phase.PROBLEM, "Terminal access is turned off for this phone in the desktop app."),
    )

    @Test
    fun pictures() {
        val activity = tool.startActivitySync(LiveActivity.intent(tool.targetContext, "pictures")) as LiveActivity
        Thread.sleep(1200)
        val which = InstrumentationRegistry.getArguments().getString("name").orEmpty()
        val sideways = InstrumentationRegistry.getArguments().getString("land") == "1"
        if (sideways) tool.runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        if (sideways) Thread.sleep(1500)
        val monitor = tool.addMonitor(LiveActivity::class.java.name, null, false)
        val now = (monitor.lastActivity ?: current()) as LiveActivity
        val model = ViewModelProvider(now)[LiveViewModel::class.java]
        tool.runOnMainSync { model.input.stop() }
        @Suppress("UNCHECKED_CAST")
        val flow = LiveSession::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(model.session) as MutableStateFlow<LiveState>
        for ((name, state) in states) {
            tool.runOnMainSync { flow.value = state }
            repeat(if (state.hearing || state.phase == Phase.SPEAKING) 12 else 9) { i ->
                if (state.headline.isNotEmpty() && (state.hearing || state.phase == Phase.SPEAKING)) {
                    model.input.level.value = listOf(.2f, .8f, .5f, 1f, .3f, .7f)[i % 6]
                }
                Thread.sleep(100)
            }
            save("$which$name")
            model.input.level.value = 0f
        }
        if (!sideways) {
            tool.runOnMainSync { flow.value = states.getValue("4-acting"); StepsSheet().showOnce(now.supportFragmentManager) }
            Thread.sleep(900); save("${which}9-steps")
            tool.runOnMainSync { (now.supportFragmentManager.fragments.first() as StepsSheet).dismissNow(); flow.value = states.getValue("7-paused"); TypeSheet().showOnce(now.supportFragmentManager) }
            Thread.sleep(1500); save("${which}10-type")
        }
        tool.runOnMainSync { flow.value = LiveState(); now.finish() }
    }

    private fun current(): android.app.Activity {
        var found: android.app.Activity? = null
        tool.runOnMainSync {
            found = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).firstOrNull()
        }
        return found!!
    }

    private fun save(name: String) {
        val shot = tool.uiAutomation.takeScreenshot() ?: return
        File(folder, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }
}
