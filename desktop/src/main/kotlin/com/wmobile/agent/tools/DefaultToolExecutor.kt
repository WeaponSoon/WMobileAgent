package com.wmobile.agent.tools

import com.wmobile.agent.browser.BrowserAutomation
import com.wmobile.agent.browser.WebRenderEngine
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.network.WebFetchService
import com.wmobile.agent.network.WebSearchService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal fun defaultAgentTools(
    commandTaskManager: CommandTaskManager,
    searchConfigStore: WebSearchConfigStore,
    webSearchService: WebSearchService,
    renderEngine: WebRenderEngine,
    browserAutomation: BrowserAutomation,
    fetchConfigStore: WebFetchConfigStore,
    webFetchService: WebFetchService,
): List<AgentTool> = listOf(
    ReadTextTool(),
    ReadImageTool(),
    WriteTextTool(),
    AppendTextTool(),
    ReplaceTextTool(),
    DeleteFileTool(),
    ListFilesTool(),
    ExecuteCommandTool(commandTaskManager),
    BackgroundTaskWaitTool(commandTaskManager),
    BackgroundTaskOutputTool(commandTaskManager),
    BackgroundTaskKillTool(commandTaskManager),
    WebProviderStatusTool(fetchConfigStore, searchConfigStore),
    WebSearchTool(searchConfigStore, webSearchService),
    WebFetchTool(renderEngine, fetchConfigStore, webFetchService),
    BrowserTool(browserAutomation),
)

class DefaultToolExecutor(
    private val paths: AppPaths,
    commandTaskManager: CommandTaskManager,
    searchConfigStore: WebSearchConfigStore,
    webSearchService: WebSearchService,
    renderEngine: WebRenderEngine,
    browserAutomation: BrowserAutomation,
    fetchConfigStore: WebFetchConfigStore,
    webFetchService: WebFetchService,
    private val tools: List<AgentTool> = defaultAgentTools(
        commandTaskManager,
        searchConfigStore,
        webSearchService,
        renderEngine,
        browserAutomation,
        fetchConfigStore,
        webFetchService,
    ),
) : ToolExecutor {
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
            val effectiveContext = if (context.paths == null) context.copy(paths = paths) else context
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
            commandTaskManager: CommandTaskManager,
            searchConfigStore: WebSearchConfigStore,
            webSearchService: WebSearchService,
            renderEngine: WebRenderEngine,
            browserAutomation: BrowserAutomation,
            fetchConfigStore: WebFetchConfigStore,
            webFetchService: WebFetchService,
        ): List<AgentTool> = defaultAgentTools(
            commandTaskManager,
            searchConfigStore,
            webSearchService,
            renderEngine,
            browserAutomation,
            fetchConfigStore,
            webFetchService,
        )
    }
}
