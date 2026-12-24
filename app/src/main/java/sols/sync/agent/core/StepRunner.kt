package sols.sync.agent.core

/** Carries out one step, tells whoever is watching, and writes down what came of it. */
class StepRunner(
    private val desktop: Desktop,
    private val approver: Approver,
    private val emit: (AgentEvent) -> Unit,
) {
    private var id = 0L

    /** [watch] looks at the screen afterwards, to see whether something changed. */
    suspend fun run(proposed: ToolCall, task: Task, watch: Boolean): ToolResult {
        val call = Grounding.resolve(proposed, task.seen)
        val before = task.seen
        val step = ++id
        emit(AgentEvent.StepStarted(step, call.title(before), if (call.tool == Tool.RUN_COMMAND) call.arg("command") else ""))
        val result = desktop.perform(call, before, approver)
        val looks = call.tool.changesScreen && !result.refused
        if (looks) task.seen = if (watch) desktop.observe() else null
        val unchanged = looks && watch && task.seen?.changed == false
        emit(
            AgentEvent.StepFinished(
                step, result.ok, if (result.ok) call.done(before) else call.title(before), result.text,
                result.image ?: task.seen?.image?.takeIf { looks }, result.refused
            )
        )
        val said = result.more.ifBlank { result.text }
        // A failed launch says what is installed, so the next try can use a real name.
        task.info = said.takeIf { call.tool == Tool.OPEN_APP && !result.ok || call.tool == Tool.RUN_COMMAND || result.ok && call.tool.informs }
        task.steps += (if (result.ok) call.done(before) else "${call.title(before)} FAILED") + " → " +
            result.text.replace(Regex("\\s+"), " ").take(200).ifBlank { "ok" } + if (unchanged) " (nothing on the screen changed)" else ""
        return result
    }

    suspend fun look(task: Task, picture: Boolean = false) {
        if (task.seen == null || picture && task.seen?.image == null) task.seen = desktop.observe(picture)
    }
}

/** Finds what the words of a step mean on the screen. */
object Grounding {
    private val PASSIVE = setOf("label", "text", "heading", "paragraph", "static", "image", "window", "panel")

    /** Replaces a described target with its element when exactly one fits. */
    fun resolve(call: ToolCall, seen: Observation?): ToolCall {
        if (call.tool != Tool.CLICK || call.element != null || seen == null) return call
        val found = find(call.arg("target"), seen.elements) ?: return call
        return call.copy(args = call.args - "target" - "where" + ("element" to found.id.toString()))
    }

    fun find(target: String, elements: List<Element>): Element? {
        val wanted = Wording.normalize(target)
        if (wanted.isEmpty()) return null
        val enabled = elements.filter { it.enabled }
        val exact = enabled.filter { Wording.normalize(it.name) == wanted }
        val near = if (wanted.length < 3) emptyList() else enabled.filter { Wording.normalize(it.name).startsWith(wanted) }
        for (found in listOf(exact, near)) {
            val usable = found.filter { it.role !in PASSIVE }
            (usable.singleOrNull() ?: found.singleOrNull())?.let { return it }
            if (found.isNotEmpty()) return null
        }
        return null
    }
}
