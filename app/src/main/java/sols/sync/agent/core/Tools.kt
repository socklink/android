package sols.sync.agent.core

/** Something an agent can do. The descriptions are written for the model. */
enum class Tool(val id: String, val help: String, val params: List<Param> = emptyList()) {
    OPEN_APP("open_app", "Start an installed app", listOf(Param("name", "App name, e.g. Files"))),
    LOOKUP(
        "lookup", "Read a fact about the computer",
        listOf(Param("topic", "What to read", options = listOf("disk", "memory", "battery", "date", "uptime", "network")))
    ),
    RUN_COMMAND("run_command", "Run one short shell command", listOf(Param("command", "The command, e.g. ls ~/Downloads"))),
    WINDOWS("windows", "List the open windows"),
    CLICK(
        "click", "Click something on the screen",
        listOf(
            Param("element", "Its number in the ELEMENTS list", number = true, required = false),
            Param("target", "Only when it has no number: its exact text or a short description", required = false),
            Param("where", "With target: roughly where, e.g. top right", required = false),
            Param("kind", "left unless told otherwise", required = false, options = listOf("left", "double", "right")),
        )
    ),
    TYPE_TEXT(
        "type_text", "Type text into a field",
        listOf(
            Param("text", "The text"),
            Param("element", "The field's number; leave out for the focused field", number = true, required = false),
        )
    ),
    PRESS_KEY("press_key", "Press a key such as Enter, Escape, Tab, Down, ctrl+l or alt+F4", listOf(Param("key", "The key"))),
    SCROLL(
        "scroll", "Scroll the window",
        listOf(Param("direction", "up or down", options = listOf("up", "down")), Param("amount", "1 to 30", number = true, required = false))
    ),
    DRAG("drag", "Drag from one thing to another", listOf(Param("from", "Text or description"), Param("to", "Text or description"))),
    LOOK("look", "Show the screen to the user"),
    FINISH("finish", "The goal is reached", listOf(Param("say", "The result or the answer, in one short sentence"))),
    ASK_USER("ask_user", "Only when the goal can't be understood", listOf(Param("question", "The question")));

    /** Changes what is on the screen, so the agent has to look again. */
    val changesScreen get() = this in setOf(OPEN_APP, CLICK, TYPE_TEXT, PRESS_KEY, SCROLL, DRAG)

    /** Its output is information, possibly the answer itself. */
    val informs get() = this in setOf(LOOKUP, RUN_COMMAND, WINDOWS)

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id.trim() }
    }
}

class Param(
    val name: String,
    val help: String,
    val number: Boolean = false,
    val required: Boolean = true,
    val options: List<String> = emptyList(),
)

/** One step chosen by a model or a reflex. */
data class ToolCall(val tool: Tool, val args: Map<String, String> = emptyMap()) {

    fun arg(name: String): String = args[name].orEmpty()
    val element: Int? get() = args["element"]?.toDoubleOrNull()?.toInt()

    /** Null when the call can be made, else what is missing. */
    fun problem(): String? {
        tool.params.firstOrNull { it.required && arg(it.name).isBlank() }?.let { return "${tool.id} needs ${it.name}" }
        for (p in tool.params) {
            val value = args[p.name] ?: continue
            if (p.number && value.toDoubleOrNull() == null) return "${p.name} must be a number"
            if (p.options.isNotEmpty() && value !in p.options) return "${p.name} must be one of ${p.options.joinToString()}"
        }
        if (tool == Tool.CLICK && element == null && arg("target").isBlank()) return "click needs element or target"
        return null
    }

    /** What the user reads while it happens. [seen] turns element numbers into names. */
    fun title(seen: Observation? = null): String = when (tool) {
        Tool.OPEN_APP -> "Opening ${arg("name")}"
        Tool.LOOKUP -> "Checking ${if (arg("topic") == "date") "the date" else arg("topic")}"
        Tool.RUN_COMMAND -> "Running ${arg("command").take(80)}"
        Tool.WINDOWS -> "Looking at the open windows"
        Tool.CLICK -> when (arg("kind")) {
            "double" -> "Double-clicking "
            "right" -> "Right-clicking "
            else -> "Clicking "
        } + place(seen)
        Tool.TYPE_TEXT -> "Typing “${arg("text").take(60)}”"
        Tool.PRESS_KEY -> "Pressing ${arg("key")}"
        Tool.SCROLL -> "Scrolling ${arg("direction")}"
        Tool.DRAG -> "Dragging ${arg("from")} to ${arg("to")}"
        Tool.LOOK -> "Looking at the screen"
        Tool.FINISH, Tool.ASK_USER -> tool.id
    }

    /** The same once it has worked, for the caption and the reply. */
    fun done(seen: Observation? = null): String = when (tool) {
        Tool.OPEN_APP -> "Opened ${arg("name")}"
        Tool.LOOKUP -> "Checked ${if (arg("topic") == "date") "the date" else arg("topic")}"
        Tool.RUN_COMMAND -> "Ran ${arg("command").take(80)}"
        Tool.WINDOWS -> "Looked at the open windows"
        Tool.CLICK -> when (arg("kind")) {
            "double" -> "Double-clicked "
            "right" -> "Right-clicked "
            else -> "Clicked "
        } + place(seen)
        Tool.TYPE_TEXT -> "Typed “${arg("text").take(60)}”"
        Tool.PRESS_KEY -> "Pressed ${arg("key")}"
        Tool.SCROLL -> "Scrolled ${arg("direction")}"
        Tool.DRAG -> "Dragged ${arg("from")} to ${arg("to")}"
        Tool.LOOK -> "Looked at the screen"
        Tool.FINISH, Tool.ASK_USER -> tool.id
    }

    private fun place(seen: Observation?): String {
        val e = element ?: return arg("target")
        val found = seen?.elements?.firstOrNull { it.id == e } ?: return "item $e"
        return found.name.take(60).ifBlank { "the ${found.role}" }
    }

    companion object {
        fun of(tool: Tool, vararg args: Pair<String, String>) = ToolCall(tool, args.filter { it.second.isNotBlank() }.toMap())
    }
}
