package com.wmobile.agent.tools

import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.domain.WebSearchResultItem
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.isValidHttpUrl
import com.wmobile.agent.network.WebSearchCallResult
import com.wmobile.agent.network.WebSearchService
import kotlinx.serialization.json.JsonObject
import java.util.Locale

private const val MAX_INLINE_RESULT_CHARS = 30000

class WebSearchTool(
    private val configStore: WebSearchConfigStore,
    private val searchService: WebSearchService,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "web_search",
        description = "使用 DeepSeek 网页搜索 API 搜索互联网内容，返回标题、URL、摘要、站点、日期和分数。" +
            "需要在“设置 → 网页与浏览器（网页搜索）”中配置并启用 DeepSeek API Key；可用 web_provider_status 查询当前配置是否可用。",
        parameters = objectSchema(
            properties = mapOf(
                "query" to stringSchema("搜索关键词，长度 1～128 个 Unicode 字符，不能为空白"),
                "maxResults" to integerSchema("返回结果条数，默认 5，范围 1～50", minimum = 1, maximum = 50),
                "includeContent" to booleanSchema("是否在结果中附上网页正文，默认 false"),
                "timeoutSeconds" to integerSchema("本次搜索整体超时时间（秒），默认 10，范围 1～120", minimum = 1, maximum = 120),
            ),
            required = listOf("query"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val query = arguments.optionalString("query")
            ?: throw IllegalArgumentException("缺少必需参数：query")
        if (query.isBlank()) throw IllegalArgumentException("参数 query 不能为空")
        val queryLength = query.codePointCount(0, query.length)
        if (queryLength !in 1..128) {
            throw IllegalArgumentException("参数 query 长度必须为 1～128 个 Unicode 字符（当前 $queryLength）")
        }
        val maxResults = arguments.optionalInt("maxResults") ?: 5
        if (maxResults !in 1..50) {
            throw IllegalArgumentException("参数 maxResults 必须在 1～50 之间（当前 $maxResults）")
        }
        val includeContent = arguments.optionalBoolean("includeContent") ?: false
        val timeoutSeconds = arguments.optionalInt("timeoutSeconds") ?: 10
        if (timeoutSeconds !in 1..120) {
            throw IllegalArgumentException("参数 timeoutSeconds 必须在 1～120 之间（当前 $timeoutSeconds）")
        }

        val status = configStore.getConfigStatus()
        val config = when (status) {
            WebSearchConfigStatus.NotConfigured -> {
                return@runIoTool ToolResult(
                    "网页搜索尚未配置：请前往“设置 → 网页与浏览器（网页搜索）”填写 DeepSeek API Key、API 地址并保存启用。",
                    isError = true,
                )
            }
            is WebSearchConfigStatus.DecryptionFailed -> {
                return@runIoTool ToolResult(status.message, isError = true)
            }
            is WebSearchConfigStatus.Ready -> status.config
        }
        if (!config.enabled) {
            return@runIoTool ToolResult(
                "网页搜索已禁用：请前往“设置 → 网页与浏览器（网页搜索）”启用后重试。",
                isError = true,
            )
        }
        if (config.apiKey.isBlank()) {
            return@runIoTool ToolResult(
                "网页搜索未配置 API Key：请前往“设置 → 网页与浏览器（网页搜索）”填写 API Key 后重试。",
                isError = true,
            )
        }
        if (!isValidHttpUrl(config.baseUrl)) {
            return@runIoTool ToolResult(
                "网页搜索 API 地址无效：请前往“设置 → 网页与浏览器（网页搜索）”填写有效的 http/https 地址。",
                isError = true,
            )
        }
        EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(config.baseUrl)?.let { error ->
            return@runIoTool ToolResult("网页搜索 API 地址无效：$error。", isError = true)
        }

        when (
            val result = searchService.search(
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                query = query,
                count = maxResults,
                includeContent = includeContent,
                timeoutSeconds = timeoutSeconds,
            )
        ) {
            is WebSearchCallResult.Failure -> ToolResult(result.message, isError = true)
            is WebSearchCallResult.Success -> {
                if (result.results.isEmpty()) {
                    ToolResult("未找到结果")
                } else {
                    val markdown = formatResults(query, result.results, includeContent)
                    ToolResult(truncateInline(markdown))
                }
            }
        }
    }

    private fun formatResults(
        query: String,
        results: List<WebSearchResultItem>,
        includeContent: Boolean,
    ): String = buildString {
        append("搜索“").append(query).append("”找到 ").append(results.size).append(" 条结果：\n")
        results.forEachIndexed { index, item ->
            val title = item.title?.trim().orEmpty().ifBlank {
                item.url?.trim().orEmpty().ifBlank { "（无标题）" }
            }
            append("\n### ").append(index + 1).append(". ").append(title).append("\n\n")
            append("- URL: ").append(item.url?.trim().orEmpty().ifBlank { "（未提供）" }).append("\n")
            val summary = item.summary?.trim().takeIf { !it.isNullOrEmpty() }
                ?: item.snippet?.trim().takeIf { !it.isNullOrEmpty() }
            append("- 摘要: ").append(summary ?: "（未提供）").append("\n")
            append("- 站点: ").append(item.siteName?.trim().orEmpty().ifBlank { "（未提供）" }).append("\n")
            append("- 日期: ").append(item.date?.trim().orEmpty().ifBlank { "（未提供）" }).append("\n")
            append("- 分数: ").append(formatScore(item.rerankScore) ?: "（未提供）").append("\n")
            if (includeContent) {
                val content = item.content?.trim().takeIf { !it.isNullOrEmpty() }
                if (content != null) {
                    append("\n正文：\n\n").append(content).append("\n")
                } else {
                    append("\n正文：\n\n（未提供）\n")
                }
            }
        }
    }

    private fun formatScore(score: Double?): String? {
        if (score == null) return null
        return String.format(Locale.ROOT, "%.4f", score).trimEnd('0').trimEnd('.')
    }

    private fun truncateInline(text: String): String {
        if (text.length <= MAX_INLINE_RESULT_CHARS) return text
        val originalLength = text.length
        val suffix = "\n\n…（内容过长已截断：原始长度 $originalLength 字符，返回长度 $MAX_INLINE_RESULT_CHARS 字符）"
        val prefixLength = (MAX_INLINE_RESULT_CHARS - suffix.length).coerceAtLeast(0)
        return text.take(prefixLength) + suffix
    }
}
