package sols.sync.agent.core

class ToolResult(
    val ok: Boolean,
    /** For the user. */
    val text: String,
    /** For the model, when it needs to know more, such as which apps are installed. */
    val more: String = "",
    val image: ScreenImage? = null,
    /** The user said no. */
    val refused: Boolean = false,
)

/** The computer. It decides itself what needs the user's approval, and calls [Approver] for it. */
interface Desktop {
    /** Connects when needed. Throws with a message for the user when that fails. */
    suspend fun connect()
    val os: String

    suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver): ToolResult

    /**
     * Looks at the window in front, once it had time to react to the last step.
     * [picture] asks for an image even when the app reports its elements.
     */
    suspend fun observe(picture: Boolean = false): Observation
}

fun interface Approver {
    /** Suspends until the user allows or refuses. */
    suspend fun approve(title: String, detail: String): Boolean
}

/** What happens during a task, for whoever shows it. */
sealed interface AgentEvent {
    data object Thinking : AgentEvent
    data class StepStarted(val id: Long, val title: String, val detail: String = "") : AgentEvent
    data class StepFinished(
        val id: Long,
        val ok: Boolean,
        val title: String,
        val detail: String,
        val image: ScreenImage? = null,
        val refused: Boolean = false,
    ) : AgentEvent
}
