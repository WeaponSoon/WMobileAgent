package com.wmobile.agent.tools

import android.content.Context
import com.wmobile.agent.domain.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal fun defaultAgentTools(): List<AgentTool> = listOf(
    ReadTextTool(),
    WriteTextTool(),
    AppendTextTool(),
    ReplaceTextTool(),
    DeleteFileTool(),
    ListFilesTool(),
    PythonExecTool(),
    GitTool(),
)

class DefaultToolExecutor(
    context: Context,
    private val tools: List<AgentTool> = defaultAgentTools(),
) : ToolExecutor {
    @Suppress("unused")
    private val appContext: Context = context.applicationContext

    private val toolByName: Map<String, AgentTool> = tools.associateBy { it.definition.name }

    override fun definitions(): List<ToolDefinition> = tools.map { it.definition }

    override suspend fun execute(call: ToolCall, context: ToolContext): ToolResult {
        val tool = toolByName[call.name]
            ?: return ToolResult("未知工具：${call.name}", isError = true)
        val arguments = try {
            val element = Json.parseToJsonElement(call.argumentsJson.ifBlank { "{}" })
            element as? JsonObject
                ?: return ToolResult("工具 ${call.name} 的参数必须是 JSON 对象", isError = true)
        } catch (e: Exception) {
            return ToolResult(
                "工具 ${call.name} 的参数不是合法 JSON：${e.message ?: "解析失败"}",
                isError = true,
            )
        }
        return try {
            tool.execute(arguments, context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ToolResult(
                "工具 ${call.name} 执行失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                isError = true,
            )
        }
    }

    companion object {
        fun defaultTools(): List<AgentTool> = defaultAgentTools()
    }
}
