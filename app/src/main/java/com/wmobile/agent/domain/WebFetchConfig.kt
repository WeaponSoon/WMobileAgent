package com.wmobile.agent.domain

import kotlinx.coroutines.flow.Flow

const val DEFAULT_DEEPSEEK_FETCH_BASE_URL = "https://api.deepseek.com/v1/tools/fetch"

data class WebFetchConfig(
    val id: String = "deepseek",
    val provider: String = "DeepSeek",
    val baseUrl: String = DEFAULT_DEEPSEEK_FETCH_BASE_URL,
    val apiKey: String = "",
    val enabled: Boolean = false,
)

sealed interface WebFetchConfigStatus {
    data object NotConfigured : WebFetchConfigStatus
    data class Ready(val config: WebFetchConfig) : WebFetchConfigStatus
    data class DecryptionFailed(
        val baseUrl: String,
        val enabled: Boolean,
        val message: String,
    ) : WebFetchConfigStatus
}

interface WebFetchConfigStore {
    fun observeConfig(): Flow<WebFetchConfigStatus>
    suspend fun getConfigStatus(): WebFetchConfigStatus
    suspend fun saveConfig(baseUrl: String, apiKey: String, enabled: Boolean)
}
