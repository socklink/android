package sols.sync.system

import sols.sync.network.tls.PinnedTls
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.SSLSocket

/** Helpers for authenticating and encrypting camera/mic/audio stream sockets. */
object StreamAuth {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    class TlsStreamTarget(
        val host: String,
        val port: Int,
        val pinnedFingerprint: ByteArray,
    )

    /** 43 random alphanumeric characters (~256 bits). */
    fun newToken(): String {
        val random = SecureRandom()
        return String(CharArray(43) { ALPHABET[random.nextInt(ALPHABET.length)] })
    }

    /** Constant-time comparison. */
    fun matches(presented: String, expected: String): Boolean =
        MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))

    /** Read one line of at most [max] characters; null if it is longer or the stream ends. */
    fun readLineLimited(reader: BufferedReader, max: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > max) return null
        }
        return sb.toString()
    }

    /**
     * Opens a certificate-pinned TLS connection to the desktop's sync port, sends the
     * JSON stream-attach handshake line, and verifies the 3-byte `"OK\n"` acknowledgement
     * without wrapping the stream in a buffered reader (preserving exact binary framing).
     */
    @Throws(Exception::class)
    fun openTlsStreamSocket(
        target: TlsStreamTarget,
        attachPayloadJson: String,
        handshakeTimeoutMs: Int = 5000,
        ackTimeoutMs: Int = 30_000,
    ): SSLSocket {
        val conn = PinnedTls.connect(
            target.host,
            target.port,
            handshakeTimeoutMs,
            target.pinnedFingerprint,
        )
        val ssl = conn.socket
        try {
            ssl.tcpNoDelay = true
            ssl.soTimeout = ackTimeoutMs
            val out = ssl.getOutputStream()
            out.write((attachPayloadJson + "\n").toByteArray(Charsets.UTF_8))
            out.flush()

            verifyAttachAck(ssl.getInputStream())
            return ssl
        } catch (e: Exception) {
            try { ssl.close() } catch (_: Exception) {}
            throw e
        }
    }

    @Throws(IOException::class)
    internal fun verifyAttachAck(input: InputStream) {
        val ack = ByteArray(3)
        var got = 0
        while (got < 3) {
            val n = input.read(ack, got, 3 - got)
            if (n <= 0) {
                throw IOException("Encrypted stream closed before acknowledgement")
            }
            got += n
        }
        val ackStr = String(ack, Charsets.US_ASCII)
        if (ackStr != "OK\n") {
            throw IOException("Desktop rejected or failed to start stream (${ackStr.trim()})")
        }
    }
}
