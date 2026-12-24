package sols.sync.agent

import sols.sync.agent.core.*

object Picture : ScreenImage

/** Answers from a script and remembers what it was asked. */
class FakeBrain(vararg steps: ToolCall?, var route: String = "WINDOW", var space: Int = 8000) : Brain {
    private val script = ArrayDeque(steps.toList())
    val decisions = ArrayList<DecisionRequest>()
    val written = ArrayList<String>()
    var tooLong = 0

    override suspend fun room(agent: Agent, picture: Boolean) = space
    override suspend fun decide(request: DecisionRequest): ToolCall? {
        decisions += request
        if (tooLong-- > 0) throw PromptTooLong()
        return if (script.isEmpty()) error("The model was asked once too often:\n${request.prompt}") else script.removeFirst()
    }
    override suspend fun write(prompt: String, image: ScreenImage?): String {
        written += prompt
        return if ("SHELL" in prompt) route else if (image != null) "A picture of cats" else "42 GB are free"
    }
}

class FakeDesktop(var elements: List<Element> = emptyList()) : Desktop {
    val calls = ArrayList<ToolCall>()
    var looks = 0
    var changed: Boolean? = true
    var picture: ScreenImage? = null
    var ask = setOf<Tool>()
    var fail: (ToolCall) -> ToolResult? = { null }

    override suspend fun connect() {}
    override val os = "Linux"
    override suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver): ToolResult {
        if (call.tool in ask && !approver.approve("Run a command", call.arg("command"))) return ToolResult(false, "Refused", refused = true)
        calls += call
        return fail(call) ?: ToolResult(true, if (call.tool.informs) "Avail 42G" else "ok")
    }
    override suspend fun observe(picture: Boolean): Observation {
        looks++
        return Observation("Files", "Home", elements, { _, _ -> "text" }, this.picture ?: Picture.takeIf { picture }, changed)
    }
}

fun call(tool: Tool, vararg args: Pair<String, String>) = ToolCall.of(tool, *args)
fun finish(say: String) = call(Tool.FINISH, "say" to say)
