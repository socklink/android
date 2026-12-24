package sols.sync.agent

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.core.*
import sols.sync.agent.session.*
import sols.sync.agent.speech.*

/** The session with real agents, a scripted model and a fake microphone, voice and computer. */
class LiveSessionTest {
    private class Ear : SpeechInput {
        override val level = MutableStateFlow(0f)
        var on: ((SpeechInput.Result) -> Unit)? = null
        override fun listen(onResult: (SpeechInput.Result) -> Unit) { on = onResult }
        override fun stop() { on = null }
        override fun close() {}
        fun hear(text: String) = on!!.also { on = null }(SpeechInput.Result.Final(text))
    }
    private class Voice : SpeechOutput {
        override val level = MutableStateFlow(0f)
        val said = ArrayList<String>()
        var done: (() -> Unit)? = null
        override fun say(text: String, onDone: () -> Unit) { said += text; done = onDone }
        override fun stop() { done = null }
        override fun close() {}
        fun end() = done!!.also { done = null }()
    }

    private val ear = Ear()
    private val voice = Voice()

    private fun test(brain: Brain, desktop: Desktop, block: suspend (LiveSession) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val session = LiveSession(scope, ear, voice, {}) { approver, emit, gate ->
            Supervisor(brain, desktop, approver, emit, gate).let { s -> Assistant { s.handle(it) } }
        }
        session.dispatch(LiveEvent.Opened)
        try { withTimeout(5000) { block(session) } } finally { scope.cancel() }
    }
    private suspend fun until(what: () -> Boolean) { while (!what()) delay(1) }
    private fun counting() = FakeBrain("ls ~/Downloads | wc -l").apply { choose = { "command:" }; says = "There are 42" }
    private val count = call(Tool.RUN_COMMAND, "command" to "ls ~/Downloads | wc -l")

    @Test
    fun aSpokenYesRunsTheCommandAndListeningGoesOn() {
        val desktop = FakeDesktop().apply { ask = setOf(Tool.RUN_COMMAND) }
        test(counting(), desktop) { session ->
            ear.hear("which process is the busiest one")
            until { session.state.value.phase == Phase.APPROVING }
            assertNull("the microphone is off while the phone talks", ear.on)
            assertTrue(desktop.calls.isEmpty())
            voice.end()
            ear.hear("yes")
            until { session.state.value.phase == Phase.SPEAKING }
            assertEquals(listOf(count), desktop.calls)
            assertEquals("There are 42", voice.said.last())
            voice.end()
            assertNotNull(ear.on)
        }
    }

    @Test
    fun stoppingWhileAskedRunsNothing() {
        val desktop = FakeDesktop().apply { ask = setOf(Tool.RUN_COMMAND) }
        test(counting(), desktop) { session ->
            ear.hear("which process is the busiest one")
            until { session.state.value.phase == Phase.APPROVING }
            session.dispatch(LiveEvent.Decided(false))
            until { session.state.value.phase == Phase.SPEAKING }
            assertTrue(desktop.calls.isEmpty())
        }
    }

    @Test
    fun aHeldTaskTakesNoFurtherStep() {
        val desktop = FakeDesktop(listOf(Element(1, "button", "Save"), Element(2, "button", "Send")))
        test(FakeBrain(), desktop) { session ->
            ear.hear("click Save and click Send")
            session.dispatch(LiveEvent.MicTapped)
            delay(50)
            val before = desktop.calls.size
            assertTrue(before < 2)
            session.dispatch(LiveEvent.MicTapped)
            until { session.state.value.phase == Phase.SPEAKING }
            assertEquals(2, desktop.calls.size)
        }
    }

    @Test
    fun aNewRequestAfterStoppingStartsClean() {
        val slow = object : Desktop by FakeDesktop() {
            override suspend fun connect() { delay(60_000) }
        }
        test(FakeBrain(), slow) { session ->
            ear.hear("open Files")
            delay(20)
            session.dispatch(LiveEvent.OrbTapped)
            assertEquals(Phase.LISTENING, session.state.value.phase)
            ear.hear("open Chrome")
            delay(20)
            assertEquals(2, session.state.value.run)
            assertEquals(Phase.THINKING, session.state.value.phase)
        }
    }

    @Test
    fun aLostConnectionIsAProblem() {
        val gone = object : Desktop by FakeDesktop() {
            override suspend fun connect() = error("Your computer is offline.")
        }
        test(FakeBrain(), gone) { session ->
            ear.hear("open Files")
            until { session.state.value.phase == Phase.PROBLEM }
            assertEquals("Your computer is offline.", voice.said.single())
        }
    }
}
