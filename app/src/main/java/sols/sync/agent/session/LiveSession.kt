package sols.sync.agent.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import sols.sync.agent.core.AgentEvent
import sols.sync.agent.core.Approver
import sols.sync.agent.core.Outcome
import sols.sync.agent.speech.SpeechInput
import sols.sync.agent.speech.SpeechOutput

/** Runs one request at a time. */
fun interface Assistant {
    suspend fun handle(request: String): Outcome
}

/**
 * Ties speech, the agents and the screen together: events go through [LiveReducer], which decides,
 * and this carries out the effects. Everything happens on the thread of [scope].
 */
class LiveSession(
    private val scope: CoroutineScope,
    private val input: SpeechInput,
    private val output: SpeechOutput,
    private val notify: (show: Boolean) -> Unit,
    pausable: Boolean = true,
    assistant: (Approver, (AgentEvent) -> Unit, gate: suspend () -> Unit) -> Assistant,
) {
    private val _state = MutableStateFlow(LiveState(pausable = pausable))
    val state: StateFlow<LiveState> = _state

    private val held = MutableStateFlow(false)
    private var task: Job? = null
    private var run = 0
    private var answer: CompletableDeferred<Boolean>? = null

    private val assistant = assistant(
        { title, detail -> approve(title, detail) },
        { event -> dispatch(LiveEvent.Agent(run, event)) },
        { held.first { !it } }
    )

    fun dispatch(event: LiveEvent) {
        val next = LiveReducer.reduce(_state.value, event)
        _state.value = next.state
        next.effects.forEach(::carryOut)
    }

    private fun carryOut(effect: LiveEffect) {
        when (effect) {
            LiveEffect.Listen -> input.listen { heard ->
                dispatch(
                    when (heard) {
                        is SpeechInput.Result.Partial -> LiveEvent.Hearing(heard.text)
                        is SpeechInput.Result.Final -> LiveEvent.Heard(heard.text)
                        SpeechInput.Result.Silence -> LiveEvent.Silence
                        is SpeechInput.Result.Problem -> LiveEvent.CannotListen(heard.message)
                    }
                )
            }
            LiveEffect.StopListening -> input.stop()
            is LiveEffect.Say -> output.say(effect.text) { dispatch(LiveEvent.SpeechDone) }
            LiveEffect.Hush -> output.stop()
            is LiveEffect.Run -> start(effect.run, effect.request)
            LiveEffect.StopTask -> task?.cancel()
            is LiveEffect.Hold -> held.value = effect.on
            is LiveEffect.Answer -> answer?.complete(effect.allow)
            LiveEffect.ShowNotification -> notify(true)
            LiveEffect.HideNotification -> notify(false)
        }
    }

    private fun start(number: Int, request: String) {
        val previous = task
        held.value = false
        task = scope.launch {
            // The computer and the model work on one request at a time.
            previous?.cancel()
            previous?.join()
            run = number
            val event = try {
                LiveEvent.Finished(number, assistant.handle(request))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LiveEvent.Broke(number, e.localizedMessage ?: "Something went wrong.")
            }
            dispatch(event)
        }
    }

    private suspend fun approve(title: String, detail: String): Boolean {
        val mine = CompletableDeferred<Boolean>()
        answer = mine
        dispatch(LiveEvent.ApprovalAsked(run, Approval(title, detail)))
        return try {
            mine.await()
        } catch (e: CancellationException) {
            dispatch(LiveEvent.ApprovalExpired(run))
            throw e
        } finally {
            answer = null
        }
    }
}
