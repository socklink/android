package sols.sync.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.core.*

/** Whole requests, from the words to the reply, with a scripted model on a computer that behaves like one. */
class AgentTaskTest {
    private val events = ArrayList<AgentEvent>()
    private var allow = true
    private fun agent(brain: Brain, desktop: Desktop, gate: suspend () -> Unit = {}) = Supervisor(brain, desktop, { _, _ -> allow }, { events += it }, gate) {}
    private fun Supervisor.ask(vararg requests: String): Outcome = runBlocking { requests.map { handle(it) }.last() }

    // ── Recipes on a simulated computer ──────────────────────────────────────

    private val sim = SimDesktop()

    @Test
    fun createsAFolderAndSeesIt() {
        assertEquals(Outcome.Done("Created the folder Trips."), agent(FakeBrain(), sim).ask("open files and create a folder called Trips"))
        assertTrue("Trips/" in sim.files.getValue(""))
        assertFalse("Enter would need the user's OK", "press_key Enter" in sim.log)
    }

    @Test
    fun aSlowWindowIsWaitedFor() {
        agent(FakeBrain(), sim).ask("open the calculator", "click on 7", "click the plus button", "click eight")
        assertEquals("7+8", sim.calc)
    }

    @Test
    fun opensNestedFoldersAndFiles() {
        assertTrue(agent(FakeBrain(), sim).ask("open files, open the documents folder and then open notes.txt") is Outcome.Done)
        assertEquals("notes.txt", sim.opened)
    }

    @Test
    fun whenADoubleClickDoesNothingTheKeyboardDoes() {
        sim.doubleClickWorks = false
        assertTrue(agent(FakeBrain(), sim).ask("open files and go to the documents folder") is Outcome.Done)
        assertEquals("Documents", sim.folder)
    }

    @Test
    fun aKnownFolderIsFoundFromAnywhere() {
        agent(FakeBrain(), sim).ask("open files", "open the documents folder", "go to the downloads folder")
        assertEquals("Downloads", sim.folder)
    }

    @Test
    fun renamesAndRemembersWhatItIs() {
        val said = agent(FakeBrain(), sim).ask("open files", "open documents", "rename report.txt to final.txt", "move it to the trash")
        assertEquals(Outcome.Done("Moved final.txt to the trash."), said)
        assertEquals(setOf("notes.txt"), sim.files.getValue("Documents").toSet())
    }

    @Test
    fun neverDeletesWhatWasNotSelected() {
        val stubborn = object : Desktop by sim {
            override suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver) =
                if (call.tool == Tool.CLICK && sim.folder == "Documents") ToolResult(true, "ok") else sim.perform(call, seen, approver)
        }
        val agent = agent(FakeBrain(), stubborn)
        agent.ask("open files", "open documents")
        sim.selected = "notes.txt"
        assertTrue(agent.ask("move report.txt to the trash") is Outcome.Failed)
        assertFalse("press_key Delete" in sim.log)
        assertEquals(2, sim.files.getValue("Documents").size)
    }

    @Test
    fun asksWhichOneAndGoesOnWithTheAnswer() {
        sim.files.getValue("Documents") += "report.pdf"
        val agent = agent(FakeBrain(), sim)
        assertTrue(agent.ask("open files", "open documents", "create a new folder") is Outcome.NeedsUser)
        assertEquals(Outcome.Done("Created the folder Taxes."), agent.ask("Taxes"))
        val which = agent.ask("delete the file report")
        assertTrue(which is Outcome.NeedsUser && "report.txt or report.pdf" in which.message || which is Outcome.NeedsUser && "report.pdf or report.txt" in which.message)
        assertEquals(4, sim.files.getValue("Documents").size)
    }

    @Test
    fun worksOutASumInTheCalculator() {
        assertEquals(Outcome.Done("That's 84."), agent(FakeBrain(), sim).ask("open the calculator and work out 12 times 7"))
        assertEquals("84", sim.calc)
    }

    @Test
    fun savesOrDiscardsAsTold() {
        for ((answer, button) in listOf("save it, don't discard" to "Save", "save" to "Save", "discard them" to "Discard", "hmm" to null)) {
            val desktop = object : FakeDesktop(listOf(Element(1, "text field", "", "draft"))) {
                override fun react(call: ToolCall, seen: Observation?) {
                    if (call.arg("key") == "alt+F4") elements = listOf(Element(1, "button", "Cancel"), Element(2, "button", "Discard"), Element(3, "button", "Save"))
                    if (call.tool == Tool.CLICK) { app = ""; elements = emptyList() }
                }
                override suspend fun observe(picture: Boolean) = super.observe(picture).copy(title = "")
            }
            val agent = agent(FakeBrain(), desktop)
            assertTrue(agent.ask("close this window") is Outcome.NeedsUser)
            agent.ask(answer)
            assertEquals(answer, button?.let { if (it == "Save") "3" else "2" }, desktop.calls.lastOrNull { it.tool == Tool.CLICK }?.arg("element"))
        }
    }

    // ── Finding what isn't in sight ──────────────────────────────────────────

    /** GNOME's calculator doesn't report its menu, so the word has to be read from the picture. */
    @Test
    fun opensMenusToFindSomething() {
        for (pictureOnly in listOf(true, false)) {
            val sim = SimDesktop().apply { menuInPictureOnly = pictureOnly }
            val brain = FakeBrain().apply { choose = { if (it.options.any { o -> "Basic" in o }) "Basic" else null } }
            assertEquals(Outcome.Done("Switched to scientific mode."), agent(brain, sim).ask("open the calculator and switch it to scientific mode"))
            assertEquals("Scientific", sim.mode)
        }
    }

    @Test
    fun picksWhatIsMeantWhenItIsCalledDifferently() {
        sim.scientific = "Advanced"
        val brain = FakeBrain().apply { choose = { if ("Advanced" in it.options) "Advanced" else "Basic" } }
        assertEquals(Outcome.Done("I chose Advanced, the closest to scientific mode."), agent(brain, sim).ask("open the calculator and switch it to scientific mode"))
        assertEquals("Scientific", sim.mode)
    }

    @Test
    fun aWrongWayIsLeftAndTheNextOneTried() {
        val brain = FakeBrain().apply { choose = { q -> if (q.options.any { "Main Menu" in it }) "Main Menu" else "Basic" } }
        assertTrue(agent(brain, sim).ask("open the calculator and switch it to scientific mode") is Outcome.Done)
        assertEquals("Scientific", sim.mode)
    }

    @Test
    fun aSwitchIsFoundOnAnotherPageAndOnlyFlippedWhenNeeded() {
        val brain = FakeBrain().apply { choose = { q -> q.options.firstOrNull { "Appearance" in it || "Dark" in it }?.let { if ("Dark" in it) "Dark" else "Appearance" } } }
        val agent = agent(brain, sim)
        assertTrue(agent.ask("open settings and turn on dark style") is Outcome.Done)
        assertTrue(sim.dark)
        assertTrue(agent.ask("turn on dark style") is Outcome.Done)
        assertTrue("it was on already", sim.dark)
    }

    @Test
    fun noticesWhenAClickHitSomethingElse() {
        sim.rowsMiss = true
        val brain = FakeBrain().apply { choose = { q -> q.options.firstOrNull { "Appearance" in it } } }
        assertTrue(agent(brain, sim).ask("open settings and turn on dark style") is Outcome.Done)
        assertEquals("Appearance", sim.page)
        assertTrue(sim.dark)
    }

    @Test
    fun asksWhenTwoMenusHaveSomethingLikeIt() {
        sim.scientific = "Advanced"
        val twoMenus = object : Desktop by sim {
            // The main menu has a number format with that name.
            var main = false
            override suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver): ToolResult {
                val name = seen?.elements?.firstOrNull { it.id == call.element }?.name
                main = call.tool == Tool.CLICK && name == "Main Menu"
                return if (main) ToolResult(true, "ok") else sim.perform(call, seen, approver)
            }
            override suspend fun observe(picture: Boolean) = sim.observe(picture).let { if (main) it.copy(title = it.title, elements = it.elements.map { e -> if (e.name == "Main Menu") e.copy(value = "on") else e }) else it }
            override val labels get() = if (main) listOf("Scientific" to Spot(9, 9)) else sim.labels
            override suspend fun point(target: String, where: String, guess: Boolean) = labels.firstOrNull { it.first.lowercase().startsWith(target.lowercase()) }?.second
        }
        val brain = FakeBrain().apply { choose = { q -> when {
            q.options.any { ">" in it } -> null
            "Advanced" in q.options -> "Advanced"
            else -> if (q.options.any { "Basic" in it }) "Basic" else "Main Menu"
        } } }
        val agent = agent(object : Brain by brain {
            // Both ways look promising.
            override suspend fun weigh(question: Question) = brain.weigh(question).let { l -> if ("first" in question.ask) l.map { maxOf(it, 0.3) } else l }
        }, twoMenus)
        val said = agent.ask("open the calculator and switch it to scientific mode")
        assertTrue(said.message, said is Outcome.NeedsUser && "Advanced or scientific" in said.message)
        assertTrue(agent.ask("advanced") is Outcome.Done)
        assertEquals("Scientific", sim.mode)
    }

    @Test
    fun saysWhatItCouldNotFind() {
        val said = agent(FakeBrain("DONE", "DONE", "DONE"), sim).ask("open the calculator", "click on the banana")
        assertTrue(said.message, said is Outcome.Failed && "banana" in said.message)
    }

    // ── Plans the model writes ───────────────────────────────────────────────

    @Test
    fun aPlanOfTheModelRunsLikeARecipe() {
        val brain = FakeBrain("OPEN Files\nNEW FOLDER Bills\nDONE")
        assertTrue(agent(brain, sim).ask("I need somewhere to put my bills") is Outcome.Done)
        assertTrue("Bills/" in sim.files.getValue(""))
    }

    @Test
    fun aFailedPlanIsReplacedByOneThatKnowsWhy() {
        val brain = FakeBrain("CLICK Create Folder Wizard\nDONE", "NEW FOLDER Bills\nDONE")
        assertTrue(agent(brain, sim).ask("open files", "I need somewhere to put my bills") is Outcome.Done)
        assertTrue("PROBLEM: I couldn't find “Create Folder Wizard”" in brain.written.last())
        assertTrue("Bills/" in sim.files.getValue(""))
    }

    @Test
    fun aPlanThatDidNotGetThereIsNotCalledDone() {
        val brain = FakeBrain("CLICK Main Menu", "CLICK Back", "CLICK Open Trash").apply { judge = { 0.1 } }
        val said = agent(brain, sim).ask("open files", "sort the bills by date")
        assertTrue(said.message, said is Outcome.Failed)
    }

    @Test
    fun aModelNeverDeletesOnItsOwn() {
        val brain = FakeBrain("TRASH notes.txt\nDONE", "TRASH notes.txt", "TRASH notes.txt")
        val agent = agent(brain, sim)
        agent.ask("open files", "open documents", "make this folder look nicer")
        assertTrue("notes.txt" in sim.files.getValue("Documents"))
        agent(FakeBrain("TRASH notes.txt\nDONE"), sim).ask("chuck out the notes")
        assertFalse("notes.txt" in sim.files.getValue("Documents"))
    }

    // ── Talking to the user ──────────────────────────────────────────────────

    private val save = Element(7, "button", "Save")

    @Test
    fun tellsWhatItDoes() {
        val desktop = FakeDesktop(listOf(save))
        assertEquals(Outcome.Done("Clicked Save."), agent(FakeBrain(), desktop).ask("open Notes and click Save"))
        assertEquals(listOf("Opened Notes", "Clicked Save"), events.filterIsInstance<AgentEvent.StepFinished>().map { it.title })
        assertEquals(call(Tool.CLICK, "element" to "7"), desktop.calls.last())
    }

    @Test
    fun aFactIsLookedUpAndAnswered() {
        val brain = FakeBrain()
        val desktop = FakeDesktop()
        assertEquals("42 GB are free", agent(brain, desktop).ask("How much disk space is left?").message)
        assertEquals(listOf(call(Tool.LOOKUP, "topic" to "disk")), desktop.calls)
        assertTrue("Avail 42G" in brain.written.single())
    }

    @Test
    fun aQuestionAboutTheComputerBecomesACommandTheUserSees() {
        val brain = FakeBrain("ls ~/Downloads | wc -l").apply { choose = { "command:" } }
        val desktop = FakeDesktop().apply { ask = setOf(Tool.RUN_COMMAND) }
        assertEquals("42 GB are free", agent(brain, desktop).ask("which process is the busiest one").message)
        assertEquals("ls ~/Downloads | wc -l", desktop.calls.single().arg("command"))
        allow = false
        assertEquals("Okay, I left it.", agent(FakeBrain("ls").apply { choose = { "command:" } }, desktop).ask("which process is the busiest one").message)
        assertEquals("nothing ran", 1, desktop.calls.size)
        assertTrue(events.filterIsInstance<AgentEvent.StepFinished>().last().refused)
    }

    @Test
    fun questionsAboutTheScreenUseAPicture() {
        assertEquals("A picture of cats", agent(FakeBrain(), FakeDesktop(listOf(save))).ask("What is on my screen?").message)
        assertEquals("A picture of cats", agent(FakeBrain(), FakeDesktop(listOf(save))).ask("What does this error say?").message)
    }

    @Test
    fun anUnknownAppIsMatchedWithTheInstalledOnes() {
        val brain = FakeBrain().apply { choose = { "Photo" } }
        val desktop = FakeDesktop().apply { fail = { if (it.tool == Tool.OPEN_APP && it.arg("name") == "lightroom") ToolResult(false, "Not found", listOf("Photo Editor", "Files")) else null } }
        assertTrue(agent(brain, desktop).ask("launch lightroom") is Outcome.Done)
        assertEquals(listOf("lightroom", "Photo Editor"), desktop.calls.map { it.arg("name") })
        assertTrue(agent(FakeBrain(), desktop).ask("launch lightroom") is Outcome.Failed)
    }

    @Test
    fun aSiteIsOpenedWhenThereIsNoAppForIt() {
        val desktop = FakeDesktop().apply { fail = { if (it.tool == Tool.OPEN_APP) ToolResult(false, "Not found", listOf("Files")) else null } }
        assertTrue(agent(FakeBrain(), desktop).ask("open YouTube") is Outcome.Done)
        assertEquals("https://www.youtube.com", desktop.calls.last().arg("target"))
    }

    @Test
    fun aPictureIsUsedWhenTheAppShowsNoElements() {
        val desktop = FakeDesktop().apply { picture = Picture; spot = { _, guess -> if (guess) Spot(3, 4) else null } }
        assertTrue(agent(FakeBrain(), desktop).ask("click the gear") is Outcome.Done)
        assertEquals(call(Tool.CLICK, "target" to "gear", "x" to "3", "y" to "4"), desktop.calls.last())
    }

    @Test
    fun saysSoWhenNothingChanged() {
        val desktop = FakeDesktop(listOf(save)).apply { changed = false }
        val said = agent(FakeBrain(), desktop).ask("click Save")
        assertEquals(Outcome.Failed("Clicked Save, but nothing on the screen changed."), said)
        assertEquals("a second click could undo the first", 1, desktop.calls.size)
    }

    @Test
    fun saysSoWhenEnterDidNothing() {
        val desktop = FakeDesktop(listOf(save)).apply { changed = false }
        assertEquals(Outcome.Failed("Pressed Enter, but nothing on the screen changed."), agent(FakeBrain(), desktop).ask("press enter"))
        assertEquals(1, desktop.calls.size)
    }

    @Test
    fun waitsAtTheGateBeforeEveryStep() {
        var gates = 0
        agent(FakeBrain(), FakeDesktop(listOf(save)), { gates++ }).ask("open Notes and click Save")
        assertEquals(2, gates)
    }

    @Test
    fun givesUpInTheEnd() {
        val brain = FakeBrain(*Array(3) { "nonsense" })
        assertTrue(agent(brain, FakeDesktop(listOf(save))).ask("tidy up everything") is Outcome.Failed)
        assertEquals(3, brain.written.size)
    }
}
