package sols.sync.agent.core

/** What a request came to. [message] is shown and read aloud. */
sealed interface Outcome {
    val message: String

    data class Done(override val message: String) : Outcome
    data class NeedsUser(override val message: String) : Outcome
    data class Failed(override val message: String) : Outcome
}

/**
 * Takes a request from the first word to the reply.
 *
 * A small model is good at choosing and bad at steering, so it doesn't steer here. A request is split
 * into its instructions; each becomes a plan, from the [Phrasebook] when it is something people ask
 * for every day, else from a few lines the model writes. The [Runner] carries plans out and checks
 * every step on the screen. When a plan fails, a new one is made from what the screen shows by then.
 */
class Supervisor(
    private val brain: Brain,
    private val desktop: Desktop,
    approver: Approver,
    private val emit: (AgentEvent) -> Unit,
    gate: suspend () -> Unit = {},
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    private val runner = Runner(desktop, brain, approver, emit, gate, pause)

    /** Steps of earlier requests. */
    private val memory = ArrayDeque<String>()

    /** What a question to the user was about: makes the full request from the answer. */
    private var open: ((String) -> String)? = null

    /** The question is whether to save before a window closes. */
    private var closing = false

    /** What had more than one meaning in the instruction being done. */
    private var unclear: Done.Unclear? = null

    /** What "it" means. */
    private var about: String? = null

    /** The agent has brought a window to the front or worked in it, so "here" means that one. */
    private var inUse = false

    suspend fun handle(request: String): Outcome {
        val answered = open
        open = null
        val decided = closing && Wording.saveOrDiscard(request) != null
        closing = false
        val goal = if (answered != null && (decided || !Wording.isNewRequest(request))) answered(request.trim()) else request.trim()
        val task = Task(goal, memory.toList())
        runner.start()
        try {
            emit(AgentEvent.Thinking)
            desktop.connect()
            return carryOut(task)
        } finally {
            memory += task.steps
            while (memory.size > MEMORY_STEPS) memory.removeFirst()
        }
    }

    /** Forgets the conversation. */
    fun reset() {
        memory.clear()
        open = null
        closing = false
        unclear = null
        about = null
        inUse = false
    }

    private suspend fun carryOut(task: Task): Outcome {
        if (Wording.asksAboutScreen(task.goal)) return aboutScreen(task)
        Wording.lookup(task.goal)?.let { topic ->
            if (runner.act(ToolCall.of(Tool.LOOKUP, "topic" to topic), task).ok) return Outcome.Done(answer(task.goal, task))
        }
        val clauses = Phrasebook.split(task.goal)
        var said: String? = null
        for ((i, clause) in clauses.withIndex()) {
            val rest = clauses.drop(i + 1)
            val outcome = if (Wording.isQuestion(clause.text)) question(clause, task) else order(clause, task)
            if (outcome !is Outcome.Done) {
                if (outcome is Outcome.NeedsUser) open?.let { full -> open = { a -> (listOf(full(a)) + rest.map { it.text }).joinToString(" and ") } }
                return if (outcome is Outcome.Failed && i > 0) Outcome.Failed("${said.orEmpty()} ${outcome.message}".trim()) else outcome
            }
            if (outcome == REFUSED) return outcome
            said = outcome.message
        }
        return Outcome.Done(said ?: "I didn't catch that.")
    }

    private fun scene(task: Task, seen: Observation?) = Scene(Scene.kind(seen), desktop.offers, about, inUse, seen, desktop.os)

    /** Carries out one instruction. */
    private suspend fun order(clause: Phrasebook.Clause, task: Task): Outcome {
        if (clause.app != null) bringUp(clause.app, task)?.let { return it }
        // Starting an app needs no look at what is there before.
        val seen = if (Wording.onlyOpensAnApp(clause.text) && !inUse) task.seen else runner.look(task)
        return when (val reading = Phrasebook.read(clause.text, scene(task, seen))) {
            is Reading.Say -> Outcome.Done(reading.text)
            is Reading.Ask -> Outcome.NeedsUser(reading.question).also { open = reading.then }
            is Reading.Do -> follow(reading.plan, clause, task)
            null -> improvise(clause.text, task, null)
        }.also {
            // The answer to "which one?" takes the place of the words that weren't clear.
            unclear?.let { u -> open = { answer -> u.options.maxByOrNull { Names.fit(answer, it) }.orEmpty().let { name -> clause.text.replaceFirst(u.words, name).takeIf { t -> t != clause.text } ?: "click $name" } } }
            unclear = null
        }
    }

    private suspend fun bringUp(app: String, task: Task): Outcome? {
        if (Expect.Front(listOf(app)).met(null, runner.look(task)) == true) return null
        return when (val done = runner.run(Phrasebook.openApp(app), task)) {
            Done.Yes, is Done.Unseen -> null.also { inUse = true }
            else -> report(done)
        }
    }

    /** Does a plan of the [Phrasebook], and lets the model find another way when it doesn't work out. */
    private suspend fun follow(plan: Plan, clause: Phrasebook.Clause, task: Task): Outcome {
        val done = runner.run(plan, task)
        val last = plan.steps.last()
        if (plan.steps.any { it.call.tool.changesScreen }) inUse = true
        if (done == Done.Yes) {
            plan.about?.let { about = it }
            return Outcome.Done(when {
                plan.tell != null && task.info != null -> plan.tell.invoke(task.info!!)
                last.call.tool == Tool.FIND_FILES -> found(task)
                last.call.tool == Tool.VOLUME || last.call.tool == Tool.MEDIA -> task.info ?: "Done."
                runner.instead != null -> runner.instead!!.let { (asked, name) -> "I chose $name, the closest to $asked." }
                else -> sentence(plan.say ?: task.steps.lastOrNull { !it.startsWith("(") } ?: "Done")
            })
        }
        if (done == Done.Refused || done is Done.Unclear) return report(done)
        unsaved(plan, task)?.let { return it }
        // What names one exact thing, or deletes, is not something to try other ways for.
        val strict = plan.steps.any { it.must || it.unless != null }
        // Clicking something without any visible effect may still have worked.
        val pressed = last.call.tool == Tool.PRESS_KEY && plan.steps.size == 1 && done is Done.Unseen
        val clicked = last.call.tool == Tool.CLICK && plan.steps.size == 1 &&
            // Somebody who names a button wants that one, not something the model comes up with.
            (done is Done.Unseen || last.target?.explore == false && !last.target.opens)
        val opensApp = last.call.tool == Tool.OPEN_APP
        if (strict || clicked || pressed || opensApp || runner.exhausted) return report(done, task)
        return improvise(clause.text, task, (done as? Done.No)?.why ?: (done as Done.Unseen).why)
    }

    /** A window that asks whether to save before it closes. */
    private fun unsaved(plan: Plan, task: Task): Outcome? {
        if (plan.steps.last().expect != Expect.Left) return null
        val discard = task.seen?.elements?.firstOrNull { it.enabled && Regex("(?i)discard.*|don.?t save|close without saving").matches(Names.shown(it.name)) } ?: return null
        closing = true
        // Anything unclear cancels: lost work doesn't come back.
        open = { answer -> when (Wording.saveOrDiscard(answer)) { "save" -> "click Save"; "discard" -> "click ${Names.shown(discard.name)}"; else -> "press escape" } }
        return Outcome.NeedsUser("There are unsaved changes. Should I save or discard them?")
    }

    /**
     * Lets the model plan a request in a few lines, does them, and looks whether that was it. What
     * went wrong and what the screen shows by then go into the next attempt.
     */
    private suspend fun improvise(request: String, task: Task, problem: String?): Outcome {
        var trouble = problem
        val since = task.steps.size
        val failed = HashSet<String>()
        repeat(MAX_PLANS) {
            if (runner.exhausted) return@repeat
            val seen = runner.look(task)
            emit(AgentEvent.Thinking)
            val written = brain.write(Prompts.plan(request, seen, task.steps.drop(since), task.before, trouble), careful = true)
            val lines = written.lines().map { it.trim() }.takeWhile { !it.startsWith("DONE", true) && !it.startsWith("WINDOW") && !it.startsWith("REQUEST") }
                .mapNotNull { Phrasebook.line(it, scene(task, seen)) }
                .filter { (order, _) -> order !in failed && allowed(order, request) }.take(MAX_LINES)
            if (lines.isEmpty()) {
                trouble = trouble ?: "No usable command came back."
                return@repeat
            }
            var stopped: String? = null
            for ((order, _) in lines) {
                // Read again: which window is in front decides how a command is done.
                val (_, plan) = Phrasebook.line(order, scene(task, runner.look(task))) ?: continue
                val done = runner.run(plan, task)
                if (plan.steps.any { it.call.tool.changesScreen }) inUse = true
                if (done == Done.Refused || done is Done.Unclear) return report(done)
                if (done != Done.Yes) {
                    failed += order
                    stopped = ((done as? Done.No)?.why ?: (done as Done.Unseen).why).replaceFirstChar(Char::uppercase) + "."
                    break
                }
                plan.about?.let { about = it }
            }
            if (stopped == null) {
                emit(AgentEvent.Thinking)
                if (carriedOut(request, task, since)) return Outcome.Done(summary(task.steps.drop(since)))
                stopped = "The request is not carried out yet."
            }
            trouble = stopped
        }
        val did = task.steps.drop(since).filter { "FAILED" !in it && !it.startsWith("(") }
        val why = trouble?.trimEnd('.')?.takeIf { it != "The request is not carried out yet" && it != "No usable command came back" }
        return Outcome.Failed(
            when {
                did.isEmpty() && why == null -> "I don't know how to do that yet. Try telling me step by step."
                why == null -> "${summary(did)} I'm not sure that did it, so please check."
                else -> "${why.replaceFirstChar(Char::uppercase)}, so I couldn't finish that."
            }
        )
    }

    /**
     * The model tends to call anything done. It has to say so, and separately recognise the request
     * from the steps; the two together are right far more often than either.
     */
    private suspend fun carriedOut(request: String, task: Task, since: Int): Boolean {
        val state = Prompts.state(runner.look(task), task.steps.drop(since), request)
        if (brain.judge(state, "The request \"$request\" has been carried out.") < CARRIED_OUT) return false
        return brain.weigh(Question(state, "What was the user trying to do with these steps?", listOf(request, "something else"))).first() >= CARRIED_OUT
    }

    /** Nothing gets deleted because a model thought so, and the request itself is never typed. */
    private fun allowed(order: String, request: String): Boolean {
        if (order.startsWith("TRASH")) return Wording.wantsDeleting(request)
        if (order.startsWith("TYPE ")) {
            val text = Wording.normalize(order.drop(5))
            return text.length <= 8 || text != Wording.normalize(request)
        }
        return true
    }

    // ── Questions ────────────────────────────────────────────────────────────

    private suspend fun question(clause: Phrasebook.Clause, task: Task): Outcome {
        val ask = clause.text
        (Phrasebook.read(ask, scene(task, task.seen)) as? Reading.Say)?.let { return Outcome.Done(it.text) }
        if (Wording.asksForWindows(ask) && runner.act(ToolCall.of(Tool.WINDOWS), task).ok) return Outcome.Done(answer(ask, task))
        (Phrasebook.read(ask, scene(task, task.seen)) as? Reading.Do)?.let { return follow(it.plan, clause, task) }
        (Phrasebook.about(ask, scene(task, task.seen)) as? Reading.Do)?.let { return follow(it.plan, clause, task) }
        if (Wording.refersToScreen(ask)) return aboutScreen(task)
        val kinds = listOf(
            "command: a question about files, folders, programs or the state of this computer", "screen: a question about what the screen shows now",
            "knowledge: a general question that has nothing to do with this computer", "action: something the computer should do in an app",
        )
        val likely = brain.weigh(Question("A user speaks to an assistant that controls their computer.", "What kind of request is this: $ask", kinds))
        return when (likely.indices.maxByOrNull { likely[it] }) {
            0 -> byCommand(ask, task)
            1 -> aboutScreen(task)
            2 -> Outcome.Done(brain.write(Prompts.knowledge(ask)).trim().ifBlank { "I don't know." })
            else -> improvise(ask, task, null)
        }
    }

    private suspend fun byCommand(ask: String, task: Task): Outcome {
        emit(AgentEvent.Thinking)
        val command = brain.write(Prompts.command(ask, desktop.os), careful = true).lines().map { it.trim().trim('`') }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("QUESTION") && it != "bash" && it != "sh" }
            ?: return Outcome.Failed("I don't know how to find that out.")
        val result = runner.act(ToolCall.of(Tool.RUN_COMMAND, "command" to command), task)
        return when {
            result.refused -> REFUSED
            result.ok -> Outcome.Done(answer(ask, task))
            else -> Outcome.Failed("I couldn't find that out: ${result.text.take(160)}")
        }
    }

    private suspend fun answer(ask: String, task: Task): String {
        val output = task.info.orEmpty()
        if (output.isBlank()) return "There was nothing to report."
        emit(AgentEvent.Thinking)
        return brain.write(Prompts.answer(ask, output)).trim().ifBlank { output.lines().first() }
    }

    private suspend fun aboutScreen(task: Task): Outcome {
        val seen = runner.look(task, picture = true)
        val image = seen.image ?: return Outcome.Failed(seen.problem ?: "I can't see the screen.")
        emit(AgentEvent.Thinking)
        return Outcome.Done(brain.write(Prompts.aboutScreen(task.goal), image).trim().ifBlank { "Here's your screen." })
    }

    // ── Telling ──────────────────────────────────────────────────────────────

    /** Never claims success for something that couldn't be seen. */
    private fun report(done: Done, task: Task? = null): Outcome = when (done) {
        Done.Yes -> Outcome.Done("Done.")
        Done.Refused -> REFUSED
        is Done.No -> Outcome.Failed(sentence(done.why))
        is Done.Unseen -> Outcome.Failed(task?.steps?.lastOrNull { "FAILED" !in it && !it.startsWith("(") }?.let { "$it, but ${done.why}." } ?: sentence(done.why))
        is Done.Unclear -> Outcome.NeedsUser(done.question).also { unclear = done }
    }

    private fun found(task: Task): String {
        val paths = task.info.orEmpty().lines().filter { it.startsWith("/") || it.matches(Regex("[A-Z]:\\\\.*")) }
        if (paths.isEmpty()) return task.info?.lines()?.firstOrNull()?.let(::sentence) ?: "I found nothing."
        about = paths.first().substringAfterLast('/').substringAfterLast('\\')
        val folder = paths.first().substringBeforeLast('/').substringAfterLast('/')
        return if (paths.size == 1) "I found $about in $folder." else "I found ${paths.size}. The newest is $about in $folder."
    }

    private fun summary(steps: List<String>): String {
        val did = steps.filter { "FAILED" !in it && !it.startsWith("(") && !it.startsWith("Pressed Escape") && !it.startsWith("Scrolled") }.distinct()
        return if (did.isEmpty()) "Done." else sentence(did.takeLast(2).joinToString(", then ") { it.substringBefore(" → ") }.replace(Regex(", then ([A-Z])")) { ", then " + it.groupValues[1].lowercase() })
    }

    private fun sentence(s: String) = s.trim().replaceFirstChar(Char::uppercase).let { if (it.last() in ".!?") it else "$it." }

    private companion object {
        const val MEMORY_STEPS = 5
        const val MAX_PLANS = 3
        const val MAX_LINES = 6

        /** Below this the model thinks that something is still missing. */
        const val CARRIED_OUT = 0.5
        val REFUSED = Outcome.Done("Okay, I left it.")
    }
}
