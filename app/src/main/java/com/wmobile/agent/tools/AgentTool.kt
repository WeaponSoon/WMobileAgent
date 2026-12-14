package com.wmobile.agent.tools

import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.Workspace
import kotlinx.serialization.json.JsonObject

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class ToolContext(
    val workspace: Workspace,
    val sessionId: String,
)

data class ToolResult(
    val content: String,
    val isError: Boolean = false,
)

interface AgentTool {
    val definition: ToolDefinition
    suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}

interface ToolExecutor {
    fun definitions(): List<ToolDefinition>
    suspend fun execute(call: ToolCall, context: ToolContext): ToolResult
}
