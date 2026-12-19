package sols.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sols.sync.network.ReconnectBackoff

class ReconnectBackoffTest {
    private var now = 0L
    private val backoff = ReconnectBackoff({ now }, longArrayOf(1_000, 2_000, 4_000))

    @Test
    fun firstAttemptIsAlwaysAllowed() {
        assertTrue(backoff.canAttempt("a", "10.0.0.2:8080"))
    }

    @Test
    fun failuresBlockUntilTheDelayPassesAndGrow() {
        backoff.onFailure("a", "10.0.0.2:8080")
        assertFalse(backoff.canAttempt("a", "10.0.0.2:8080"))
        now += 1_000
        assertTrue(backoff.canAttempt("a", "10.0.0.2:8080"))

        backoff.onFailure("a", "10.0.0.2:8080") // second failure waits 2 s
        now += 1_999
        assertFalse(backoff.canAttempt("a", "10.0.0.2:8080"))
        now += 1
        assertTrue(backoff.canAttempt("a", "10.0.0.2:8080"))
    }

    @Test
    fun delayStopsGrowingAtTheLastStep() {
        repeat(10) { backoff.onFailure("a", "t") }
        now += 4_000
        assertTrue(backoff.canAttempt("a", "t"))
    }

    @Test
    fun aMovedDesktopIsTriedImmediately() {
        backoff.onFailure("a", "10.0.0.2:8080")
        assertTrue(backoff.canAttempt("a", "10.0.0.9:8080"))
    }

    @Test
    fun successAndResetClearTheState() {
        backoff.onFailure("a", "t")
        backoff.onSuccess("a")
        assertTrue(backoff.canAttempt("a", "t"))

        backoff.onFailure("b", "t")
        backoff.resetAll()
        assertTrue(backoff.canAttempt("b", "t"))
    }

    @Test
    fun devicesAreIndependent() {
        backoff.onFailure("a", "t")
        assertTrue(backoff.canAttempt("b", "t"))
        assertEquals(false, backoff.canAttempt("a", "t"))
    }
}
