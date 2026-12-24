package sols.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sols.sync.voice.ActiveWindow
import sols.sync.voice.AgentAction
import sols.sync.voice.Box
import sols.sync.voice.DesktopCommands
import sols.sync.voice.DirectSteps
import sols.sync.voice.Point
import sols.sync.voice.Route
import sols.sync.voice.Screen
import sols.sync.voice.ScreenPointer
import sols.sync.voice.Word
import java.util.concurrent.TimeUnit

class VoiceAgentTest {

    @Test
    fun parsesFencedReplyWithBracesInStrings() {
        val a = AgentAction.parse("```json\n{\"tool\":\"type_text\",\"args\":{\"text\":\"a } b\"},\"say\":\"Typing\"}\n``` {x}")!!
        assertEquals("type_text", a.tool)
        assertEquals("a } b", a.arg("text"))
    }

    @Test
    fun acceptsFlatArgumentsAndNumbers() {
        val a = AgentAction.parse("{\"tool\":\"scroll\",\"direction\":\"down\",\"amount\":3}")!!
        assertEquals("3", a.arg("amount"))
    }

    @Test
    fun rejectsUnknownOrIncompleteActions() {
        assertNull(AgentAction.parse("{\"tool\":\"format_disk\",\"args\":{}}"))
        assertNull(AgentAction.parse("{\"tool\":\"command\",\"args\":{}}"))
        assertNull(AgentAction.parse("{\"tool\":\"click\",\"args\":{\"x\":5}}"))
        assertNull(AgentAction.parse("no json here"))
        assertNull(AgentAction.parse("{\"tool\":\"done\""))
    }

    @Test
    fun commandsAndSubmittedTextNeedConfirmation() {
        fun key(k: String) = AgentAction("press_key", mapOf("key" to k), "")
        assertTrue(AgentAction("command", mapOf("command" to "ls"), "").needsConfirmation(""))
        assertTrue(AgentAction("type_text", mapOf("text" to "rm x\n"), "").needsConfirmation(""))
        assertTrue(key("Enter").needsConfirmation("rm x"))
        assertTrue(key("ctrl+m").needsConfirmation("rm x"))
        assertFalse(key("Enter").needsConfirmation(""))
        assertFalse(key("Escape").needsConfirmation("rm x"))
    }

    private fun line(top: Int, left: Int, vararg words: String) =
        words.mapIndexed { i, w -> Word(w, left + i * 100, top, left + i * 100 + 80, top + 20) }

    private val screen = Screen(
        1920, 1080,
        listOf(
            line(10, 10, "File", "Edit", "View"),
            line(500, 600, "Open", "the", "File", "now"),
            line(900, 1700, "Save", "As"),
            line(950, 1700, "Settings"),
        )
    )

    @Test
    fun findsTextByWordsRegionAndOcrSlip() {
        assertEquals(50 to 20, screen.find("File"))
        assertEquals(790 to 510, screen.find("the file"))
        assertEquals(1790 to 910, screen.find("save as"))
        assertEquals(1740 to 960, screen.find("Setting"))
        assertEquals(1740 to 960, screen.find("Sett1ngs"))
        assertNull(screen.find("Print"))
        assertNull(screen.find("  "))
    }

    @Test
    fun readsTheRoute() {
        assertEquals(Route.TERMINAL, Route.parse(" shell\n"))
        assertEquals(Route.SCREEN, Route.parse("**WINDOW**"))
        assertNull(Route.parse("SHELL or WINDOW"))
        assertNull(Route.parse(""))
        assertTrue(Route.TERMINAL.offers("command") && !Route.TERMINAL.offers("click"))
        assertTrue(Route.SCREEN.offers("click") && !Route.SCREEN.offers("command"))
    }

    @Test
    fun knowsWhenOpeningTheAppIsEverything() {
        for (t in listOf("Open vs code", "open Files.", "please launch the calculator", "start Chrome"))
            assertTrue(t, Route.onlyOpensAnApp(t))
        for (t in listOf("open chrome and search cats", "open the file menu", "open notes.txt in vs code", "how much memory is free"))
            assertFalse(t, Route.onlyOpensAnApp(t))
    }

    @Test
    fun obviousWordingSkipsTheModel() {
        assertEquals(Route.TERMINAL, Route.obvious("Open vs code"))
        assertEquals(Route.SCREEN, Route.obvious("open the file menu in the terminal app"))
        assertEquals(Route.SCREEN, Route.obvious("what is on my screen"))
        assertNull(Route.obvious("how much disk space is left"))
    }

    @Test
    fun answersContinueTheGoalButNewRequestsReplaceIt() {
        assertEquals("vs code", Route.appName("Please open the vs code app."))
        assertEquals("open VS Code", Route.withAnswer("open the editor", "VS Code"))
        assertTrue(Route.isNewRequest("create a folder test"))
        assertTrue(Route.isNewRequest("open vs code"))
        assertFalse(Route.isNewRequest("vs code"))
        assertFalse(Route.isNewRequest("the second one"))
    }

    @Test
    fun knowsWhenTheScreenshotIsEverything() {
        for (t in listOf("Take a screenshot", "show me my screen", "take a screenshot of my desktop."))
            assertTrue(t, Route.onlyWantsScreenshot(t))
        for (t in listOf("what is on my screen", "take a screenshot and close chrome"))
            assertFalse(t, Route.onlyWantsScreenshot(t))
    }

    private fun steps(goal: String) = DirectSteps.plan(goal).map { p ->
        p.actions?.joinToString("+") { a -> a.tool + a.args.toSortedMap().values } ?: "model:${p.text}"
    }

    @Test
    fun plainInstructionsNeedNoModel() {
        assertEquals(listOf("open_app[calculator]", "click[7]"), steps("Open the calculator and click on 7"))
        assertEquals(listOf("open_app[terminal]+click[File, menu]"), steps("open the File menu in the terminal app"))
        assertEquals(listOf("type_text[salt and pepper]", "press_key[Enter]"), steps("type salt and pepper, then press enter"))
        assertEquals(listOf("press_key[ctrl+t]"), steps("press control t"))
        assertEquals(listOf("click[Save, button]"), steps("please click the Save button."))
        assertEquals(listOf("double_click[Trips]", "scroll[down]"), steps("double click Trips and scroll down"))
        assertEquals(listOf("open_app[chrome]", "model:search for cats"), steps("open chrome and search for cats"))
        assertEquals(listOf("model:how much disk space is left"), steps("how much disk space is left"))
        assertEquals(listOf("model:write an email to the team"), steps("write an email to the team"))
        assertEquals(listOf("model:type hello in the search box"), steps("type hello in the search box"))
    }

    @Test
    fun spokenPlacesAndPronouns() {
        assertEquals(listOf("click[create a new folder icon, right]"), steps("click on create a new folder icon at right"))
        assertEquals(listOf("click[gear, top right corner]"), steps("click the gear in the top right corner"))
        assertEquals(listOf("model:click it"), steps("click it"))
        assertEquals(listOf("click[create a new folder, button]", "type_text[test]"), steps("click on the create a new folder button and name it as test"))
    }

    @Test
    fun followUpsStayInTheWindow() {
        assertTrue(Route.staysInWindow("ok in this I need you to create a new folder name the test and select the folder"))
        assertTrue(Route.staysInWindow("create a new folder named test"))
        assertTrue(Route.staysInWindow("what is this"))
        assertFalse(Route.staysInWindow("how much disk space is left"))
        assertFalse(Route.staysInWindow("create a folder using the terminal"))
    }

    private fun picture(vararg boxes: Box, color: Int = 0xFFFFFFFF.toInt()) = IntArray(ActiveWindow.COLUMNS * ActiveWindow.ROWS) { i ->
        if (boxes.any { it.contains(i % ActiveWindow.COLUMNS, i / ActiveWindow.COLUMNS) }) color else 0xFF202020.toInt()
    }

    @Test
    fun aNewDialogBecomesTheActiveWindow() {
        val dialog = Box(80, 40, 160, 100)
        val clock = Box(110, 0, 125, 3)
        val opened = ActiveWindow.compare(picture(), picture(dialog, clock), 1920, 1080)
        assertEquals(Box(640, 320, 1280, 800), opened.window)
        assertTrue(opened.any)
        // Only the clock ticking: something changed, but no window did.
        assertNull(ActiveWindow.compare(picture(), picture(clock), 1920, 1080).window)
        assertFalse(ActiveWindow.compare(picture(dialog), picture(dialog), 1920, 1080).any)
        // A list updating inside the dialog doesn't shrink it; another window replaces it.
        assertEquals(opened.window, ActiveWindow.next(opened.window, Box(700, 400, 1000, 700)))
        assertEquals(Box(0, 0, 900, 900), ActiveWindow.next(opened.window, Box(0, 0, 900, 900)))
    }

    @Test
    fun readsPointsAndBoxesFromTheModel() {
        assertEquals(0.25 to 0.5, ScreenPointer.parse("[500, 250]"))
        assertEquals(0.3 to 0.15, ScreenPointer.parse("```json\n[100, 200, 200, 400]\n```"))
        assertNull(ScreenPointer.parse("[]"))
        assertNull(ScreenPointer.parse("[500, 1200]"))
        assertNull(ScreenPointer.parse("not visible"))
    }

    @Test
    fun ownLabelsBeatWordsInSentences() {
        assertEquals(listOf(Point(1740, 960)), screen.findAll("Settings"))
        assertEquals(2, screen.findAll("file").size)
        assertTrue(screen.findAll("gear icon").isEmpty())
    }

    @Test
    fun describeKeepsRelevantLinesWhenShort() {
        val text = screen.describe("open settings", 60)
        assertTrue(text, text.contains("Settings"))
        assertTrue(text.length <= 60)
    }

    private fun sh(line: String): String {
        val p = ProcessBuilder("sh", "-c", line).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        return out.trim()
    }

    @Test
    fun wrappedCommandKeepsQuotingAndReportsFailure() {
        assertEquals("it's \"ok\"", sh(DesktopCommands.wrap("echo \"it's \\\"ok\\\"\"", "Linux")))
        assertEquals("[exit code 3]", sh(DesktopCommands.wrap("exit 3", "Linux")))
        // Reading stdin must not swallow the desktop shell's next lines.
        assertEquals("", sh(DesktopCommands.wrap("cat", "Linux")))
    }

    @Test
    fun openAppTreatsTheNameAsData() {
        val marker = "/tmp/socklink-injected-${System.nanoTime()}"
        val out = sh(DesktopCommands.openApp("zzz'; touch $marker; \$(touch $marker) #", "Linux"))
        assertTrue(out, out.startsWith("✗ No installed app"))
        assertFalse(java.io.File(marker).exists())
        assertNotNull(DesktopCommands.openApp("Files", "macOS"))
    }
}
