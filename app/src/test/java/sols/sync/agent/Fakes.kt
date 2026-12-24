package sols.sync.agent

import sols.sync.agent.core.*

object Picture : ScreenImage

/** Answers as told and remembers what it was asked. */
class FakeBrain(vararg plans: String) : Brain {
    private val plans = ArrayDeque(plans.toList())
    val questions = ArrayList<Question>()
    val written = ArrayList<String>()

    /** The text of the option that is chosen, or null for none of them. */
    var choose: (Question) -> String? = { null }
    var judge: (String) -> Double = { 0.9 }
    var says = "42 GB are free"

    override suspend fun weigh(question: Question): List<Double> {
        questions += question
        val wanted = if ("trying to do" in question.ask) question.options.first().takeIf { judge(question.evidence) > 0.5 } else choose(question)
        return question.options.map { if (wanted != null && wanted in it) 0.8 else 0.01 }
    }
    override suspend fun judge(evidence: String, statement: String) = judge(evidence)
    override suspend fun write(prompt: String, image: ScreenImage?, careful: Boolean): String {
        written += prompt
        return when {
            image != null -> "A picture of cats"
            "commands for a computer" in prompt -> plans.removeFirstOrNull() ?: error("The model was asked for one plan too many:\n$prompt")
            "shell command" in prompt -> plans.removeFirstOrNull() ?: "ls"
            else -> says
        }
    }
}

/** A window that never changes by itself; says yes to everything. */
open class FakeDesktop(var elements: List<Element> = emptyList()) : Desktop {
    val calls = ArrayList<ToolCall>()
    var looks = 0
    var app = "Notes"
    var changed: Boolean? = true
    var picture: ScreenImage? = null
    var ask = setOf<Tool>()
    var fail: (ToolCall) -> ToolResult? = { null }
    var spot: (String, Boolean) -> Spot? = { _, _ -> null }

    override suspend fun connect() {}
    override val os = "Linux"
    override var offers = setOf("open", "find_files", "volume", "media")
    override suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver): ToolResult {
        if (call.tool in ask && !approver.approve("Run a command", call.arg("command"))) return ToolResult(false, "Refused", refused = true)
        calls += call
        fail(call)?.let { return it }
        react(call, seen)
        return ToolResult(true, if (call.tool.informs) "Avail 42G" else if (call.tool == Tool.OPEN_APP) "Opened ${call.arg("name")}" else "ok")
    }

    /** What the screen does about it. By default a window opens and a title counts the rest. */
    open fun react(call: ToolCall, seen: Observation?) {
        if (call.tool == Tool.OPEN_APP) app = call.arg("name") else if (call.tool == Tool.TYPE_TEXT) typed += call.arg("text")
        if (changed != false) count++
    }
    var typed = ""
    private var count = 0

    override suspend fun observe(picture: Boolean): Observation {
        looks++
        return Observation(app, "$count $typed", elements, { _, _ -> "text" }, this.picture ?: Picture.takeIf { picture }, changed)
    }
    override suspend fun point(target: String, where: String, guess: Boolean) = spot(target, guess)
}

/**
 * A computer with a file manager, a calculator and a settings app that behave like the real ones:
 * windows take a while, folders open on a double click, and some menus only show in a picture.
 */
class SimDesktop : Desktop {
    val files = sortedMapOf("" to sortedSetOf("Documents/", "Downloads/"), "Documents" to sortedSetOf("notes.txt", "report.txt"), "Downloads" to sortedSetOf("photo.txt"))
    var app = ""
    private var next = ""
    private var delayLooks = 0
    var folder = ""
    var selected: String? = null
    var opened: String? = null
    private var removed: String? = null
    /** new, rename or menu */
    var dialog = ""
    var field = ""
    private var marked = false
    var calc = ""
    var mode = "Basic"
    var page = "Wi-Fi"

    /** Pressing a page only highlights another row, as seen with GNOME's settings. */
    var rowsMiss = false
    private var highlighted: String? = null
    var dark = false
    val log = ArrayList<String>()
    override var offers = emptySet<String>()
    /** The menu isn't among the elements, as with GNOME's calculator. */
    var menuInPictureOnly = true
    var doubleClickWorks = true
    private var shown: List<Element> = emptyList()

    override val os = "Linux"
    override suspend fun connect() {}

    private fun names(): List<Triple<String, String, String>> = when (app) {
        "Files" -> files.getValue(folder).map { Triple("cell", if (it.endsWith("/")) it.dropLast(1) + ". Folder" else "$it. File", if (it == selected) "selected" else "") } +
            listOfNotNull(removed?.let { Triple("label", "“$it” moved to trash", "") }) + listOf(Triple("button", "Back", ""), Triple("toggle button", "Main Menu", "off"), Triple("list item", "Open Trash", ""), Triple("list item", "Open Personal Folder", "selected")) +
            when (dialog) {
                "new" -> listOf(Triple("text field", "Folder Name", field), Triple(if (field.isEmpty()) "off" else "button", "Create", ""), Triple("label", "New Folder", ""))
                "rename" -> listOf(Triple("text field", "New Filename", field), Triple("button", "Rename", ""))
                else -> emptyList()
            }
        "gnome-calculator" -> listOf(Triple("text field", "", calc)) + "7 8 9 × + =".split(' ').map { Triple("button", it, "") } +
            listOf(Triple("toggle button", if (dialog == "menu") "$mode $mode" else mode, if (dialog == "menu") "on" else "off"), Triple("toggle button", "Main Menu", "off")) +
            if (dialog == "menu" && !menuInPictureOnly) listOf(Triple("list item", "Basic", ""), Triple("list item", "Scientific", "")) else emptyList()
        "Settings" -> listOf("Wi-Fi", "Sound", "Appearance").map { Triple("button", it, if (it == (highlighted ?: page)) "selected" else "") } +
            if (page == "Appearance") listOf(Triple("switch", "Dark Style", if (dark) "on" else "off")) else emptyList()
        else -> emptyList()
    }

    override suspend fun observe(picture: Boolean): Observation {
        if (delayLooks > 0 && --delayLooks == 0) app = next
        if (app.isEmpty()) { shown = emptyList(); return Observation() }
        shown = names().mapIndexed { i, (role, name, value) ->
            Element(i + 1, if (role == "off") "button" else role, name, value, focused = role == "text field", enabled = role != "off")
        }
        val title = when (app) { "Files" -> opened ?: folder.ifEmpty { "Home" }; "gnome-calculator" -> "Calculator"; else -> app }
        return Observation(app, title, shown, image = Picture.takeIf { picture })
    }

    /** What the mode is called here; it is only written in the picture. */
    var scientific = "Scientific"
    override val labels get() = if (app == "gnome-calculator" && dialog == "menu") listOf("Basic Ctrl+Alt+B" to Spot(5, 1), "$scientific Ctrl+Alt+A" to Spot(5, 5), "Keyboard" to Spot(5, 9)) else emptyList()

    override suspend fun point(target: String, where: String, guess: Boolean): Spot? =
        if (app == "Settings") names().firstOrNull { it.second.equals(target, ignoreCase = true) }?.let { Spot(1, 1) } else labels.firstOrNull { it.first.lowercase().startsWith(target.lowercase()) }?.second

    override suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver): ToolResult {
        val name = shown.firstOrNull { it.id == call.element }?.name
        log += listOf(call.tool.id, name ?: "", call.arg("name") + call.arg("text") + call.arg("key"), call.arg("kind")).filter { it.isNotEmpty() }.joinToString(" ")
        when (call.tool) {
            Tool.OPEN_APP -> {
                next = when (call.arg("name").lowercase()) { "files" -> "Files"; "calculator" -> "gnome-calculator"; "settings" -> "Settings"; else -> return ToolResult(false, "No installed app is called ${call.arg("name")}", listOf("Files", "Calculator", "Settings")) }
                delayLooks = 6
                return ToolResult(true, "Opened ${call.arg("name")}")
            }
            Tool.TYPE_TEXT -> if (app == "gnome-calculator") calc += call.arg("text") else field = if (marked || call.element != null) call.arg("text") else field + call.arg("text")
            Tool.PRESS_KEY -> key(call.arg("key"))
            Tool.CLICK -> if (app == "Settings" && rowsMiss && name in setOf("Sound", "Appearance")) highlighted = "Wi-Fi".takeIf { page != it } ?: "Sound" else press(name ?: if (app == "Settings") call.arg("target").also { highlighted = null } else if (call.arg("y") == "5") "Scientific" else call.arg("target"), call.arg("kind") == "double")
            Tool.SCROLL -> {}
            else -> return ToolResult(false, "not here")
        }
        return ToolResult(true, "ok")
    }

    private fun key(k: String) {
        marked = k == "ctrl+a"
        when {
            app == "gnome-calculator" && k == "Escape" -> { calc = ""; dialog = "" }
            k == "Escape" -> dialog = ""
            app != "Files" -> {}
            k == "ctrl+shift+n" -> { dialog = "new"; field = "" }
            k == "F2" && selected != null -> { dialog = "rename"; field = selected!!; marked = true }
            k == "Delete" -> selected?.let { files.getValue(folder) -= it; removed = it; selected = null }
            k == "alt+Home" -> folder = ""
            k == "Enter" && selected != null -> open(selected!!)
        }
    }

    private fun open(item: String) { if (item.endsWith("/")) { folder = item.dropLast(1); selected = null } else opened = item }

    private fun press(name: String, double: Boolean) {
        val item = name.removeSuffix(". File").replace(". Folder", "/")
        when {
            app == "Files" && item in files.getValue(folder) -> { selected = item; if (double && doubleClickWorks) open(item) }
            name == "Create" -> { files.getValue(folder) += "$field/"; dialog = "" }
            name == "Rename" -> { files.getValue(folder).let { it -= selected!!; it += field }; selected = null; dialog = "" }
            name == "=" -> calc = Sums.read(calc)?.result ?: calc
            name in setOf("7", "8", "9", "+") -> calc += name
            app == "gnome-calculator" && Names.shown(name) == mode -> dialog = if (dialog == "menu") "" else "menu"
            name == "Scientific" -> { mode = "Scientific"; dialog = "" }
            app == "Settings" && name == "Dark Style" -> dark = !dark
            app == "Settings" -> page = name
        }
    }
}

fun call(tool: Tool, vararg args: Pair<String, String>) = ToolCall.of(tool, *args)
