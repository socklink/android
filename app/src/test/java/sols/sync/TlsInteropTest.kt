package sols.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test
import sols.sync.network.tls.PinnedTls
import java.io.File

/**
 * Talks to the desktop's real rustls proxy. Skipped unless SOCKLINK_INTEROP_PORT and
 * SOCKLINK_INTEROP_FP point at a running `interop_server` test (see tls.rs).
 */
class TlsInteropTest {
    private val port = System.getenv("SOCKLINK_INTEROP_PORT")?.toIntOrNull()
    private val fpFile = System.getenv("SOCKLINK_INTEROP_FP")?.let(::File)

    private fun roundTrip(conn: PinnedTls.Connection): String {
        conn.socket.use {
            it.getOutputStream().write("hello\n".toByteArray())
            it.getOutputStream().flush()
            return it.getInputStream().bufferedReader().readLine()
        }
    }

    @Test
    fun pairingConnectionThenPinnedConnectionThenWrongPin() {
        assumeTrue(port != null && fpFile != null)
        val expected = PinnedTls.hexToBytes(fpFile!!.readText().trim())!!

        // First contact (pairing): no pin, fingerprint is reported.
        val first = PinnedTls.connect("127.0.0.1", port!!, 5000, null)
        assertArrayEquals(expected, first.fingerprint)
        assertEquals("HELLO", roundTrip(first))

        // Paired: correct pin works.
        assertEquals("HELLO", roundTrip(PinnedTls.connect("127.0.0.1", port, 5000, expected)))

        // A different certificate (wrong pin) is refused.
        val wrong = expected.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertThrows(PinnedTls.PinMismatchException::class.java) {
            PinnedTls.connect("127.0.0.1", port, 5000, wrong)
        }
    }
}
