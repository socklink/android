package sols.sync.agent.brain

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.FunctionCall
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import sols.sync.agent.core.Agent
import sols.sync.agent.core.Tool
import sols.sync.agent.core.ToolCall

/** The agents' tools in Gemini Nano's own function calling format. */
@OptIn(com.google.mlkit.genai.common.ExperimentalGenAiApi::class)
object NanoTools {
    fun instructions(agent: Agent) = agent.instructions

    fun declare(tools: List<Tool>): List<FunctionDeclaration> = tools.map { tool ->
        val parameters = if (tool.params.isEmpty()) null else FunctionSchema(
            type = FunctionType.OBJECT,
            properties = tool.params.associate { p ->
                p.name to FunctionSchema(
                    type = if (p.number) FunctionType.INTEGER else FunctionType.STRING,
                    description = p.help,
                    enum = p.options.ifEmpty { null },
                )
            },
            required = tool.params.filter { it.required }.map { it.name },
        )
        FunctionDeclaration(tool.id, tool.help, parameters)
    }

    fun read(call: FunctionCall): ToolCall? {
        val tool = Tool.of(call.name) ?: return null
        return ToolCall(tool, ActionJson.clean(tool, call.arguments.mapValues { (_, v) -> v.text() }))
    }

    private fun FunctionArgValue.text(): String = when (this) {
        is FunctionArgValue.StringValue -> value
        is FunctionArgValue.IntValue -> value.toString()
        is FunctionArgValue.LongValue -> value.toString()
        is FunctionArgValue.DoubleValue -> value.toString()
        is FunctionArgValue.BoolValue -> value.toString()
        else -> ""
    }
}
