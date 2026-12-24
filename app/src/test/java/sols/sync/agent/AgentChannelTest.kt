package sols.sync.agent

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import sols.sync.agent.core.Approver
import sols.sync.agent.desktop.AgentChannel
import sols.sync.agent.desktop.DesktopProblem
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The phone's side of the connection against a small stand-in for the computer. */
class AgentChannelTest {
    private val received = LinkedBlockingQueue<JsonObject>()
    private val nobody = Approver { _, _ -> fail("should not be asked"); false }

    private fun next() = received.poll(5, TimeUnit.SECONDS) ?: error("nothing arrived")

    private fun connect(greeting: String? = HELLO, reply: Socket.(JsonObject) -> Unit = {}): AgentChannel {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.accept().use { s ->
                val lines = s.getInputStream().bufferedReader()
                runCatching {
                    received += Json.parseToJsonElement(lines.readLine()).jsonObject
                    s.say("""{"type":"auth_response","ok":true}""")
                    greeting?.let { s.say(it) }
                    while (true) Json.parseToJsonElement(lines.readLine() ?: break).jsonObject.let { received += it; s.reply(it) }
                }
            }
        }
        val socket = Socket("127.0.0.1", server.localPort).apply { soTimeout = 500 }
        return AgentChannel(socket.getInputStream(), socket.getOutputStream(), socket).apply {
            open("secret", "phone"); socket.soTimeout = 0; listen()
        }
    }

    private fun Socket.say(line: String) = getOutputStream().run { write((line + "\n").toByteArray()); flush() }
    private fun JsonObject.id() = getValue("id").jsonPrimitive.long
    private val none = JsonObject(emptyMap())

    @Test
    fun signsInAndGetsAnswersInAnyOrder() = runBlocking {
        val held = ArrayList<Long>()
        val channel = connect { m ->
            held += m.id()
            if (held.size == 2) held.reversed().forEach { say("""{"type":"result","id":$it,"ok":true,"text":"answer $it"}""") }
        }
        assertEquals("agent", next()["channel"]!!.jsonPrimitive.content)
        assertTrue(channel.hello.uiTree)
        val both = listOf(async { channel.call("a", none, nobody) }, async { channel.call("b", none, nobody) }).awaitAll()
        assertEquals(setOf("answer 1", "answer 2"), both.map { it.text }.toSet())
        channel.close()
    }

    @Test
    fun anOldComputerIsAskedToUpdate() {
        for (greeting in listOf(null, """{"type":"output","text":"$ "}""", """{"type":"hello","protocol":9}""")) {
            val e = assertThrows(DesktopProblem::class.java) { connect(greeting) }
            assertEquals(AgentChannel.UPDATE, e.message)
        }
    }

    @Test
    fun theAnswerCarriesTheNumberOfTheQuestion() = runBlocking {
        val channel = connect { m ->
            when (m["type"]!!.jsonPrimitive.content) {
                "call" -> say("""{"type":"needs_approval","id":${m.id()},"approval":"n-42","title":"Run a command","detail":"rm a"}""")
                "approve" -> say("""{"type":"result","id":${m.id()},"ok":false,"text":"Not run","data":{"reason":"refused"}}""")
            }
        }
        var asked = ""
        val reply = channel.call("run_command", none) { _, detail -> asked = detail; false }
        assertEquals("rm a", asked)
        assertEquals("refused", reply.reason)
        repeat(2) { next() }
        val answer = next()
        assertEquals("n-42", answer["approval"]!!.jsonPrimitive.content)
        assertFalse(answer["allow"]!!.jsonPrimitive.boolean)
        channel.close()
    }

    @Test
    fun aQuestionTheComputerTakesBackStopsWaiting() = runBlocking {
        val channel = connect { m ->
            say("""{"type":"needs_approval","id":${m.id()},"approval":"n","title":"","detail":""}""")
            say("""{"type":"result","id":${m.id()},"ok":false,"text":"Expired","data":{"reason":"cancelled"}}""")
        }
        assertEquals("Expired", withTimeout(3000) { channel.call("x", none) { _, _ -> awaitCancellation() } }.text)
        channel.close()
    }

    @Test
    fun progressLeavesTheQuestionOpen() = runBlocking {
        val channel = connect { m ->
            if (m["type"]!!.jsonPrimitive.content == "call") {
                say("""{"type":"needs_approval","id":${m.id()},"approval":"n","title":"","detail":""}""")
                say("""{"type":"progress","id":${m.id()},"text":"Still working"}""")
            } else {
                say("""{"type":"result","id":${m.id()},"ok":true,"text":"Done"}""")
            }
        }
        val reply = withTimeout(3000) { channel.call("x", none) { _, _ -> delay(300); true } }
        assertEquals("Done", reply.text)
        repeat(2) { next() }
        assertTrue(next()["allow"]!!.jsonPrimitive.boolean)
        channel.close()
    }

    @Test
    fun stoppingTellsTheComputer() = runBlocking {
        val channel = connect()
        next()
        val job = launch(Dispatchers.Default) { channel.call("run_command", none, nobody) }
        val id = next().id()
        job.cancelAndJoin()
        val cancel = next()
        assertEquals("cancel" to id, cancel["type"]!!.jsonPrimitive.content to cancel.id())
        channel.close()
    }

    @Test
    fun aLostConnectionEndsEveryCall() = runBlocking {
        val channel = connect { close() }
        val e = runCatching { withTimeout(3000) { channel.call("x", none, nobody) } }.exceptionOrNull()
        assertEquals(AgentChannel.LOST, e?.message)
        assertFalse(channel.isOpen)
        assertEquals(AgentChannel.LOST, runCatching { channel.call("x", none, nobody) }.exceptionOrNull()?.message)
    }

    private companion object {
        const val HELLO = """{"type":"hello","protocol":1,"os":"Ubuntu","tools":[],"ui_tree":true}"""
    }
}
