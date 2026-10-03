package sols.sync.system

import java.io.BufferedReader
import java.security.MessageDigest
import java.security.SecureRandom

/** Helpers for authenticating the desktop on the phone's camera/mic stream sockets. */
object StreamAuth {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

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
}
