package sols.sync.agent

import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.core.*

class LoopGuardTest {
    private fun guard(goal: String = "tidy up the desk") = LoopGuard(goal)
    private fun LoopGuard.go(call: ToolCall, agent: Agent = Agents.SCREEN, may: Boolean = false, ok: Boolean = true, changed: Boolean? = true) =
        judge(call, agent, may).also { if (it == Verdict.Go) record(call, ok, changed) }

    @Test
    fun theSameClickThreeTimesIsEnough() {
        val g = guard()
        val click = call(Tool.CLICK, "element" to "1")
        assertEquals(Verdict.Go, g.go(click))
        assertEquals(Verdict.Go, g.go(click))
        assertTrue(g.go(click) is Verdict.GiveUp)
    }

    @Test
    fun scrollingOnIsProgressUntilNothingMoves() {
        val g = guard()
        val down = call(Tool.SCROLL, "direction" to "down")
        repeat(5) { assertEquals(Verdict.Go, g.go(down)) }
        g.go(down, changed = false)
        g.go(down, changed = false)
        assertTrue(g.go(down) is Verdict.GiveUp)
    }

    @Test
    fun theGoalIsNotTyped() {
        assertTrue(guard("tidy up the desk").go(call(Tool.TYPE_TEXT, "text" to "tidy up the desk")) is Verdict.Skip)
        assertEquals(Verdict.Go, guard("search for red bicycles").go(call(Tool.TYPE_TEXT, "text" to "red bicycles")))
        assertEquals(Verdict.Go, guard("create a folder named Holiday 2026").go(call(Tool.TYPE_TEXT, "text" to "Holiday 2026")))
    }

    @Test
    fun anAppIsOpenedOnce() {
        val open = call(Tool.OPEN_APP, "name" to "Files")
        val g = guard("open Files and tidy up")
        g.go(open, Agents.SYSTEM)
        assertTrue(g.judge(open, Agents.SYSTEM, true) is Verdict.HandOver)
        assertTrue(g.judge(open, Agents.SCREEN, false) is Verdict.Skip)
        val only = guard("open Files")
        only.go(open, Agents.SYSTEM)
        assertEquals(Verdict.Enough, only.judge(open, Agents.SYSTEM, true))
        // One that didn't start may be tried again.
        val failed = guard("open Files")
        failed.go(open, Agents.SYSTEM, ok = false)
        assertEquals(Verdict.Go, failed.judge(open, Agents.SYSTEM, true))
    }

    @Test
    fun aCommandRunsOnce() {
        val g = guard()
        g.go(call(Tool.RUN_COMMAND, "command" to "ls"), Agents.SYSTEM)
        g.go(call(Tool.WINDOWS), Agents.SYSTEM)
        assertEquals(Verdict.Enough, g.judge(call(Tool.RUN_COMMAND, "command" to " ls "), Agents.SYSTEM, true))
    }

    @Test
    fun twoFailuresHandOver() {
        val g = guard()
        g.go(call(Tool.CLICK, "target" to "a"), ok = false)
        g.go(call(Tool.CLICK, "target" to "b"), ok = false)
        assertTrue(g.judge(call(Tool.CLICK, "target" to "c"), Agents.SCREEN, true) is Verdict.HandOver)
        assertEquals("starts afresh", Verdict.Go, g.judge(call(Tool.RUN_COMMAND, "command" to "ls"), Agents.SYSTEM, false))
    }

    @Test
    fun aToolOfTheOtherAgentIsNeverRun() {
        assertTrue(guard().judge(call(Tool.RUN_COMMAND, "command" to "ls"), Agents.SCREEN, false) is Verdict.Skip)
        assertTrue(guard().judge(call(Tool.RUN_COMMAND, "command" to "ls"), Agents.SCREEN, true) is Verdict.HandOver)
    }
}
