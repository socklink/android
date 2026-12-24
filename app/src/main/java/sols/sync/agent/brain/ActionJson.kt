package sols.sync.agent.brain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import sols.sync.agent.core.Agent
import sols.sync.agent.core.Example
import sols.sync.agent.core.Tool
import sols.sync.agent.core.ToolCall

/** Tool calls as plain JSON, for models without function calling. */
object ActionJson {
    /** What the model is told: the agent's rules, its tools, the format and examples in it. */
    fun instructions(agent: Agent): String = buildString {
        append(agent.instructions)
        append("\nReply with ONE JSON object only: {\"tool\":\"name\",\"args\":{...}}\n\nTools:\n")
        for (tool in agent.tools) {
            append(tool.id)
            tool.params.joinTo(this, ", ", " {", "}") { p ->
                "\"${p.name}\"${if (p.required) "" else "?"}: ${p.options.joinToString("|").ifEmpty { p.help }}"
            }
            append(" ").append(tool.help).append('\n')
        }
        append("\nExamples:")
        agent.examples.forEach { append('\n').append(example(it)) }
    }

    private fun example(e: Example) = "GOAL: ${e.goal}. STEPS DONE: ${e.done}\n${write(e.next)}"

    fun write(call: ToolCall): String {
        val args = call.args.entries.joinToString(",") { (k, v) ->
            val number = call.tool.params.firstOrNull { it.name == k }?.number == true
            "\"$k\":" + if (number) v else JsonPrimitive(v).toString()
        }
        return "{\"tool\":\"${call.tool.id}\",\"args\":{$args}}"
    }

    /** Null when the reply names no known tool. Tolerates code fences and chatter. */
    fun parse(raw: String): ToolCall? {
        val json = firstObject(raw) ?: return null
        val obj = runCatching { LENIENT.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return null
        val tool = Tool.of(obj["tool"].text()) ?: return null
        val args = HashMap<String, String>()
        // Small models sometimes put the arguments next to "tool" instead of in "args".
        for ((k, v) in obj) if (k != "tool" && k != "args") v.text().ifBlank { null }?.let { args[k] = it }
        (obj["args"] as? JsonObject)?.forEach { (k, v) -> v.text().ifBlank { null }?.let { args[k] = it } }
        return ToolCall(tool, clean(tool, args))
    }

    /** Keeps only what the tool knows, so the same step always looks the same. */
    fun clean(tool: Tool, args: Map<String, String>): Map<String, String> =
        args.filter { (k, v) -> v.isNotBlank() && tool.params.any { it.name == k } }

    private val LENIENT = Json { isLenient = true; ignoreUnknownKeys = true }

    private fun JsonElement?.text(): String = when (this) {
        is JsonPrimitive -> contentOrNull.orEmpty()
        is JsonArray -> joinToString(" ") { it.text() }
        else -> ""
    }

    /** The first balanced {...}, ignoring braces inside strings. */
    private fun firstObject(raw: String): String? {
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
