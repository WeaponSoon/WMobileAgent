package com.wmobile.agent.domain

enum class ProviderQuotaKind(val providerId: String) {
    DEEPSEEK("deepseek"),
    OPENCODE_GO("opencode-go"),
    OPENCODE_ZEN("opencode-zen");

    companion object {
        fun fromProviderId(id: String): ProviderQuotaKind? =
            entries.firstOrNull { it.providerId == id }
    }
}

data class DeepSeekBalanceInfo(
    val currency: String,
    val totalBalance: String,
    val grantedBalance: String? = null,
    val toppedUpBalance: String? = null,
)

data class OpenCodeGoWindow(
    val id: String,
    val label: String,
    val status: String? = null,
    val usedPercent: Double,
    val remainingPercent: Double,
    val resetsAt: String? = null,
)

sealed interface ProviderQuotaData {
    data class DeepSeek(
        val isAvailable: Boolean,
        val balances: List<DeepSeekBalanceInfo>,
    ) : ProviderQuotaData

    data class OpenCodeGo(
        val windows: List<OpenCodeGoWindow>,
    ) : ProviderQuotaData

    data object OpenCodeZenUnsupported : ProviderQuotaData

    data object Unsupported : ProviderQuotaData
}

sealed interface ProviderQuotaResult {
    data class Success(val data: ProviderQuotaData) : ProviderQuotaResult
    data class Failure(val message: String) : ProviderQuotaResult
}
