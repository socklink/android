package sols.sync.agent.core

import kotlin.math.abs

/** What a step is about, in the words of the user or the model. */
data class Target(
    val words: String,
    /** Roughly where, e.g. "top right"; only a picture can tell. */
    val where: String = "",
    /** It gets opened like a file or folder, not only pressed. */
    val opens: Boolean = false,
    /** Acting on the wrong thing would do harm, so nothing is guessed. */
    val exact: Boolean = false,
    /** It may be behind a menu or on another page, which can be opened to find it. */
    val explore: Boolean = false,
    /** "on" or "off", for a switch. */
    val state: String = "",
)

/** How names on a screen are compared with words. */
object Names {
    private val SYMBOLS = mapOf(
        "+" to "plus", "-" to "minus", "−" to "minus", "–" to "minus", "×" to "times", "*" to "times", "÷" to "divide", "/" to "divide",
        "=" to "equals", "%" to "percent", "." to "point", "," to "comma", "√" to "root", "π" to "pi", "^" to "power",
        "multiply" to "times", "multiplied" to "times", "multiplication" to "times", "divided" to "divide", "division" to "divide",
        "subtract" to "minus", "equal" to "equals", "dot" to "point", "decimal" to "point",
        "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
    )

    private val SAME = listOf(
        setOf("settings", "preferences", "options", "prefs"), setOf("delete", "remove", "erase"), setOf("trash", "bin"), setOf("search", "find"),
        setOf("main", "primary", "hamburger", "application"), setOf("picture", "photo", "image", "pictures", "photos", "images"),
        setOf("folder", "directory"), setOf("close", "quit", "exit", "dismiss"), setOf("ok", "okay", "confirm", "accept"),
        setOf("new", "create", "add"), setOf("next", "forward", "continue"), setOf("previous", "back"), setOf("login", "signin"),
        setOf("colour", "color"), setOf("home", "personal"), setOf("movies", "videos", "video"), setOf("about", "info"),
    )

    /** Words that say what kind of thing is meant and are rarely part of its name, with the roles they fit. */
    private val KINDS = mapOf(
        "button" to setOf("button", "toggle button", "menu button"), "icon" to setOf("button", "toggle button", "icon"),
        "link" to setOf("link"), "tab" to setOf("tab", "list item"), "menu" to setOf("menu", "menu button", "menu item", "toggle button"),
        "checkbox" to setOf("check box", "switch"), "switch" to setOf("switch", "toggle button", "check box"),
        "toggle" to setOf("switch", "toggle button", "check box"), "field" to setOf("text field", "password field"),
        "box" to setOf("text field", "check box", "combo box"), "bar" to setOf("text field"), "option" to emptySet(), "item" to emptySet(),
        "entry" to emptySet(), "section" to emptySet(), "page" to emptySet(), "mode" to emptySet(), "view" to emptySet(), "key" to emptySet(),
        "sign" to emptySet(), "symbol" to emptySet(), "folder" to emptySet(), "file" to emptySet(), "app" to emptySet(), "setting" to emptySet(),
        "document" to emptySet(), "conversation" to emptySet(), "chat" to emptySet(),
    )
    private val FILLER = setOf("its", "their", "the", "a", "an", "my", "on", "to", "of", "called", "named", "this", "that", "please", "by")

    /** File managers say what an item is after its name: "Documents. Folder". */
    private val ITEM_KIND = Regex("\\. (Folder|File|Link|Drive)$")

    /** A name as a person would say it: "Home Home" is "Home", "Documents. Folder" is "Documents". */
    fun shown(name: String): String {
        val plain = name.replace(Regex("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]"), "").trim().replace(ITEM_KIND, "")
        val half = plain.length / 2
        return if (plain.length % 2 == 1 && plain[half].isWhitespace() && plain.take(half) == plain.drop(half + 1)) plain.take(half) else plain
    }

    fun words(s: String): List<String> {
        val plain = shown(s).lowercase().trim()
        SYMBOLS[plain]?.let { return listOf(it) }
        val found = plain.split(Regex("[^\\p{L}\\p{N}+×÷=%√π−*]+")).filter { it.isNotEmpty() }
        return if (found.size == 1) listOf(SYMBOLS[found[0]] ?: found[0]) else found
    }

    /** [said] without the words for the kind of thing it is: "scientific mode" is written "Scientific". */
    fun core(said: String): String = said.trim().split(Regex("\\s+")).filter { it.lowercase() !in KINDS && it.lowercase() !in FILLER }.joinToString(" ")

    fun squash(s: String) = shown(s).lowercase().filter { it.isLetterOrDigit() }

    /** How well [name] fits what was [said], 0 to 1. */
    fun fit(said: String, name: String): Double {
        if (name.isBlank()) return 0.0
        val a = squash(said)
        if (a.isNotEmpty() && a == squash(name)) return 1.0
        val all = words(said).filter { it !in FILLER }.ifEmpty { words(said) }
        val n = words(name)
        if (all.isEmpty() || n.isEmpty()) return 0.0
        val core = all.filter { it !in KINDS }
        return maxOf(compare(all, n), if (core.isEmpty() || core.size == all.size) 0.0 else 0.98 * compare(core.map { SYMBOLS[it].takeIf { core.size == 1 } ?: it }, n))
    }

    private fun compare(said: List<String>, name: List<String>): Double {
        if (said == name) return 1.0
        val covered = said.sumOf { w -> name.maxOf { same(w, it) } } / said.size
        if (covered < 0.6) return 0.0
        val used = name.sumOf { n -> said.maxOf { same(it, n) } } / name.size
        val inOrder = if (name.take(said.size) == said) 0.02 else 0.0
        return minOf(0.99, 0.75 * covered + 0.25 * used + inOrder)
    }

    private fun same(a: String, b: String): Double = when {
        a == b -> 1.0
        SAME.any { a in it && b in it } -> 0.9
        minOf(a.length, b.length) >= 4 && (a.startsWith(b) || b.startsWith(a)) && abs(a.length - b.length) <= 3 -> 0.85
        minOf(a.length, b.length) >= 5 && oneEdit(a, b) -> 0.8
        else -> 0.0
    }

    private fun oneEdit(a: String, b: String): Boolean {
        if (abs(a.length - b.length) > 1) return false
        val prefix = a.commonPrefixWith(b).length
        val suffix = a.drop(prefix).commonSuffixWith(b.drop(prefix)).length
        return maxOf(a.length, b.length) - prefix - suffix <= 1
    }

    /** The roles that go with a word like "button" in [said]; empty when it names none. */
    fun roles(said: String): Set<String> = words(said).lastOrNull()?.let { KINDS[it] }.orEmpty()
}

/** Finds what the words of a step mean on the screen. No model: this is quick, and it can say "not here". */
object Grounding {
    sealed interface Found {
        data class Sure(val element: Element) : Found
        /** Several could be meant, best first. */
        data class Unsure(val elements: List<Element>) : Found
        data object Nothing : Found
    }

    private const val GOOD = 0.78
    private const val EXACT = 0.86
    private const val POSSIBLE = 0.55
    private const val CLEAR = 0.06
    private val NTH = Regex("(?:the )?(first|second|third|fourth|fifth|last) (.+)", RegexOption.IGNORE_CASE)

    fun find(target: Target, elements: List<Element>): Found {
        NTH.matchEntire(target.words.trim())?.let { m ->
            val alike = rank(m.groupValues[2], elements).let { all -> all.filter { it.second >= all.first().second - CLEAR && it.second >= POSSIBLE } }
                .map { it.first }.sortedBy { it.id }
            val at = listOf("first", "second", "third", "fourth", "fifth").indexOf(m.groupValues[1].lowercase())
            (if (at < 0) alike.lastOrNull() else alike.getOrNull(at))?.takeIf { alike.size > 1 }?.let { return Found.Sure(it) }
        }
        val ranked = rank(target.words, elements).filter { it.second >= POSSIBLE }
        val (best, score) = ranked.firstOrNull() ?: return Found.Nothing
        val rival = ranked.firstOrNull { Names.squash(it.first.name) != Names.squash(best.name) }
        val clear = rival == null || score - rival.second > CLEAR || score > 0.99
        return if (score >= (if (target.exact) EXACT else GOOD) && clear) Found.Sure(best)
        else Found.Unsure(ranked.map { it.first }.distinctBy { Names.squash(it.name) }.take(8))
    }

    /** All elements that fit [said] at all, best first; of equals the first on the screen, which is on top. */
    private fun rank(said: String, elements: List<Element>): List<Pair<Element, Double>> {
        val roles = Names.roles(said)
        return elements.map { e ->
            var score = maxOf(Names.fit(said, e.name), if (e.editable) 0.6 * Names.fit(said, e.value) else 0.0)
            if (score > 0) {
                if (e.passive) score -= 0.12
                if (!e.enabled) score -= 0.3
                if (roles.isNotEmpty()) score += if (e.role in roles) 0.05 else -0.03
            }
            e to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }
    }

    private val OPENERS = setOf(
        "menu", "menu button", "menu item", "toggle button", "combo box", "tab", "list item", "row", "button", "link", "tree item", "cell"
    )
    private val NO_WAY = Regex(
        "\\b(search|find|star|close|back|forward|undo|redo|delete|remove|erase|trash|send|submit|buy|pay|order|quit|exit|log ?out|sign ?out|shut|restart|power off|" +
            "reset|install|uninstall|minimi[sz]e|maximi[sz]e|cancel|clear|format|empty|post|share|call)\\b", RegexOption.IGNORE_CASE
    )

    /** Buttons in a row, one of them selected: the pages of a window, as in a settings app. */
    fun pages(elements: List<Element>): List<Element> {
        val at = elements.indexOfFirst { it.role == "button" && it.value == "selected" }
        if (at < 0) return emptyList()
        val from = elements.take(at).indexOfLast { it.role != "button" } + 1
        return elements.drop(from).takeWhile { it.role == "button" }
    }

    /** An ordinary button does something, unless its name says that it shows something. */
    private val SHOWS = Regex("…$|\\.\\.\\.$|\\b(settings?|options?|preferences|more|menu|view|tools?|customi[sz]e|advanced|properties|details|show|manage|sort|filter|about|edit)\\b", RegexOption.IGNORE_CASE)

    /** What may be pressed just to see what is behind it. */
    fun openers(elements: List<Element>): List<Element> = (pages(elements) + elements).filter {
        val name = Names.shown(it.name)
        if (it.value == "selected") return@filter false
        if (it in pages(elements)) return@filter it.enabled && name.count(Char::isLetter) >= 3
        it.enabled && it.role in OPENERS && name.count(Char::isLetter) >= 3 && !NO_WAY.containsMatchIn(name) &&
            (it.role != "button" || SHOWS.containsMatchIn(name)) &&
            // Files and other content don't lead to a setting.
            !(it.role == "cell" || it.role == "row" && it.name != name)
    }.distinctBy { Names.squash(it.name) }.take(Brain.MAX_OPTIONS)
}
