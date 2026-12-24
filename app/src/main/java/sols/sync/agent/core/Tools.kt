package sols.sync.agent.core

/** Something the computer can do for the agent. */
enum class Tool(val id: String) {
    OPEN_APP("open_app"),
    /** A file, folder or web address, with its usual app. */
    OPEN("open"),
    FIND_FILES("find_files"),
    LOOKUP("lookup"),
    RUN_COMMAND("run_command"),
    WINDOWS("windows"),
    VOLUME("volume"),
    MEDIA("media"),
    CLICK("click"),
    TYPE_TEXT("type_text"),
    PRESS_KEY("press_key"),
    SCROLL("scroll"),
    DRAG("drag"),
    LOOK("look");

    /** Changes what is on the screen, so it has to be looked at again. */
    val changesScreen get() = this in setOf(OPEN_APP, OPEN, CLICK, TYPE_TEXT, PRESS_KEY, SCROLL, DRAG)

    /** Its output is information, possibly the answer itself. */
    val informs get() = this in setOf(LOOKUP, RUN_COMMAND, WINDOWS, FIND_FILES, VOLUME, MEDIA)
}

/** One thing done on the computer. */
data class ToolCall(val tool: Tool, val args: Map<String, String> = emptyMap()) {

    fun arg(name: String): String = args[name].orEmpty()
    val element: Int? get() = args["element"]?.toIntOrNull()

    /** What the user reads while it happens. [seen] turns element numbers into names. */
    fun title(seen: Observation? = null): String = when (tool) {
        Tool.OPEN_APP -> "Opening ${arg("name")}"
        Tool.OPEN -> "Opening ${shownPlace()}"
        Tool.FIND_FILES -> "Looking for ${arg("name")}"
        Tool.LOOKUP -> "Checking ${fact()}"
        Tool.RUN_COMMAND -> "Running ${arg("command").take(80)}"
        Tool.WINDOWS -> "Looking at the open windows"
        Tool.VOLUME -> "Changing the volume"
        Tool.MEDIA -> "Controlling the player"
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
    }

    /** The same once it has worked, for the caption and the reply. */
    fun done(seen: Observation? = null): String = when (tool) {
        Tool.OPEN_APP -> "Opened ${arg("name")}"
        Tool.OPEN -> "Opened ${shownPlace()}"
        Tool.FIND_FILES -> "Looked for ${arg("name")}"
        Tool.LOOKUP -> "Checked ${fact()}"
        Tool.RUN_COMMAND -> "Ran ${arg("command").take(80)}"
        Tool.WINDOWS -> "Looked at the open windows"
        Tool.VOLUME -> "Changed the volume"
        Tool.MEDIA -> "Controlled the player"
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
    }

    private fun fact() = if (arg("topic") == "date") "the date" else arg("topic")
    private fun shownPlace() = arg("target").removePrefix("https://").removePrefix("~/").substringBefore("?").trimEnd('/').take(60)

    private fun place(seen: Observation?): String {
        val e = element ?: return arg("target")
        val found = seen?.elements?.firstOrNull { it.id == e } ?: return arg("target").ifBlank { "item $e" }
        return Names.shown(found.name).take(60).ifBlank { "the ${found.role}" }
    }

    companion object {
        fun of(tool: Tool, vararg args: Pair<String, String>) = ToolCall(tool, args.filter { it.second.isNotBlank() }.toMap())
    }
}
