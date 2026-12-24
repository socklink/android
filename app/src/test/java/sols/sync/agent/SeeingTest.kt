package sols.sync.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sols.sync.agent.desktop.ActiveWindow
import sols.sync.agent.desktop.Box
import sols.sync.agent.desktop.Point
import sols.sync.agent.desktop.Screen
import sols.sync.agent.desktop.ScreenPointer
import sols.sync.agent.desktop.Word

/** Finding things in pictures of the screen. */
class SeeingTest {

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
}
