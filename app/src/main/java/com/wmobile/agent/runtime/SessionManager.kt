package com.wmobile.agent.runtime

import com.wmobile.agent.domain.UserMessageDraft
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow

interface SessionManager {
    val activeSessionIds: StateFlow<Set<String>>
    fun sendMessage(sessionId: String, draft: UserMessageDraft): Job
    fun compress(sessionId: String): Job
    fun stop(sessionId: String)
}
