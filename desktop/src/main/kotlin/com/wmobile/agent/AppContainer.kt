package com.wmobile.agent

import com.wmobile.agent.browser.BrowserDefaults
import com.wmobile.agent.browser.BrowserInstaller
import com.wmobile.agent.browser.HeadedBrowserLauncher
import com.wmobile.agent.browser.PlaywrightBrowserEngine
import com.wmobile.agent.command.BackgroundTaskCompletion
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.data.AesGcmSecretCipher
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.data.BackupManager
import com.wmobile.agent.data.JsonAgentRepository
import com.wmobile.agent.data.JsonRemoteConfigStore
import com.wmobile.agent.data.JsonWebFetchConfigStore
import com.wmobile.agent.data.JsonWebSearchConfigStore
import com.wmobile.agent.data.SettingsStore
import com.wmobile.agent.data.WorkspaceFileService
import com.wmobile.agent.network.DefaultModelGateway
import com.wmobile.agent.network.DefaultProviderQuotaService
import com.wmobile.agent.network.DeepSeekWebFetchService
import com.wmobile.agent.network.DeepSeekWebSearchService
import com.wmobile.agent.remote.RemoteE2EStateStore
import com.wmobile.agent.runtime.DefaultSessionManager
import com.wmobile.agent.runtime.SessionManager
import com.wmobile.agent.tools.DefaultToolExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AppContainer(
    val dataDir: Path = AppPaths.defaultDataDir(),
) {
    val paths: AppPaths = AppPaths(dataDir)
    val cipher: AesGcmSecretCipher = AesGcmSecretCipher.default(paths.dataDir)
    val repository: JsonAgentRepository = JsonAgentRepository(paths, cipher)
    val settingsStore: SettingsStore = SettingsStore(paths)
    val fetchConfigStore: JsonWebFetchConfigStore = JsonWebFetchConfigStore(paths, cipher)
    val searchConfigStore: JsonWebSearchConfigStore = JsonWebSearchConfigStore(paths, cipher)
    val remoteConfigStore: JsonRemoteConfigStore = JsonRemoteConfigStore(paths, cipher)
    val remoteE2EStateStore: RemoteE2EStateStore = RemoteE2EStateStore(paths.remoteE2EStateFile)
    val backupManager: BackupManager = BackupManager(paths)
    val fileService: WorkspaceFileService = WorkspaceFileService()
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val maxToolSteps: StateFlow<Int> = settingsStore.settings
        .map { it.maxToolSteps }
        .stateIn(scope, SharingStarted.Eagerly, settingsStore.settings.value.maxToolSteps)

    val gateway: DefaultModelGateway = DefaultModelGateway()
    val webSearchService: DeepSeekWebSearchService = DeepSeekWebSearchService()
    val webFetchService: DeepSeekWebFetchService = DeepSeekWebFetchService()
    val providerQuotaService: DefaultProviderQuotaService = DefaultProviderQuotaService()

    val browserEngine: PlaywrightBrowserEngine = PlaywrightBrowserEngine(
        defaultDefaults = {
            val settings = settingsStore.settings.value
            BrowserDefaults(
                width = settings.headlessViewportWidth,
                height = settings.headlessViewportHeight,
                deviceScaleFactor = settings.headlessDeviceScaleFactor,
            )
        },
    )
    val headedBrowser: HeadedBrowserLauncher = HeadedBrowserLauncher(paths.browserDebugProfileDir)
    val browserInstaller: BrowserInstaller = BrowserInstaller()

    val commandTaskManager: CommandTaskManager = CommandTaskManager(scope)
    val toolExecutor: DefaultToolExecutor = DefaultToolExecutor(
        paths = paths,
        commandTaskManager = commandTaskManager,
        searchConfigStore = searchConfigStore,
        webSearchService = webSearchService,
        renderEngine = browserEngine,
        browserAutomation = browserEngine,
        fetchConfigStore = fetchConfigStore,
        webFetchService = webFetchService,
    )
    val sessionManager: DefaultSessionManager = DefaultSessionManager(
        repository = repository,
        gateway = gateway,
        toolExecutor = toolExecutor,
        scope = scope,
        globalDirectory = paths.dataDir.toFile(),
        maxToolSteps = maxToolSteps,
        customInstructions = { settingsStore.settings.value.customInstructions },
    )

    init {
        commandTaskManager.onBackgroundTaskFinished = { completion ->
            sessionManager.onBackgroundTaskFinished(completion)
            notifyBackgroundTaskFinished(completion)
        }
        scope.launch(Dispatchers.IO) {
            runCatching { repository.ensureDefaults() }
        }
    }

    private fun notifyBackgroundTaskFinished(completion: BackgroundTaskCompletion) {
        val settings = settingsStore.settings.value
        if (!settings.notifyBackgroundTasks) return
        scope.launch(Dispatchers.IO) {
            val info = completion.info
            val status = when (info.status) {
                com.wmobile.agent.command.BackgroundTaskStatus.RUNNING -> "运行中"
                com.wmobile.agent.command.BackgroundTaskStatus.COMPLETED -> "已完成"
                com.wmobile.agent.command.BackgroundTaskStatus.FAILED -> "失败"
                com.wmobile.agent.command.BackgroundTaskStatus.KILLED -> "已终止"
            }
            val title = "WMobileAgent 后台任务$status"
            val body = buildString {
                append(info.toolName)
                if (info.description.isNotBlank()) append("：").append(info.description)
                info.exitCode?.let { append("（退出码 ").append(it).append("）") }
            }.take(180)
            sendMacNotification(title, body)
        }
    }

    private fun sendMacNotification(title: String, body: String) {
        if (!AppPaths.isMac()) return
        runCatching {
            val script = "display notification \"${escapeAppleScript(body)}\" with title \"${escapeAppleScript(title)}\""
            val process = ProcessBuilder("/usr/bin/osascript", "-e", script).start()
            process.waitFor(3, TimeUnit.SECONDS)
        }
    }

    private fun escapeAppleScript(text: String): String =
        text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

    private val shutdownStarted = AtomicBoolean(false)

    suspend fun shutdown() {
        if (!shutdownStarted.compareAndSet(false, true)) return
        runCatching { commandTaskManager.shutdown() }
        runCatching { withTimeoutOrNull(3_000) { headedBrowser.shutdown() } }
        runCatching { withTimeoutOrNull(4_000) { browserEngine.shutdown() } }
        runCatching { scope.cancel() }
    }

    fun shutdownBlocking() {
        runCatching {
            runBlocking {
                withTimeoutOrNull(6_000) { shutdown() }
            }
        }
    }
}
