package sols.sync.agent

import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.core.AgentEvent
import sols.sync.agent.core.Outcome
import sols.sync.agent.session.*
import sols.sync.agent.session.LiveEffect.*

class LiveReducerTest {
    private var state = LiveState()
    private var effects = emptyList<LiveEffect>()

    private fun on(vararg events: LiveEvent): LiveState {
        for (e in events) LiveReducer.reduce(state, e).let { state = it.state; effects = it.effects }
        return state
    }
    private fun agent(e: AgentEvent) = LiveEvent.Agent(state.run, e)
    private fun working() = on(LiveEvent.Opened, LiveEvent.Heard("open Files")).also { on(agent(AgentEvent.StepStarted(1, "Opening Files"))) }
    private fun asked() = working().also { on(LiveEvent.ApprovalAsked(state.run, Approval("Run a command", "rm a"))) }
    private fun step() = state.log.filterIsInstance<LogItem.Step>().last()

    @Test
    fun aWholeRound() {
        on(LiveEvent.Opened)
        assertEquals(Phase.LISTENING, state.phase); assertEquals(listOf(Listen), effects)
        assertEquals("open", on(LiveEvent.Hearing("open")).headline)
        on(LiveEvent.Heard("open Files"))
        assertEquals(Phase.THINKING, state.phase); assertEquals(listOf(StopListening, Run(1, "open Files")), effects)
        on(agent(AgentEvent.StepStarted(1, "Opening Files")))
        assertEquals(Phase.ACTING, state.phase); assertEquals(1, state.step)
        on(agent(AgentEvent.StepFinished(1, true, "Opened Files", "")))
        assertEquals("Opened Files", state.caption); assertEquals(1, state.pulses)
        on(LiveEvent.Finished(1, Outcome.Done("Files is open.")))
        assertEquals(Phase.SPEAKING, state.phase); assertEquals(listOf(Say("Files is open.")), effects)
        on(LiveEvent.SpeechDone)
        assertEquals(Phase.LISTENING, state.phase); assertEquals(listOf(Listen), effects)
    }

    @Test
    fun threeSilentRoundsPause() {
        on(LiveEvent.Opened, LiveEvent.Silence, LiveEvent.Silence)
        assertEquals(listOf(Listen), effects)
        on(LiveEvent.Silence)
        assertEquals(Phase.PAUSED, state.phase); assertTrue(effects.isEmpty()); assertFalse(state.hearing)
        on(LiveEvent.MicTapped)
        assertEquals(Phase.LISTENING, state.phase)
    }

    @Test
    fun approvingReadsAloudThenListensForFixedPhrases() {
        asked()
        assertEquals(Phase.APPROVING, state.phase); assertEquals("rm a", state.headline)
        assertEquals(listOf(Say("Run a command: rm a. Shall I?")), effects)
        assertFalse("the microphone is off while the phone talks", state.hearing)
        on(LiveEvent.Heard("yes"))
        assertNotNull("not an answer to anything", state.approval)
        on(LiveEvent.SpeechDone)
        assertEquals(listOf(Listen), effects)
        on(LiveEvent.Heard("yes"))
        assertEquals(listOf(Hush, StopListening, Answer(true)), effects); assertNull(state.approval)
    }

    @Test
    fun anythingElseWaitsForATap() {
        asked(); on(LiveEvent.SpeechDone, LiveEvent.Heard("yes but only the first one"))
        assertNotNull(state.approval); assertTrue(effects.isEmpty()); assertFalse(state.hearing)
        on(LiveEvent.Decided(false))
        assertTrue(Answer(false) in effects)
        on(LiveEvent.Decided(true))
        assertTrue("an answer counts once", effects.isEmpty())
    }

    @Test
    fun silenceNeverApproves() {
        asked(); on(LiveEvent.SpeechDone, LiveEvent.Silence, LiveEvent.Silence, LiveEvent.Silence)
        assertEquals(Phase.APPROVING, state.phase); assertFalse(state.hearing); assertTrue(effects.isEmpty())
    }

    @Test
    fun phrases() {
        for (t in listOf("Yes", "yes, please.", "Run it!", "go ahead")) assertEquals(t, true, ApprovalPhrases.parse(t))
        for (t in listOf("No", "stop", "Don’t run it", "don't")) assertEquals(t, false, ApprovalPhrases.parse(t))
        for (t in listOf("", "yes no", "maybe", "run it later", "yesterday", "oh yes well")) assertNull(t, ApprovalPhrases.parse(t))
    }

    @Test
    fun pausingHoldsTheTaskAndResumingGoesOn() {
        working(); on(LiveEvent.MicTapped)
        assertEquals(listOf(Hold(true)), effects); assertEquals(Phase.PAUSED, state.phase)
        on(agent(AgentEvent.StepFinished(1, true, "Opened Files", "")), agent(AgentEvent.Thinking))
        assertEquals("still paused", Phase.PAUSED, state.phase); assertEquals("Opened Files", state.caption)
        on(LiveEvent.MicTapped)
        assertEquals(listOf(Hold(false)), effects); assertEquals(Phase.THINKING, state.phase)
    }

    @Test
    fun tappingTheOrbStopsAndLateNewsIsIgnored() {
        working(); on(LiveEvent.OrbTapped)
        assertEquals(listOf(StopTask, Hold(false), Listen), effects)
        assertEquals(LogItem.Step.State.SKIPPED, step().state)
        val before = state
        on(agent(AgentEvent.StepFinished(1, true, "Opened Files", "")), LiveEvent.Finished(state.run, Outcome.Done("x")))
        assertEquals(before, state)
    }

    @Test
    fun tappingTheOrbInterruptsSpeech() {
        working(); on(LiveEvent.Finished(1, Outcome.Done("A long story")), LiveEvent.OrbTapped)
        assertEquals(listOf(Hush, Listen), effects)
    }

    @Test
    fun leavingHoldsAndReturningGoesOn() {
        working(); on(LiveEvent.Left)
        assertEquals(listOf(Hush, StopListening, Hold(true), ShowNotification), effects)
        on(LiveEvent.Returned)
        assertEquals(listOf(HideNotification, Hold(false)), effects); assertEquals(Phase.THINKING, state.phase)
    }

    @Test
    fun aPauseByHandLastsThroughLeaving() {
        working(); on(LiveEvent.MicTapped, LiveEvent.Left, LiveEvent.Returned)
        assertEquals(Phase.PAUSED, state.phase); assertTrue(state.held)
    }

    @Test
    fun nothingIsSaidOrHeardWhileAway() {
        working(); on(LiveEvent.Left)
        on(LiveEvent.ApprovalAsked(1, Approval("Run a command", "rm a")))
        assertEquals(listOf(ShowNotification), effects)
        on(LiveEvent.SpeechDone)
        assertTrue(effects.isEmpty())
        on(LiveEvent.Returned)
        assertTrue(effects.any { it is Say })
        on(LiveEvent.Decided(true), LiveEvent.Left, LiveEvent.Finished(1, Outcome.Done("ok")))
        assertFalse(effects.any { it is Say })
    }

    @Test
    fun anAnswerAfterReturningDoesNotLeaveTheTaskHeld() {
        working(); on(LiveEvent.Left, LiveEvent.ApprovalAsked(1, Approval("Run a command", "rm a")), LiveEvent.Returned)
        on(LiveEvent.Decided(true))
        assertFalse(state.held); assertEquals(Phase.ACTING, state.phase)
    }

    @Test
    fun aProblemIsShownAndNothingGoesOnByItself() {
        working(); on(LiveEvent.Broke(1, "Your computer is offline."))
        assertEquals(Phase.PROBLEM, state.phase)
        on(LiveEvent.SpeechDone)
        assertEquals(Phase.PROBLEM, state.phase); assertTrue(effects.isEmpty())
        on(LiveEvent.MicTapped)
        assertEquals(Phase.LISTENING, state.phase)
    }

    @Test
    fun typingWorksUnlessATaskRuns() {
        on(LiveEvent.Opened, LiveEvent.Typed("open Files"))
        assertEquals(listOf(Hush, StopListening, Run(1, "open Files")), effects)
        on(LiveEvent.Typed("something else"))
        assertEquals(1, state.run)
    }

    @Test
    fun anExpiredQuestionGoesAway() {
        asked(); on(LiveEvent.ApprovalExpired(1))
        assertNull(state.approval); assertEquals(Phase.ACTING, state.phase)
    }

    @Test
    fun withoutAMicrophoneThereIsAProblemToRead() {
        on(LiveEvent.Opened, LiveEvent.CannotListen("Allow the microphone"))
        assertEquals(Phase.PROBLEM, state.phase); assertEquals("Allow the microphone", state.headline)
    }

    @Test
    fun aTaskOnTheComputerGoesOnWhileTheUserIsAway() {
        state = LiveState(pausable = false)
        working()
        on(LiveEvent.MicTapped)
        assertEquals(Phase.ACTING, state.phase); assertTrue("it can't be held", effects.isEmpty())
        on(LiveEvent.Left)
        assertFalse(state.held); assertEquals(listOf(Hush, StopListening, ShowNotification), effects)
        on(LiveEvent.ApprovalAsked(state.run, Approval("Run a command", "rm a")))
        assertEquals(listOf(ShowNotification), effects)
        on(LiveEvent.Returned)
        assertTrue("asked again, aloud", effects.any { it is Say })
        on(LiveEvent.Decided(true), LiveEvent.Left, LiveEvent.Finished(state.run, Outcome.Done("Done.")))
        assertEquals(Phase.PAUSED, state.phase); assertTrue(ShowNotification in effects)
    }
}
