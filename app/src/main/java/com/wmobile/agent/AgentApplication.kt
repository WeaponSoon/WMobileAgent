package com.wmobile.agent

import android.app.Application
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.wmobile.agent.data.FileBrowserRepository
import com.wmobile.agent.data.RoomAgentRepository
import com.wmobile.agent.data.RoomWebFetchConfigStore
import com.wmobile.agent.data.RoomWebSearchConfigStore
import com.wmobile.agent.data.ShareManager
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.network.DeepSeekWebFetchService
import com.wmobile.agent.network.DeepSeekWebSearchService
import com.wmobile.agent.network.DefaultModelGateway
import com.wmobile.agent.network.DefaultProviderQuotaService
import com.wmobile.agent.network.HeadlessWebViewEngine
import com.wmobile.agent.runtime.DefaultSessionManager
import com.wmobile.agent.tools.DefaultToolExecutor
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
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }
        val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val storageManager = StorageManager(this)
        val shareManager = ShareManager(this)
        val repository = RoomAgentRepository(this)
        val fileBrowser = FileBrowserRepository(this, storageManager)
        val gateway = DefaultModelGateway()
        val searchConfigStore = RoomWebSearchConfigStore(this)
        val webSearchService = DeepSeekWebSearchService()
        val fetchConfigStore = RoomWebFetchConfigStore(this)
        val webFetchService = DeepSeekWebFetchService()
        val providerQuotaService = DefaultProviderQuotaService()
        val webViewEngine = HeadlessWebViewEngine()
        val toolExecutor = DefaultToolExecutor(
            this,
            searchConfigStore,
            webSearchService,
            webViewEngine,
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
        container = AppContainer(
            storageManager,
            shareManager,
            fileBrowser,
            repository,
            gateway,
            sessionManager,
            searchConfigStore,
            webSearchService,
            fetchConfigStore,
            webFetchService,
            providerQuotaService,
            webViewEngine,
            applicationScope,
        )
        applicationScope.launch { repository.ensureDefaults() }
        applicationScope.launch(Dispatchers.Main.immediate) {
            combine(
                sessionManager.activeSessionIds,
                sessionManager.titleGenerationSessionIds,
            ) { activeSessions, titleSessions ->
                (activeSessions + titleSessions).size
            }
                .distinctUntilChanged()
                .collect { taskCount ->
                    if (taskCount > 0) {
                        AgentExecutionService.startOrUpdate(this@AgentApplication, taskCount)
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
