package sols.sync.agent.core

/** How an agent's turn ended. */
sealed interface End {
    data class Finished(val say: String) : End

    /** The task is done and [Task.info] or the screen holds the answer. */
    data object Answered : End
    data class Asks(val question: String) : End
    data class Failed(val message: String) : End
    data object HandedOver : End
    data object Refused : End
}

/** Looks, lets the model choose one step, does it, and starts again, until the agent is finished or stuck. */
class AgentLoop(
    private val brain: Brain,
    private val desktop: Desktop,
    private val runner: StepRunner,
    private val emit: (AgentEvent) -> Unit,
    /** Suspends for as long as the task is paused. */
    private val gate: suspend () -> Unit,
) {
    suspend fun run(agent: Agent, task: Task, guard: LoopGuard, mayHandOver: Boolean): End {
        while (guard.stepsLeft > 0) {
            gate()
            emit(AgentEvent.Thinking)
            if (agent.sees) runner.look(task)
            val call = choose(agent, task, guard.stepsLeft)
                ?: return End.Failed("I couldn't work out the next step. Try saying it another way.")
            if (call.tool == Tool.FINISH) return End.Finished(call.arg("say"))
            if (call.tool == Tool.ASK_USER) return End.Asks(call.arg("question"))
            when (val verdict = guard.judge(call, agent, mayHandOver)) {
                Verdict.Go -> {
                    gate()
                    val result = runner.run(call, task, watch = agent.sees)
                    if (result.refused) return End.Refused
                    guard.record(call, result.ok, task.seen?.changed)
                }
                is Verdict.Skip -> task.steps += verdict.note
                is Verdict.HandOver -> {
                    task.steps += verdict.note
                    return End.HandedOver
                }
                is Verdict.GiveUp -> return End.Failed(verdict.message)
                Verdict.Enough -> return End.Answered
            }
        }
        return End.Failed("I stopped after ${LoopGuard.MAX_STEPS} steps without finishing. Tell me how to continue.")
    }

    private suspend fun choose(agent: Agent, task: Task, stepsLeft: Int): ToolCall? {
        val image = task.seen?.image.takeIf { agent.sees && task.seen?.elements.isNullOrEmpty() }
        var room = brain.room(agent, image != null)
        var hint = ""
        repeat(3) {
            val prompt = ContextBuilder.next(task, desktop.os, agent.sees, stepsLeft, room) + hint
            val call = try {
                brain.decide(DecisionRequest(agent, prompt, image))
            } catch (e: PromptTooLong) {
                if (it == 2) throw e
                room = room * 2 / 3
                return@repeat
            }
            val problem = if (call == null) "it was not one of the tools" else call.problem() ?: unknownElement(call, task) ?: return call
            hint = "\n(Your last answer could not be used: $problem.)"
        }
        return null
    }

    private fun unknownElement(call: ToolCall, task: Task): String? {
        val element = call.element ?: return null
        val elements = task.seen?.elements.orEmpty()
        return when {
            elements.any { it.id == element } -> null
            elements.isEmpty() -> "there is no ELEMENTS list here; leave element out and describe the target in words"
            else -> "there is no element $element"
        }
    }
}
