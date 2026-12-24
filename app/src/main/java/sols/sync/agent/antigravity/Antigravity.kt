package sols.sync.agent.antigravity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import sols.sync.agent.core.AgentEvent
import sols.sync.agent.core.Approver
import sols.sync.agent.core.Outcome
import sols.sync.agent.desktop.AgentChannel
import sols.sync.agent.desktop.DesktopProblem
import sols.sync.agent.desktop.flag
import sols.sync.agent.desktop.string
import sols.sync.agent.session.Assistant
import java.io.Closeable

/** The Antigravity CLI on a computer, reached through SockLink there. */
class Antigravity(private val connect: suspend () -> AgentChannel) : Closeable {
    data class Status(val installed: Boolean, val signedIn: Boolean, val version: String)

    private var channel: AgentChannel? = null
    private val connecting = Mutex()

    /** Throws a [DesktopProblem] when it can't be told. */
    suspend fun status(): Status {
        val reply = call("antigravity_status")
        if (!reply.ok) throw DesktopProblem(reply.text)
        return Status(reply.data["installed"].flag(), reply.data["signed_in"].flag(), reply.data["version"].string())
    }

    /** Opens the sign-in page on the computer and returns once the user is done there. */
    suspend fun signIn() {
        val reply = call("antigravity_sign_in")
        if (!reply.ok) throw DesktopProblem(reply.text)
    }

    /** Starts it ahead of the first request, which then doesn't have to wait. Nothing is lost if that fails. */
    suspend fun prepare() {
        try {
            if (PREPARE in channel().hello.tools) call(PREPARE)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The first request will tell what is wrong.
        }
    }

    suspend fun ask(request: String, approver: Approver, onStep: (JsonObject) -> Unit): AgentChannel.Reply =
        call("antigravity", buildJsonObject { put("prompt", request) }, approver) { (it["step"] as? JsonObject)?.let(onStep) }

    private suspend fun call(
        tool: String, args: JsonObject = JsonObject(emptyMap()), approver: Approver = NOBODY, onProgress: (JsonObject) -> Unit = {},
    ): AgentChannel.Reply {
        val open = channel()
        if (tool !in open.hello.tools) throw DesktopProblem(AgentChannel.UPDATE)
        return open.call(tool, args, onProgress, approver)
    }

    /** One at a time, so that a request during [prepare] doesn't connect twice. */
    private suspend fun channel(): AgentChannel = connecting.withLock {
        channel?.takeIf { it.isOpen } ?: connect().also { channel = it }
    }

    override fun close() {
        channel?.close()
        channel = null
    }

    private companion object {
        const val PREPARE = "antigravity_prepare"
        val NOBODY = Approver { _, _ -> false }
    }
}

/** Gives whole requests to Antigravity, which remembers the ones before, and shows what it does. */
class AntigravityAssistant(
    private val antigravity: Antigravity,
    private val approver: Approver,
    private val emit: (AgentEvent) -> Unit,
) : Assistant {
    private var lastId = 0L

    override suspend fun handle(request: String): Outcome {
        emit(AgentEvent.Thinking)
        val running = HashMap<String, Long>()
        var refused = false
        val asking = Approver { title, detail -> approver.approve(title, detail).also { refused = !it } }
        val reply = antigravity.ask(request, asking) { step ->
            val key = step["key"].string()
            val title = step["title"].string()
            val detail = step["detail"].string()
            when (val state = step["state"].string()) {
                "running" -> if (key !in running) {
                    running[key] = ++lastId
                    emit(AgentEvent.StepStarted(lastId, title, detail))
                }
                "done", "failed" -> running.remove(key)?.let { id ->
                    emit(AgentEvent.StepFinished(id, state == "done", title, detail, refused = refused && state == "failed"))
                    refused = false
                    if (running.isEmpty()) emit(AgentEvent.Thinking)
                }
            }
        }
        return when {
            reply.ok -> Outcome.Done(reply.text)
            reply.reason == "signed_out" -> Outcome.Failed("Antigravity is signed out. Sign in from SockLink’s settings.")
            else -> Outcome.Failed(reply.text)
        }
    }
}
