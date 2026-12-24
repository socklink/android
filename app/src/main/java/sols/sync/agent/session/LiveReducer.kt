package sols.sync.agent.session

import sols.sync.agent.core.AgentEvent
import sols.sync.agent.core.Outcome
import sols.sync.agent.session.LiveEffect.*
import sols.sync.agent.session.LogItem.Step.State

data class Next(val state: LiveState, val effects: List<LiveEffect> = emptyList())

/** Every change of the Live screen, as one function without side effects. */
object LiveReducer {
    /** Listening ends by itself after this many rounds in which nobody spoke, to save battery. */
    const val MAX_SILENCES = 3

    fun reduce(s: LiveState, e: LiveEvent): Next = when (e) {
        LiveEvent.Opened -> if (s.phase == Phase.PAUSED && !s.working && s.log.isEmpty()) listen(s) else Next(s)
        is LiveEvent.Hearing -> Next(if (s.phase == Phase.LISTENING && e.text.isNotBlank()) s.copy(headline = e.text) else s)
        is LiveEvent.Heard -> when {
            s.approval != null -> if (!s.hearing) Next(s) else when (val answer = ApprovalPhrases.parse(e.text)) {
                null -> Next(s.copy(hearing = false, caption = TAP_TO_ANSWER))
                else -> decide(s, answer)
            }
            s.phase == Phase.LISTENING -> request(s, e.text)
            else -> Next(s)
        }
        LiveEvent.Silence -> silence(s)
        is LiveEvent.CannotListen -> when {
            s.approval != null -> Next(s.copy(hearing = false, caption = TAP_TO_ANSWER))
            s.phase == Phase.LISTENING -> Next(s.copy(phase = Phase.PROBLEM, hearing = false, headline = e.message, caption = ""))
            else -> Next(s)
        }
        LiveEvent.SpeechDone -> when {
            s.away -> Next(s)
            s.approval != null -> if (s.hearing) Next(s) else Next(s.copy(hearing = true, silences = 0), listOf(Listen))
            s.phase == Phase.SPEAKING -> listen(s)
            else -> Next(s)
        }
        is LiveEvent.Typed -> if (s.working) Next(s) else request(s, e.text).let { it.copy(effects = listOf(Hush) + it.effects) }
        LiveEvent.OrbTapped -> orb(s)
        LiveEvent.MicTapped -> mic(s)
        is LiveEvent.Decided -> if (s.approval == null) Next(s) else decide(s, e.allow)
        LiveEvent.Left -> leave(s)
        LiveEvent.Returned -> comeBack(s)
        is LiveEvent.Agent -> if (e.run == s.run && s.working) Next(agent(s, e.event)) else Next(s)
        is LiveEvent.ApprovalAsked -> if (e.run != s.run || !s.working) Next(s) else {
            val asked = s.copy(
                phase = Phase.APPROVING, approval = e.approval, headline = e.approval.detail.ifBlank { e.approval.title },
                caption = e.approval.title, hearing = false, silences = 0, log = s.log.lastStep { it.copy(state = State.WAITING) }
            )
            Next(asked, if (s.away) listOf(ShowNotification) else listOf(ask(e.approval)))
        }
        is LiveEvent.ApprovalExpired -> if (e.run != s.run || s.approval == null) Next(s) else
            Next(s.copy(approval = null, hearing = false, phase = if (s.held) Phase.PAUSED else Phase.ACTING), listOf(Hush, StopListening))
        is LiveEvent.Finished -> if (e.run != s.run || !s.working) Next(s) else finish(s, e.outcome)
        is LiveEvent.Broke -> if (e.run != s.run || !s.working) Next(s) else {
            val over = settled(s, e.message).copy(phase = Phase.PROBLEM, headline = e.message, caption = "")
            Next(over, listOf(Hush, StopListening, Hold(false)) + if (s.away) emptyList() else listOf(Say(e.message)))
        }
    }

    private fun listen(s: LiveState, caption: String = s.caption): Next = Next(
        s.copy(phase = Phase.LISTENING, headline = "", caption = caption, hearing = true, silences = 0, returns = false), listOf(Listen)
    )

    private fun request(s: LiveState, text: String): Next {
        val request = text.trim()
        if (request.isEmpty()) return Next(s)
        val run = s.run + 1
        return Next(
            s.copy(
                phase = Phase.THINKING, headline = THINKING, caption = request, step = 0, run = run, working = true, held = false,
                hearing = false, silences = 0, log = s.log + LogItem.Said(s.nextId(), request)
            ),
            listOf(StopListening, Run(run, request))
        )
    }

    private fun silence(s: LiveState): Next {
        if (!s.hearing) return Next(s)
        val silences = s.silences + 1
        return when {
            s.approval != null && silences >= MAX_SILENCES -> Next(s.copy(hearing = false, caption = TAP_TO_ANSWER))
            silences >= MAX_SILENCES -> Next(paused(s).copy(caption = "Tap the microphone to go on"))
            else -> Next(s.copy(silences = silences), listOf(Listen))
        }
    }

    private fun decide(s: LiveState, allow: Boolean): Next = Next(
        s.copy(
            approval = null, hearing = false, phase = if (s.held) Phase.PAUSED else Phase.ACTING,
            headline = s.log.lastStep()?.title.orEmpty(), caption = "", log = s.log.lastStep { it.copy(state = State.RUNNING) }
        ),
        listOf(Hush, StopListening, Answer(allow))
    )

    private fun orb(s: LiveState): Next = when (s.phase) {
        Phase.SPEAKING -> listen(s).let { it.copy(effects = listOf(Hush) + it.effects) }
        Phase.THINKING, Phase.ACTING -> {
            val stopped = settled(s, "Stopped.")
            listen(stopped, "Stopped").let { it.copy(effects = listOf(StopTask, Hold(false)) + it.effects) }
        }
        // Skips the question and listens for the answer.
        Phase.APPROVING -> if (s.hearing) Next(s) else Next(s.copy(hearing = true, silences = 0), listOf(Hush, Listen))
        Phase.LISTENING -> mic(s)
        Phase.PAUSED, Phase.PROBLEM -> resume(s)
    }

    private fun mic(s: LiveState): Next = when (s.phase) {
        Phase.PAUSED, Phase.PROBLEM -> resume(s)
        Phase.APPROVING -> if (s.hearing) Next(s.copy(hearing = false, caption = TAP_TO_ANSWER), listOf(StopListening)) else orb(s)
        Phase.THINKING, Phase.ACTING -> if (s.pausable) Next(paused(s).copy(held = true), listOf(Hold(true))) else Next(s)
        Phase.LISTENING, Phase.SPEAKING -> Next(paused(s), listOf(Hush, StopListening))
    }

    private fun resume(s: LiveState): Next =
        if (s.working) Next(s.copy(phase = Phase.THINKING, headline = THINKING, held = false, returns = false), listOf(Hold(false)))
        else listen(s, "").let { it.copy(effects = listOf(Hush) + it.effects) }

    private fun paused(s: LiveState) = s.copy(phase = Phase.PAUSED, headline = "Paused", hearing = false)

    /** Gemini Nano may not run in the background; what runs on the computer goes on and still asks. */
    private fun leave(s: LiveState): Next {
        val gone = s.copy(away = true, hearing = false)
        val quiet = listOf(Hush, StopListening)
        return when {
            s.approval != null -> Next(gone, quiet + ShowNotification)
            s.working && !s.pausable -> Next(gone, quiet + ShowNotification)
            s.working && !s.held -> Next(paused(gone).copy(held = true, returns = true), quiet + Hold(true) + ShowNotification)
            s.phase == Phase.LISTENING || s.phase == Phase.SPEAKING -> Next(paused(gone).copy(returns = true), quiet)
            else -> Next(gone, quiet)
        }
    }

    private fun comeBack(s: LiveState): Next {
        if (!s.away) return Next(s)
        val here = s.copy(away = false)
        val next = when {
            s.approval != null -> Next(
                here.copy(held = s.held && !s.returns, returns = false), (if (s.returns) listOf(Hold(false)) else emptyList()) + ask(s.approval)
            )
            s.returns -> resume(here.copy(returns = false))
            else -> Next(here)
        }
        return next.copy(effects = listOf(HideNotification) + next.effects)
    }

    private fun agent(s: LiveState, e: AgentEvent): LiveState {
        val quiet = s.held || s.approval != null
        return when (e) {
            AgentEvent.Thinking -> if (quiet) s else s.copy(phase = Phase.THINKING, headline = THINKING)
            is AgentEvent.StepStarted -> s.copy(
                phase = if (quiet) s.phase else Phase.ACTING,
                headline = if (quiet) s.headline else e.title,
                step = s.step + 1,
                log = s.log + LogItem.Step(s.nextId(), e.id, e.title, e.detail, State.RUNNING)
            )
            is AgentEvent.StepFinished -> s.copy(
                caption = if (e.refused) "Not run" else if (e.ok) e.title else "${e.title}: didn't work",
                pulses = if (e.ok) s.pulses + 1 else s.pulses,
                log = s.log.map {
                    if (it !is LogItem.Step || it.number != e.id || it.state !in OPEN) it
                    else it.copy(
                        title = e.title, detail = e.detail.ifBlank { it.detail }.take(1500), image = e.image,
                        state = if (e.refused) State.SKIPPED else if (e.ok) State.DONE else State.FAILED
                    )
                }
            )
        }
    }

    private fun finish(s: LiveState, outcome: Outcome): Next {
        val over = settled(s, outcome.message)
        return if (s.away || s.held) Next(
            over.copy(phase = Phase.PAUSED, headline = outcome.message), listOf(Hold(false)) + if (s.away) listOf(ShowNotification) else emptyList()
        ) else Next(over.copy(phase = Phase.SPEAKING, headline = outcome.message), listOf(Say(outcome.message)))
    }

    /** Nothing may look busy once the task has ended. */
    private fun settled(s: LiveState, reply: String): LiveState = s.copy(
        working = false, held = false, approval = null, hearing = false, returns = false,
        log = s.log.map { if (it is LogItem.Step && it.state in OPEN) it.copy(state = State.SKIPPED) else it } +
            LogItem.Replied(s.nextId(), reply)
    )

    private fun ask(a: Approval) = Say("${a.title.trimEnd('.')}: ${a.detail.take(160)}. Shall I?")

    private val OPEN = setOf(State.RUNNING, State.WAITING)
    private const val THINKING = "Thinking…"
    private const val TAP_TO_ANSWER = "Tap Run or Don’t run"

    private fun LiveState.nextId() = (log.lastOrNull()?.id ?: 0L) + 1
    private fun List<LogItem>.lastStep() = lastOrNull { it is LogItem.Step } as LogItem.Step?
    private fun List<LogItem>.lastStep(change: (LogItem.Step) -> LogItem.Step): List<LogItem> {
        val i = indexOfLast { it is LogItem.Step && it.state in OPEN }
        return if (i < 0) this else toMutableList().also { it[i] = change(it[i] as LogItem.Step) }
    }
}
