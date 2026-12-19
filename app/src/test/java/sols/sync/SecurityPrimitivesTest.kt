package sols.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sols.sync.network.PairingSession
import sols.sync.network.tls.PinnedTls
import sols.sync.system.StreamAuth
import java.io.BufferedReader
import java.io.StringReader

class SecurityPrimitivesTest {
    @Test
    fun sasMatchesDesktopVector() {
        // Same inputs and expected value as `sas_matches_cross_platform_vector` in
        // desktop/src-tauri/src/network/pairing.rs.
        val fp = ByteArray(32) { it.toByte() }
        assertEquals("929466", PairingSession.sasCode("phone-1", "desktop-1", "aabbcc", "ddeeff", fp))
    }

    @Test
    fun sasChangesWithCertificate() {
        val a = PairingSession.sasCode("p", "d", "n1", "n2", ByteArray(32) { 1 })
        val b = PairingSession.sasCode("p", "d", "n1", "n2", ByteArray(32) { 2 })
        assertNotEquals(a, b)
    }

    @Test
    fun commitmentIsSha256Hex() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PairingSession.sha256Hex("abc".toByteArray())
        )
    }

    @Test
    fun hexRoundTrip() {
        val bytes = byteArrayOf(0, 1, 127, -1)
        assertArrayEquals(bytes, PinnedTls.hexToBytes(PinnedTls.sha256Hex(bytes)))
        assertNull(PinnedTls.hexToBytes(""))
        assertNull(PinnedTls.hexToBytes("abc"))
        assertNull(PinnedTls.hexToBytes("zz"))
    }

    @Test
    fun streamTokensAreUniqueAndMatchConstantTime() {
        val a = StreamAuth.newToken()
        val b = StreamAuth.newToken()
        assertEquals(43, a.length)
        assertNotEquals(a, b)
        assertTrue(StreamAuth.matches(a, a))
        assertFalse(StreamAuth.matches(a, b))
        assertFalse(StreamAuth.matches("", a))
    }

    @Test
    fun limitedLineReaderCapsLength() {
        fun reader(s: String) = BufferedReader(StringReader(s))
        assertEquals("GET /x HTTP/1.1", StreamAuth.readLineLimited(reader("GET /x HTTP/1.1\r\nrest"), 512))
        assertNull(StreamAuth.readLineLimited(reader("a".repeat(600) + "\n"), 512))
        assertNull(StreamAuth.readLineLimited(reader(""), 512))
    }

    @Test
    fun verifyAttachAckPreservesTrailingBinaryBytes() {
        val stream = java.io.ByteArrayInputStream("OK\nRIFF".toByteArray(Charsets.US_ASCII))
        StreamAuth.verifyAttachAck(stream)
        val remaining = stream.readBytes()
        assertArrayEquals("RIFF".toByteArray(Charsets.US_ASCII), remaining)

        val rejected = java.io.ByteArrayInputStream("ER\n".toByteArray(Charsets.US_ASCII))
        assertTrue(runCatching { StreamAuth.verifyAttachAck(rejected) }.isFailure)
    }
}
