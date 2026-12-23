package com.wmobile.agent

import android.app.Application
import com.wmobile.agent.data.FileBrowserRepository
import com.wmobile.agent.data.GitCredentialStore
import com.wmobile.agent.data.RoomAgentRepository
import com.wmobile.agent.data.RoomWebFetchConfigStore
import com.wmobile.agent.data.RoomWebSearchConfigStore
import com.wmobile.agent.data.ShareManager
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.data.TextReadingProgressStore
import com.wmobile.agent.network.DeepSeekWebFetchService
import com.wmobile.agent.network.DeepSeekWebSearchService
import com.wmobile.agent.network.DefaultModelGateway
import com.wmobile.agent.network.DefaultProviderQuotaService
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.command.GitAuthManager
import com.wmobile.agent.command.GitCommandService
import com.wmobile.agent.network.CefriumWebRenderEngine
import com.wmobile.agent.runtime.DefaultSessionManager
import com.wmobile.agent.tools.DefaultToolExecutor
import com.wmobile.agent.tts.TtsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class AgentApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val storageManager = StorageManager(this)
        val shareManager = ShareManager(this)
        val repository = RoomAgentRepository(this)
        val fileBrowser = FileBrowserRepository(this, storageManager)
        val textReadingProgressStore = TextReadingProgressStore(this)
        val ttsManager = TtsManager(this)
        val gateway = DefaultModelGateway()
        val searchConfigStore = RoomWebSearchConfigStore(this)
        val webSearchService = DeepSeekWebSearchService()
        val fetchConfigStore = RoomWebFetchConfigStore(this)
        val webFetchService = DeepSeekWebFetchService()
        val providerQuotaService = DefaultProviderQuotaService()
        val renderEngine = CefriumWebRenderEngine(this)
        val commandTaskManager = CommandTaskManager(this, applicationScope)
        val gitCredentialStore = GitCredentialStore(this)
        val gitAuthManager = GitAuthManager(this, gitCredentialStore)
        val gitCommandService = GitCommandService(this, commandTaskManager, gitAuthManager)
        val toolExecutor = DefaultToolExecutor(
            this,
            commandTaskManager,
            gitAuthManager,
            searchConfigStore,
            webSearchService,
            renderEngine,
            fetchConfigStore,
            webFetchService,
        )
        val sessionManager = DefaultSessionManager(
            repository,
            gateway,
            toolExecutor,
            applicationScope,
            globalDirectory = storageManager.globalDir,
            maxToolSteps = storageManager.maxToolSteps,
        )
        commandTaskManager.onBackgroundTaskFinished = { completion ->
            sessionManager.onBackgroundTaskFinished(completion)
        }
        container = AppContainer(
            storageManager,
            shareManager,
            fileBrowser,
            repository,
            gateway,
            sessionManager,
            commandTaskManager,
            gitAuthManager,
            gitCommandService,
            searchConfigStore,
            webSearchService,
            fetchConfigStore,
            webFetchService,
            providerQuotaService,
            renderEngine,
            applicationScope,
            textReadingProgressStore,
            ttsManager,
        )
        applicationScope.launch { repository.ensureDefaults() }
        applicationScope.launch(Dispatchers.Main.immediate) {
            combine(
                sessionManager.activeSessionIds,
                sessionManager.titleGenerationSessionIds,
                commandTaskManager.runningTaskCount,
                gitAuthManager.pendingRequests,
            ) { activeSessions, titleSessions, backgroundTasks, pendingAuth ->
                ((activeSessions + titleSessions).size + backgroundTasks) to pendingAuth.size
            }
                .distinctUntilChanged()
                .collect { (taskCount, waitingAuthCount) ->
                    if (taskCount > 0) {
                        AgentExecutionService.startOrUpdate(
                            this@AgentApplication,
                            taskCount,
                            waitingAuthCount,
                        )
                    } else {
                        AgentExecutionService.stop(this@AgentApplication)
                    }
                }
        }
    }

    override fun onTerminate() {
        container.applicationScope.cancel()
        super.onTerminate()
    }
}
