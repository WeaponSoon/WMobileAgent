package com.wmobile.agent.runtime

import com.wmobile.agent.domain.UserMessageDraft
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

sealed interface TitleGenerationEvent {
    data class Failed(val sessionId: String, val message: String) : TitleGenerationEvent
    data class NoContent(val sessionId: String) : TitleGenerationEvent
}

interface SessionManager {
    val activeSessionIds: StateFlow<Set<String>>
    val titleGenerationSessionIds: StateFlow<Set<String>>
    val titleGenerationEvents: SharedFlow<TitleGenerationEvent>
    fun sendMessage(sessionId: String, draft: UserMessageDraft): Job
    fun compress(sessionId: String): Job
    fun generateTitle(sessionId: String): Job
    fun stop(sessionId: String)
}
