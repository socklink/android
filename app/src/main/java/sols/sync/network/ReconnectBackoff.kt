package sols.sync.network

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-device throttle for *automatic* connection attempts.
 *
 * Attempts are driven by events (a discovery broadcast, the network coming back, the
 * screen turning on), never by a timer, so there is no polling loop to slow down.
 * What this prevents is a desktop that is announcing itself but refusing us (firewall,
 * wrong certificate, session limit) from costing a full TLS handshake on every
 * broadcast. Manual connects, network changes and the screen turning on reset it.
 */
class ReconnectBackoff(
    private val clock: () -> Long,
    private val stepsMs: LongArray = DEFAULT_STEPS_MS,
) {
    private class State(var failures: Int, var retryAt: Long, var target: String)

    private val states = ConcurrentHashMap<String, State>()

    /**
     * Whether an automatic attempt to [target] (`ip:port`) is allowed now. A target that
     * differs from the one that last failed is always allowed: the desktop moved.
     */
    fun canAttempt(deviceId: String, target: String): Boolean {
        val s = states[deviceId] ?: return true
        return s.target != target || clock() >= s.retryAt
    }

    fun onFailure(deviceId: String, target: String) {
        val s = states.getOrPut(deviceId) { State(0, 0L, target) }
        if (s.target != target) {
            s.failures = 0
            s.target = target
        }
        val delay = stepsMs[minOf(s.failures, stepsMs.lastIndex)]
        s.failures++
        s.retryAt = clock() + delay
    }

    fun onSuccess(deviceId: String) {
        states.remove(deviceId)
    }

    fun reset(deviceId: String) {
        states.remove(deviceId)
    }

    fun resetAll() {
        states.clear()
    }

    companion object {
        val DEFAULT_STEPS_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 16_000, 30_000)
    }
}
