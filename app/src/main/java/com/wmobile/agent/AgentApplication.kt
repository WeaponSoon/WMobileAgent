package com.wmobile.agent

import android.app.Application
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.wmobile.agent.data.FileBrowserRepository
import com.wmobile.agent.data.RoomAgentRepository
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.network.DefaultModelGateway
import com.wmobile.agent.runtime.DefaultSessionManager
import com.wmobile.agent.tools.DefaultToolExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        val repository = RoomAgentRepository(this)
        val fileBrowser = FileBrowserRepository(this, storageManager)
        val gateway = DefaultModelGateway()
        val toolExecutor = DefaultToolExecutor(this)
        val sessionManager = DefaultSessionManager(
            repository,
            gateway,
            toolExecutor,
            applicationScope,
            globalDirectory = storageManager.globalDir,
        )
        container = AppContainer(storageManager, fileBrowser, repository, gateway, sessionManager, applicationScope)
        applicationScope.launch { repository.ensureDefaults() }
    }

    override fun onTerminate() {
        container.applicationScope.cancel()
        super.onTerminate()
    }
}
