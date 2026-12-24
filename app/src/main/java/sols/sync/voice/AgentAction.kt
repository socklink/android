package sols.sync.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One step chosen by the model: a desktop tool, or `done` / `ask` to hand back to the user. */
data class AgentAction(val tool: String, val args: Map<String, String>, val say: String) {

    fun arg(name: String): String = args[name].orEmpty()

    val isFinal: Boolean get() = tool == "done" || tool == "ask"

    /** Tools that change what is on the screen, so the agent should look again afterwards. */
    val changesScreen: Boolean
        get() = tool in POINTER || tool in setOf("open_app", "type_text", "press_key", "scroll", "drag")

    /** Tools whose output is information, possibly the answer itself. */
    val informs: Boolean get() = tool in setOf("command", "get_info", "get_windows", "screenshot")

    /**
     * Shell commands always need the user's OK. Typing into a terminal and pressing Enter is
     * the same thing by another route, so submitting typed text needs it too.
     */
    fun needsConfirmation(typedText: String): Boolean = when (tool) {
        "command" -> true
        "type_text" -> arg("text").any { it == '\n' || it == '\r' }
        "press_key" -> typedText.isNotBlank() && submits(arg("key"))
        else -> false
    }

    /** Short title for the step card. */
    fun title(): String = when (tool) {
        "open_app" -> "Open ${arg("name")}"
        "command" -> "Run ${arg("command").take(80)}"
        "click" -> "Click ${place()}"
        "double_click" -> "Double-click ${place()}"
        "right_click" -> "Right-click ${place()}"
        "drag" -> "Drag ${arg("from")} to ${arg("to")}"
        "type_text" -> "Type “${arg("text").take(60)}”"
        "press_key" -> "Press ${arg("key")}"
        "scroll" -> "Scroll ${arg("direction")}"
        "screenshot" -> "Take a screenshot"
        "get_windows" -> "List open windows"
        "get_info" -> "Read system info"
        else -> tool
    }

    private fun place() = if (arg("target").isNotBlank()) "“${arg("target")}”" else "(${arg("x")}, ${arg("y")})"

    companion object {
        val POINTER = setOf("click", "double_click", "right_click")

        private val REQUIRED = mapOf(
            "open_app" to listOf("name"),
            "command" to listOf("command"),
            "drag" to listOf("from", "to"),
            "type_text" to listOf("text"),
            "press_key" to listOf("key"),
            "scroll" to listOf("direction"),
            "screenshot" to emptyList(),
            "get_windows" to emptyList(),
            "get_info" to emptyList(),
            "done" to emptyList(),
            "ask" to emptyList(),
        )

        private fun submits(key: String): Boolean {
            val parts = key.lowercase().split('+')
            return parts.last() in setOf("enter", "return") ||
                ("ctrl" in parts && parts.last() in setOf("j", "m", "o"))
        }

        /** Null when the reply holds no usable action. Tolerates code fences and chatter. */
        fun parse(raw: String): AgentAction? {
            val json = firstObject(raw) ?: return null
            val obj = runCatching { LENIENT.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return null
            val tool = obj["tool"].text().trim()
            val args = HashMap<String, String>()
            // Small models sometimes put the arguments next to "tool" instead of in "args".
            for ((k, v) in obj) if (k !in setOf("tool", "args", "say")) v.text().ifBlank { null }?.let { args[k] = it }
            (obj["args"] as? JsonObject)?.forEach { (k, v) -> v.text().ifBlank { null }?.let { args[k] = it } }

            if (tool in POINTER) {
                val hasPoint = args["x"]?.toDoubleOrNull() != null && args["y"]?.toDoubleOrNull() != null
                if (args["target"].isNullOrBlank() && !hasPoint) return null
            } else {
                val required = REQUIRED[tool] ?: return null
                if (required.any { args[it].isNullOrBlank() }) return null
            }
            return AgentAction(tool, args, obj["say"].text().trim())
        }

        private val LENIENT = Json { isLenient = true; ignoreUnknownKeys = true }

        private fun JsonElement?.text(): String = when (this) {
            is JsonPrimitive -> contentOrNull.orEmpty()
            is JsonArray -> joinToString(" ") { it.text() }
            else -> ""
        }

        /** The first balanced {...}, ignoring braces inside strings. */
        internal fun firstObject(raw: String): String? {
            val start = raw.indexOf('{')
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until raw.length) {
                val c = raw[i]
                when {
                    escaped -> escaped = false
                    inString && c == '\\' -> escaped = true
                    c == '"' -> inString = !inString
                    inString -> {}
                    c == '{' -> depth++
                    c == '}' -> if (--depth == 0) return raw.substring(start, i + 1)
                }
            }
            return null
        }
    }
}
