package sols.sync.agent.core

/** A question with fixed answers. [evidence] is what is known, [options] are what can be chosen. */
class Question(val evidence: String, val ask: String, val options: List<String>)

/**
 * A small language model. It is never asked "what do you do next": it ranks a few options, says how
 * likely a statement is, or writes something short. Everything around that is ordinary code.
 */
interface Brain {
    /** How likely each option is, in the same order. What is missing to 1 is "none of them". */
    suspend fun weigh(question: Question): List<Double>

    /** How likely [statement] is true, going by [evidence]. */
    suspend fun judge(evidence: String, statement: String): Double

    /**
     * Plain text, with a look at [image] if there is one. [careful] asks for the most capable model
     * there is, for the few answers that decide what will be done.
     */
    suspend fun write(prompt: String, image: ScreenImage? = null, careful: Boolean = false): String

    companion object {
        /** More options than this don't fit into one [Question]. */
        const val MAX_OPTIONS = 24
    }
}

/** The prompt didn't fit; try again with a shorter one. */
class PromptTooLong(cause: Throwable? = null) : Exception("The request is too long for the model", cause)
