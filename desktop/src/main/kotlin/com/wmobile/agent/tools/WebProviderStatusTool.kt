package com.wmobile.agent.tools

import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.isValidHttpUrl

class WebProviderStatusTool(
    private val fetchConfigStore: WebFetchConfigStore,
    private val searchConfigStore: WebSearchConfigStore,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "web_provider_status",
        description = "查询网页获取和网页搜索供应商是否已保存配置、启用、API Key 可用、API 地址合法以及当前是否可用。" +
            "执行网页任务前可用本工具选择供应商；只查询本地配置，不发起网络请求，也不会返回 API Key。",
        parameters = objectSchema(properties = emptyMap()),
    )

    override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject, context: ToolContext): ToolResult =
        runIoTool {
            val fetchStatus = fetchConfigStore.getConfigStatus()
            val searchStatus = searchConfigStore.getConfigStatus()
            ToolResult(
                buildString {
                    appendLine("网页供应商配置状态（仅检查本地配置，未测试网络连接）：")
                    appendLine()
                    appendFetchStatus(fetchStatus)
                    appendLine()
                    appendSearchStatus(searchStatus)
                    appendLine()
                    append("本地网页获取 provider=local 无需供应商配置，支持 static、render 和 screenshot。")
                },
            )
        }

    private fun StringBuilder.appendFetchStatus(status: WebFetchConfigStatus) {
        appendLine("## 网页获取（web_fetch provider=deepseek）")
        when (status) {
            WebFetchConfigStatus.NotConfigured -> appendUnavailable(
                configured = false,
                enabled = false,
                keyState = "未配置",
                baseUrl = "",
                detail = "请前往“设置 → 网页与浏览器（网页获取）”完成配置。",
            )
            is WebFetchConfigStatus.DecryptionFailed -> appendUnavailable(
                configured = true,
                enabled = status.enabled,
                keyState = "解密失败",
                baseUrl = status.baseUrl,
                detail = status.message,
            )
            is WebFetchConfigStatus.Ready -> appendConfig(
                configured = true,
                enabled = status.config.enabled,
                apiKey = status.config.apiKey,
                baseUrl = status.config.baseUrl,
                capability = "支持静态获取网页 Markdown 正文",
            )
        }
    }

    private fun StringBuilder.appendSearchStatus(status: WebSearchConfigStatus) {
        appendLine("## 网页搜索（web_search）")
        when (status) {
            WebSearchConfigStatus.NotConfigured -> appendUnavailable(
                configured = false,
                enabled = false,
                keyState = "未配置",
                baseUrl = "",
                detail = "请前往“设置 → 网页与浏览器（网页搜索）”完成配置。",
            )
            is WebSearchConfigStatus.DecryptionFailed -> appendUnavailable(
                configured = true,
                enabled = status.enabled,
                keyState = "解密失败",
                baseUrl = status.baseUrl,
                detail = status.message,
            )
            is WebSearchConfigStatus.Ready -> appendConfig(
                configured = true,
                enabled = status.config.enabled,
                apiKey = status.config.apiKey,
                baseUrl = status.config.baseUrl,
                capability = "支持 DeepSeek 网页搜索",
            )
        }
    }

    private fun StringBuilder.appendUnavailable(
        configured: Boolean,
        enabled: Boolean,
        keyState: String,
        baseUrl: String,
        detail: String,
    ) {
        appendLine("- 供应商: DeepSeek")
        appendLine("- 已保存配置: ${configured.yesNo()}")
        appendLine("- 已启用: ${enabled.yesNo()}")
        appendLine("- API Key 状态: $keyState")
        appendLine("- API 地址: ${baseUrl.ifBlank { "（未配置）" }}")
        appendLine("- 当前可用: 否")
        append("- 说明: $detail")
    }

    private fun StringBuilder.appendConfig(
        configured: Boolean,
        enabled: Boolean,
        apiKey: String,
        baseUrl: String,
        capability: String,
    ) {
        val keyReady = apiKey.isNotBlank()
        val urlValid = isValidHttpUrl(baseUrl) && EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(baseUrl) == null
        val available = enabled && keyReady && urlValid
        appendLine("- 供应商: DeepSeek")
        appendLine("- 已保存配置: ${configured.yesNo()}")
        appendLine("- 已启用: ${enabled.yesNo()}")
        appendLine("- API Key 状态: ${if (keyReady) "已配置且可读取" else "缺失"}")
        appendLine("- API 地址: ${baseUrl.ifBlank { "（未配置）" }}")
        appendLine("- API 地址合法: ${urlValid.yesNo()}")
        appendLine("- 当前可用: ${available.yesNo()}")
        append("- 能力: $capability")
    }

    private fun Boolean.yesNo(): String = if (this) "是" else "否"
}
