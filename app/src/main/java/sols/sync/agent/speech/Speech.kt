package sols.sync.agent.speech

import kotlinx.coroutines.flow.StateFlow

/** Turns one thing the user says into text. */
interface SpeechInput {
    sealed interface Result {
        data class Partial(val text: String) : Result
        data class Final(val text: String) : Result
        data object Silence : Result
        data class Problem(val message: String) : Result
    }

    /** Loudness from 0 to 1. */
    val level: StateFlow<Float>

    /** Reports partial results and then exactly one of the others, unless [stop] comes first. */
    fun listen(onResult: (Result) -> Unit)
    fun stop()
    fun close()
}

/** Reads short replies aloud. */
interface SpeechOutput {
    val level: StateFlow<Float>

    /** [onDone] is called once when it was said to the end or couldn't be, but not after [stop]. */
    fun say(text: String, onDone: () -> Unit)
    fun stop()
    fun close()
}
