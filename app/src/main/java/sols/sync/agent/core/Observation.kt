package sols.sync.agent.core

/** A button, field or label in the window in front, as the computer reports it. */
data class Element(
    val id: Int,
    val role: String,
    val name: String,
    /** What is in a field, or "on", "off", "selected". */
    val value: String = "",
    val focused: Boolean = false,
    val enabled: Boolean = true,
) {
    val editable get() = role in FIELDS
    val passive get() = role in PASSIVE

    companion object {
        private val FIELDS = setOf("text field", "password field", "terminal", "entry")
        private val PASSIVE = setOf("label", "text", "heading", "paragraph", "static", "image", "window", "panel", "notification", "info bar", "alert")
    }
}

/** A picture of the screen. What it is made of is up to the platform. */
interface ScreenImage

/** What the computer's screen shows at one moment. */
data class Observation(
    val app: String = "",
    val title: String = "",
    val elements: List<Element> = emptyList(),
    /** Text read from [image], used when the app doesn't report its elements. */
    val text: (goal: String, maxChars: Int) -> String = { _, _ -> "" },
    val image: ScreenImage? = null,
    /** Whether the picture differs from the one before; null when there is nothing to compare. */
    val changed: Boolean? = null,
    /** Why the screen can't be seen, if it can't. */
    val problem: String? = null,
) {
    /** Neither a window nor a picture: an app is still starting, or there is no window. */
    val blank get() = app.isBlank() && title.isBlank() && elements.isEmpty()

    val window get() = listOf(app, title).filter { it.isNotBlank() }.distinct().joinToString(" – ").replace('\n', ' ').take(100)

    val focus get() = elements.firstOrNull { it.focused && it.editable }

    /** Whether this shows something else than [before]; null when that can't be told. */
    fun differsFrom(before: Observation?): Boolean? = when {
        before == null -> null
        app != before.app || title != before.title -> true
        elements.isNotEmpty() && before.elements.isNotEmpty() -> elements.map { it.copy(id = 0) } != before.elements.map { it.copy(id = 0) }
        elements.isNotEmpty() != before.elements.isNotEmpty() -> true
        else -> changed
    }

    /** Whether it is another page, folder or window, not only the same one reacting. */
    fun isElsewhereThan(before: Observation?): Boolean? {
        if (before == null) return null
        if (app != before.app || title != before.title) return true
        if (elements.isEmpty() || before.elements.isEmpty()) return differsFrom(before)
        val now = elements.map { it.name }.toSet()
        val then = before.elements.map { it.name }.toSet()
        val moved = (now - then).size + (then - now).size
        return moved >= maxOf(3, then.size * 3 / 10)
    }

    /** Names of what can be used, for a prompt; what shares words with [goal] comes first when not all fit. */
    fun controls(goal: String, maxChars: Int): String {
        if (elements.isEmpty()) return text(goal, maxChars).ifBlank { "none" }
        val wanted = Wording.words(goal)
        val names = elements.filter { !it.passive && it.enabled }.map { e ->
            Names.shown(e.name).replace(Regex("\\s+"), " ").replace(',', ' ').take(50) + when {
                e.editable -> " (field${if (e.focused) ", focused" else ""})"
                e.value == "on" || e.value == "off" || e.value == "selected" -> " (${e.value})"
                else -> ""
            }
        }.filter { it.isNotBlank() }.distinct()
        var left = maxChars
        val kept = names.withIndex().sortedByDescending { (_, n) -> Wording.words(n).any { it in wanted } }
            .takeWhile { left -= it.value.length + 2; left >= 0 }
        return kept.sortedBy { it.index }.joinToString(", ") { it.value }.ifBlank { "none" }
    }
}
