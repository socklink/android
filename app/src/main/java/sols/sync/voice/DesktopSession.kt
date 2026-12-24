package sols.sync.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import sols.sync.SyncApp
import sols.sync.network.tls.PinnedTls
import sols.sync.system.TrustedPeersStore
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.util.UUID

/** Client for the desktop's terminal/action socket (same protocol as TerminalActivity). */
class DesktopSession(private val app: SyncApp, private val deviceId: String) {

    /** [marker] is echoed after a command, tying its output to this request. */
    private class Pending(val marker: String?, val result: CompletableDeferred<String> = CompletableDeferred())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var pending: Pending? = null
    private val buffer = StringBuilder()

    /** Actions given up on (stopped, timed out) whose reply is still on its way. */
    private var abandoned = 0

    var os: String = ""
        private set

    /** Connects if needed. Throws with a readable message when the desktop can't be reached. */
    suspend fun connect() = withContext(Dispatchers.IO) {
        if (synchronized(lock) { socket != null }) return@withContext
        val info = app.terminalInfos[deviceId]
        val live = app.discoveredCache[deviceId]
        if (info == null || live == null) error("Your computer is offline.")
        if (!info.enabled) error("Terminal access is turned off for this phone in the desktop app.")
        // Same pinned TLS as the terminal: the cert saved when this desktop was paired.
        val peer = TrustedPeersStore(app).get(deviceId)
        val pin = peer?.certFingerprint?.let { PinnedTls.hexToBytes(it) }
            ?: error("This computer has no pinned certificate. Pair it again.")
        os = live.os.takeIf { it.isNotBlank() && !it.equals("unknown", true) } ?: peer.os

        val sock: Socket = PinnedTls.connect(live.ip, info.port, 10_000, pin).socket
        try {
            sock.soTimeout = 10_000
            val stream = sock.getOutputStream()
            // The desktop keys its grant by this phone's id, which it sends as `username`.
            val auth = JSONObject().put("type", "auth").put("token", info.password ?: "").put("device_id", info.username)
            stream.write((auth.toString() + "\n").toByteArray())
            stream.flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val resp = JSONObject(reader.readLine() ?: error("The computer closed the connection."))
            if (resp.optString("type") != "auth_response" || !resp.optBoolean("ok", false)) {
                error("The computer rejected this phone's authorization.")
            }
            sock.soTimeout = 0
            synchronized(lock) {
                socket = sock
                out = stream
                buffer.setLength(0)
                abandoned = 0
            }
            scope.launch { listen(sock, reader) }
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
    }

    private fun listen(sock: Socket, reader: BufferedReader) {
        try {
            while (true) {
                val msg = JSONObject(reader.readLine() ?: break)
                synchronized(lock) {
                    when (msg.optString("type")) {
                        "output" -> buffer.append(msg.optString("text"))
                        "complete" -> onComplete()
                        "error" -> finish("✗ ${msg.optString("message")}")
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { sock.close() }
            synchronized(lock) {
                if (socket === sock) {
                    socket = null
                    out = null
                    finish("✗ The connection to the computer was lost")
                }
            }
        }
    }

    private fun onComplete() {
        val text = buffer.toString()
        val waiting = pending
        val fromCommand = text.contains(MARKER)
        when {
            waiting?.marker != null && text.contains(waiting.marker) ->
                finish(text.substringBefore(waiting.marker).trim())
            fromCommand -> buffer.setLength(0) // a command we no longer wait for
            abandoned > 0 -> { abandoned--; buffer.setLength(0) }
            waiting != null && waiting.marker == null -> finish(text.trim())
            else -> buffer.setLength(0)
        }
    }

    private fun finish(text: String) {
        buffer.setLength(0)
        pending?.result?.complete(text)
        pending = null
    }

    /** A desktop action such as `click` with its arguments. */
    suspend fun action(name: String, args: Map<String, Any> = emptyMap()): String {
        val msg = JSONObject().put("type", "action").put("action", name)
        args.forEach { (k, v) -> msg.put(k, v) }
        // Long enough for the user to answer the desktop's one-time approval dialog.
        return exchange(msg, null, 85_000)
    }

    /** A shell line from [DesktopCommands]. */
    suspend fun shell(line: String): String {
        val marker = MARKER + UUID.randomUUID().toString().take(8)
        val separator = if (DesktopCommands.family(os) == DesktopCommands.Family.WINDOWS) " & " else "; "
        val msg = JSONObject().put("type", "command").put("command", "$line${separator}echo $marker")
        return exchange(msg, marker, (DesktopCommands.TIMEOUT_SECONDS + 8) * 1000L)
    }

    private suspend fun exchange(msg: JSONObject, marker: String?, timeoutMs: Long): String =
        withContext(Dispatchers.IO) {
            connect()
            val request = Pending(marker)
            val stream = synchronized(lock) {
                pending = request
                buffer.setLength(0)
                out
            } ?: return@withContext "✗ Not connected to the computer"
            try {
                stream.write((msg.toString() + "\n").toByteArray(Charsets.UTF_8))
                stream.flush()
                withTimeoutOrNull(timeoutMs) { request.result.await() } ?: "✗ The computer didn't answer in time"
            } catch (e: java.io.IOException) {
                "✗ ${e.localizedMessage}"
            } finally {
                synchronized(lock) {
                    if (pending === request) {
                        pending = null
                        if (marker == null) abandoned++
                    }
                }
            }
        }

    fun close() {
        synchronized(lock) { socket }?.let { s -> Thread { runCatching { s.close() } }.start() }
        scope.cancel()
    }

    private companion object {
        const val MARKER = "__SOCKLINK_AGENT_"
    }
}
