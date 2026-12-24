package sols.sync.voice

/**
 * Reads plain instructions such as "open the calculator and click on 7" without the model.
 * Faster, and it does exactly what was said; anything less plain is left to Gemini Nano.
 */
object DirectSteps {
    /** One part of the request. [actions] is null when the model has to work it out. */
    data class Part(val text: String, val actions: List<AgentAction>?)

    private const val VERBS = "open|launch|start|click|double[ -]?click|right[ -]?click|tap|press|hit|type|write|enter|scroll|take|close|" +
        "search|go|name|rename|select|choose|find|save|copy|paste|play|show|tell|send|create|make|run|switch|move|drag"

    // Only split where a new instruction starts, so "type salt and pepper" stays whole.
    private val BETWEEN = Regex("\\s*(?:,\\s*(?:and\\s+)?(?:then\\s+)?|\\s+and\\s+then\\s+|\\s+and\\s+|\\s+then\\s+|[.;]\\s+(?:then\\s+)?)(?=(?:$VERBS)\\b)", RegexOption.IGNORE_CASE)
    private val POLITE = Regex("^(?:please|can you|could you)\\s+", RegexOption.IGNORE_CASE)

    fun plan(goal: String): List<Part> = goal.trim().replace(POLITE, "").split(BETWEEN)
        .map { it.trim() }.filter { it.isNotEmpty() }.map { Part(it, parse(it)) }

    private fun rx(pattern: String) = Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val MENU = rx("open (?:the |my )?(.{1,30}?) menu(?: (?:in|of) (?:the |my )?(.{2,40}?)(?: app| window)?)?")
    private val POINT = rx("(click|tap|hit|press|double[ -]?click|right[ -]?click)(?: on)?(?: the)? (.{1,60})")
    private val TYPE = rx("(?:type|write)(?: in)? (.+)")
    private val SCROLL = rx("scroll (up|down)(?: (?:a bit|a little|the page))?")

    internal fun parse(text: String): List<AgentAction>? {
        TYPE.matchEntire(text)?.let { m ->
            // "write an email to Sam" asks for content; "type an email" is rare enough to treat the same.
            val what = m.groupValues[1].trim().removeSurrounding("\"").removeSurrounding("“", "”")
            if (Regex("^(an?|the|some|my) ", RegexOption.IGNORE_CASE).containsMatchIn(what) || IN_PLACE.containsMatchIn(what)) return null
            return listOf(action("type_text", "text" to what))
        }
        val t = text.trimEnd('.', '!', '?', ' ')
        NAME_IT.matchEntire(t)?.let { return listOf(action("type_text", "text" to it.groupValues[1].trim())) }
        if (Route.onlyWantsScreenshot(t)) return listOf(action("screenshot"))
        SCROLL.matchEntire(t)?.let { return listOf(action("scroll", "direction" to it.groupValues[1].lowercase())) }
        MENU.matchEntire(t)?.let { m ->
            val click = action("click", "target" to m.groupValues[1], "where" to "menu")
            val app = m.groupValues[2]
            return if (app.isBlank()) listOf(click) else listOf(action("open_app", "name" to app), click)
        }
        if (Route.onlyOpensAnApp(t)) return listOf(action("open_app", "name" to Route.appName(t)))
        POINT.matchEntire(t)?.let { m ->
            val verb = m.groupValues[1].lowercase().replace(Regex("[ -]"), "")
            val (what, side) = splitPlace(m.groupValues[2].trim())
            // "click it" only means something together with what happened before.
            if (what.lowercase() in PRONOUNS) return null
            if (verb == "press" || verb == "hit") key(what)?.let { return listOf(action("press_key", "key" to it)) }
            val tool = when (verb) { "doubleclick" -> "double_click"; "rightclick" -> "right_click"; else -> "click" }
            // "Save button" reads "Save" on the screen.
            val label = what.replace(Regex("\\s+(button|link|tab|option)$", RegexOption.IGNORE_CASE), "")
            return listOf(action(tool, "target" to label, "where" to listOf(if (label == what) "" else what.removePrefix(label).trim(), side).filter { it.isNotEmpty() }.joinToString(" ")))
        }
        return null
    }

    private val NAME_IT = rx("(?:re)?name (?:it|this|the folder|the file)(?: as| to)? (.{1,60})")
    private val PRONOUNS = setOf("it", "this", "that", "here", "there", "them", "this one", "that one")
    private val PLACE = rx("(.+?)(?: icon)? (?:at|on|in|to) (?:the )?((?:top|bottom|upper|lower|middle|center)?[ -]?(?:left|right|top|bottom|center)(?: corner| side)?)")

    /** "new folder icon at right" → "new folder icon" and "right". */
    private fun splitPlace(what: String): Pair<String, String> {
        val m = PLACE.matchEntire(what) ?: return what to ""
        val side = m.groupValues[2]
        return what.dropLast(side.length).trim().replace(rx("(.+?) (?:at|on|in|to)(?: the)?"), "$1") to side
    }

    /** "type hello in the search box": the place has to be found first. */
    private val IN_PLACE = Regex("\\b(in|into|on) (the|my)\\b", RegexOption.IGNORE_CASE)

    private val NAMED_KEYS = mapOf(
        "enter" to "Enter", "return" to "Enter", "escape" to "Escape", "esc" to "Escape", "tab" to "Tab", "space" to "space",
        "backspace" to "BackSpace", "delete" to "Delete", "home" to "Home", "end" to "End", "up" to "Up", "down" to "Down",
        "left" to "Left", "right" to "Right", "page up" to "PageUp", "page down" to "PageDown",
    )
    private val MODIFIERS = mapOf("ctrl" to "ctrl", "control" to "ctrl", "alt" to "alt", "shift" to "shift", "super" to "super")

    private fun key(spoken: String): String? {
        val s = spoken.lowercase().replace(Regex("\\s+(key|arrow)$"), "")
        NAMED_KEYS[s]?.let { return it }
        val parts = s.split(Regex("\\s*\\+\\s*|\\s+(?:and\\s+)?")).filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val modifiers = parts.dropLast(1).map { MODIFIERS[it] ?: return null }
        val last = parts.last()
        val final = NAMED_KEYS[last] ?: last.takeIf { it.length == 1 || it.matches(Regex("f([1-9]|1[0-2])")) } ?: return null
        return (modifiers + final).joinToString("+")
    }

    private fun action(tool: String, vararg args: Pair<String, String>) =
        AgentAction(tool, args.filter { it.second.isNotBlank() }.toMap(), "")
}
