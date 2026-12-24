package sols.sync.agent.core

/** What can be told from the words of a request alone, without a model. */
object Wording {
    fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** The words of [s] that say something, normalized. */
    fun words(s: String): Set<String> = s.split(Regex("\\W+")).map(::normalize).filter { it.length > 2 }.toSet()

    private val OPENS_APP = Regex("(please |can you |could you )?(open|launch|start|run)( up)? .+", RegexOption.IGNORE_CASE)
    private val MORE_TO_DO = Regex("[,;.\\n]\\s*\\S|\\b(and|then|with|in|on|to|after|menu|tab|file|folder|page)\\b", RegexOption.IGNORE_CASE)

    /** True for "open VS Code"; false when the request asks for anything beyond that. */
    fun onlyOpensAnApp(goal: String): Boolean =
        goal.trim().let { OPENS_APP.matches(it) && !MORE_TO_DO.containsMatchIn(it) }

    private val SCREENSHOT = Regex(
        "(please |can you |could you )?(take|grab|get|send|show)( me)?( a| the| my)? (screenshot|screen shot|screen)( of (my|the) (screen|computer|desktop|pc))?( please)?[.!?]*",
        RegexOption.IGNORE_CASE
    )

    fun onlyWantsScreenshot(goal: String): Boolean = SCREENSHOT.matches(goal.trim())

    /** "vs code" from "please open VS Code." */
    fun appName(goal: String): String =
        goal.trim().replace(Regex("^(please |can you |could you )?(open|launch|start|run)( up)? (the |my )?", RegexOption.IGNORE_CASE), "")
            .trimEnd('.', '!', '?', ' ').replace(Regex("\\s+(app|application|please)$", RegexOption.IGNORE_CASE), "")

    private val REQUEST = Regex(
        "(please |can you |could you )?(open|launch|start|run|create|make|delete|remove|find|show|list|search|click|tap|press|" +
            "type|write|scroll|take|close|play|stop|turn|set|mute|lock|go|how|what|which|who|when|where|why|is|are)\\b.*\\s\\S.*",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    /** Whether [message] stands on its own rather than answering the agent's question. */
    fun isNewRequest(message: String): Boolean = REQUEST.matches(message.trim())

    private val QUESTION = Regex("(please )?(how|what|which|who|when|where|is|are|does|do)\\b.*", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val REFERS_BACK = Regex("\\b(this|here|it|that|these|those|there)\\b", RegexOption.IGNORE_CASE)
    private val SHELL_WORDS = Regex("\\b(terminal|command|shell)\\b", RegexOption.IGNORE_CASE)

    /** Whether a message goes on with the window in use, as "in this, create a folder" does. */
    fun staysInWindow(message: String): Boolean =
        !SHELL_WORDS.containsMatchIn(message) && (REFERS_BACK.containsMatchIn(message) || !QUESTION.matches(message.trim()))

    /** The goal once the user has answered a question about it. */
    fun withAnswer(goal: String, answer: String): String =
        if (onlyOpensAnApp(goal)) "open $answer" else "$goal\nThe user added: $answer"

    private val UI_WORDS = Regex(
        "\\b(click|tap|press|scroll|drag|menu|button|popup|pop-up|dialog|checkbox|tab|type|screenshot|on (my|the) screen)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LOOKUPS = listOf(
        "disk" to Regex("\\b(disk|storage|drive) (space|usage)\\b|\\b(free|enough|much) (disk|storage|space)\\b", RegexOption.IGNORE_CASE),
        "memory" to Regex("\\b(memory|ram)\\b.*\\b(free|used|left|available|have)\\b|\\b(free|much) (memory|ram)\\b", RegexOption.IGNORE_CASE),
        "battery" to Regex("\\bbattery\\b", RegexOption.IGNORE_CASE),
        "uptime" to Regex("\\buptime\\b|how long .*\\b(been on|running)\\b", RegexOption.IGNORE_CASE),
        "network" to Regex("\\bip address\\b", RegexOption.IGNORE_CASE),
    )

    /** The fact a plain question asks for, as "how much disk space is left?" asks for the disk. */
    fun lookup(goal: String): String? =
        if (!QUESTION.matches(goal.trim())) null else LOOKUPS.firstOrNull { it.second.containsMatchIn(goal) }?.first

    /** Whether the wording alone says that a window has to be used. */
    fun needsScreen(goal: String): Boolean = UI_WORDS.containsMatchIn(goal)

    /** Whether the user is asking about what is on the screen. */
    fun asksAboutScreen(goal: String): Boolean =
        QUESTION.matches(goal.trim()) && Regex("\\bon (my|the) (screen|display)\\b", RegexOption.IGNORE_CASE).containsMatchIn(goal)
}
