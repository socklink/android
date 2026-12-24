package sols.sync.agent.core

/** What to do with a step the model proposed. */
sealed interface Verdict {
    data object Go : Verdict

    /** Don't do it, and tell the model why. */
    data class Skip(val note: String) : Verdict

    /** What was asked has already happened; the last output holds the answer. */
    data object Enough : Verdict

    /** This agent can't get further; let the other one try. */
    data class HandOver(val note: String) : Verdict

    data class GiveUp(val message: String) : Verdict
}

/**
 * Keeps a small model from going in circles. Every rule answers a mistake Gemini Nano made on a real
 * desktop: it often repeats a step that worked instead of finishing, and doing that for an app or a
 * command does real things twice.
 */
class LoopGuard(private val goal: String) {
    private val opened = HashSet<String>()
    private val ran = HashSet<String>()
    private var last: ToolCall? = null
    private var lastInformed = false
    private var unchanged = false
    private var repeats = 0
    private var failures = 0
    private var steps = 0

    val stepsLeft get() = MAX_STEPS - steps

    fun judge(call: ToolCall, agent: Agent, mayHandOver: Boolean): Verdict {
        steps++
        val again = call == last
        // Pressing Tab or scrolling again is progress for as long as the screen moves.
        repeats = if (again && !(call.tool in MAY_REPEAT && !unchanged)) repeats + 1 else 0
        last = call

        if (call.tool == Tool.RUN_COMMAND && call.arg("command").trim() in ran) return Verdict.Enough
        if (again && call.tool.informs && lastInformed) return Verdict.Enough
        if (again && call.tool == Tool.LOOK) return Verdict.Enough
        if (call.tool == Tool.OPEN_APP && key(call) in opened && Wording.onlyOpensAnApp(goal)) return Verdict.Enough

        if (repeats >= MAX_REPEATS) return Verdict.GiveUp("I kept trying the same step without getting further, so I stopped.")
        if (call.tool == Tool.TYPE_TEXT && typesTheGoal(call.arg("text"))) {
            return Verdict.Skip("Typing the GOAL itself is wrong; do its first step instead")
        }
        if (call.tool == Tool.OPEN_APP && key(call) in opened) {
            val note = "${call.arg("name")} is already open; do the next part of the GOAL"
            // What is left after starting the app happens inside it.
            return if (!agent.sees && mayHandOver) handOver(note) else Verdict.Skip(note)
        }
        if (mayHandOver && (failures >= MAX_FAILURES || call.tool !in agent.tools)) {
            return handOver("That way did not work out, so try another")
        }
        if (call.tool !in agent.tools) return Verdict.Skip("${call.tool.id} can't be used here")
        return Verdict.Go
    }

    fun record(call: ToolCall, ok: Boolean, changed: Boolean?) {
        failures = if (ok) 0 else failures + 1
        unchanged = changed == false
        lastInformed = ok && call.tool.informs
        if (!ok) return
        when (call.tool) {
            Tool.OPEN_APP -> opened += key(call)
            Tool.RUN_COMMAND -> ran += call.arg("command").trim()
            else -> {}
        }
    }

    private fun handOver(note: String): Verdict {
        last = null
        repeats = 0
        failures = 0
        return Verdict.HandOver(note)
    }

    private fun key(call: ToolCall) = Wording.normalize(call.arg("name"))

    private fun typesTheGoal(text: String): Boolean {
        val t = Wording.normalize(text)
        val g = Wording.normalize(goal)
        return t.length > 8 && (t in g || g in t) && !WANTS_TYPING.containsMatchIn(goal)
    }

    companion object {
        const val MAX_STEPS = 12
        private const val MAX_REPEATS = 2
        private const val MAX_FAILURES = 2
        private val MAY_REPEAT = setOf(Tool.PRESS_KEY, Tool.SCROLL)
        private val WANTS_TYPING = Regex("\\b(type|write|enter|search|name|named|called|rename)\\b", RegexOption.IGNORE_CASE)
    }
}
