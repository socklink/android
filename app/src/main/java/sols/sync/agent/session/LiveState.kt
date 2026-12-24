package sols.sync.agent.session

import sols.sync.agent.core.AgentEvent
import sols.sync.agent.core.Outcome
import sols.sync.agent.core.ScreenImage

enum class Phase { LISTENING, THINKING, ACTING, APPROVING, SPEAKING, PAUSED, PROBLEM }

data class Approval(val title: String, val detail: String)

/** One line of the history. */
sealed interface LogItem {
    val id: Long

    data class Said(override val id: Long, val text: String) : LogItem
    data class Replied(override val id: Long, val text: String) : LogItem
    data class Step(
        override val id: Long,
        /** The number the agent gave it. */
        val number: Long,
        val title: String,
        val detail: String,
        val state: State,
        val image: ScreenImage? = null,
    ) : LogItem {
        enum class State { RUNNING, WAITING, DONE, FAILED, SKIPPED }
    }
}

/** Everything the Live screen shows. */
data class LiveState(
    val phase: Phase = Phase.PAUSED,
    /** What the user says, what is happening, or the reply. */
    val headline: String = "",
    /** The last finished step, or a hint. */
    val caption: String = "",
    /** How many steps this task has taken; the last one is still running while [acting]. */
    val step: Int = 0,
    /** Goes up with every step that worked, for the ring around the gel. */
    val pulses: Int = 0,
    val log: List<LogItem> = emptyList(),
    val approval: Approval? = null,
    val hearing: Boolean = false,
    /** Counts requests, so what a stopped task still reports can be told apart. */
    val run: Int = 0,
    val working: Boolean = false,
    /** The task waits before its next step. */
    val held: Boolean = false,
    /** Whether a task can wait between two steps. One that can't goes on while the user is away. */
    val pausable: Boolean = true,
    val silences: Int = 0,
    val away: Boolean = false,
    /** Go on by itself when the user comes back. */
    val returns: Boolean = false,
) {
    val acting get() = phase == Phase.ACTING || phase == Phase.APPROVING
    val canType get() = !working
}

sealed interface LiveEvent {
    data object Opened : LiveEvent
    data class Hearing(val text: String) : LiveEvent
    data class Heard(val text: String) : LiveEvent
    data object Silence : LiveEvent

    /** Listening doesn't work; [message] says why. */
    data class CannotListen(val message: String) : LiveEvent
    data object SpeechDone : LiveEvent
    data class Typed(val text: String) : LiveEvent
    data object OrbTapped : LiveEvent
    data object MicTapped : LiveEvent
    data class Decided(val allow: Boolean) : LiveEvent
    data object Left : LiveEvent
    data object Returned : LiveEvent

    data class Agent(val run: Int, val event: AgentEvent) : LiveEvent
    data class ApprovalAsked(val run: Int, val approval: Approval) : LiveEvent

    /** The computer no longer waits for the answer. */
    data class ApprovalExpired(val run: Int) : LiveEvent
    data class Finished(val run: Int, val outcome: Outcome) : LiveEvent
    data class Broke(val run: Int, val message: String) : LiveEvent
}

/** What has to be done because of an event. */
sealed interface LiveEffect {
    data object Listen : LiveEffect
    data object StopListening : LiveEffect
    data class Say(val text: String) : LiveEffect
    data object Hush : LiveEffect
    data class Run(val run: Int, val request: String) : LiveEffect
    data object StopTask : LiveEffect
    data class Hold(val on: Boolean) : LiveEffect
    data class Answer(val allow: Boolean) : LiveEffect
    data object ShowNotification : LiveEffect
    data object HideNotification : LiveEffect
}
