package com.wmobile.agent

import com.wmobile.agent.data.FileBrowserRepository
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.runtime.SessionManager
import kotlinx.coroutines.CoroutineScope

data class AppContainer(
    val storageManager: StorageManager,
    val fileBrowser: FileBrowserRepository,
    val repository: AgentRepository,
    val gateway: ModelGateway,
    val sessionManager: SessionManager,
    val applicationScope: CoroutineScope,
)
