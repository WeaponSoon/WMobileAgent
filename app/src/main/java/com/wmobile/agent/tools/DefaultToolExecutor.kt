package com.wmobile.agent.tools

import android.content.Context
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.command.GitAuthManager
import com.wmobile.agent.network.WebRenderEngine
import com.wmobile.agent.network.WebFetchService
import com.wmobile.agent.network.WebSearchService
import com.wmobile.agent.runtime.SubagentManager
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal fun defaultAgentTools(
    context: Context,
    commandTaskManager: CommandTaskManager,
    gitAuthManager: GitAuthManager,
    searchConfigStore: WebSearchConfigStore,
    webSearchService: WebSearchService,
    renderEngine: WebRenderEngine,
    fetchConfigStore: WebFetchConfigStore,
    webFetchService: WebFetchService,
    subagentManager: SubagentManager? = null,
): List<AgentTool> = buildList {
    addAll(
        listOf(
            ReadTextTool(),
            ReadImageTool(),
            WriteTextTool(),
            AppendTextTool(),
            ReplaceTextTool(),
            DeleteFileTool(),
            ListFilesTool(),
            PythonExecTool(context, commandTaskManager),
            GitTool(context, commandTaskManager, gitAuthManager),
            BackgroundTaskWaitTool(commandTaskManager),
            BackgroundTaskOutputTool(commandTaskManager),
            BackgroundTaskKillTool(commandTaskManager),
            WebProviderStatusTool(fetchConfigStore, searchConfigStore),
            WebSearchTool(searchConfigStore, webSearchService),
            WebFetchTool(renderEngine, fetchConfigStore, webFetchService),
        ),
    )
    if (subagentManager != null) {
        addAll(subagentTools(subagentManager))
    }
}

class DefaultToolExecutor(
    context: Context,
    commandTaskManager: CommandTaskManager,
    gitAuthManager: GitAuthManager,
    searchConfigStore: WebSearchConfigStore,
    webSearchService: WebSearchService,
    renderEngine: WebRenderEngine,
    fetchConfigStore: WebFetchConfigStore,
    webFetchService: WebFetchService,
    private val tools: List<AgentTool> = defaultAgentTools(
        context,
        commandTaskManager,
        gitAuthManager,
        searchConfigStore,
        webSearchService,
        renderEngine,
        fetchConfigStore,
        webFetchService,
    ),
) : ToolExecutor {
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
            val effectiveContext = if (context.appContext == null) {
                context.copy(appContext = appContext)
            } else {
                context
            }
            tool.execute(arguments, effectiveContext)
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
        fun defaultTools(
            context: Context,
            commandTaskManager: CommandTaskManager,
            gitAuthManager: GitAuthManager,
            searchConfigStore: WebSearchConfigStore,
            webSearchService: WebSearchService,
            renderEngine: WebRenderEngine,
            fetchConfigStore: WebFetchConfigStore,
            webFetchService: WebFetchService,
            subagentManager: SubagentManager? = null,
        ): List<AgentTool> = defaultAgentTools(
            context,
            commandTaskManager,
            gitAuthManager,
            searchConfigStore,
            webSearchService,
            renderEngine,
            fetchConfigStore,
            webFetchService,
            subagentManager,
        )
    }
}
