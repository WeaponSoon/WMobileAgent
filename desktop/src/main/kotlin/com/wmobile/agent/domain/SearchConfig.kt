package com.wmobile.agent.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

const val DEFAULT_DEEPSEEK_SEARCH_BASE_URL = "https://api.deepseek.com/v1/tools/search"

data class WebSearchConfig(
    val id: String = "deepseek",
    val provider: String = "DeepSeek",
    val baseUrl: String = DEFAULT_DEEPSEEK_SEARCH_BASE_URL,
    val apiKey: String = "",
    val enabled: Boolean = false,
)

sealed interface WebSearchConfigStatus {
    data object NotConfigured : WebSearchConfigStatus
    data class Ready(val config: WebSearchConfig) : WebSearchConfigStatus
    data class DecryptionFailed(
        val baseUrl: String,
        val enabled: Boolean,
        val message: String,
    ) : WebSearchConfigStatus
}

interface WebSearchConfigStore {
    fun observeConfig(): Flow<WebSearchConfigStatus>
    suspend fun getConfigStatus(): WebSearchConfigStatus
    suspend fun saveConfig(baseUrl: String, apiKey: String, enabled: Boolean)
}

@Serializable
data class WebSearchResultItem(
    val title: String? = null,
    val url: String? = null,
    val snippet: String? = null,
    val summary: String? = null,
    val content: String? = null,
    @SerialName("site_name") val siteName: String? = null,
    val date: String? = null,
    @SerialName("rerank_score") val rerankScore: Double? = null,
    val authority: Double? = null,
)

fun isValidHttpUrl(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty() || value.any { it.isWhitespace() }) return false
    return try {
        val uri = URI(value)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    } catch (e: URISyntaxException) {
        false
    }
}
