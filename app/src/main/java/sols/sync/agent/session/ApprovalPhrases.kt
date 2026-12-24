package sols.sync.agent.session

/** Understands a spoken answer to "Shall I?". Fixed phrases only, never the model. */
object ApprovalPhrases {
    private val YES = setOf("yes", "yes please", "yes run it", "yes do it", "run", "run it", "do it", "go ahead", "allow", "allow it")
    private val NO = setOf("no", "no thanks", "no thank you", "stop", "dont", "do not", "dont run it", "do not run it", "dont do it", "cancel")

    /** Null when it is neither, which means: keep waiting. */
    fun parse(said: String): Boolean? {
        val words = said.lowercase().replace(Regex("['’]"), "").split(Regex("[^a-z]+")).filter { it.isNotEmpty() }.joinToString(" ")
        return when (words) {
            in YES -> true
            in NO -> false
            else -> null
        }
    }
}
