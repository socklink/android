package sols.sync.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.antigravity.Antigravity
import sols.sync.agent.antigravity.AntigravityAssistant
import sols.sync.agent.core.AgentEvent
import sols.sync.agent.core.Approver
import sols.sync.agent.core.Outcome
import sols.sync.agent.desktop.AgentChannel
import sols.sync.agent.desktop.DesktopProblem
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Antigravity as the phone sees it, against a stand-in for the computer. */
class AntigravityTest {
    private val events = ArrayList<AgentEvent>()
    private val asked = ArrayList<String>()

    private fun computer(tools: String = TOOLS, reply: (JsonObject) -> List<String>) = Antigravity {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.accept().use { s ->
                val lines = s.getInputStream().bufferedReader()
                fun say(line: String) = s.getOutputStream().run { write((line + "\n").toByteArray()); flush() }
                runCatching {
                    lines.readLine()
                    say("""{"type":"auth_response","ok":true}""")
                    say("""{"type":"hello","protocol":1,"os":"linux","tools":[$tools],"ui_tree":true}""")
                    while (true) reply(Json.parseToJsonElement(lines.readLine() ?: break).jsonObject).forEach(::say)
                }
            }
        }
        val socket = Socket("127.0.0.1", server.localPort)
        AgentChannel(socket.getInputStream(), socket.getOutputStream(), socket).apply { open("secret", "phone"); listen() }
    }

    private fun ask(computer: Antigravity, allow: Boolean = true): Outcome = runBlocking {
        val approver = Approver { title, detail -> asked += "$title: $detail"; allow }
        computer.use { AntigravityAssistant(it, approver, events::add).handle("make a file") }
    }

    private fun step(state: String, detail: String) =
        """{"type":"progress","id":1,"text":"","step":{"key":"c1","title":"Create a file","detail":"$detail","state":"$state"}}"""

    /** Asks first, then ends the step and the request as the answer says. */
    private fun working(m: JsonObject): List<String> = when (m["type"]!!.jsonPrimitive.content) {
        "call" -> {
            assertEquals("make a file", m["args"]!!.jsonObject["prompt"]!!.jsonPrimitive.content)
            listOf(step("running", "touch a"), """{"type":"needs_approval","id":1,"approval":"n","title":"Run a command","detail":"touch a"}""")
        }
        "approve" -> {
            val state = if (m["allow"]!!.jsonPrimitive.boolean) "done" else "failed"
            listOf(step(state, ""), """{"type":"result","id":1,"ok":true,"text":"All $state."}""")
        }
        else -> emptyList()
    }

    @Test
    fun stepsAndQuestionsReachTheUser() {
        assertEquals(Outcome.Done("All done."), ask(computer(reply = ::working)))
        assertEquals(listOf("Run a command: touch a"), asked)
        assertEquals(
            listOf(
                AgentEvent.Thinking, AgentEvent.StepStarted(1, "Create a file", "touch a"),
                AgentEvent.StepFinished(1, true, "Create a file", ""), AgentEvent.Thinking
            ), events
        )
    }

    @Test
    fun aRefusedStepIsShownAsNotRun() {
        ask(computer(reply = ::working), allow = false)
        assertTrue(events.filterIsInstance<AgentEvent.StepFinished>().single().refused)
    }

    @Test
    fun signedOutLeadsToTheSettings() {
        val out = ask(computer { listOf("""{"type":"result","id":1,"ok":false,"text":"x","data":{"reason":"signed_out"}}""") })
        assertTrue(out is Outcome.Failed && "settings" in out.message)
    }

    @Test
    fun anOlderComputerIsAskedToUpdate() {
        val e = assertThrows(DesktopProblem::class.java) { ask(computer(tools = "\"observe\"") { emptyList() }) }
        assertEquals(AgentChannel.UPDATE, e.message)
    }

    @Test
    fun readsTheStatus() = runBlocking {
        val data = """{"installed":true,"signed_in":false,"version":"1.6.4"}"""
        computer { listOf("""{"type":"result","id":1,"ok":true,"text":"","data":$data}""") }.use {
            assertEquals(Antigravity.Status(installed = true, signedIn = false, version = "1.6.4"), it.status())
        }
    }

    @Test
    fun preparingAndTheRequestShareOneConversation() {
        val called = ArrayList<String>()
        val tools = "$TOOLS,\"antigravity_prepare\""
        val computer = computer(tools) { m ->
            called += m["tool"]!!.jsonPrimitive.content
            listOf("""{"type":"result","id":${m["id"]},"ok":true,"text":"Fine."}""")
        }
        runBlocking { computer.prepare() }
        assertEquals(Outcome.Done("Fine."), ask(computer))
        assertEquals(listOf("antigravity_prepare", "antigravity"), called)
    }

    @Test
    fun preparingNeverFailsLoudly() = runBlocking {
        computer { throw AssertionError("An older computer is not asked") }.use { it.prepare() }
        Antigravity { throw DesktopProblem("Your computer is offline.") }.prepare()
        Antigravity { throw IllegalStateException() }.prepare()
    }

    private companion object {
        const val TOOLS = "\"antigravity\",\"antigravity_status\",\"antigravity_sign_in\""
    }
}
