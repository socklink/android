package sols.sync.agent

import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.live.GelBody
import sols.sync.agent.live.GelMood
import sols.sync.agent.session.LiveState
import sols.sync.agent.session.Phase
import sols.sync.agent.session.words
import kotlin.math.abs

/** How the gel moves between its states, and the words next to it. */
class GelTest {
    private fun GelBody.pass(seconds: Float, heard: Float = 0f) = repeat((seconds * 60).toInt()) { advance(1 / 60f, heard) }

    @Test
    fun everyStateLooksDifferentWithoutColour() {
        val moods = Phase.entries.map { GelMood.of(it) }
        // Size, split, square, stretch, sag, rings and reach; not the colours or speeds.
        val shapes = moods.map { m -> listOf(0, 2, 3, 4, 5, 6, 8).map { m.shape[it] } }
        for (a in shapes.indices) for (b in 0 until a) {
            assertTrue("${Phase.entries[a]} and ${Phase.entries[b]}", shapes[a].zip(shapes[b]).sumOf { (x, y) -> abs(x - y).toDouble() } > .25)
        }
        assertEquals(moods.size, moods.map { it.main }.toSet().size)
    }

    @Test
    fun itBendsIntoTheNextStateWithoutJumps() {
        val body = GelBody()
        var before = body.size
        // Changes come faster than the gel settles.
        for (round in 0 until 40) {
            body.become(GelMood.of(Phase.entries[round % Phase.entries.size]))
            repeat(7) {
                body.advance(1 / 60f, if (round % 3 == 0) 1f else 0f)
                assertTrue("jumped from $before to ${body.size}", abs(body.size - before) < .06f)
                assertTrue(body.size in .4f..1.6f)
                before = body.size
            }
        }
    }

    @Test
    fun itRestsOnlyWhilePaused() {
        val body = GelBody()
        body.become(GelMood.LISTENING); body.pass(2f, .5f)
        assertTrue(body.moving)
        body.become(GelMood.PAUSED); body.pass(4f)
        assertFalse("still moving after 4 seconds", body.moving)
        assertEquals(GelMood.PAUSED.size, body.size, .01f)
    }

    @Test
    fun soundOnlyMovesItWhereItShould() {
        val body = GelBody()
        body.become(GelMood.LISTENING); body.pass(1f); body.pass(.5f, 1f)
        assertTrue(body.level > .9f)
        body.become(GelMood.THINKING); body.pass(1.5f, 1f)
        assertTrue(body.level < .05f)
    }

    @Test
    fun aFingerDentsItAndItComesBack() {
        val body = GelBody()
        body.press(.2f, -.3f); body.pass(.5f)
        assertTrue(body.poke > .5f)
        body.release(); body.pass(2f)
        assertEquals(0f, body.poke, .02f)
    }

    @Test
    fun aLateFrameDoesNotBreakIt() {
        val body = GelBody()
        body.become(GelMood.PROBLEM); body.press(0f, 0f)
        repeat(20) { body.advance(5f, 1f) }
        assertTrue(body.size.isFinite() && body.sag in .8f..1.2f)
    }

    @Test
    fun nothingIsSaidTwice() {
        assertEquals("What should I do?", LiveState(Phase.LISTENING, hearing = true).words().headline)
        val thinking = LiveState(Phase.THINKING, "Thinking…", "Open Files").words()
        assertEquals(listOf("Thinking", "Open Files", ""), listOf(thinking.state, thinking.headline, thinking.caption))
        assertEquals("Tap the microphone to go on", LiveState(Phase.PAUSED, "Paused", "Tap the microphone to go on").words().headline)
        val asked = LiveState(Phase.APPROVING, "rm a", "Run a command").words()
        assertEquals("rm a" to "Run a command", asked.headline to asked.caption)
    }
}
