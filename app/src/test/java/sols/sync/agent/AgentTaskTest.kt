package sols.sync.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.core.*

/** Whole requests, from the words to the reply, with a scripted model and computer. */
class AgentTaskTest {
    private val events = ArrayList<AgentEvent>()
    private var allow = true
    private fun supervisor(brain: Brain, desktop: Desktop, gate: suspend () -> Unit = {}) =
        Supervisor(brain, desktop, { _, _ -> allow }, { events += it }, gate)

    private val save = Element(7, "button", "Save")
    private val field = Element(9, "entry", "Name", focused = true)

    @Test
    fun plainOrdersNeedNoModel() = runBlocking {
        val desktop = FakeDesktop(listOf(save))
        val said = supervisor(FakeBrain(), desktop).handle("open Files and click Save")
        assertEquals(Outcome.Done("Clicked Save."), said)
        assertEquals(listOf(call(Tool.OPEN_APP, "name" to "Files"), call(Tool.CLICK, "element" to "7")), desktop.calls)
        assertEquals(listOf("Opened Files", "Clicked Save"), events.filterIsInstance<AgentEvent.StepFinished>().map { it.title })
    }

    @Test
    fun openingAnAppDoesNotLookAtTheScreen() = runBlocking {
        val desktop = FakeDesktop()
        assertEquals("Opened Files.", supervisor(FakeBrain(), desktop).handle("open Files").message)
        assertEquals(0, desktop.looks)
    }

    @Test
    fun aFactIsLookedUpAndAnswered() = runBlocking {
        val brain = FakeBrain()
        val desktop = FakeDesktop()
        assertEquals("42 GB are free", supervisor(brain, desktop).handle("How much disk space is left?").message)
        assertEquals(listOf(call(Tool.LOOKUP, "topic" to "disk")), desktop.calls)
        assertTrue("Avail 42G" in brain.written.single())
    }

    @Test
    fun theModelWorksThroughAWindow() = runBlocking {
        val brain = FakeBrain(call(Tool.CLICK, "element" to "7"), call(Tool.TYPE_TEXT, "text" to "Trips"), finish("Created Trips"))
        val desktop = FakeDesktop(listOf(save, field))
        assertEquals(Outcome.Done("Created Trips"), supervisor(brain, desktop).handle("create a folder named Trips"))
        assertTrue("[7] button \"Save\"" in brain.decisions[0].prompt)
        assertNull("elements make the picture unnecessary", brain.decisions[0].image)
        assertTrue("1. Clicked Save → ok" in brain.decisions[1].prompt)
    }

    @Test
    fun aPictureIsUsedWhenTheAppShowsNoElements() = runBlocking {
        val brain = FakeBrain(call(Tool.CLICK, "target" to "gear"), finish("ok"))
        val desktop = FakeDesktop().apply { picture = Picture }
        supervisor(brain, desktop).handle("change the colour of the page")
        assertSame(Picture, brain.decisions[0].image)
        assertEquals("gear", desktop.calls[0].arg("target"))
    }

    @Test
    fun theRestOfAMixedOrderGoesToTheScreenAgent() = runBlocking {
        val brain = FakeBrain(finish("Found cats"))
        val desktop = FakeDesktop(listOf(field))
        assertEquals("Found cats", supervisor(brain, desktop).handle("open chrome and search for cats").message)
        assertTrue("GOAL: search for cats\n" in brain.decisions[0].prompt)
        assertSame(Agents.SCREEN, brain.decisions[0].agent)
    }

    @Test
    fun refusingEndsTheTask() = runBlocking {
        allow = false
        val desktop = FakeDesktop().apply { ask = setOf(Tool.RUN_COMMAND) }
        val brain = FakeBrain(call(Tool.RUN_COMMAND, "command" to "rm a"), route = "SHELL")
        assertEquals("Okay, I left it.", supervisor(brain, desktop).handle("get rid of the file a").message)
        assertTrue(desktop.calls.isEmpty())
        assertTrue(events.filterIsInstance<AgentEvent.StepFinished>().single().refused)
    }

    @Test
    fun handsOverOnceAndOnlyOnce() = runBlocking {
        val brain = FakeBrain(
            call(Tool.CLICK, "target" to "x"), // the system agent can't click
            call(Tool.RUN_COMMAND, "command" to "ls"), // the screen agent can't run commands
            finish("ok"), route = "SHELL"
        )
        val desktop = FakeDesktop()
        supervisor(brain, desktop).handle("sort out my files")
        assertEquals(listOf(Agents.SYSTEM, Agents.SCREEN, Agents.SCREEN), brain.decisions.map { it.agent })
        assertTrue(desktop.calls.isEmpty())
    }

    @Test
    fun aRepeatedCommandIsAnsweredInsteadOfRunTwice() = runBlocking {
        val ls = call(Tool.RUN_COMMAND, "command" to "ls")
        val desktop = FakeDesktop()
        val said = supervisor(FakeBrain(ls, ls, route = "SHELL"), desktop).handle("list my files")
        assertEquals("42 GB are free", said.message)
        assertEquals(1, desktop.calls.size)
    }

    @Test
    fun anUnknownAppIsRetriedWithTheInstalledNames() = runBlocking {
        val brain = FakeBrain(call(Tool.OPEN_APP, "name" to "VS Code"), call(Tool.OPEN_APP, "name" to "VS Code"))
        val desktop = FakeDesktop().apply {
            fail = { if (it.arg("name") == "editor") ToolResult(false, "Not found", "Not found. Installed: VS Code, Files") else null }
        }
        assertTrue(supervisor(brain, desktop).handle("launch the editor") is Outcome.Done)
        assertTrue("Installed: VS Code" in brain.decisions[0].prompt)
        assertEquals(listOf("editor", "VS Code"), desktop.calls.map { it.arg("name") })
    }

    @Test
    fun anAnswerContinuesTheGoalAndANewRequestReplacesIt() = runBlocking {
        val brain = FakeBrain(call(Tool.ASK_USER, "question" to "Which one?"), finish("ok"), call(Tool.ASK_USER, "question" to "Which?"), finish("ok"))
        val agent = supervisor(brain, FakeDesktop(listOf(save)))
        assertEquals(Outcome.NeedsUser("Which one?"), agent.handle("tidy up the photos"))
        agent.handle("the second one")
        assertTrue("tidy up the photos\nThe user added: the second one" in brain.decisions[1].prompt)
        agent.handle("tidy up the music")
        agent.handle("find the red folder")
        assertTrue("GOAL: find the red folder" in brain.decisions[3].prompt)
    }

    /** Gemini Nano answered "click element 1" to a picture without a list, on a Pixel 10. */
    @Test
    fun anInventedElementIsNeverPressed() = runBlocking {
        val brain = FakeBrain(call(Tool.CLICK, "element" to "1"), call(Tool.CLICK, "target" to "gear"), finish("ok"))
        val desktop = FakeDesktop().apply { picture = Picture }
        supervisor(brain, desktop).handle("change the colour of the page")
        assertTrue("describe the target in words" in brain.decisions[1].prompt)
        assertEquals(listOf(call(Tool.CLICK, "target" to "gear")), desktop.calls)
    }

    @Test
    fun aLongPromptIsShortenedAndAWrongAnswerExplained() = runBlocking {
        val brain = FakeBrain(call(Tool.CLICK, "element" to "99"), finish("ok")).apply { tooLong = 1 }
        assertEquals("ok", supervisor(brain, FakeDesktop(listOf(save))).handle("tidy up").message)
        assertTrue("there is no element 99" in brain.decisions[2].prompt)
    }

    @Test
    fun givesUpWhenNoAnswerIsUsable() = runBlocking {
        assertTrue(supervisor(FakeBrain(null, null, null), FakeDesktop(listOf(save))).handle("tidy up") is Outcome.Failed)
    }

    @Test
    fun saysSoWhenNothingChanged() = runBlocking {
        val desktop = FakeDesktop(listOf(save)).apply { changed = false }
        assertTrue(supervisor(FakeBrain(), desktop).handle("click Save") is Outcome.Failed)
    }

    @Test
    fun questionsAboutTheScreenUseAPicture() = runBlocking {
        assertEquals("A picture of cats", supervisor(FakeBrain(), FakeDesktop(listOf(save))).handle("What is on my screen?").message)
    }

    @Test
    fun stopsAfterTwelveSteps() = runBlocking {
        val steps = (1..20).map { call(Tool.TYPE_TEXT, "text" to "word $it") }.toTypedArray()
        val desktop = FakeDesktop(listOf(field))
        assertTrue(supervisor(FakeBrain(*steps), desktop).handle("tidy up") is Outcome.Failed)
        assertEquals(LoopGuard.MAX_STEPS, desktop.calls.size)
    }

    @Test
    fun waitsAtTheGateBeforeEveryStep() = runBlocking {
        var gates = 0
        supervisor(FakeBrain(), FakeDesktop(listOf(save))) { gates++ }.handle("open Files and click Save")
        assertEquals(2, gates)
    }

    @Test
    fun followUpsRememberWhatWasDone() = runBlocking {
        val brain = FakeBrain(finish("ok"))
        val agent = supervisor(brain, FakeDesktop(listOf(save)))
        agent.handle("open Files")
        agent.handle("create a folder in this")
        assertTrue("DONE BEFORE" in brain.decisions[0].prompt && "- Opened Files" in brain.decisions[0].prompt)
        assertTrue("no question which agent fits", brain.written.isEmpty())
    }
}
