package com.wmobile.agent

import com.wmobile.agent.data.FileBrowserRepository
import com.wmobile.agent.data.ShareManager
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.data.TextReadingProgressStore
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.command.GitAuthManager
import com.wmobile.agent.command.GitCommandService
import com.wmobile.agent.network.WebRenderEngine
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.network.ProviderQuotaService
import com.wmobile.agent.network.WebFetchService
import com.wmobile.agent.network.WebSearchService
import com.wmobile.agent.runtime.SessionManager
import com.wmobile.agent.runtime.SubagentManager
import com.wmobile.agent.tts.TtsManager
import kotlinx.coroutines.CoroutineScope

data class AppContainer(
    val storageManager: StorageManager,
    val shareManager: ShareManager,
    val fileBrowser: FileBrowserRepository,
    val repository: AgentRepository,
    val gateway: ModelGateway,
    val sessionManager: SessionManager,
    val commandTaskManager: CommandTaskManager,
    val gitAuthManager: GitAuthManager,
    val gitCommandService: GitCommandService,
    val searchConfigStore: WebSearchConfigStore,
    val webSearchService: WebSearchService,
    val fetchConfigStore: WebFetchConfigStore,
    val webFetchService: WebFetchService,
    val providerQuotaService: ProviderQuotaService,
    val renderEngine: WebRenderEngine,
    val applicationScope: CoroutineScope,
    val textReadingProgressStore: TextReadingProgressStore,
    val ttsManager: TtsManager,
    val subagentManager: SubagentManager,
)
