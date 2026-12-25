package com.wmobile.agent.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.wmobile.agent.AppContainer
import com.wmobile.agent.browser.BrowserAction
import com.wmobile.agent.browser.BrowserActionOutcome
import com.wmobile.agent.browser.BrowserActionRequest
import com.wmobile.agent.browser.BrowserEngineStatus
import com.wmobile.agent.browser.WebRenderMode
import com.wmobile.agent.browser.WebRenderRequest
import com.wmobile.agent.browser.WebRenderResult
import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.data.AppSettings
import com.wmobile.agent.data.FileItemUi
import com.wmobile.agent.data.ThemePreference
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderQuotaKind
import com.wmobile.agent.domain.ProviderQuotaResult
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.DEFAULT_REMOTE_DEVICE_ID
import com.wmobile.agent.domain.RemoteConfig
import com.wmobile.agent.domain.RemoteConfigStatus
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.normalizeRemoteRelayUrl
import com.wmobile.agent.domain.validateRemoteDeviceId
import com.wmobile.agent.domain.validateRemoteRelayUrl
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.isValidHttpUrl
import com.wmobile.agent.network.WebFetchCallResult
import com.wmobile.agent.network.WebSearchCallResult
import com.wmobile.agent.remote.RemoteE2E
import com.wmobile.agent.remote.RemoteHostClient
import com.wmobile.agent.remote.RemoteHostPhase
import com.wmobile.agent.remote.RemoteHostStatus
import com.wmobile.agent.runtime.ContextUsageSnapshot
import com.wmobile.agent.runtime.TitleGenerationEvent
import com.wmobile.agent.web.DirectoryWebRoot
import com.wmobile.agent.web.LocalWebServer
import com.wmobile.agent.web.SingleFileWebRoot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.imageio.ImageIO

enum class MainScreen(val label: String) {
    SESSIONS("会话"),
    WORKSPACES("工作区"),
    WEB_DEBUG("H5 调试"),
    TASKS("后台任务"),
    SETTINGS("设置"),
}

data class DiscoveredModelsState(
    val providerId: String,
    val providerName: String,
    val models: List<DiscoveredModel>,
)

sealed interface WebTestState {
    data object Idle : WebTestState
    data object Running : WebTestState
    data class Success(val message: String) : WebTestState
    data class Failure(val message: String) : WebTestState
}

data class WorkspaceBrowserState(
    val workspaceId: String? = null,
    val relativePath: String = "",
    val items: List<FileItemUi> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

data class WebDebugState(
    val serverUrl: String? = null,
    val serverRootPath: String? = null,
    val serverRootIsFile: Boolean = false,
    val serverRunning: Boolean = false,
    val serverError: String? = null,
    val previewUrl: String? = null,
    val previewLoading: Boolean = false,
    val previewImage: ByteArray? = null,
    val previewWidth: Int = 0,
    val previewHeight: Int = 0,
    val previewFullPageTruncated: Boolean = false,
    val previewText: String? = null,
    val previewError: String? = null,
    val previewConsole: String? = null,
    val previewNetwork: String? = null,
    val headedOpen: Boolean = false,
    val headedBusy: Boolean = false,
    val headedUrl: String? = null,
)

data class QuotaUiState(
    val loading: Boolean = false,
    val result: ProviderQuotaResult? = null,
)

/**
 * 桌面端应用状态与业务动作（对应 Android AgentViewModel）。
 */
class AppState(val container: AppContainer) {
    private val repository = container.repository
    private val settingsStore = container.settingsStore
    private val sessionManager = container.sessionManager
    private val gateway = container.gateway
    private val scope = container.scope
    private val paths = container.paths

    // region Global flows

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private val _initializing = MutableStateFlow(true)
    val initializing: StateFlow<Boolean> = _initializing.asStateFlow()

    val workspaces: StateFlow<List<Workspace>> = repository.observeWorkspaces()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val sessions: StateFlow<List<Session>> = repository.observeSessions()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val providers: StateFlow<List<ProviderConfig>> = repository.observeProviders()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val models: StateFlow<List<ModelConfig>> = repository.observeModels()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val providerDecryptionErrors: StateFlow<Map<String, String>> = repository.providerDecryptionErrors

    val settings: StateFlow<AppSettings> = settingsStore.settings
    val activeSessionIds: StateFlow<Set<String>> = sessionManager.activeSessionIds
    val titleGenerationSessionIds: StateFlow<Set<String>> = sessionManager.titleGenerationSessionIds
    val backgroundTasks: StateFlow<List<BackgroundTaskInfo>> = container.commandTaskManager.backgroundTasks
    val runningTaskCount: StateFlow<Int> = container.commandTaskManager.runningTaskCount

    private val _screen = MutableStateFlow(MainScreen.SESSIONS)
    val screen: StateFlow<MainScreen> = _screen.asStateFlow()

    private val _createSessionDialogRequested = MutableStateFlow(false)
    val createSessionDialogRequested: StateFlow<Boolean> = _createSessionDialogRequested.asStateFlow()
    private val _createWorkspaceDialogRequested = MutableStateFlow(false)
    val createWorkspaceDialogRequested: StateFlow<Boolean> = _createWorkspaceDialogRequested.asStateFlow()
    private val _aboutDialogRequested = MutableStateFlow(false)
    val aboutDialogRequested: StateFlow<Boolean> = _aboutDialogRequested.asStateFlow()

    fun requestCreateSessionDialog() {
        _createSessionDialogRequested.value = true
    }

    fun dismissCreateSessionDialog() {
        _createSessionDialogRequested.value = false
    }

    fun requestCreateWorkspaceDialog() {
        _createWorkspaceDialogRequested.value = true
    }

    fun dismissCreateWorkspaceDialog() {
        _createWorkspaceDialogRequested.value = false
    }

    fun requestAboutDialog() {
        _aboutDialogRequested.value = true
    }

    fun dismissAboutDialog() {
        _aboutDialogRequested.value = false
    }

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

    val selectedSession: StateFlow<Session?> =
        combine(sessions, selectedSessionId) { list, id -> list.firstOrNull { it.id == id } }
            .stateIn(scope, SharingStarted.Eagerly, null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<Message>> = selectedSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList())
            else repository.observeMessages(id)
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _contextUsage = MutableStateFlow<ContextUsageSnapshot?>(null)
    val contextUsage: StateFlow<ContextUsageSnapshot?> = _contextUsage.asStateFlow()
    private var contextUsageJob: Job? = null

    private val _composerText = MutableStateFlow("")
    val composerText: StateFlow<String> = _composerText.asStateFlow()
    private val _composerAttachments = MutableStateFlow<List<Attachment>>(emptyList())
    val composerAttachments: StateFlow<List<Attachment>> = _composerAttachments.asStateFlow()
    private val drafts = mutableMapOf<String, ComposerDraft>()
    private val draftLock = Any()

    // endregion

    // region File browser state

    private val _selectedWorkspaceId = MutableStateFlow<String?>(null)
    val selectedWorkspaceId: StateFlow<String?> = _selectedWorkspaceId.asStateFlow()

    private val _workspaceBrowser = MutableStateFlow(WorkspaceBrowserState())
    val workspaceBrowser: StateFlow<WorkspaceBrowserState> = _workspaceBrowser.asStateFlow()

    private val _fileClipboard = MutableStateFlow<FileItemUi?>(null)
    val fileClipboard: StateFlow<FileItemUi?> = _fileClipboard.asStateFlow()
    private var browserLoadToken = 0L

    // endregion

    // region Settings/provider state

    private val _discoveredModels = MutableStateFlow<DiscoveredModelsState?>(null)
    val discoveredModels: StateFlow<DiscoveredModelsState?> = _discoveredModels.asStateFlow()
    private val _loadingModelsProviderId = MutableStateFlow<String?>(null)
    val loadingModelsProviderId: StateFlow<String?> = _loadingModelsProviderId.asStateFlow()
    private val _savingModels = MutableStateFlow(false)
    val savingModels: StateFlow<Boolean> = _savingModels.asStateFlow()

    val webSearchConfig: StateFlow<WebSearchConfigStatus> = container.searchConfigStore.observeConfig()
        .stateIn(scope, SharingStarted.Eagerly, WebSearchConfigStatus.NotConfigured)
    val webFetchConfig: StateFlow<WebFetchConfigStatus> = container.fetchConfigStore.observeConfig()
        .stateIn(scope, SharingStarted.Eagerly, WebFetchConfigStatus.NotConfigured)
    val remoteConfig: StateFlow<RemoteConfigStatus> = container.remoteConfigStore.observeConfig()
        .stateIn(scope, SharingStarted.Eagerly, RemoteConfigStatus.NotConfigured)
    private val _remoteHostStatus = MutableStateFlow(RemoteHostStatus(RemoteHostPhase.DISCONNECTED))
    val remoteHostStatus: StateFlow<RemoteHostStatus> = _remoteHostStatus.asStateFlow()
    private var remoteHostClient: RemoteHostClient? = null
    private var remoteStatusJob: Job? = null
    private val _webSearchTestState = MutableStateFlow<WebTestState>(WebTestState.Idle)
    val webSearchTestState: StateFlow<WebTestState> = _webSearchTestState.asStateFlow()
    private val _webFetchTestState = MutableStateFlow<WebTestState>(WebTestState.Idle)
    val webFetchTestState: StateFlow<WebTestState> = _webFetchTestState.asStateFlow()

    private val _quotas = MutableStateFlow<Map<String, QuotaUiState>>(emptyMap())
    val quotas: StateFlow<Map<String, QuotaUiState>> = _quotas.asStateFlow()

    private val _backups = MutableStateFlow(container.backupManager.listBackups())
    val backups: StateFlow<List<com.wmobile.agent.data.BackupManager.BackupInfo>> = _backups.asStateFlow()

    // endregion

    // region Browser / web debug state

    private val _browserStatus = MutableStateFlow<BrowserEngineStatus?>(null)
    val browserStatus: StateFlow<BrowserEngineStatus?> = _browserStatus.asStateFlow()
    private val _browserStatusLoading = MutableStateFlow(false)
    val browserStatusLoading: StateFlow<Boolean> = _browserStatusLoading.asStateFlow()
    private val _browserInstalling = MutableStateFlow(false)
    val browserInstalling: StateFlow<Boolean> = _browserInstalling.asStateFlow()
    private val _browserInstallLog = MutableStateFlow<List<String>>(emptyList())
    val browserInstallLog: StateFlow<List<String>> = _browserInstallLog.asStateFlow()

    private val _webDebug = MutableStateFlow(WebDebugState())
    val webDebug: StateFlow<WebDebugState> = _webDebug.asStateFlow()
    private var localWebServer: LocalWebServer? = null
    private var previewImageBitmapRef: Pair<ByteArray, ImageBitmap>? = null

    // endregion

    init {
        scope.launch {
            runCatching { repository.ensureDefaults() }
            restoreInitialSelections()
            _initializing.value = false
        }
        scope.launch {
            sessionManager.titleGenerationEvents.collect { event ->
                when (event) {
                    is TitleGenerationEvent.NoContent -> toast("暂无可用于生成标题的对话内容")
                    is TitleGenerationEvent.Failed -> toast("生成标题失败：${event.message}")
                }
            }
        }
        scope.launch {
            container.commandTaskManager.backgroundTasks.collect { tasks ->
                // 仅触发 UI 更新，任务结果通知由 SessionManager/容器负责
                if (tasks.any { it.status == com.wmobile.agent.command.BackgroundTaskStatus.RUNNING }) {
                    // no-op
                }
            }
        }
        scope.launch {
            val status = container.remoteConfigStore.getConfigStatus()
            if (status is RemoteConfigStatus.Ready && status.config.enabled) {
                startRemoteHost(status.config)
            }
        }
    }

    fun saveRemoteConfig(relayUrl: String, deviceId: String, token: String, e2eKey: String, enabled: Boolean) {
        scope.launch {
            try {
                val normalizedUrl = normalizeRemoteRelayUrl(relayUrl)
                val normalizedDevice = deviceId.trim().ifEmpty { DEFAULT_REMOTE_DEVICE_ID }
                val normalizedToken = token.trim()
                val normalizedE2eKey = RemoteE2E.normalizeKey(e2eKey)
                if (enabled || normalizedUrl.isNotEmpty()) {
                    validateRemoteRelayUrl(normalizedUrl)?.let { throw IllegalArgumentException(it) }
                }
                validateRemoteDeviceId(normalizedDevice)?.let { throw IllegalArgumentException(it) }
                if (enabled && normalizedToken.isEmpty()) {
                    throw IllegalArgumentException("启用远程控制前请填写访问令牌")
                }
                if (enabled || normalizedE2eKey.isNotEmpty()) {
                    RemoteE2E.validateKey(normalizedE2eKey)?.let { throw IllegalArgumentException(it) }
                }
                container.remoteConfigStore.saveConfig(
                    normalizedUrl,
                    normalizedDevice,
                    normalizedToken,
                    normalizedE2eKey,
                    enabled,
                )
                val saved = container.remoteConfigStore.getConfigStatus()
                if (enabled && saved is RemoteConfigStatus.Ready) {
                    startRemoteHost(saved.config)
                    toast("已保存远程控制配置，正在加密连接中继")
                } else {
                    stopRemoteHost()
                    toast("已保存远程控制配置（未启用）")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("保存远程控制配置失败：${t.message ?: "未知错误"}")
            }
        }
    }

    private fun startRemoteHost(config: RemoteConfig) {
        stopRemoteHost()
        val e2eError = if (config.e2eKey.isBlank()) {
            "端到端密钥未配置，请在远程控制设置中生成或输入密钥"
        } else {
            RemoteE2E.validateKey(config.e2eKey)
        }
        if (e2eError != null) {
            _remoteHostStatus.value = RemoteHostStatus(RemoteHostPhase.ERROR, e2eError)
            return
        }
        val client = try {
            RemoteHostClient(
                relayUrl = config.relayUrl,
                token = config.token,
                deviceId = config.deviceId,
                e2eKey = RemoteE2E.normalizeKey(config.e2eKey),
                e2eStateStore = container.remoteE2EStateStore,
                repository = repository,
                sessionManager = sessionManager,
                scope = scope,
                defaultModelIdProvider = { settingsStore.settings.value.defaultModelId },
            )
        } catch (t: Throwable) {
            _remoteHostStatus.value = RemoteHostStatus(
                RemoteHostPhase.ERROR,
                "初始化加密远程控制失败：${t.message ?: "未知错误"}",
            )
            return
        }
        remoteHostClient = client
        remoteStatusJob = scope.launch {
            client.status.collect { _remoteHostStatus.value = it }
        }
        client.start()
        _remoteHostStatus.value = client.status.value
    }

    private fun stopRemoteHost() {
        remoteStatusJob?.cancel()
        remoteStatusJob = null
        remoteHostClient?.stop()
        remoteHostClient = null
        _remoteHostStatus.value = RemoteHostStatus(RemoteHostPhase.DISCONNECTED)
    }

    private suspend fun restoreInitialSelections() {
        val settingsValue = settingsStore.settings.value
        val workspaceList = repository.observeWorkspaces().first()
        val chosenWorkspace = workspaceList.firstOrNull { it.id == settingsValue.lastSelectedWorkspaceId }
            ?: workspaceList.firstOrNull()
        if (chosenWorkspace != null) {
            _selectedWorkspaceId.value = chosenWorkspace.id
            loadWorkspaceBrowser(chosenWorkspace, "")
        }
        val sessionList = repository.observeSessions().first()
        val lastSession = sessionList.firstOrNull { it.id == settingsValue.lastSelectedSessionId && !it.archived }
        if (lastSession != null) {
            _selectedSessionId.value = lastSession.id
            refreshContextUsage(lastSession.id)
        }
    }

    fun toast(message: String) {
        _snackbarEvents.tryEmit(message)
    }

    // region Navigation / sessions

    fun openScreen(target: MainScreen) {
        if (target != MainScreen.SESSIONS) {
            selectSession(null)
        }
        _screen.value = target
        if (target == MainScreen.TASKS) {
            // 后台任务来自 StateFlow，无需刷新
        }
        if (target == MainScreen.SETTINGS) {
            if (_browserStatus.value == null && !_browserStatusLoading.value) refreshBrowserStatus()
            _backups.value = container.backupManager.listBackups()
        }
    }

    fun openSessionsHome() {
        selectSession(null)
        _screen.value = MainScreen.SESSIONS
    }

    fun selectSession(sessionId: String?) {
        val current = _selectedSessionId.value
        if (current == sessionId) return
        val currentText = _composerText.value
        val currentAttachments = _composerAttachments.value
        synchronized(draftLock) {
            if (current != null) drafts[current] = ComposerDraft(currentText, currentAttachments)
        }
        _selectedSessionId.value = sessionId
        if (sessionId == null) {
            _composerText.value = ""
            _composerAttachments.value = emptyList()
            _contextUsage.value = null
            settingsStore.setLastSelectedSessionId(null)
        } else {
            val draft = synchronized(draftLock) { drafts[sessionId] } ?: ComposerDraft("", emptyList())
            _composerText.value = draft.text
            _composerAttachments.value = draft.attachments
            settingsStore.setLastSelectedSessionId(sessionId)
            refreshContextUsage(sessionId)
            _screen.value = MainScreen.SESSIONS
        }
    }

    fun refreshContextUsage(sessionId: String) {
        contextUsageJob?.cancel()
        _contextUsage.value = null
        contextUsageJob = scope.launch {
            val usage = runCatching { sessionManager.getContextUsage(sessionId) }.getOrNull()
            if (_selectedSessionId.value == sessionId) _contextUsage.value = usage
        }
    }

    fun createSession(
        workspaceId: String,
        modelId: String,
        title: String,
        autoGenerateTitle: Boolean,
        compressionThreshold: Float,
        reasoningLevel: String?,
        onCreated: ((Session) -> Unit)? = null,
    ) {
        scope.launch {
            try {
                if (repository.getWorkspace(workspaceId) == null) throw IllegalArgumentException("所选工作区不存在")
                val model = repository.getModel(modelId) ?: throw IllegalArgumentException("所选模型不存在")
                val now = System.currentTimeMillis()
                val placeholder = "新会话 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
                val custom = if (autoGenerateTitle) "" else title.trim()
                val effectiveTitle = custom.ifEmpty { placeholder }
                val customized = custom.isNotEmpty()
                val session = Session(
                    id = UUID.randomUUID().toString(),
                    title = effectiveTitle,
                    workspaceId = workspaceId,
                    modelId = modelId,
                    reasoningLevel = resolveReasoningLevel(model, reasoningLevel),
                    compressionThreshold = compressionThreshold.coerceIn(0.2f, 0.95f),
                    autoGenerateTitle = autoGenerateTitle,
                    autoTitleUsed = !autoGenerateTitle,
                    titleCustomized = customized,
                    titleLocked = customized,
                    createdAt = now,
                    updatedAt = now,
                )
                repository.saveSession(session)
                selectSession(session.id)
                onCreated?.invoke(session)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("创建会话失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun updateSession(
        sessionId: String,
        title: String,
        modelId: String,
        compressionThreshold: Float,
        reasoningLevel: String?,
    ) {
        scope.launch {
            try {
                if (sessionId in sessionManager.titleGenerationSessionIds.value) {
                    toast("正在生成标题，请稍候")
                    return@launch
                }
                val session = repository.getSession(sessionId) ?: throw IllegalStateException("会话不存在")
                if (session.archived) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                val trimmedTitle = title.trim()
                if (trimmedTitle.isEmpty()) throw IllegalArgumentException("会话标题不能为空")
                val model = repository.getModel(modelId) ?: throw IllegalArgumentException("所选模型不存在")
                val resolvedReasoning = resolveReasoningLevel(model, reasoningLevel)
                val clampedThreshold = compressionThreshold.coerceIn(0.2f, 0.95f)
                val titleChanged = trimmedTitle != session.title
                val otherChanged = modelId != session.modelId ||
                    resolvedReasoning != session.reasoningLevel ||
                    clampedThreshold != session.compressionThreshold
                repository.saveSession(
                    session.copy(
                        title = trimmedTitle,
                        modelId = modelId,
                        reasoningLevel = resolvedReasoning,
                        compressionThreshold = clampedThreshold,
                        autoTitleUsed = if (titleChanged) true else session.autoTitleUsed,
                        titleCustomized = if (titleChanged) true else session.titleCustomized,
                        titleLocked = if (titleChanged) true else session.titleLocked,
                        updatedAt = if (otherChanged) System.currentTimeMillis() else session.updatedAt,
                    ),
                )
                toast("会话设置已更新")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("更新会话失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun generateTitle(sessionId: String) {
        scope.launch {
            val session = repository.getSession(sessionId) ?: return@launch toast("会话不存在")
            if (session.archived) return@launch toast("已归档，仅供查看")
            if (sessionId in sessionManager.titleGenerationSessionIds.value) return@launch
            runCatching { sessionManager.generateTitle(sessionId) }
                .onFailure { toast("生成标题失败：${it.message ?: "未知错误"}") }
        }
    }

    fun compressSession(sessionId: String) {
        scope.launch {
            val session = repository.getSession(sessionId) ?: return@launch toast("会话不存在")
            if (session.archived) return@launch toast("已归档，仅供查看")
            runCatching { sessionManager.compress(sessionId) }
                .onSuccess { toast("正在压缩会话上下文") }
                .onFailure { toast("压缩上下文失败：${it.message ?: "未知错误"}") }
        }
    }

    fun stopSession(sessionId: String) {
        runCatching { sessionManager.stop(sessionId) }
            .onFailure { toast("停止运行失败：${it.message ?: "未知错误"}") }
    }

    fun deleteSession(sessionId: String) {
        scope.launch {
            try {
                runCatching { sessionManager.stop(sessionId) }
                scope.launch { container.browserEngine.closeSession(sessionId) }
                synchronized(draftLock) { drafts.remove(sessionId) }
                if (_selectedSessionId.value == sessionId) selectSession(null)
                repository.deleteSession(sessionId)
                toast("已删除会话")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("删除会话失败：${t.message ?: "未知错误"}")
            }
        }
    }

    private fun resolveReasoningLevel(model: ModelConfig, level: String?): String? =
        level?.trim()?.takeIf { it.isNotEmpty() && it in model.reasoningLevels }

    fun killBackgroundTask(taskId: String) {
        scope.launch {
            try {
                val info = container.commandTaskManager.killTask(taskId)
                if (info == null) toast("后台任务不存在") else toast("已请求结束后台任务：${info.id}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("结束后台任务失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun clearFinishedBackgroundTasks() {
        container.commandTaskManager.clearFinishedTasks()
        toast("已清除完成的后台任务记录")
    }

    // endregion

    // region Composer / attachments

    fun onComposerTextChange(text: String) {
        _composerText.value = text
    }

    fun removeComposerAttachment(index: Int) {
        _composerAttachments.value = _composerAttachments.value.filterIndexed { i, _ -> i != index }
    }

    fun clearComposer() {
        _composerText.value = ""
        _composerAttachments.value = emptyList()
    }

    fun sendMessage() {
        val sessionId = _selectedSessionId.value ?: return toast("请先选择会话")
        val text = _composerText.value
        val attachments = _composerAttachments.value
        if (text.isBlank() && attachments.isEmpty()) return toast("请输入消息或添加附件")
        scope.launch {
            try {
                val session = repository.getSession(sessionId)
                if (session?.archived == true) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                if (session == null) {
                    toast("会话不存在")
                    return@launch
                }
                sessionManager.sendMessage(
                    sessionId = sessionId,
                    draft = UserMessageDraft(text = text.trim(), attachments = attachments),
                )
                if (_selectedSessionId.value == sessionId) {
                    _composerText.value = ""
                    _composerAttachments.value = emptyList()
                    synchronized(draftLock) { drafts.remove(sessionId) }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("发送失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun addAttachmentFiles(files: List<File>) {
        val sessionId = _selectedSessionId.value ?: return toast("请先选择会话")
        if (files.isEmpty()) return
        scope.launch {
            try {
                val session = repository.getSession(sessionId) ?: throw IllegalStateException("会话不存在")
                if (session.archived) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                val imported = withContext(Dispatchers.IO) {
                    files.mapIndexedNotNull { index, file ->
                        runCatching { importAttachment(sessionId, file) }
                            .onFailure { toast("导入 ${file.name} 失败：${it.message ?: "未知错误"}") }
                            .getOrNull()
                    }
                }
                if (imported.isNotEmpty()) {
                    synchronized(draftLock) {
                        if (_selectedSessionId.value == sessionId) {
                            _composerAttachments.value = _composerAttachments.value + imported
                        } else {
                            val draft = drafts[sessionId] ?: ComposerDraft("", emptyList())
                            drafts[sessionId] = draft.copy(attachments = draft.attachments + imported)
                        }
                    }
                    toast("已添加 ${imported.size} 个附件")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("导入附件失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun addClipboardImage() {
        val sessionId = _selectedSessionId.value ?: return toast("请先选择会话")
        val image = runCatching {
            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
            if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) return@runCatching null
            clipboard.getData(DataFlavor.imageFlavor) as? java.awt.Image
        }.getOrNull()
        if (image == null) {
            toast("剪贴板中没有图片")
            return
        }
        scope.launch {
            try {
                val session = repository.getSession(sessionId) ?: throw IllegalStateException("会话不存在")
                if (session.archived) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                val attachment = withContext(Dispatchers.IO) {
                    val dir = paths.attachmentDir(sessionId).toFile()
                    val file = File(dir, "clipboard-${System.currentTimeMillis()}.png")
                    val buffered = if (image is BufferedImage) image else {
                        val bi = BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB)
                        val g = bi.createGraphics()
                        g.drawImage(image, 0, 0, null)
                        g.dispose()
                        bi
                    }
                    ImageIO.write(buffered, "png", file)
                    Attachment(
                        displayName = file.name,
                        path = file.absolutePath,
                        mimeType = "image/png",
                        kind = AttachmentKind.IMAGE,
                    )
                }
                addAttachmentToSession(sessionId, attachment)
                toast("已添加剪贴板图片")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("粘贴图片失败：${t.message ?: "未知错误"}")
            }
        }
    }

    private fun addAttachmentToSession(sessionId: String, attachment: Attachment) {
        synchronized(draftLock) {
            if (_selectedSessionId.value == sessionId) {
                _composerAttachments.value = _composerAttachments.value + attachment
            } else {
                val draft = drafts[sessionId] ?: ComposerDraft("", emptyList())
                drafts[sessionId] = draft.copy(attachments = draft.attachments + attachment)
            }
        }
    }

    private fun importAttachment(sessionId: String, file: File): Attachment {
        if (!file.exists()) throw IllegalArgumentException("文件不存在：${file.path}")
        val canonical = file.canonicalFile
        val name = canonical.name
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val imageMime = imageMimeFor(ext)
        if (imageMime != null) {
            if (canonical.length() > 20L * 1024 * 1024) {
                throw IllegalArgumentException("图片超过 20 MB 限制：${canonical.length()} 字节")
            }
            val target = File(paths.attachmentDir(sessionId).toFile(), "${UUID.randomUUID()}-${AppPaths.sanitizeFileComponent(name)}")
            canonical.copyTo(target, overwrite = true)
            return Attachment(
                displayName = name,
                path = target.absolutePath,
                mimeType = imageMime,
                kind = AttachmentKind.IMAGE,
            )
        }
        val textLike = FileDialogs.isTextFile(canonical) || isSpecialTextName(name)
        if (textLike) {
            if (canonical.length() > 5L * 1024 * 1024) {
                throw IllegalArgumentException("文本文件超过 5 MB 限制，请改用工作区文件工具读取")
            }
            val bytes = canonical.readBytes()
            if (bytes.any { it == 0.toByte() }) {
                return Attachment(
                    displayName = name,
                    path = canonical.absolutePath,
                    mimeType = "application/octet-stream",
                    kind = AttachmentKind.OTHER_PATH,
                )
            }
            return Attachment(
                displayName = name,
                path = canonical.absolutePath,
                mimeType = mimeForExtension(ext),
                kind = AttachmentKind.TEXT_CONTENT,
                textContent = String(bytes, Charsets.UTF_8),
            )
        }
        return Attachment(
            displayName = name,
            path = canonical.absolutePath,
            mimeType = mimeForExtension(ext),
            kind = AttachmentKind.OTHER_PATH,
        )
    }

    private fun isSpecialTextName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower in setOf("dockerfile", "makefile", ".gitignore", ".gitattributes", ".env", ".editorconfig", "license", "readme")
            || lower.startsWith("dockerfile.")
    }

    private fun imageMimeFor(ext: String): String? = when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        else -> null
    }

    private fun mimeForExtension(ext: String): String = when (ext) {
        "json" -> "application/json"
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "js", "mjs" -> "text/javascript"
        "md", "markdown" -> "text/markdown"
        "csv" -> "text/csv"
        "xml" -> "application/xml"
        else -> if (ext.isEmpty()) "text/plain" else "text/plain"
    }

    // endregion

    // region Workspaces / file browser

    fun selectWorkspace(workspaceId: String?) {
        _selectedWorkspaceId.value = workspaceId
        settingsStore.setLastSelectedWorkspaceId(workspaceId)
        val workspace = workspaces.value.firstOrNull { it.id == workspaceId }
        if (workspace == null) {
            browserLoadToken++
            _workspaceBrowser.value = WorkspaceBrowserState()
            return
        }
        loadWorkspaceBrowser(workspace, "")
    }

    private fun loadWorkspaceBrowser(workspace: Workspace, relativePath: String) {
        val token = ++browserLoadToken
        _workspaceBrowser.value = WorkspaceBrowserState(
            workspaceId = workspace.id,
            relativePath = relativePath,
            items = emptyList(),
            loading = true,
            error = null,
        )
        scope.launch {
            try {
                val items = withContext(Dispatchers.IO) { container.fileService.list(workspace, relativePath) }
                if (token != browserLoadToken) return@launch
                _workspaceBrowser.value = WorkspaceBrowserState(
                    workspaceId = workspace.id,
                    relativePath = relativePath,
                    items = items,
                    loading = false,
                    error = null,
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (token != browserLoadToken) return@launch
                _workspaceBrowser.value = WorkspaceBrowserState(
                    workspaceId = workspace.id,
                    relativePath = relativePath,
                    items = emptyList(),
                    loading = false,
                    error = t.message ?: "读取目录失败",
                )
            }
        }
    }

    fun refreshWorkspaceBrowser() {
        val workspace = workspaces.value.firstOrNull { it.id == _selectedWorkspaceId.value } ?: return
        loadWorkspaceBrowser(workspace, _workspaceBrowser.value.relativePath)
    }

    fun openWorkspaceDirectory(relativePath: String) {
        val workspace = workspaces.value.firstOrNull { it.id == _selectedWorkspaceId.value } ?: return
        loadWorkspaceBrowser(workspace, relativePath)
    }

    fun goUpWorkspaceDirectory() {
        val current = _workspaceBrowser.value.relativePath
        if (current.isEmpty()) return
        val parent = current.substringBeforeLast('/', "")
        openWorkspaceDirectory(parent)
    }

    fun createWorkspace(name: String, rootPath: String) {
        scope.launch {
            try {
                val raw = rootPath.trim()
                if (raw.isEmpty()) throw IllegalArgumentException("请输入工作区目录路径")
                val expanded = if (raw == "~") System.getProperty("user.home")
                else if (raw.startsWith("~/")) System.getProperty("user.home") + raw.substring(1)
                else raw
                val dir = File(expanded).canonicalFile
                if (dir.exists() && !dir.isDirectory) throw IllegalArgumentException("路径不是目录：${dir.path}")
                if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                    throw IllegalArgumentException("无法创建目录：${dir.path}")
                }
                val workspace = Workspace(
                    id = UUID.randomUUID().toString(),
                    name = name.trim().ifEmpty { dir.name.ifBlank { "工作区" } },
                    rootPath = dir.path,
                    createdAt = System.currentTimeMillis(),
                )
                repository.saveWorkspace(workspace)
                selectWorkspace(workspace.id)
                toast("已创建工作区：${workspace.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("创建工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun renameWorkspace(workspaceId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return toast("请输入工作区名称")
        scope.launch {
            try {
                val workspace = repository.getWorkspace(workspaceId) ?: throw IllegalStateException("工作区不存在")
                repository.saveWorkspace(workspace.copy(name = trimmed))
                toast("已重命名工作区：$trimmed")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("重命名工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteWorkspace(workspaceId: String) {
        scope.launch {
            try {
                val workspaceSessions = repository.observeSessions().first().filter { it.workspaceId == workspaceId }
                val activeIds = sessionManager.activeSessionIds.value
                val now = System.currentTimeMillis()
                workspaceSessions.forEach { session ->
                    if (session.id in activeIds) runCatching { sessionManager.stop(session.id) }
                    scope.launch { container.browserEngine.closeSession(session.id) }
                    repository.saveSession(session.copy(archived = true, updatedAt = now))
                    if (_selectedSessionId.value == session.id) selectSession(null)
                    synchronized(draftLock) { drafts.remove(session.id) }
                }
                repository.deleteWorkspace(workspaceId)
                if (_selectedWorkspaceId.value == workspaceId) {
                    val next = repository.observeWorkspaces().first().firstOrNull()
                    consentNextWorkspace(next)
                } else {
                    refreshWorkspaceBrowser()
                }
                toast("已删除工作区，关联会话已归档（本地文件保留）")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("删除工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    private fun consentNextWorkspace(next: Workspace?) {
        if (next == null) {
            _selectedWorkspaceId.value = null
            _workspaceBrowser.value = WorkspaceBrowserState()
            settingsStore.setLastSelectedWorkspaceId(null)
        } else {
            selectWorkspace(next.id)
        }
    }

    private fun currentWorkspace(): Workspace? = workspaces.value.firstOrNull { it.id == _selectedWorkspaceId.value }

    fun createFileInBrowser(name: String, content: String = "") {
        val workspace = currentWorkspace() ?: return toast("请先选择工作区")
        val relativeDir = _workspaceBrowser.value.relativePath
        scope.launch {
            try {
                val item = withContext(Dispatchers.IO) { container.fileService.createFile(workspace, relativeDir, name, content) }
                toast("已创建文件：${item.name}")
                refreshWorkspaceBrowser()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("创建文件失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun createDirectoryInBrowser(name: String) {
        val workspace = currentWorkspace() ?: return toast("请先选择工作区")
        val relativeDir = _workspaceBrowser.value.relativePath
        scope.launch {
            try {
                val item = withContext(Dispatchers.IO) { container.fileService.createDirectory(workspace, relativeDir, name) }
                toast("已创建目录：${item.name}")
                refreshWorkspaceBrowser()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("创建目录失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun renameBrowserItem(item: FileItemUi, newName: String) {
        val workspace = currentWorkspace() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { container.fileService.rename(workspace, item.relativePath, newName) }
                toast("已重命名：${item.name} → ${newName.trim()}")
                refreshWorkspaceBrowser()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("重命名失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteBrowserItem(item: FileItemUi) {
        val workspace = currentWorkspace() ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { container.fileService.delete(workspace, item.relativePath) }
                toast("已删除：${item.name}")
                refreshWorkspaceBrowser()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("删除失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun copyBrowserItem(item: FileItemUi) {
        _fileClipboard.value = item
        toast("已复制：${item.name}")
    }

    fun cancelBrowserCopy() {
        _fileClipboard.value = null
    }

    fun pasteIntoCurrentDirectory() {
        val clip = _fileClipboard.value ?: return toast("剪贴板为空")
        val workspace = currentWorkspace() ?: return toast("请先选择工作区")
        val destDir = _workspaceBrowser.value.relativePath
        scope.launch {
            try {
                val item = withContext(Dispatchers.IO) {
                    container.fileService.copyWithinWorkspace(workspace, clip.relativePath, destDir)
                }
                toast("已粘贴：${item.name}")
                refreshWorkspaceBrowser()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("粘贴失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun importExternalFilesIntoCurrentDirectory(files: List<File>) {
        if (files.isEmpty()) return
        val workspace = currentWorkspace() ?: return toast("请先选择工作区")
        val destDir = _workspaceBrowser.value.relativePath
        scope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    container.fileService.importExternalFiles(workspace, destDir, files)
                }
                toast("已导入 ${items.size} 个项目到当前目录")
                refreshWorkspaceBrowser()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("导入失败：${t.message ?: "未知错误"}")
            }
        }
    }

    suspend fun readWorkspaceTextFile(item: FileItemUi): String {
        val workspace = currentWorkspace() ?: throw IllegalStateException("请先选择工作区")
        return withContext(Dispatchers.IO) { container.fileService.readText(workspace, item.relativePath) }
    }

    suspend fun writeWorkspaceTextFile(item: FileItemUi, content: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val workspace = currentWorkspace() ?: throw IllegalStateException("请先选择工作区")
            container.fileService.writeText(workspace, item.relativePath, content)
            refreshWorkspaceBrowser()
        }
    }

    // endregion

    // region Settings: providers / models / web configs / browser

    fun setDefaultModel(modelId: String) {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return toast("请选择默认模型")
        scope.launch {
            try {
                if (repository.getModel(trimmed) == null) throw IllegalArgumentException("所选模型不存在")
                settingsStore.setDefaultModelId(trimmed)
                toast("已设置默认模型")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("设置默认模型失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun saveProvider(provider: ProviderConfig) {
        scope.launch {
            try {
                if (provider.name.isBlank()) throw IllegalArgumentException("请输入供应商名称")
                if (provider.baseUrl.isBlank()) throw IllegalArgumentException("请输入 Base URL")
                if (provider.modelsUrl.isBlank()) throw IllegalArgumentException("请输入 Models URL")
                val cleaned = provider.copy(
                    name = provider.name.trim(),
                    baseUrl = provider.baseUrl.trim(),
                    modelsUrl = provider.modelsUrl.trim(),
                    apiKey = provider.apiKey.trim(),
                    userAgent = provider.userAgent.trim().ifBlank { "WMobileAgent/1.0" },
                    headers = provider.headers
                        .mapKeys { it.key.trim() }
                        .filterKeys { it.isNotEmpty() }
                        .mapValues { it.value.trim() }
                        .filterValues { it.isNotEmpty() },
                )
                EndpointSecurityPolicy.validateProviderEndpoint(cleaned.baseUrl, cleaned.allowCleartext)?.let {
                    throw IllegalArgumentException("Base URL：$it")
                }
                EndpointSecurityPolicy.validateProviderEndpoint(cleaned.modelsUrl, cleaned.allowCleartext)?.let {
                    throw IllegalArgumentException("Models URL：$it")
                }
                repository.saveProvider(cleaned)
                toast("已保存供应商：${cleaned.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("保存供应商失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteProvider(providerId: String) {
        scope.launch {
            try {
                val modelsForProvider = repository.observeModels().first().filter { it.providerId == providerId }
                if (settingsStore.settings.value.defaultModelId in modelsForProvider.map { it.id }) {
                    settingsStore.setDefaultModelId(null)
                }
                modelsForProvider.forEach { repository.deleteModel(it.id) }
                repository.deleteProvider(providerId)
                toast("已删除供应商及其模型配置")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("删除供应商失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun saveModel(model: ModelConfig) {
        scope.launch {
            try {
                if (model.remoteId.isBlank()) throw IllegalArgumentException("请输入 remoteId")
                if (model.displayName.isBlank()) throw IllegalArgumentException("请输入模型显示名称")
                if (model.maxOutputTokens <= 0) throw IllegalArgumentException("maxOutput 必须大于 0")
                if (model.contextWindow <= 0) throw IllegalArgumentException("contextWindow 必须大于 0")
                if (repository.getProvider(model.providerId) == null) throw IllegalArgumentException("请先保存所属供应商")
                repository.saveModel(
                    model.copy(
                        remoteId = model.remoteId.trim(),
                        displayName = model.displayName.trim(),
                        reasoningLevels = model.reasoningLevels.map { it.trim() }.filter { it.isNotEmpty() },
                    ),
                )
                toast("已保存模型：${model.displayName.trim()}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("保存模型失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteModel(modelId: String) {
        scope.launch {
            try {
                if (settingsStore.settings.value.defaultModelId == modelId) settingsStore.setDefaultModelId(null)
                repository.deleteModel(modelId)
                toast("已删除模型")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("删除模型失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun fetchProviderModels(provider: ProviderConfig) {
        if (_loadingModelsProviderId.value != null) return
        _loadingModelsProviderId.value = provider.id
        scope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) { gateway.listModels(provider) }
                    .distinctBy { it.remoteId }
                _discoveredModels.value = DiscoveredModelsState(provider.id, provider.name.ifBlank { provider.id }, fetched)
                if (fetched.isEmpty()) toast("未获取到模型列表")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("获取模型列表失败：${t.message ?: "未知错误"}")
            } finally {
                _loadingModelsProviderId.value = null
            }
        }
    }

    fun dismissDiscoveredModels() {
        _discoveredModels.value = null
    }

    fun saveDiscoveredModels(providerId: String, discovered: List<DiscoveredModel>) {
        if (_savingModels.value) return
        if (discovered.isEmpty()) return toast("请选择要保存的模型")
        _savingModels.value = true
        scope.launch {
            try {
                val existing = repository.observeModels().first()
                discovered.forEach { item ->
                    val match = existing.firstOrNull { it.providerId == providerId && it.remoteId == item.remoteId }
                    if (match != null) {
                        repository.saveModel(
                            match.copy(
                                displayName = match.displayName.ifBlank { item.displayName.ifBlank { item.remoteId } },
                                reasoningLevels = if (item.reasoningLevels.isNotEmpty()) item.reasoningLevels else match.reasoningLevels,
                                maxOutputTokens = item.maxOutputTokens,
                                contextWindow = item.contextWindow,
                                supportsImages = item.supportsImages,
                            ),
                        )
                    } else {
                        repository.saveModel(
                            ModelConfig(
                                id = UUID.randomUUID().toString(),
                                providerId = providerId,
                                remoteId = item.remoteId,
                                displayName = item.displayName.ifBlank { item.remoteId },
                                reasoningLevels = item.reasoningLevels,
                                maxOutputTokens = item.maxOutputTokens,
                                contextWindow = item.contextWindow,
                                supportsImages = item.supportsImages,
                            ),
                        )
                    }
                }
                _discoveredModels.value = null
                toast("已保存 ${discovered.size} 个模型")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("保存模型列表失败：${t.message ?: "未知错误"}")
            } finally {
                _savingModels.value = false
            }
        }
    }

    fun saveWebSearchConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        scope.launch {
            try {
                val url = baseUrl.trim()
                val key = apiKey.trim()
                if (key.isEmpty()) throw IllegalArgumentException("请输入 API Key")
                EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)?.let { throw IllegalArgumentException(it) }
                container.searchConfigStore.saveConfig(url, key, enabled)
                _webSearchTestState.value = WebTestState.Idle
                toast("已保存网页搜索配置")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("保存网页搜索配置失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun testWebSearchConfig() {
        if (_webSearchTestState.value is WebTestState.Running) return
        _webSearchTestState.value = WebTestState.Running
        scope.launch {
            try {
                val status = container.searchConfigStore.getConfigStatus()
                val failure = when (status) {
                    WebSearchConfigStatus.NotConfigured -> "尚未保存网页搜索配置，请先填写并保存后再测试连接。"
                    is WebSearchConfigStatus.DecryptionFailed -> status.message
                    is WebSearchConfigStatus.Ready -> {
                        val c = status.config
                        when {
                            c.apiKey.isBlank() -> "网页搜索未配置 API Key。"
                            !isValidHttpUrl(c.baseUrl) -> "网页搜索 API 地址无效。"
                            else -> EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(c.baseUrl)?.let { "网页搜索 API 地址无效：$it。" }
                        }
                    }
                }
                if (failure != null) {
                    _webSearchTestState.value = WebTestState.Failure(failure)
                    return@launch
                }
                val config = (status as WebSearchConfigStatus.Ready).config
                when (val result = container.webSearchService.search(config.baseUrl, config.apiKey, "DeepSeek", 1, false, 10)) {
                    is WebSearchCallResult.Success -> _webSearchTestState.value = WebTestState.Success(
                        if (result.results.isEmpty()) "连接成功：搜索 API 返回 0 条结果" else "连接成功：搜索 API 返回 ${result.results.size} 条结果",
                    )
                    is WebSearchCallResult.Failure -> _webSearchTestState.value = WebTestState.Failure(result.message)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _webSearchTestState.value = WebTestState.Failure("测试连接失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun saveWebFetchConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        scope.launch {
            try {
                val url = baseUrl.trim()
                val key = apiKey.trim()
                if (key.isEmpty()) throw IllegalArgumentException("请输入 API Key")
                EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)?.let { throw IllegalArgumentException(it) }
                container.fetchConfigStore.saveConfig(url, key, enabled)
                _webFetchTestState.value = WebTestState.Idle
                toast("已保存网页获取配置")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("保存网页获取配置失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun testWebFetchConfig() {
        if (_webFetchTestState.value is WebTestState.Running) return
        _webFetchTestState.value = WebTestState.Running
        scope.launch {
            try {
                val status = container.fetchConfigStore.getConfigStatus()
                val failure = when (status) {
                    WebFetchConfigStatus.NotConfigured -> "尚未保存网页获取配置，请先填写并保存后再测试连接。"
                    is WebFetchConfigStatus.DecryptionFailed -> status.message
                    is WebFetchConfigStatus.Ready -> {
                        val c = status.config
                        when {
                            c.apiKey.isBlank() -> "网页获取未配置 API Key。"
                            !isValidHttpUrl(c.baseUrl) -> "网页获取 API 地址无效。"
                            else -> EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(c.baseUrl)?.let { "网页获取 API 地址无效：$it。" }
                        }
                    }
                }
                if (failure != null) {
                    _webFetchTestState.value = WebTestState.Failure(failure)
                    return@launch
                }
                val config = (status as WebFetchConfigStatus.Ready).config
                when (val result = container.webFetchService.fetch(config.baseUrl, config.apiKey, "https://example.com", 10)) {
                    is WebFetchCallResult.Success -> {
                        val title = result.title?.trim().orEmpty()
                        _webFetchTestState.value = WebTestState.Success(
                            if (title.isNotEmpty()) "连接成功：返回《$title》（${result.content.length} 字符 Markdown）"
                            else "连接成功：返回 ${result.content.length} 字符 Markdown",
                        )
                    }
                    is WebFetchCallResult.Failure -> _webFetchTestState.value = WebTestState.Failure(result.message)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _webFetchTestState.value = WebTestState.Failure("测试连接失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun refreshProviderQuota(provider: ProviderConfig) {
        if (ProviderQuotaKind.fromProviderId(provider.id) == null) {
            toast("仅内置 DeepSeek / OpenCode 供应商支持额度查询")
            return
        }
        if (_quotas.value[provider.id]?.loading == true) return
        _quotas.value = _quotas.value + (provider.id to QuotaUiState(loading = true))
        scope.launch {
            val result = runCatching { container.providerQuotaService.query(provider) }
                .getOrElse { ProviderQuotaResult.Failure("查询额度失败：${it.message ?: "未知错误"}") }
            _quotas.value = _quotas.value + (provider.id to QuotaUiState(loading = false, result = result))
        }
    }

    fun setFontScale(preference: FontScalePreference) = settingsStore.setFontScale(preference)
    fun setTheme(preference: ThemePreference) = settingsStore.setTheme(preference)
    fun setCloseToTray(enabled: Boolean) = settingsStore.setCloseToTray(enabled)
    fun setNotifyBackgroundTasks(enabled: Boolean) = settingsStore.setNotifyBackgroundTasks(enabled)
    fun setCustomInstructions(text: String) = settingsStore.setCustomInstructions(text)
    fun setHeadlessViewport(width: Int, height: Int, deviceScaleFactor: Double) =
        settingsStore.setHeadlessViewport(width, height, deviceScaleFactor)

    fun setMaxToolSteps(steps: Int) {
        if (!ToolStepLimit.isValid(steps)) {
            toast("工具步骤上限必须在 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX} 之间（含边界）")
            return
        }
        runCatching { settingsStore.setMaxToolSteps(steps) }
            .onSuccess { toast("已设置工具步骤上限：$steps") }
            .onFailure { toast("保存工具步骤上限失败：${it.message ?: "未知错误"}") }
    }

    fun refreshBrowserStatus() {
        if (_browserStatusLoading.value) return
        _browserStatusLoading.value = true
        scope.launch {
            val status = runCatching { container.browserEngine.status() }.getOrElse {
                BrowserEngineStatus(available = false, message = "检测失败：${it.message ?: "未知错误"}")
            }
            _browserStatus.value = status
            _browserStatusLoading.value = false
        }
    }

    fun installChromium() {
        if (_browserInstalling.value) return
        _browserInstalling.value = true
        _browserInstallLog.value = emptyList()
        scope.launch {
            try {
                val result = container.browserInstaller.install { line ->
                    _browserInstallLog.value = (_browserInstallLog.value + line).takeLast(80)
                }
                result.onSuccess {
                    toast("Chromium 安装完成")
                }.onFailure {
                    toast("Chromium 安装失败：${it.message ?: "未知错误"}")
                }
            } finally {
                _browserInstalling.value = false
                _browserStatus.value = null
                refreshBrowserStatus()
            }
        }
    }

    fun testHeadlessBrowser() {
        scope.launch {
            try {
                val dir = paths.cacheSubdir("browser-selftest")
                val file = File(dir.toFile(), "selftest.html")
                file.writeText("<!doctype html><html><body><h1 id=\"ok\">无头浏览器正常</h1><script>document.getElementById('ok').textContent='无头浏览器正常 ✓ '+ (6*7);</script></body></html>")
                val result = container.browserEngine.render(
                    WebRenderRequest(
                        url = file.toPath().toUri().toString(),
                        mode = WebRenderMode.TEXT,
                        waitMillis = 100,
                        allowedFileRoot = dir.toString(),
                        timeoutMillis = 20_000,
                    ),
                )
                when (result) {
                    is WebRenderResult.Content -> toast("测试通过：${result.text.trim().take(80)}")
                    is WebRenderResult.Screenshot -> toast("测试异常：返回了截图")
                    is WebRenderResult.Failure -> toast("测试失败：${result.message}")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("测试失败：${t.message ?: "未知错误"}")
            }
        }
    }

    // endregion

    // region Backup

    fun exportBackup(destination: Path? = null) {
        scope.launch {
            try {
                val target = withContext(Dispatchers.IO) { container.backupManager.exportBackup(destination) }
                _backups.value = container.backupManager.listBackups()
                toast("备份已导出：${target.toAbsolutePath()}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("导出备份失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun importBackup(file: Path) {
        scope.launch {
            try {
                stopWebServerInternal()
                runCatching { container.headedBrowser.closeWindow() }
                runCatching { container.browserEngine.closeAllSessions() }
                val safety = withContext(Dispatchers.IO) { container.backupManager.importBackup(file) }
                repository.reloadFromDisk()
                settingsStore.reload()
                container.fetchConfigStore.reload()
                container.searchConfigStore.reload()
                container.remoteConfigStore.reload()
                val restoredRemote = container.remoteConfigStore.getConfigStatus()
                if (restoredRemote is RemoteConfigStatus.Ready && restoredRemote.config.enabled) {
                    startRemoteHost(restoredRemote.config)
                } else {
                    stopRemoteHost()
                }
                _selectedSessionId.value = null
                _selectedWorkspaceId.value = null
                browserLoadToken++
                _workspaceBrowser.value = WorkspaceBrowserState()
                _composerText.value = ""
                _composerAttachments.value = emptyList()
                synchronized(draftLock) { drafts.clear() }
                _discoveredModels.value = null
                _quotas.value = emptyMap()
                _backups.value = container.backupManager.listBackups()
                restoreInitialSelections()
                toast("备份已恢复（恢复前数据已自动备份至 ${safety.fileName}）")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("导入备份失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun refreshBackups() {
        _backups.value = container.backupManager.listBackups()
    }

    // endregion

    // region Web debug (H5)

    fun startWebServerForPath(rawPath: String) {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) {
            _webDebug.value = _webDebug.value.copy(serverError = "请选择目录或 HTML 文件")
            return
        }
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { File(trimmed).canonicalFile }
                if (!file.exists()) throw IllegalArgumentException("路径不存在：${file.path}")
                val isFile = file.isFile
                if (isFile && !file.name.lowercase().let { it.endsWith(".html") || it.endsWith(".htm") }) {
                    throw IllegalArgumentException("单文件模式仅支持 HTML 文件：${file.name}")
                }
                if (!isFile && !file.isDirectory) throw IllegalArgumentException("路径既不是目录也不是文件")
                val root = if (isFile) SingleFileWebRoot(file) else DirectoryWebRoot(file)
                val newServer = LocalWebServer(root)
                withContext(Dispatchers.IO) { newServer.start() }
                stopWebServerInternal()
                localWebServer = newServer
                val url = newServer.baseUrl + "/"
                _webDebug.value = _webDebug.value.copy(
                    serverUrl = url,
                    serverRootPath = file.path,
                    serverRootIsFile = isFile,
                    serverRunning = true,
                    serverError = null,
                    headedOpen = container.headedBrowser.isOpen,
                )
                toast("本地静态服务已启动：$url")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _webDebug.value = _webDebug.value.copy(
                    serverRunning = false,
                    serverError = t.message ?: "启动本地服务失败",
                )
                toast("启动本地服务失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun stopWebServer() {
        stopWebServerInternal()
        _webDebug.value = _webDebug.value.copy(
            serverUrl = null,
            serverRunning = false,
            serverRootPath = null,
            serverRootIsFile = false,
            serverError = null,
        )
        toast("本地静态服务已停止")
    }

    private fun stopWebServerInternal() {
        runCatching { localWebServer?.close() }
        localWebServer = null
    }

    fun openWebDebugUrl(url: String, useHeadedChromium: Boolean) {
        val target = url.trim()
        if (target.isEmpty()) return toast("请输入要打开的 URL")
        if (!useHeadedChromium) {
            FileDialogs.openUrlInSystemBrowser(target)
            return
        }
        if (_webDebug.value.headedBusy) return
        _webDebug.value = _webDebug.value.copy(headedBusy = true)
        scope.launch {
            val result = runCatching { container.headedBrowser.navigate(target) }.getOrElse { Result.failure(it) }
            result.onSuccess {
                _webDebug.value = _webDebug.value.copy(
                    headedOpen = true,
                    headedBusy = false,
                    headedUrl = target,
                )
            }.onFailure { error ->
                _webDebug.value = _webDebug.value.copy(
                    headedOpen = container.headedBrowser.isOpen,
                    headedBusy = false,
                )
                toast("打开调试浏览器失败：${error.message ?: "未知错误"}")
            }
        }
    }

    fun closeHeadedBrowser() {
        scope.launch {
            runCatching { container.headedBrowser.closeWindow() }
            _webDebug.value = _webDebug.value.copy(headedOpen = false, headedUrl = null)
            toast("已关闭调试浏览器窗口")
        }
    }

    fun previewWebDebug(url: String, viewportWidth: Int, viewportHeight: Int, waitMillis: Int, fullPage: Boolean) {
        val target = url.trim()
        if (target.isEmpty()) return toast("请输入要预览的 URL")
        val debug = _webDebug.value
        if (debug.previewLoading) return
        val current = debug.copy(
            previewLoading = true,
            previewError = null,
            previewUrl = target,
        )
        _webDebug.value = current
        scope.launch {
            try {
                val rootPath = debug.serverRootPath?.let { raw ->
                    val f = File(raw)
                    if (debug.serverRootIsFile) f.parentFile?.absolutePath ?: raw else raw
                } ?: _workspaceBrowser.value.workspaceId?.let { id ->
                    workspaces.value.firstOrNull { it.id == id }?.rootPath
                }.orEmpty()
                val sessionId = "__wmobile_h5_debug__"
                val outcome = executeDebugSequence(sessionId, rootPath, target, viewportWidth, viewportHeight, waitMillis, fullPage)
                if (outcome.error != null || outcome.image == null) {
                    _webDebug.value = _webDebug.value.copy(
                        previewLoading = false,
                        previewError = outcome.error ?: "预览失败",
                        previewImage = null,
                        previewText = null,
                        previewConsole = null,
                        previewNetwork = null,
                    )
                } else {
                    _webDebug.value = _webDebug.value.copy(
                        previewLoading = false,
                        previewImage = outcome.image.bytes,
                        previewWidth = outcome.image.width,
                        previewHeight = outcome.image.height,
                        previewFullPageTruncated = outcome.image.fullPageTruncated,
                        previewText = outcome.text,
                        previewConsole = outcome.console,
                        previewNetwork = outcome.network,
                        previewError = null,
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _webDebug.value = _webDebug.value.copy(
                    previewLoading = false,
                    previewError = t.message ?: "预览失败",
                )
            }
        }
    }

    private data class DebugSequenceResult(
        val image: BrowserActionOutcome.Screenshot?,
        val error: String?,
        val text: String? = null,
        val console: String? = null,
        val network: String? = null,
    )

    private suspend fun executeDebugSequence(
        sessionId: String,
        workspaceRoot: String,
        url: String,
        viewportWidth: Int,
        viewportHeight: Int,
        waitMillis: Int,
        fullPage: Boolean,
    ): DebugSequenceResult {
        val openOutcome = container.browserEngine.execute(
            BrowserActionRequest(
                sessionId = sessionId,
                workspaceRoot = workspaceRoot,
                action = BrowserAction.Open(
                    url = url,
                    waitUntil = "load",
                    waitMillis = waitMillis,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    timeoutMillis = 30_000,
                ),
            ),
        )
        if (openOutcome is BrowserActionOutcome.Failure) {
            return DebugSequenceResult(image = null, error = openOutcome.message)
        }
        val shotOutcome = container.browserEngine.execute(
            BrowserActionRequest(
                sessionId = sessionId,
                workspaceRoot = workspaceRoot,
                action = BrowserAction.Screenshot(fullPage = fullPage, timeoutMillis = 30_000),
            ),
        )
        if (shotOutcome !is BrowserActionOutcome.Screenshot) {
            val message = (shotOutcome as? BrowserActionOutcome.Failure)?.message ?: "截图失败"
            return DebugSequenceResult(image = null, error = message)
        }
        val snapshot = container.browserEngine.execute(
            BrowserActionRequest(
                sessionId = sessionId,
                workspaceRoot = workspaceRoot,
                action = BrowserAction.Snapshot(includeText = true, includeInteractive = false, maxChars = 8000),
            ),
        ) as? BrowserActionOutcome.Text
        val console = (container.browserEngine.execute(
            BrowserActionRequest(sessionId, workspaceRoot, BrowserAction.ConsoleLogs(clear = true)),
        ) as? BrowserActionOutcome.Text)?.content
        val network = (container.browserEngine.execute(
            BrowserActionRequest(sessionId, workspaceRoot, BrowserAction.NetworkLogs(clear = true)),
        ) as? BrowserActionOutcome.Text)?.content
        return DebugSequenceResult(
            image = shotOutcome,
            error = null,
            text = snapshot?.content,
            console = console,
            network = network,
        )
    }

    fun screenshotToBitmap(bytes: ByteArray): ImageBitmap? {
        val cached = previewImageBitmapRef
        if (cached != null && cached.first === bytes) return cached.second
        return runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
        }.getOrNull()?.also { previewImageBitmapRef = bytes to it }
    }

    // endregion

    // region Shutdown

    fun shutdown() {
        stopRemoteHost()
        stopWebServerInternal()
        container.shutdownBlocking()
    }

    // endregion

    private data class ComposerDraft(
        val text: String,
        val attachments: List<Attachment>,
    )
}
