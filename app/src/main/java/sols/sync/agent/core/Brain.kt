package sols.sync.agent.core

/** What a model needs to choose the next step. */
class DecisionRequest(
    val agent: Agent,
    val prompt: String,
    val image: ScreenImage? = null,
)

/** A language model. The only one for now is Gemini Nano on the phone; agents don't know which it is. */
interface Brain {
    /** How many characters a prompt may have, after [agent]'s own instructions and tools. */
    suspend fun room(agent: Agent, picture: Boolean): Int

    /** The next step, or null when no usable answer came back. */
    suspend fun decide(request: DecisionRequest): ToolCall?

    /** Plain text, with a look at [image] if there is one. */
    suspend fun write(prompt: String, image: ScreenImage? = null): String
}

/** The prompt didn't fit; try again with a shorter one. */
class PromptTooLong(cause: Throwable? = null) : Exception("The request is too long for the model", cause)
