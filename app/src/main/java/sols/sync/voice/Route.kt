package sols.sync.voice

/** How a task is carried out. Decided once up front, so each prompt only lists the tools it needs. */
enum class Route(val title: String) {
    /** Commands and launching apps. No screenshots, so it is faster and can't miss a click. */
    TERMINAL("Using the terminal"),

    /** Looking at screenshots, clicking and typing. */
    SCREEN("Using the screen");

    val other: Route get() = if (this == TERMINAL) SCREEN else TERMINAL

    /** Whether [tool] belongs to this route. */
    fun offers(tool: String): Boolean = when (tool) {
        "open_app", "done", "ask" -> true
        "command", "get_info", "get_windows" -> this == TERMINAL
        else -> this == SCREEN
    }

    companion object {
        fun prompt(goal: String) = """
Can this computer task be done with a shell command or by starting a program, or must someone look at a window and use the mouse or keyboard? Reply with one word: SHELL or WINDOW.

Task: how much memory is free → SHELL
Task: search for cats in Chrome → WINDOW
Task: turn the volume up → SHELL
Task: click the blue button → WINDOW
Task: make a folder called Trips → SHELL
Task: send a message to Sam → WINDOW
Task: what is today's date → SHELL
Task: shut down the computer → SHELL
Task: ${goal.take(400).replace('\n', ' ')} →""".trim()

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

        /** The route when the wording settles it, so the model isn't asked. */
        fun obvious(goal: String): Route? = when {
            onlyOpensAnApp(goal) -> TERMINAL
            UI_WORDS.containsMatchIn(goal) -> SCREEN
            else -> null
        }

        /** Null when the reply names neither route, or both. */
        fun parse(reply: String): Route? {
            val shell = reply.contains("SHELL", ignoreCase = true)
            val window = reply.contains("WINDOW", ignoreCase = true)
            return if (shell == window) null else if (shell) TERMINAL else SCREEN
        }
    }
}
