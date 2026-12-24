package sols.sync.agent.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import sols.sync.agent.core.Approver
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The computer answered, but not in a way to work with; the message is for the user. */
class DesktopProblem(message: String) : IOException(message)

/**
 * The agent's own connection to the computer: numbered calls, each answered by exactly one result.
 * The computer decides what needs approval and asks for it in the middle of a call.
 *
 * Works on plain streams, so it can be tested without a network.
 */
class AgentChannel(input: InputStream, private val output: OutputStream, private val connection: Closeable) : Closeable {
    class Hello(val os: String, val uiTree: Boolean, val tools: Set<String>)

    class Reply(val ok: Boolean, val text: String, val data: JsonObject) {
        val reason get() = data["reason"].string()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reader: BufferedReader = input.bufferedReader()
    private val waiting = ConcurrentHashMap<Long, Channel<JsonObject>>()
    private val ids = AtomicLong()

    @Volatile
    var isOpen = false
        private set

    lateinit var hello: Hello
        private set

    /** Signs in and waits for the greeting. Blocking; the caller sets the socket's read timeout. */
    fun open(token: String, deviceId: String) {
        send { put("type", "auth"); put("token", token); put("device_id", deviceId); put("channel", "agent") }
        val answer = read() ?: throw DesktopProblem("The computer closed the connection.")
        if (answer["type"].string() != "auth_response" || !answer["ok"].flag()) {
            throw DesktopProblem("The computer rejected this phone's authorization.")
        }
        val greeting = runCatching { read() }.getOrNull()
        if (greeting?.get("type").string() != "hello") throw DesktopProblem(UPDATE)
        if ((greeting?.get("protocol") as? JsonPrimitive)?.intOrNull != PROTOCOL) throw DesktopProblem(UPDATE)
        hello = Hello(greeting["os"].string(), greeting["ui_tree"].flag(), (greeting["tools"] as? JsonArray).orEmpty().map { it.string() }.toSet())
        isOpen = true
    }

    /** Starts delivering replies. */
    fun listen() {
        scope.launch {
            try {
                while (true) {
                    val message = read() ?: break
                    (message["id"] as? JsonPrimitive)?.longOrNull?.let { waiting[it]?.trySend(message) }
                }
            } catch (_: Exception) {
            } finally {
                close()
            }
        }
    }

    suspend fun call(tool: String, args: JsonObject, approver: Approver): Reply = call(tool, args, {}, approver)

    /** Cancelling the caller stops the call on the computer too. [onProgress] gets what is reported meanwhile. */
    suspend fun call(tool: String, args: JsonObject, onProgress: (JsonObject) -> Unit, approver: Approver): Reply {
        val id = ids.incrementAndGet()
        val inbox = Channel<JsonObject>(Channel.UNLIMITED)
        waiting[id] = inbox
        var answered = false
        try {
            if (!isOpen) throw DesktopProblem(LOST)
            withContext(Dispatchers.IO) { send { put("type", "call"); put("id", id); put("tool", tool); put("args", args) } }
            while (true) {
                val received = withTimeoutOrNull(SILENCE_MS) { inbox.receiveCatching() }
                    ?: throw DesktopProblem("The computer didn't answer in time.")
                var message: JsonObject? = received.getOrNull() ?: throw DesktopProblem(LOST)
                if (message?.get("type").string() == "needs_approval") message = approval(id, message!!, inbox, approver, onProgress)
                if (message?.get("type").string() == "progress") onProgress(message!!)
                if (message?.get("type").string() == "result") {
                    answered = true
                    return Reply(message!!["ok"].flag(), message["text"].string(), message["data"] as? JsonObject ?: JsonObject(emptyMap()))
                }
            }
        } catch (e: IOException) {
            throw e as? DesktopProblem ?: DesktopProblem(LOST)
        } finally {
            waiting.remove(id)
            // Not suspending: the caller may already be cancelled.
            if (!answered && isOpen) scope.launch { runCatching { send { put("type", "cancel"); put("id", id) } } }
        }
    }

    /**
     * Asks the user, for as long as it takes. Returns the result if the computer ends the call first;
     * any other message leaves the question open.
     */
    private suspend fun approval(id: Long, request: JsonObject, inbox: Channel<JsonObject>, approver: Approver, onProgress: (JsonObject) -> Unit): JsonObject? {
        val answer = coroutineScope {
            val asking = async { approver.approve(request["title"].string(), request["detail"].string()) }
            var decided: Any? = null
            while (decided == null) {
                decided = select<Any?> {
                    asking.onAwait { it }
                    inbox.onReceiveCatching { got ->
                        val message = got.getOrNull() ?: throw DesktopProblem(LOST)
                        if (message["type"].string() == "progress") onProgress(message)
                        message.takeIf { it["type"].string() == "result" }
                    }
                }
            }
            asking.cancel()
            decided
        }
        if (answer is JsonObject) return answer
        withContext(Dispatchers.IO) {
            send { put("type", "approve"); put("id", id); put("approval", request["approval"].string()); put("allow", answer == true) }
        }
        return null
    }

    private fun read(): JsonObject? {
        while (true) {
            val line = reader.readLine() ?: return null
            if (line.isNotBlank()) return Json.parseToJsonElement(line) as? JsonObject ?: throw IOException("Not an object")
        }
    }

    private fun send(build: JsonObjectBuilder.() -> Unit) {
        val line = (buildJsonObject(build).toString() + "\n").toByteArray()
        synchronized(output) { output.write(line); output.flush() }
    }

    override fun close() {
        isOpen = false
        waiting.values.forEach { it.close() }
        scope.cancel()
        // Closing a TLS socket writes to the network, which Android forbids on the main thread.
        Thread { runCatching { connection.close() } }.start()
    }

    companion object {
        const val PROTOCOL = 1
        const val UPDATE = "Update SockLink on your computer to use this."
        const val LOST = "The connection to the computer was lost."

        /** The computer reports back sooner than this, except while the user decides. */
        private const val SILENCE_MS = 45_000L
    }
}

internal fun JsonElement?.string(): String = (this as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonElement?.flag(): Boolean = (this as? JsonPrimitive)?.booleanOrNull == true
