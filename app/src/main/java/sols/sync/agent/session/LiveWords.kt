package sols.sync.agent.session

/** The texts of the Live screen. The state has its own word, so it isn't repeated below it. */
data class LiveWords(val state: String, val headline: String, val caption: String)

fun LiveState.words(): LiveWords {
    val state = when (phase) {
        Phase.LISTENING -> "Listening"
        Phase.THINKING -> "Thinking"
        Phase.ACTING -> "Working"
        Phase.APPROVING -> "Needs your OK"
        Phase.SPEAKING -> "Answering"
        Phase.PAUSED -> "Paused"
        Phase.PROBLEM -> "Something’s wrong"
    }
    val repeated = headline.trimEnd('…') == state
    return when {
        repeated -> LiveWords(state, caption, "")
        phase == Phase.LISTENING && headline.isBlank() ->
            LiveWords(state, "What should I do?", caption.ifBlank { if (log.isEmpty()) "Try “How much disk space is left?”" else "" })
        else -> LiveWords(state, headline, caption)
    }
}
