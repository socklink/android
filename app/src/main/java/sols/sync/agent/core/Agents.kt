package sols.sync.agent.core

/** A moment in a task and the right next step, shown to the model as an example. */
class Example(val goal: String, val done: String, val next: ToolCall)

/** An agent is only data: what it is told and what it may do. [AgentLoop] runs all of them. */
class Agent(
    val name: String,
    val instructions: String,
    val tools: List<Tool>,
    val examples: List<Example>,
    /** Whether it gets to see the screen. */
    val sees: Boolean,
)

object Agents {
    private const val COMMON =
        "You control a computer for the user, one step at a time. Choose exactly one tool for the next step. " +
            "Do only what the GOAL asks, then finish. If a step failed or changed nothing, try a different way."

    /** Questions and tasks that need no look at a window. */
    val SYSTEM = Agent(
        name = "system",
        instructions = "$COMMON To start an app use open_app; if it wasn't found, use the closest name from the installed list. " +
            "For facts about the computer use lookup. Otherwise use one short command that finishes by itself. " +
            "Never delete or overwrite files, and never install or remove software, unless the GOAL says so.",
        tools = listOf(Tool.OPEN_APP, Tool.LOOKUP, Tool.RUN_COMMAND, Tool.WINDOWS, Tool.FINISH, Tool.ASK_USER),
        examples = listOf(
            Example("how many files are in my Downloads?", "(none)", ToolCall.of(Tool.RUN_COMMAND, "command" to "ls ~/Downloads | wc -l")),
            Example("how many files are in my Downloads?", "1. Ran ls ~/Downloads | wc -l → 42", ToolCall.of(Tool.FINISH, "say" to "There are 42 files in Downloads")),
        ),
        sees = false,
    )

    /** Works inside a window. */
    val SCREEN = Agent(
        name = "screen",
        instructions = "$COMMON To start an app use open_app. Click only things you can see. " +
            "Things in the ELEMENTS list have a number: use it. Click a field before typing in it.",
        tools = listOf(
            Tool.OPEN_APP, Tool.CLICK, Tool.TYPE_TEXT, Tool.PRESS_KEY, Tool.SCROLL, Tool.DRAG, Tool.LOOK, Tool.FINISH, Tool.ASK_USER
        ),
        examples = listOf(
            Example("search cats in chrome", "1. Opened Chrome → ok", ToolCall.of(Tool.PRESS_KEY, "key" to "ctrl+l")),
            Example("create a folder named Trips here. ELEMENTS has [7] button \"New Folder\"", "(none)", ToolCall.of(Tool.CLICK, "element" to "7")),
            Example("create a folder named Trips here", "1. Clicked New Folder → ok", ToolCall.of(Tool.TYPE_TEXT, "text" to "Trips")),
        ),
        sees = true,
    )
}
