package sols.sync.agent.core

/** A button, field or label in the window in front, as the computer reports it. */
data class Element(
    val id: Int,
    val role: String,
    val name: String,
    val value: String = "",
    val focused: Boolean = false,
    val enabled: Boolean = true,
)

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
    /** Whether anything differs from the observation before; null when that can't be told. */
    val changed: Boolean? = null,
    /** Why the screen can't be seen, if it can't. */
    val problem: String? = null,
) {
    /**
     * The screen for a prompt. When not everything fits, what shares words with [goal] and what can
     * be used stays; the order on the screen is always kept.
     */
    fun describe(goal: String, maxChars: Int): String {
        if (elements.isEmpty()) return text(goal, maxChars).ifBlank { problem?.let { "(The screen can't be seen: $it)" } ?: "(No readable text)" }
        val wanted = Wording.words(goal)
        val lines = elements.map { e ->
            val line = buildString {
                append('[').append(e.id).append("] ").append(e.role)
                if (e.name.isNotBlank()) append(" \"").append(e.name.oneLine(60)).append('"')
                if (e.value.isNotBlank() && e.value != e.name) append(" = \"").append(e.value.oneLine(60)).append('"')
                if (e.focused) append(" (focused)")
                if (!e.enabled) append(" (off)")
            }
            val rank = when {
                e.focused || Wording.words(e.name).any { it in wanted } -> 0
                e.role in QUIET -> 2
                else -> 1
            }
            rank to line
        }
        var left = maxChars
        val kept = lines.withIndex().sortedBy { it.value.first }.takeWhile { left -= it.value.second.length + 1; left >= 0 }
        return kept.sortedBy { it.index }.joinToString("\n") { it.value.second }
    }

    private fun String.oneLine(max: Int) = replace(Regex("\\s+"), " ").replace('"', '\'').take(max)

    private companion object {
        val QUIET = setOf("label", "text", "heading", "paragraph", "static", "image")
    }
}
