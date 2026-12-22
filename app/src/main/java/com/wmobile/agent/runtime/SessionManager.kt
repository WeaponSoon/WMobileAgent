package com.wmobile.agent.runtime

import com.wmobile.agent.domain.UserMessageDraft
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class ContextUsageSnapshot(
    val inputTokens: Long,
    val contextWindowTokens: Int,
    val cacheHitTokens: Long? = null,
    val cacheHitRate: Double? = null,
    val providerBaselineTokens: Long? = null,
    val estimated: Boolean,
)

sealed interface TitleGenerationEvent {
    data class Failed(val sessionId: String, val message: String) : TitleGenerationEvent
    data class NoContent(val sessionId: String) : TitleGenerationEvent
}

interface SessionManager {
    val activeSessionIds: StateFlow<Set<String>>
    val titleGenerationSessionIds: StateFlow<Set<String>>
    val titleGenerationEvents: SharedFlow<TitleGenerationEvent>
    fun sendMessage(sessionId: String, draft: UserMessageDraft): Job
    fun editUserMessageAndRegenerate(sessionId: String, messageId: Long, content: String): Job
    fun compress(sessionId: String): Job
    fun generateTitle(sessionId: String): Job
    suspend fun getContextUsage(sessionId: String): ContextUsageSnapshot?
    fun stop(sessionId: String)
}
