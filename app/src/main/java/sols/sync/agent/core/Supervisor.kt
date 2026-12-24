package sols.sync.agent.core

/** What a request came to. [message] is shown and read aloud. */
sealed interface Outcome {
    val message: String

    data class Done(override val message: String) : Outcome
    data class NeedsUser(override val message: String) : Outcome
    data class Failed(override val message: String) : Outcome
}

/**
 * Takes a request from the first word to the reply. Plain orders run at once; for the rest it picks
 * the agent that fits and lets it hand over to the other one at most once.
 */
class Supervisor(
    private val brain: Brain,
    private val desktop: Desktop,
    approver: Approver,
    private val emit: (AgentEvent) -> Unit,
    private val gate: suspend () -> Unit = {},
) {
    private val runner = StepRunner(desktop, approver, emit)
    private val loop = AgentLoop(brain, desktop, runner, emit, gate)

    /** Steps of earlier requests. */
    private val memory = ArrayDeque<String>()

    /** The goal a question was asked about. */
    private var open: Task? = null

    /** The last request was carried out in a window, so "create a folder here" means that window. */
    private var inWindow = false

    suspend fun handle(request: String): Outcome {
        val asked = open
        open = null
        val task = if (asked != null && !Wording.isNewRequest(request)) {
            Task(Wording.withAnswer(asked.goal, request), asked.before).also { it.steps += asked.steps }
        } else Task(request.trim(), memory.toList())
        try {
            emit(AgentEvent.Thinking)
            desktop.connect()
            return carryOut(task).also { if (it is Outcome.NeedsUser) open = task }
        } finally {
            if (open == null) {
                memory += task.steps
                while (memory.size > MEMORY_STEPS) memory.removeFirst()
            }
        }
    }

    /** Forgets the conversation. */
    fun reset() {
        memory.clear()
        open = null
        inWindow = false
    }

    private suspend fun carryOut(task: Task): Outcome {
        if (Wording.asksAboutScreen(task.goal)) return aboutScreen(task)
        Wording.lookup(task.goal)?.let { topic ->
            if (runner.run(ToolCall.of(Tool.LOOKUP, "topic" to topic), task, watch = false).ok) return Outcome.Done(answer(task))
        }

        val parts = Reflexes.plan(task.goal)
        val guard = LoopGuard(task.goal)
        var done = 0
        for (part in parts) {
            when (follow(part, task, guard, alone = parts.size == 1)) {
                Followed.YES -> done++
                Followed.REFUSED -> return REFUSED
                Followed.NO -> break
            }
        }
        if (parts.isNotEmpty() && done == parts.size) return finished(parts.last().calls.orEmpty().last(), task)

        val left = if (done == 0) task else Task(parts.drop(done).joinToString(" and ") { it.text }, task.before).also {
            it.steps += task.steps
            it.info = task.info
            it.seen = task.seen
        }
        val agent = if (done > 0) Agents.SCREEN else choose(task.goal)
        return withAgent(agent, left, guard).also { if (left !== task) task.steps += left.steps.drop(task.steps.size) }
    }

    private enum class Followed { YES, NO, REFUSED }

    /** Does a part that needs no model. */
    private suspend fun follow(part: Reflexes.Part, task: Task, guard: LoopGuard, alone: Boolean): Followed {
        val calls = part.calls ?: return Followed.NO
        for (call in calls) {
            gate()
            if (call.tool == Tool.CLICK) runner.look(task)
            // Starting an app says itself whether it worked; anything else has to be seen.
            val result = runner.run(call, task, watch = !(alone && call.tool == Tool.OPEN_APP))
            if (result.refused) return Followed.REFUSED
            guard.record(call, result.ok, task.seen?.changed)
            if (!result.ok) return Followed.NO
            if (call.tool.changesScreen) inWindow = true
        }
        return Followed.YES
    }

    private suspend fun choose(goal: String): Agent = when {
        Wording.onlyOpensAnApp(goal) -> Agents.SYSTEM
        Wording.needsScreen(goal) -> Agents.SCREEN
        inWindow && Wording.staysInWindow(goal) -> Agents.SCREEN
        // The screen can do everything, only slower.
        else -> ContextBuilder.parseRoute(brain.write(ContextBuilder.route(goal))) ?: Agents.SCREEN
    }

    private suspend fun withAgent(first: Agent, task: Task, guard: LoopGuard): Outcome {
        var agent = first
        repeat(2) { round ->
            inWindow = agent.sees
            when (val end = loop.run(agent, task, guard, mayHandOver = round == 0)) {
                is End.Finished -> return Outcome.Done(end.say)
                End.Answered -> return Outcome.Done(
                    when {
                        Wording.onlyOpensAnApp(task.goal) -> "${Wording.appName(task.goal)} is open."
                        task.info != null -> answer(task)
                        task.seen?.image != null -> return aboutScreen(task)
                        else -> "Done."
                    }
                )
                is End.Asks -> return Outcome.NeedsUser(end.question)
                is End.Failed -> return Outcome.Failed(end.message)
                End.Refused -> return REFUSED
                End.HandedOver -> agent = if (agent === Agents.SCREEN) Agents.SYSTEM else Agents.SCREEN
            }
        }
        return Outcome.Failed("I couldn't work out how to do that.")
    }

    /** Doesn't claim success when the screen shows no reaction. */
    private fun finished(last: ToolCall, task: Task): Outcome = when {
        last.tool == Tool.LOOK -> Outcome.Done("Here's your screen.")
        last.tool.changesScreen && task.seen?.changed == false ->
            Outcome.Failed("I did it, but nothing on the screen changed.")
        else -> Outcome.Done("${last.done(task.seen)}.")
    }

    private suspend fun answer(task: Task): String {
        val output = task.info.orEmpty()
        if (output.isBlank()) return "Done."
        emit(AgentEvent.Thinking)
        return brain.write(ContextBuilder.answer(task.goal, output, brain.room(Agents.SYSTEM, false))).trim().ifBlank { output.lines().first() }
    }

    private suspend fun aboutScreen(task: Task): Outcome {
        runner.look(task, picture = true)
        val image = task.seen?.image ?: return Outcome.Failed(task.seen?.problem ?: "I can't see the screen.")
        return Outcome.Done(brain.write(ContextBuilder.aboutScreen(task.goal), image).trim().ifBlank { "Here's your screen." })
    }

    private companion object {
        const val MEMORY_STEPS = 5
        val REFUSED = Outcome.Done("Okay, I left it.")
    }
}
