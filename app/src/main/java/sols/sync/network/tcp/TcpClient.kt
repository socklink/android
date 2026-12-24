package sols.sync.network.tcp

import sols.sync.AppLog
import android.util.Log
import java.io.Closeable
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import sols.sync.network.tls.PinnedTls
import java.net.Socket

/**
 * Thin wrapper around a [Socket] used to open the sync TCP connection
 * to a desktop peer discovered via [sols.sync.network.discovery.DiscoveryScanner].
 *
 * Mirrors the desktop side `network::tcp` (the client side here).
 */
class TcpClient : Closeable {
    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null

    /** SHA-256 of the certificate the desktop presented on the current connection. */
    @Volatile
    var serverFingerprint: ByteArray? = null
        private set

    /** Human-readable reason for the last failed [connect]. */
    @Volatile
    var failure: String? = null
        private set

    /**
     * Open a TLS connection to `host:port`. Blocking — call from a background thread.
     *
     * With [pinnedFingerprint] the desktop's certificate must match it exactly; with
     * `null` (first-time pairing) any certificate is accepted and its fingerprint is
     * exposed through [serverFingerprint] so the pairing code can be bound to it.
     * @return true if the connection was established.
     */
    fun connect(
        host: String,
        port: Int,
        pinnedFingerprint: ByteArray? = null,
        timeoutMs: Int = 3000,
    ): Boolean {
        close()
        failure = null
        serverFingerprint = null
        return try {
            val conn = PinnedTls.connect(host, port, timeoutMs, pinnedFingerprint)
            val s: Socket = conn.socket
            serverFingerprint = conn.fingerprint
            // Covers the pairing wait (the desktop allows 120 s for approval). Once the
            // session is established, [markEstablished] removes the timeout.
            s.soTimeout = HANDSHAKE_READ_TIMEOUT_MS
            socket = s
            reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
            Log.i(TAG, "Connected to $host:$port")
            true
        } catch (e: PinnedTls.PinMismatchException) {
            AppLog.e(TAG, "Certificate mismatch for $host:$port")
            failure = "Desktop identity changed. Unpair this device and pair again if you trust it."
            false
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to connect to $host:$port", e)
            false
        }
    }

    /**
     * Called once authentication/pairing succeeded. An idle session is normal, so from
     * here on reads block until data arrives; a vanished desktop is detected by TCP
     * keepalive (see [sols.sync.network.SocketTuning]) instead of by an app timeout.
     */
    fun markEstablished() {
        try { socket?.soTimeout = 0 } catch (_: Exception) {}
    }

    @Synchronized
    fun writeLine(payload: String): Boolean {
        val w = writer ?: return false
        return try {
            w.write(payload)
            w.newLine()
            w.flush()
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Write line failed", e)
            false
        }
    }

    fun readLine(): String? {
        return try {
            reader?.readLine()
        } catch (e: Exception) {
            AppLog.e(TAG, "Read line failed", e)
            null
        }
    }

    /** Send a UTF-8 encoded payload. Blocking. */
    fun send(payload: String): Boolean {
        val s = socket ?: return false
        return try {
            s.getOutputStream().apply {
                write(payload.toByteArray(Charsets.UTF_8))
                flush()
            }
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Send failed", e)
            false
        }
    }

    val isConnected: Boolean get() = socket?.isConnected == true && socket?.isClosed == false

    override fun close() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        reader = null
        writer = null
    }

    private companion object {
        const val TAG = "TcpClient"
        const val HANDSHAKE_READ_TIMEOUT_MS = 150_000
    }
}
