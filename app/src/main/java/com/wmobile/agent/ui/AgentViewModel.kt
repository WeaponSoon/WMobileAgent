package com.wmobile.agent.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.GitAuthDecision
import com.wmobile.agent.domain.GitAuthRequest
import com.wmobile.agent.domain.GitCredentialSummary
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderQuotaData
import com.wmobile.agent.domain.ProviderQuotaKind
import com.wmobile.agent.domain.ProviderQuotaResult
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.SessionHistoryPolicy
import com.wmobile.agent.domain.SubagentPreset
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.DEFAULT_DEEPSEEK_FETCH_BASE_URL
import com.wmobile.agent.domain.DEFAULT_DEEPSEEK_SEARCH_BASE_URL
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.domain.isValidHttpUrl
import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.command.BackgroundTaskOutput
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.command.GitAuthManager
import com.wmobile.agent.command.GitCommandService
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.network.ProviderQuotaService
import com.wmobile.agent.network.WebFetchCallResult
import com.wmobile.agent.network.WebFetchService
import com.wmobile.agent.network.WebSearchCallResult
import com.wmobile.agent.network.WebSearchService
import com.wmobile.agent.remote.ModelRelayConfig
import com.wmobile.agent.runtime.ContextUsageSnapshot
import com.wmobile.agent.runtime.SessionManager
import com.wmobile.agent.runtime.TitleGenerationEvent
import com.wmobile.agent.data.FileBrowserRepository
import com.wmobile.agent.data.FileItem
import com.wmobile.agent.data.ShareManager
import com.wmobile.agent.data.SharedFile
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.data.TextReadingProgress
import com.wmobile.agent.data.TextReadingProgressStore
import com.wmobile.agent.tts.TtsManager
import com.wmobile.agent.tts.TtsModelState
import com.wmobile.agent.tts.TtsOwnerKeys
import com.wmobile.agent.tts.TtsPlaybackState
import java.io.File
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PickedFile(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
)

data class PendingTextImport(
    val sessionId: String,
    val file: PickedFile,
)

data class IncomingShareState(
    val batchId: String? = null,
    val staging: Boolean = true,
    val files: List<SharedFile> = emptyList(),
    val error: String? = null,
    val busy: Boolean = false,
    val statusText: String? = null,
)

data class PublicPermissionRequest(
    val id: Long,
    val workspaceName: String,
    val requestedPath: String,
    val intent: Intent?,
    val useLegacyPermission: Boolean,
)

data class DiscoveredModelsState(
    val providerId: String,
    val providerName: String,
    val models: List<DiscoveredModel>,
)

data class WebSearchConfigUiState(
    val loading: Boolean = true,
    val baseUrl: String = DEFAULT_DEEPSEEK_SEARCH_BASE_URL,
    val apiKey: String = "",
    val enabled: Boolean = false,
    val keyError: String? = null,
)

sealed interface WebSearchTestState {
    data object Idle : WebSearchTestState
    data object Running : WebSearchTestState
    data class Success(val message: String) : WebSearchTestState
    data class Failure(val message: String) : WebSearchTestState
}

data class WebFetchConfigUiState(
    val loading: Boolean = true,
    val baseUrl: String = DEFAULT_DEEPSEEK_FETCH_BASE_URL,
    val apiKey: String = "",
    val enabled: Boolean = false,
    val keyError: String? = null,
)

data class ProviderQuotaUiState(
    val loading: Boolean = false,
    val data: ProviderQuotaData? = null,
    val error: String? = null,
    val updatedAt: Long? = null,
)

private data class QuotaCacheEntry(
    val fingerprint: String,
    val result: ProviderQuotaResult,
    val fetchedAt: Long,
    var lastManualAttemptAt: Long = 0L,
)

sealed interface WebFetchTestState {
    data object Idle : WebFetchTestState
    data object Running : WebFetchTestState
    data class Success(val message: String) : WebFetchTestState
    data class Failure(val message: String) : WebFetchTestState
}

private data class ComposerDraft(
    val text: String,
    val attachments: List<Attachment>,
)

private data class PendingPublicWorkspace(
    val name: String,
    val requestedPath: String,
)

enum class FileBrowserMode { PRIVATE, WORKSPACE }

data class FileCopySource(
    val mode: FileBrowserMode,
    val workspaceId: String?,
    val item: FileItem,
)

data class FileBrowserGitExecutionResult(
    val isError: Boolean,
    val output: String,
)

data class TextEditorRequest(
    val item: FileItem,
    val startInEditMode: Boolean = false,
)

data class FileBrowserSession(
    val token: Long = 0L,
    val mode: FileBrowserMode,
    val workspace: Workspace? = null,
    val selectingPrivateDirectory: Boolean = false,
    val pendingWorkspaceName: String? = null,
    val privateRootPath: String = "",
    val currentPath: String = "",
    val items: List<FileItem> = emptyList(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val copySource: FileCopySource? = null,
    val error: String? = null,
)

class AgentViewModel(
    private val repository: AgentRepository,
    private val sessionManager: SessionManager,
    private val commandTaskManager: CommandTaskManager,
    private val gitAuthManager: GitAuthManager,
    private val gitCommandService: GitCommandService,
    private val storageManager: StorageManager,
    private val gateway: ModelGateway,
    private val fileBrowser: FileBrowserRepository,
    private val searchConfigStore: WebSearchConfigStore,
    private val webSearchService: WebSearchService,
    private val fetchConfigStore: WebFetchConfigStore,
    private val webFetchService: WebFetchService,
    private val providerQuotaService: ProviderQuotaService,
    private val shareManager: ShareManager,
    private val textReadingProgressStore: TextReadingProgressStore,
    private val ttsManager: TtsManager,
) : ViewModel() {

    val ttsModelState: StateFlow<TtsModelState> = ttsManager.modelState
    val ttsPlaybackState: StateFlow<TtsPlaybackState> = ttsManager.playbackState
    val ttsAutoReadAnswers: StateFlow<Boolean> = ttsManager.autoReadAnswers

    fun setTtsAutoReadAnswers(enabled: Boolean) {
        ttsManager.setAutoReadAnswers(enabled)
    }

    fun downloadTtsModel() {
        ttsManager.downloadModel()
    }

    fun cancelTtsModelDownload() {
        ttsManager.cancelModelDownload()
    }

    fun deleteTtsModel() {
        ttsManager.deleteModel()
    }

    fun speakTts(
        ownerKey: String,
        title: String,
        text: String,
        startOffset: Int = 0,
        endOffset: Int = text.length,
        markdown: Boolean = false,
    ) {
        ttsManager.speak(ownerKey, title, text, startOffset, endOffset, markdown)
    }

    fun speakAssistantMessage(sessionId: String, message: Message) {
        ttsManager.speak(
            ownerKey = TtsOwnerKeys.chat(sessionId, message.id),
            title = "助手回答",
            text = message.content,
            startOffset = 0,
            endOffset = message.content.length,
            markdown = true,
        )
    }

    fun stopTts() {
        ttsManager.stop()
    }

    fun stopTtsForOwnerPrefix(prefix: String) {
        ttsManager.stopForOwnerPrefix(prefix)
    }

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private val _errorDialog = MutableStateFlow<String?>(null)
    val errorDialog: StateFlow<String?> = _errorDialog.asStateFlow()

    private val _initializing = MutableStateFlow(true)
    val initializing: StateFlow<Boolean> = _initializing.asStateFlow()

    val workspaces: StateFlow<List<Workspace>> =
        repository.observeWorkspaces()
            .catch { error ->
                _snackbarEvents.tryEmit("读取工作区失败：${error.message ?: "未知错误"}")
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val workspaceCheckTick = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    val missingWorkspaceIds: StateFlow<Set<String>> =
        combine(workspaces, workspaceCheckTick) { list, _ -> list }
            .mapLatest { list ->
                withContext(Dispatchers.IO) {
                    list.filter { workspace ->
                        workspace.treeUri.isNullOrBlank() &&
                            workspace.rootPath.isNotBlank() &&
                            !runCatching { File(workspace.rootPath).isDirectory }.getOrDefault(false)
                    }.map { it.id }.toSet()
                }
            }
            .catch { emit(emptySet()) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val sessions: StateFlow<List<Session>> =
        repository.observeSessions()
            .catch { error ->
                _snackbarEvents.tryEmit("读取会话失败：${error.message ?: "未知错误"}")
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val providers: StateFlow<List<ProviderConfig>> =
        repository.observeProviders()
            .catch { error ->
                _snackbarEvents.tryEmit("读取供应商失败：${error.message ?: "未知错误"}")
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val models: StateFlow<List<ModelConfig>> =
        repository.observeModels()
            .catch { error ->
                _snackbarEvents.tryEmit("读取模型失败：${error.message ?: "未知错误"}")
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val defaultModelId: StateFlow<String?> = storageManager.defaultModelId
    val fontScalePreference: StateFlow<FontScalePreference> = storageManager.fontScalePreference
    val maxToolSteps: StateFlow<Int> = storageManager.maxToolSteps
    val h5WebServerLanEnabled: StateFlow<Boolean> = storageManager.h5WebServerLanEnabled

    val subagentPresets: StateFlow<List<SubagentPreset>> =
        repository.observeSubagentPresets()
            .catch { error ->
                _snackbarEvents.tryEmit("读取 Subagent 预设失败：${error.message ?: "未知错误"}")
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeSessionIds: StateFlow<Set<String>> = sessionManager.activeSessionIds
    val titleGenerationSessionIds: StateFlow<Set<String>> = sessionManager.titleGenerationSessionIds
    val backgroundTasks: StateFlow<List<BackgroundTaskInfo>> = commandTaskManager.backgroundTasks
    val pendingGitAuthRequests: StateFlow<List<GitAuthRequest>> = gitAuthManager.pendingRequests
    val gitCredentials: StateFlow<List<GitCredentialSummary>> = gitAuthManager.credentials

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()
    private val _contextUsage = MutableStateFlow<ContextUsageSnapshot?>(null)
    val contextUsage: StateFlow<ContextUsageSnapshot?> = _contextUsage.asStateFlow()
    private var contextUsageJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<Message>> =
        _selectedSessionId
            .flatMapLatest { sessionId ->
                if (sessionId == null) {
                    flowOf(emptyList())
                } else {
                    repository.observeMessages(sessionId)
                        .catch { error ->
                            _snackbarEvents.tryEmit("读取消息失败：${error.message ?: "未知错误"}")
                            emit(emptyList())
                        }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _composerText = MutableStateFlow("")
    val composerText: StateFlow<String> = _composerText.asStateFlow()

    private val _composerAttachments = MutableStateFlow<List<Attachment>>(emptyList())
    val composerAttachments: StateFlow<List<Attachment>> = _composerAttachments.asStateFlow()

    private val _isImportingAttachments = MutableStateFlow(false)
    val isImportingAttachments: StateFlow<Boolean> = _isImportingAttachments.asStateFlow()

    private val _pendingTextImport = MutableStateFlow<PendingTextImport?>(null)
    val pendingTextImport: StateFlow<PendingTextImport?> = _pendingTextImport.asStateFlow()

    private val _publicPermissionRequest = MutableStateFlow<PublicPermissionRequest?>(null)
    val publicPermissionRequest: StateFlow<PublicPermissionRequest?> = _publicPermissionRequest.asStateFlow()

    private val _allFilesAccessGranted = MutableStateFlow(
        runCatching { storageManager.hasPublicStoragePermission() }.getOrDefault(false),
    )
    val allFilesAccessGranted: StateFlow<Boolean> = _allFilesAccessGranted.asStateFlow()

    private val _discoveredModels = MutableStateFlow<DiscoveredModelsState?>(null)
    val discoveredModels: StateFlow<DiscoveredModelsState?> = _discoveredModels.asStateFlow()

    private val _loadingModelsProviderId = MutableStateFlow<String?>(null)
    val loadingModelsProviderId: StateFlow<String?> = _loadingModelsProviderId.asStateFlow()

    private val _savingModels = MutableStateFlow(false)
    val savingModels: StateFlow<Boolean> = _savingModels.asStateFlow()

    val webSearchConfig: StateFlow<WebSearchConfigUiState> =
        searchConfigStore.observeConfig()
            .map { status ->
                when (status) {
                    WebSearchConfigStatus.NotConfigured -> WebSearchConfigUiState(loading = false)
                    is WebSearchConfigStatus.Ready -> WebSearchConfigUiState(
                        loading = false,
                        baseUrl = status.config.baseUrl,
                        apiKey = status.config.apiKey,
                        enabled = status.config.enabled,
                    )
                    is WebSearchConfigStatus.DecryptionFailed -> WebSearchConfigUiState(
                        loading = false,
                        baseUrl = status.baseUrl,
                        apiKey = "",
                        enabled = status.enabled,
                        keyError = status.message,
                    )
                }
            }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(
                    WebSearchConfigUiState(
                        loading = false,
                        keyError = "读取网页搜索配置失败：${error.message ?: "未知错误"}",
                    )
                )
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WebSearchConfigUiState())

    private val _webSearchTestState = MutableStateFlow<WebSearchTestState>(WebSearchTestState.Idle)
    val webSearchTestState: StateFlow<WebSearchTestState> = _webSearchTestState.asStateFlow()

    val webFetchConfig: StateFlow<WebFetchConfigUiState> =
        fetchConfigStore.observeConfig()
            .map { status ->
                when (status) {
                    WebFetchConfigStatus.NotConfigured -> WebFetchConfigUiState(loading = false)
                    is WebFetchConfigStatus.Ready -> WebFetchConfigUiState(
                        loading = false,
                        baseUrl = status.config.baseUrl,
                        apiKey = status.config.apiKey,
                        enabled = status.config.enabled,
                    )
                    is WebFetchConfigStatus.DecryptionFailed -> WebFetchConfigUiState(
                        loading = false,
                        baseUrl = status.baseUrl,
                        apiKey = "",
                        enabled = status.enabled,
                        keyError = status.message,
                    )
                }
            }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(
                    WebFetchConfigUiState(
                        loading = false,
                        keyError = "读取网页获取配置失败：${error.message ?: "未知错误"}",
                    )
                )
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WebFetchConfigUiState())

    private val _webFetchTestState = MutableStateFlow<WebFetchTestState>(WebFetchTestState.Idle)
    val webFetchTestState: StateFlow<WebFetchTestState> = _webFetchTestState.asStateFlow()

    private val _providerQuotas = MutableStateFlow<Map<String, ProviderQuotaUiState>>(emptyMap())
    val providerQuotas: StateFlow<Map<String, ProviderQuotaUiState>> = _providerQuotas.asStateFlow()
    private val quotaCache = mutableMapOf<String, QuotaCacheEntry>()
    private val quotaJobs = mutableMapOf<String, Job>()
    private val quotaJobFingerprints = mutableMapOf<String, String>()
    private var quotaPollingJob: Job? = null
    private var quotaVisible = false

    private val _fileBrowserSession = MutableStateFlow<FileBrowserSession?>(null)
    val fileBrowserSession: StateFlow<FileBrowserSession?> = _fileBrowserSession.asStateFlow()

    private val _textEditorRequest = MutableStateFlow<TextEditorRequest?>(null)
    val textEditorRequest: StateFlow<TextEditorRequest?> = _textEditorRequest.asStateFlow()

    private val _incomingShare = MutableStateFlow<IncomingShareState?>(null)
    val incomingShare: StateFlow<IncomingShareState?> = _incomingShare.asStateFlow()

    private var browserLoadJob: Job? = null
    private var browserTokenCounter = 0L
    private var shareJob: Job? = null
    private var shareToken = 0L

    private val drafts = mutableMapOf<String, ComposerDraft>()
    private val textImportQueue = ArrayDeque<PendingTextImport>()
    private var activeImportCount = 0
    private var pendingPublicWorkspace: PendingPublicWorkspace? = null
    private var creatingPublicWorkspace = false
    private var permissionRequestCounter = 0L

    init {
        viewModelScope.launch {
            sessionManager.titleGenerationEvents.collect { event ->
                when (event) {
                    is TitleGenerationEvent.NoContent -> toast("暂无可用于生成标题的对话内容")
                    is TitleGenerationEvent.Failed -> toast("生成标题失败：${event.message}")
                }
            }
        }
        viewModelScope.launch {
            try {
                repository.ensureDefaults()
                if (repository.observeProviders().first().isEmpty()) {
                    ProviderTemplates.defaults.forEach { repository.saveProvider(it) }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("初始化失败：${t.message ?: "未知错误"}")
            } finally {
                _initializing.value = false
            }
        }
    }

    fun dismissErrorDialog() {
        _errorDialog.value = null
    }

    private fun toast(message: String) {
        _snackbarEvents.tryEmit(message)
    }

    // region Workspaces

    fun requestCreateWorkspace(name: String, isPublic: Boolean, requestedPath: String) {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            toast("请输入工作区名称")
            return
        }
        if (!isPublic) {
            createPrivateWorkspace(trimmedName)
            return
        }
        val path = requestedPath.trim()
        if (path.isEmpty()) {
            toast("请输入公共工作区的绝对路径")
            return
        }
        if (!path.startsWith("/")) {
            toast("公共工作区路径必须是绝对路径")
            return
        }
        pendingPublicWorkspace = PendingPublicWorkspace(trimmedName, path)
        val hasPermission = runCatching { storageManager.hasPublicStoragePermission() }.getOrDefault(false)
        if (hasPermission) {
            pendingPublicWorkspace = null
            createPublicWorkspace(trimmedName, path)
        } else {
            launchPublicPermissionRequest(trimmedName, path)
        }
    }

    private fun launchPublicPermissionRequest(name: String, requestedPath: String) {
        val useLegacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        val intent = if (useLegacy) {
            null
        } else {
            runCatching { storageManager.publicStoragePermissionIntent() }.getOrNull()
        }
        if (!useLegacy && intent == null) {
            pendingPublicWorkspace = null
            _errorDialog.value = "无法获取公共存储授权界面，请在系统设置中为应用开启所有文件访问权限"
            return
        }
        _publicPermissionRequest.value = PublicPermissionRequest(
            id = ++permissionRequestCounter,
            workspaceName = name,
            requestedPath = requestedPath,
            intent = intent,
            useLegacyPermission = useLegacy,
        )
    }

    fun legacyStoragePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    fun requestAllFilesAccess() {
        val useLegacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !_allFilesAccessGranted.value
        val intent = if (useLegacy) {
            null
        } else {
            runCatching { storageManager.publicStoragePermissionIntent() }.getOrNull()
        }
        if (!useLegacy && intent == null) {
            _errorDialog.value = "无法获取存储授权界面，请在系统设置中搜索“所有文件访问权限”"
            return
        }
        _publicPermissionRequest.value = PublicPermissionRequest(
            id = ++permissionRequestCounter,
            workspaceName = "",
            requestedPath = "",
            intent = intent,
            useLegacyPermission = useLegacy,
        )
    }

    fun onPublicPermissionRequestHandled(id: Long) {
        if (_publicPermissionRequest.value?.id == id) {
            _publicPermissionRequest.value = null
        }
    }

    fun onPublicPermissionLaunchFailed(message: String) {
        pendingPublicWorkspace = null
        _errorDialog.value = "无法启动系统授权界面：$message"
    }

    fun onPublicPermissionResult(legacyGranted: Boolean? = null) {
        val hasPermission = runCatching { storageManager.hasPublicStoragePermission() }.getOrDefault(false)
        _allFilesAccessGranted.value = hasPermission
        val pending = pendingPublicWorkspace ?: return
        if (legacyGranted == true || hasPermission) {
            pendingPublicWorkspace = null
            createPublicWorkspace(pending.name, pending.requestedPath)
        } else {
            pendingPublicWorkspace = null
            _errorDialog.value = "未获得公共存储权限，无法创建公共工作区"
        }
    }

    fun onAppResumed() {
        workspaceCheckTick.update { it + 1 }
        _allFilesAccessGranted.value = runCatching {
            storageManager.hasPublicStoragePermission()
        }.getOrDefault(false)
        val pending = pendingPublicWorkspace ?: return
        if (_publicPermissionRequest.value != null) return
        val hasPermission = runCatching { storageManager.hasPublicStoragePermission() }.getOrDefault(false)
        if (hasPermission) {
            pendingPublicWorkspace = null
            createPublicWorkspace(pending.name, pending.requestedPath)
        }
    }

    private fun createPrivateWorkspace(name: String) {
        viewModelScope.launch {
            try {
                val workspace: Workspace? = withContext(Dispatchers.IO) {
                    storageManager.createPrivateWorkspace(name)
                }
                if (workspace == null) {
                    _errorDialog.value = "创建私有工作区失败"
                    return@launch
                }
                repository.saveWorkspace(workspace)
                toast("已创建工作区：${workspace.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _errorDialog.value = "创建私有工作区失败：${t.message ?: "未知错误"}"
            }
        }
    }

    private fun createPublicWorkspace(name: String, requestedPath: String) {
        if (creatingPublicWorkspace) return
        creatingPublicWorkspace = true
        viewModelScope.launch {
            try {
                val workspace: Workspace? = withContext(Dispatchers.IO) {
                    storageManager.createPublicWorkspace(name, requestedPath)
                }
                if (workspace == null) {
                    _errorDialog.value = "创建公共工作区失败"
                    return@launch
                }
                repository.saveWorkspace(workspace)
                toast("已创建公共工作区：${workspace.rootPath}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _errorDialog.value = "创建公共工作区失败：${t.message ?: "未知错误"}"
            } finally {
                creatingPublicWorkspace = false
            }
        }
    }

    fun createPublicWorkspaceFromTree(displayName: String?, treeUri: Uri) {
        viewModelScope.launch {
            try {
                val workspace = withContext(Dispatchers.IO) {
                    storageManager.registerPublicWorkspace(
                        displayName?.trim()?.takeIf { it.isNotEmpty() },
                        treeUri,
                    )
                }
                repository.saveWorkspace(workspace)
                workspaceCheckTick.update { it + 1 }
                toast("已创建公共工作区：${workspace.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("创建公共工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun renameWorkspace(workspaceId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            toast("请输入工作区名称")
            return
        }
        viewModelScope.launch {
            try {
                val workspace = repository.getWorkspace(workspaceId)
                    ?: throw IllegalStateException("工作区不存在")
                repository.saveWorkspace(workspace.copy(name = trimmed))
                toast("已重命名工作区：$trimmed")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("重命名工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteWorkspace(workspaceId: String) {
        viewModelScope.launch {
            try {
                val workspaceSessions = repository.observeSessions().first()
                    .filter { it.workspaceId == workspaceId }
                val activeIds = sessionManager.activeSessionIds.value
                val now = System.currentTimeMillis()
                workspaceSessions.forEach { session ->
                    if (session.id in activeIds) {
                        runCatching { sessionManager.stop(session.id) }
                    }
                    repository.saveSession(
                        session.copy(
                            archived = true,
                            updatedAt = now,
                        )
                    )
                    if (_selectedSessionId.value == session.id) {
                        selectSession(null)
                    }
                    drafts.remove(session.id)
                }
                if (_fileBrowserSession.value?.workspace?.id == workspaceId) {
                    closeFileBrowser()
                }
                repository.deleteWorkspace(workspaceId)
                workspaceCheckTick.update { it + 1 }
                toast("已删除工作区，关联会话已归档")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("删除工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    // endregion

    // region Sessions

    fun refreshContextUsage(sessionId: String) {
        contextUsageJob?.cancel()
        _contextUsage.value = null
        contextUsageJob = viewModelScope.launch {
            val usage = sessionManager.getContextUsage(sessionId)
            if (_selectedSessionId.value == sessionId) {
                _contextUsage.value = usage
            }
        }
    }

    fun selectSession(sessionId: String?) {
        val current = _selectedSessionId.value
        if (current == sessionId) return
        if (current != null) {
            drafts[current] = ComposerDraft(_composerText.value, _composerAttachments.value)
        }
        _selectedSessionId.value = sessionId
        if (sessionId == null) {
            _composerText.value = ""
            _composerAttachments.value = emptyList()
        } else {
            val draft = drafts[sessionId]
            _composerText.value = draft?.text ?: ""
            _composerAttachments.value = draft?.attachments ?: emptyList()
        }
    }

    fun createSession(
        workspaceId: String,
        modelId: String,
        compressionThreshold: Float,
        reasoningLevel: String?,
        autoGenerateTitle: Boolean = true,
        customTitle: String = "",
        onCreated: ((Session) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            try {
                if (repository.getWorkspace(workspaceId) == null) {
                    throw IllegalArgumentException("所选工作区不存在")
                }
                val model = repository.getModel(modelId)
                    ?: throw IllegalArgumentException("所选模型不存在")
                val now = System.currentTimeMillis()
                val placeholderTitle = "新会话 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
                val custom = if (autoGenerateTitle) "" else customTitle.trim()
                val title = custom.ifEmpty { placeholderTitle }
                val customized = custom.isNotEmpty()
                val session = Session(
                    id = UUID.randomUUID().toString(),
                    title = title,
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
                _errorDialog.value = "创建会话失败：${t.message ?: "未知错误"}"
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
        viewModelScope.launch {
            try {
                if (sessionId in sessionManager.titleGenerationSessionIds.value) {
                    toast("正在生成标题，请稍候")
                    return@launch
                }
                val session = repository.getSession(sessionId)
                    ?: throw IllegalStateException("会话不存在")
                if (session.archived) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                val trimmedTitle = title.trim()
                if (trimmedTitle.isEmpty()) {
                    throw IllegalArgumentException("会话标题不能为空")
                }
                val model = repository.getModel(modelId)
                    ?: throw IllegalArgumentException("所选模型不存在")
                val resolvedReasoning = resolveReasoningLevel(model, reasoningLevel)
                val clampedThreshold = compressionThreshold.coerceIn(0.2f, 0.95f)
                val titleChanged = trimmedTitle != session.title
                val otherSettingsChanged = modelId != session.modelId ||
                    resolvedReasoning != session.reasoningLevel ||
                    clampedThreshold != session.compressionThreshold
                if (sessionId in sessionManager.titleGenerationSessionIds.value) {
                    toast("正在生成标题，请稍候")
                    return@launch
                }
                repository.saveSession(
                    session.copy(
                        title = trimmedTitle,
                        modelId = modelId,
                        reasoningLevel = resolvedReasoning,
                        compressionThreshold = clampedThreshold,
                        autoTitleUsed = if (titleChanged) true else session.autoTitleUsed,
                        titleCustomized = if (titleChanged) true else session.titleCustomized,
                        titleLocked = if (titleChanged) true else session.titleLocked,
                        updatedAt = if (otherSettingsChanged) System.currentTimeMillis() else session.updatedAt,
                    )
                )
                toast("会话设置已更新")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("更新会话失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun generateTitle(sessionId: String) {
        viewModelScope.launch {
            val session = runCatching { repository.getSession(sessionId) }.getOrNull()
            if (session == null) {
                toast("会话不存在")
                return@launch
            }
            if (session.archived) {
                toast("已归档，仅供查看")
                return@launch
            }
            if (sessionId in sessionManager.titleGenerationSessionIds.value) return@launch
            runCatching { sessionManager.generateTitle(sessionId) }
                .onFailure { toast("生成标题失败：${it.message ?: "未知错误"}") }
        }
    }

    private fun resolveReasoningLevel(model: ModelConfig, level: String?): String? =
        level?.trim()?.takeIf { it.isNotEmpty() && it in model.reasoningLevels }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            try {
                runCatching { sessionManager.stop(sessionId) }
                drafts.remove(sessionId)
                if (_selectedSessionId.value == sessionId) {
                    selectSession(null)
                }
                repository.deleteSession(sessionId)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("删除会话失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun stopSession(sessionId: String) {
        runCatching { sessionManager.stop(sessionId) }
            .onFailure { toast("停止运行失败：${it.message ?: "未知错误"}") }
    }

    fun killBackgroundTask(taskId: String) {
        viewModelScope.launch {
            try {
                val info = commandTaskManager.killTask(taskId)
                if (info == null) {
                    toast("后台任务不存在")
                } else if (info.status == BackgroundTaskStatus.KILLED) {
                    toast("已结束后台任务：${info.id}")
                } else {
                    toast("后台任务状态：${info.id}（${info.status.name.lowercase()}）")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("结束后台任务失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun getBackgroundTaskOutput(taskId: String, maxChars: Int = 20_000): BackgroundTaskOutput? =
        commandTaskManager.getTaskOutput(taskId, maxChars)

    fun compressSession(sessionId: String) {
        viewModelScope.launch {
            val session = runCatching { repository.getSession(sessionId) }.getOrNull()
            if (session?.archived == true) {
                toast("已归档，仅供查看")
                return@launch
            }
            runCatching { sessionManager.compress(sessionId) }
                .onSuccess { toast("正在压缩会话上下文") }
                .onFailure { toast("压缩上下文失败：${it.message ?: "未知错误"}") }
        }
    }

    fun branchSessionFromMessage(message: Message) {
        viewModelScope.launch {
            try {
                if (message.sessionId in sessionManager.activeSessionIds.value) {
                    toast("会话正在运行，请先停止后再创建分支")
                    return@launch
                }
                val source = repository.getSession(message.sessionId)
                    ?: throw IllegalStateException("会话不存在")
                if (source.archived) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                if (!SessionHistoryPolicy.canBranchFrom(message)) {
                    throw IllegalArgumentException("只能从一轮对话的最终助手回复创建分支")
                }
                val all = repository.getMessages(source.id)
                val prefix = SessionHistoryPolicy.branchPrefix(all, message.id)
                    ?: throw IllegalArgumentException("要分支的消息不存在")
                val resetHashes = SessionHistoryPolicy.shouldResetInstructionHashesForBranch(all, message.id)
                val now = System.currentTimeMillis()
                val branch = Session(
                    id = UUID.randomUUID().toString(),
                    title = SessionHistoryPolicy.branchTitle(source.title),
                    workspaceId = source.workspaceId,
                    modelId = source.modelId,
                    reasoningLevel = source.reasoningLevel,
                    compressionThreshold = source.compressionThreshold,
                    contextStartMessageId = null,
                    instructionHashesJson = if (resetHashes) "{}" else source.instructionHashesJson,
                    archived = false,
                    autoGenerateTitle = false,
                    autoTitleUsed = true,
                    titleCustomized = true,
                    titleLocked = true,
                    createdAt = now,
                    updatedAt = now,
                )
                val saved = repository.saveBranchSessionWithMessages(branch, prefix)
                selectSession(saved.id)
                toast("已创建分支会话")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("创建分支失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun editUserMessageAndRegenerate(message: Message, content: String) {
        viewModelScope.launch {
            try {
                if (message.sessionId in sessionManager.activeSessionIds.value) {
                    toast("会话正在运行，请先停止后再修改")
                    return@launch
                }
                val session = repository.getSession(message.sessionId)
                    ?: throw IllegalStateException("会话不存在")
                if (session.archived) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                if (!SessionHistoryPolicy.isEditableUserMessage(message)) {
                    throw IllegalArgumentException("只能修改普通用户消息")
                }
                val trimmed = content.trim()
                if (trimmed.isEmpty() && message.attachments.isEmpty()) {
                    toast("消息内容不能为空")
                    return@launch
                }
                sessionManager.editUserMessageAndRegenerate(message.sessionId, message.id, trimmed)
                toast("正在修改消息并重新生成回复")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("修改消息失败：${t.message ?: "未知错误"}")
            }
        }
    }

    // endregion

    // region Incoming share

    fun handleIncomingShareIntent(intent: Intent) {
        if (!ShareManager.isShareIntent(intent)) return
        shareToken += 1
        val token = shareToken
        shareJob?.cancel()
        val previous = _incomingShare.value
        if (previous?.batchId != null) {
            cleanupShareBatchAsync(previous.batchId)
        }
        val batchId = UUID.randomUUID().toString()
        _incomingShare.value = IncomingShareState(
            batchId = batchId,
            staging = true,
        )
        shareJob = viewModelScope.launch {
            try {
                val batch = shareManager.stageShareIntent(intent, batchId)
                if (token != shareToken) {
                    cleanupShareBatchAsync(batchId)
                    return@launch
                }
                _incomingShare.value = IncomingShareState(
                    batchId = batchId,
                    staging = false,
                    files = batch.files,
                )
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { shareManager.cleanupBatch(batchId) }
                    }
                    throw t
                }
                if (token != shareToken) {
                    cleanupShareBatchAsync(batchId)
                    return@launch
                }
                _incomingShare.value = IncomingShareState(
                    batchId = batchId,
                    staging = false,
                    error = "接收分享文件失败：${t.message ?: "未知错误"}",
                )
            }
        }
    }

    fun cancelIncomingShare() {
        shareToken += 1
        shareJob?.cancel()
        shareJob = null
        val state = _incomingShare.value
        _incomingShare.value = null
        state?.batchId?.let { cleanupShareBatchAsync(it) }
    }

    fun addIncomingShareToSession(sessionId: String) {
        val state = _incomingShare.value ?: return
        if (state.staging || state.busy) return
        val batchId = state.batchId ?: return
        val files = state.files
        if (files.isEmpty()) return
        val token = shareToken
        shareJob?.cancel()
        _incomingShare.value = state.copy(
            busy = true,
            statusText = "正在导入附件…",
            error = null,
        )
        shareJob = viewModelScope.launch {
            try {
                val session = repository.getSession(sessionId)
                    ?: throw IllegalStateException("会话不存在")
                if (session.archived) {
                    throw IllegalStateException("会话已归档，仅供查看")
                }
                val workspace = repository.getWorkspace(session.workspaceId)
                    ?: throw IllegalStateException("会话所属工作区不存在")
                val imported = mutableListOf<Attachment>()
                files.forEachIndexed { index, file ->
                    ensureActive()
                    val current = _incomingShare.value
                    if (token == shareToken && current?.batchId == batchId) {
                        _incomingShare.value = current.copy(
                            statusText = "正在导入 ${index + 1}/${files.size}：${file.originalName}",
                        )
                    }
                    val kind = when (classifySharedFile(file)) {
                        FileCategory.IMAGE -> AttachmentKind.IMAGE
                        FileCategory.TEXT -> AttachmentKind.TEXT_PATH
                        FileCategory.OTHER -> AttachmentKind.OTHER_PATH
                    }
                    val attachment = withContext(Dispatchers.IO) {
                        storageManager.importAttachment(
                            uri = Uri.fromFile(file.stagedFile),
                            displayName = file.originalName,
                            mimeType = file.mimeType,
                            workspace = workspace,
                            kind = kind,
                        )
                    }
                    imported.add(attachment)
                }
                if (token != shareToken) {
                    cleanupShareBatchAsync(batchId)
                    return@launch
                }
                imported.forEach { addAttachmentToSession(sessionId, it) }
                selectSession(sessionId)
                _incomingShare.value = null
                cleanupShareBatchAsync(batchId)
                toast("已向会话添加 ${imported.size} 个附件")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val current = _incomingShare.value
                if (token == shareToken && current?.batchId == batchId) {
                    _incomingShare.value = current.copy(
                        busy = false,
                        statusText = null,
                        error = "添加附件失败：${t.message ?: "未知错误"}",
                    )
                }
            }
        }
    }

    fun saveIncomingShareToWorkspace(workspaceId: String) {
        val state = _incomingShare.value ?: return
        if (state.staging || state.busy) return
        val batchId = state.batchId ?: return
        val files = state.files
        if (files.isEmpty()) return
        val token = shareToken
        shareJob?.cancel()
        _incomingShare.value = state.copy(
            busy = true,
            statusText = "正在保存文件…",
            error = null,
        )
        shareJob = viewModelScope.launch {
            try {
                val workspace = repository.getWorkspace(workspaceId)
                    ?: throw IllegalStateException("工作区不存在")
                val savedPaths = mutableListOf<String>()
                files.forEachIndexed { index, file ->
                    ensureActive()
                    val current = _incomingShare.value
                    if (token == shareToken && current?.batchId == batchId) {
                        _incomingShare.value = current.copy(
                            statusText = "正在保存 ${index + 1}/${files.size}：${file.originalName}",
                        )
                    }
                    val saved = withContext(Dispatchers.IO) {
                        storageManager.saveSharedFileToWorkspace(
                            sourceFile = file.stagedFile,
                            displayName = file.originalName,
                            mimeType = file.mimeType,
                            workspace = workspace,
                        )
                    }
                    savedPaths.add(saved.path)
                }
                if (token != shareToken) {
                    cleanupShareBatchAsync(batchId)
                    return@launch
                }
                _incomingShare.value = null
                cleanupShareBatchAsync(batchId)
                val message = if (savedPaths.size == 1) {
                    "已保存到：${savedPaths.first()}"
                } else {
                    "已保存 ${savedPaths.size} 个文件：\n" + savedPaths.joinToString("\n")
                }
                toast(message)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val current = _incomingShare.value
                if (token == shareToken && current?.batchId == batchId) {
                    _incomingShare.value = current.copy(
                        busy = false,
                        statusText = null,
                        error = "保存到工作区失败：${t.message ?: "未知错误"}",
                    )
                }
            }
        }
    }

    private fun cleanupShareBatchAsync(batchId: String) {
        if (batchId.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { shareManager.cleanupBatch(batchId) }
        }
    }

    private fun classifySharedFile(file: SharedFile): FileCategory =
        classifyFile(file.originalName, file.mimeType)

    // endregion

    // region Composer and attachments

    fun onComposerTextChange(text: String) {
        _composerText.value = text
    }

    fun removeComposerAttachment(index: Int) {
        _composerAttachments.update { list ->
            if (index !in list.indices) list else list.filterIndexed { i, _ -> i != index }
        }
    }

    fun clearComposer() {
        _composerText.value = ""
        _composerAttachments.value = emptyList()
    }

    fun sendMessage() {
        val sessionId = _selectedSessionId.value
        if (sessionId == null) {
            toast("请先选择会话")
            return
        }
        val text = _composerText.value
        val attachments = _composerAttachments.value
        if (text.isBlank() && attachments.isEmpty()) {
            toast("请输入消息或添加附件")
            return
        }
        viewModelScope.launch {
            try {
                val session = repository.getSession(sessionId)
                if (session?.archived == true) {
                    toast("已归档，仅供查看")
                    return@launch
                }
                sessionManager.sendMessage(
                    sessionId = sessionId,
                    draft = UserMessageDraft(text = text.trim(), attachments = attachments),
                )
                if (_selectedSessionId.value == sessionId) {
                    _composerText.value = ""
                    _composerAttachments.value = emptyList()
                }
                drafts.remove(sessionId)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("发送失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun onFilesPicked(files: List<PickedFile>) {
        val sessionId = _selectedSessionId.value
        if (sessionId == null) {
            toast("请先选择会话")
            return
        }
        if (sessions.value.firstOrNull { it.id == sessionId }?.archived == true) {
            toast("已归档，仅供查看")
            return
        }
        if (files.isEmpty()) return
        files.forEach { file ->
            when (classifyFile(file)) {
                FileCategory.IMAGE -> importFile(sessionId, file, AttachmentKind.IMAGE)
                FileCategory.TEXT -> enqueueTextFile(sessionId, file)
                FileCategory.OTHER -> importFile(sessionId, file, AttachmentKind.OTHER_PATH)
            }
        }
    }

    fun resolvePendingTextImport(joinContent: Boolean) {
        val pending = textImportQueue.removeFirstOrNull()
        _pendingTextImport.value = null
        if (pending != null) {
            importFile(
                sessionId = pending.sessionId,
                file = pending.file,
                kind = if (joinContent) AttachmentKind.TEXT_CONTENT else AttachmentKind.TEXT_PATH,
            )
        }
        showNextTextImport()
    }

    fun skipPendingTextImport() {
        textImportQueue.removeFirstOrNull()
        _pendingTextImport.value = null
        showNextTextImport()
    }

    private fun enqueueTextFile(sessionId: String, file: PickedFile) {
        textImportQueue.addLast(PendingTextImport(sessionId, file))
        showNextTextImport()
    }

    private fun showNextTextImport() {
        _pendingTextImport.value = textImportQueue.firstOrNull()
    }

    private fun importFile(sessionId: String, file: PickedFile, kind: AttachmentKind) {
        activeImportCount += 1
        _isImportingAttachments.value = true
        viewModelScope.launch {
            try {
                val session = repository.getSession(sessionId)
                    ?: throw IllegalStateException("会话不存在")
                val workspace = repository.getWorkspace(session.workspaceId)
                    ?: throw IllegalStateException("会话所属工作区不存在")
                val imported: Attachment? = withContext(Dispatchers.IO) {
                    storageManager.importAttachment(
                        uri = file.uri,
                        displayName = file.displayName,
                        mimeType = file.mimeType,
                        workspace = workspace,
                        kind = kind,
                    )
                }
                if (imported != null) {
                    addAttachmentToSession(sessionId, imported)
                } else {
                    toast("导入文件失败：${file.displayName}")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("导入 ${file.displayName} 失败：${t.message ?: "未知错误"}")
            } finally {
                activeImportCount = (activeImportCount - 1).coerceAtLeast(0)
                _isImportingAttachments.value = activeImportCount > 0
            }
        }
    }

    private fun addAttachmentToSession(sessionId: String, attachment: Attachment) {
        if (_selectedSessionId.value == sessionId) {
            _composerAttachments.update { it + attachment }
        } else {
            val draft = drafts[sessionId] ?: ComposerDraft("", emptyList())
            drafts[sessionId] = draft.copy(attachments = draft.attachments + attachment)
        }
    }

    private fun classifyFile(file: PickedFile): FileCategory =
        classifyFile(file.displayName, file.mimeType)

    private fun classifyFile(displayName: String, mimeType: String): FileCategory {
        val mime = mimeType.lowercase()
        val extension = displayName.substringAfterLast('.', "").lowercase()
        val imageExtensions = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif",
        )
        if (mime.startsWith("image/") || extension in imageExtensions) return FileCategory.IMAGE
        val textMimes = setOf(
            "application/json",
            "application/xml",
            "application/javascript",
            "application/x-javascript",
            "application/yaml",
            "application/x-yaml",
            "application/x-sh",
            "application/sql",
        )
        val textExtensions = setOf(
            "txt", "md", "markdown", "json", "jsonc", "jsonl", "xml", "yaml", "yml", "csv", "tsv",
            "log", "ini", "conf", "config", "toml", "properties", "gradle", "kts", "kt", "java",
            "py", "js", "jsx", "ts", "tsx", "html", "htm", "css", "scss", "sh", "bat", "ps1",
            "sql", "c", "h", "cpp", "hpp", "cc", "go", "rs", "rb", "php", "swift", "dart", "vue",
            "rst", "tex", "lua", "pl", "r", "cs", "vb", "proto", "graphql", "dockerfile", "makefile",
            "env", "gitignore", "gitattributes", "editorconfig",
        )
        val lowerName = displayName.lowercase(Locale.ROOT)
        val specialTextName = lowerName in setOf(
            "dockerfile", "containerfile", "makefile", ".gitignore", ".gitattributes",
            ".env", ".editorconfig",
        ) || lowerName.startsWith("dockerfile.")
        return if (mime.startsWith("text/") || mime in textMimes || extension in textExtensions || specialTextName) {
            FileCategory.TEXT
        } else {
            FileCategory.OTHER
        }
    }

    private enum class FileCategory { IMAGE, TEXT, OTHER }

    // endregion

    // region File browser

    fun openPrivateFileBrowser(selectDirectory: Boolean, pendingWorkspaceName: String? = null) {
        val token = ++browserTokenCounter
        viewModelScope.launch {
            try {
                val rootPath = withContext(Dispatchers.IO) { fileBrowser.privateRootPath() }
                if (token != browserTokenCounter) return@launch
                val session = FileBrowserSession(
                    token = token,
                    mode = FileBrowserMode.PRIVATE,
                    selectingPrivateDirectory = selectDirectory,
                    pendingWorkspaceName = pendingWorkspaceName?.trim()?.takeIf { it.isNotEmpty() },
                    privateRootPath = rootPath,
                    currentPath = rootPath,
                    loading = true,
                )
                _fileBrowserSession.value = session
                startBrowserLoad(session)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("无法打开私有外部存储：${t.message ?: "未知错误"}")
            }
        }
    }

    fun openWorkspaceFileBrowser(workspaceId: String) {
        val token = ++browserTokenCounter
        viewModelScope.launch {
            val workspace = runCatching { repository.getWorkspace(workspaceId) }.getOrNull()
            if (token != browserTokenCounter) return@launch
            if (workspace == null) {
                toast("工作区不存在")
                return@launch
            }
            val session = FileBrowserSession(
                token = token,
                mode = FileBrowserMode.WORKSPACE,
                workspace = workspace,
                currentPath = "",
                loading = true,
            )
            _fileBrowserSession.value = session
            startBrowserLoad(session)
        }
    }

    fun closeFileBrowser() {
        browserTokenCounter += 1
        browserLoadJob?.cancel()
        browserLoadJob = null
        _fileBrowserSession.value = null
        _textEditorRequest.value = null
        workspaceCheckTick.update { it + 1 }
    }

    fun openFileTextEditor(item: FileItem, startInEditMode: Boolean = false) {
        if (item.isDirectory) return
        _textEditorRequest.value = TextEditorRequest(
            item = item,
            startInEditMode = startInEditMode,
        )
    }

    fun closeFileTextEditor() {
        _textEditorRequest.value = null
    }

    private fun textReadingProgressKey(item: FileItem): String =
        item.id.ifBlank { item.path }

    fun loadTextReadingProgress(item: FileItem): TextReadingProgress? =
        textReadingProgressStore.load(textReadingProgressKey(item))

    fun saveTextReadingProgress(item: FileItem, progress: TextReadingProgress) {
        textReadingProgressStore.save(textReadingProgressKey(item), progress)
    }

    private fun startBrowserLoad(session: FileBrowserSession) {
        browserLoadJob?.cancel()
        browserLoadJob = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { loadFileBrowserItems(session) }
                val current = _fileBrowserSession.value
                if (current != null && current.token == session.token && current.currentPath == session.currentPath) {
                    _fileBrowserSession.value = current.copy(items = items, loading = false, error = null)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val current = _fileBrowserSession.value
                if (current != null && current.token == session.token && current.currentPath == session.currentPath) {
                    _fileBrowserSession.value = current.copy(
                        loading = false,
                        error = t.message ?: "读取目录失败",
                    )
                }
                toast("读取目录失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun refreshFileBrowser() {
        val current = _fileBrowserSession.value ?: return
        if (current.busy) return
        val updated = current.copy(loading = true, error = null)
        _fileBrowserSession.value = updated
        startBrowserLoad(updated)
    }

    fun navigateFileBrowser(path: String) {
        val current = _fileBrowserSession.value ?: return
        if (path == current.currentPath) return
        if (current.mode == FileBrowserMode.PRIVATE &&
            isGlobalPrivatePath(current.privateRootPath, path)
        ) {
            toast("禁止访问 global 目录")
            return
        }
        val updated = current.copy(currentPath = path, loading = true, error = null)
        _fileBrowserSession.value = updated
        browserLoadJob?.cancel()
        browserLoadJob = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { loadFileBrowserItems(updated) }
                val now = _fileBrowserSession.value
                if (now != null && now.token == updated.token && now.currentPath == updated.currentPath) {
                    _fileBrowserSession.value = now.copy(items = items, loading = false, error = null)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val now = _fileBrowserSession.value
                if (now != null && now.token == updated.token && now.currentPath == updated.currentPath) {
                    _fileBrowserSession.value = now.copy(
                        currentPath = current.currentPath,
                        items = current.items,
                        loading = false,
                        error = null,
                    )
                }
                toast("打开目录失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun goUpFileBrowser() {
        val current = _fileBrowserSession.value ?: return
        val parent = fileBrowserParentPath(current) ?: return
        navigateFileBrowser(parent)
    }

    fun canFileBrowserGoUp(session: FileBrowserSession): Boolean = fileBrowserParentPath(session) != null

    fun canUseCurrentPrivateDirectory(session: FileBrowserSession): Boolean {
        if (session.mode != FileBrowserMode.PRIVATE) return false
        if (session.currentPath.isBlank()) return false
        val root = canonicalOrSelf(session.privateRootPath)
        val path = canonicalOrSelf(session.currentPath)
        if (path == root) return false
        if (!path.startsWith(root + File.separator)) return false
        return !isGlobalPrivatePath(session.privateRootPath, path)
    }

    fun createFileInBrowser(name: String, content: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            toast("请输入文件名")
            return
        }
        withFileBrowserOperation("创建文件失败", "已创建文件：$trimmed") { session ->
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.createPrivateFile(
                    parent = session.currentPath.ifBlank { session.privateRootPath },
                    name = trimmed,
                    content = content,
                )

                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.createWorkspaceFile(
                        workspace = workspace,
                        parent = session.currentPath,
                        name = trimmed,
                        content = content,
                    )
                }
            }
        }
    }

    fun createDirectoryInBrowser(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            toast("请输入目录名称")
            return
        }
        withFileBrowserOperation("创建目录失败", "已创建目录：$trimmed") { session ->
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.createPrivateDirectory(
                    parent = session.currentPath.ifBlank { session.privateRootPath },
                    name = trimmed,
                )

                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.createWorkspaceDirectory(
                        workspace = workspace,
                        parent = session.currentPath,
                        name = trimmed,
                    )
                }
            }
        }
    }

    fun deleteFileBrowserItem(item: FileItem) {
        val current = _fileBrowserSession.value ?: return
        if (current.copySource?.item?.path == item.path) {
            _fileBrowserSession.value = current.copy(copySource = null)
        }
        withFileBrowserOperation("删除失败", "已删除：${item.name}") { session ->
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.deletePrivate(item)
                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.deleteWorkspaceFile(workspace, item)
                }
            }
        }
    }

    fun renameFileBrowserItem(item: FileItem, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            toast("请输入名称")
            return
        }
        val current = _fileBrowserSession.value ?: return
        val clearCopySource = current.copySource?.let { source ->
            source.mode == current.mode &&
                source.workspaceId == current.workspace?.id &&
                source.item.path == item.path
        } == true
        withFileBrowserOperation(
            failurePrefix = "重命名失败",
            successMessage = "已重命名：$trimmed",
            onSuccess = {
                if (clearCopySource) {
                    val now = _fileBrowserSession.value
                    if (now != null && now.copySource?.item?.path == item.path) {
                        _fileBrowserSession.value = now.copy(copySource = null)
                    }
                }
            },
        ) { session ->
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.renamePrivate(item, trimmed)
                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.renameWorkspaceFile(workspace, item, trimmed)
                }
            }
        }
    }

    fun copyFileBrowserItem(item: FileItem) {
        val current = _fileBrowserSession.value ?: return
        _fileBrowserSession.value = current.copy(
            copySource = FileCopySource(
                mode = current.mode,
                workspaceId = current.workspace?.id,
                item = item,
            ),
        )
        toast("已选择复制：${item.name}，请进入目标目录后粘贴")
    }

    fun cancelFileBrowserCopy() {
        val current = _fileBrowserSession.value ?: return
        _fileBrowserSession.value = current.copy(copySource = null)
    }

    fun pasteIntoCurrentDirectory() {
        val current = _fileBrowserSession.value ?: return
        val source = current.copySource ?: return
        if (source.mode != current.mode || source.workspaceId != current.workspace?.id) {
            toast("只能在同一个私有存储或工作区内粘贴")
            return
        }
        withFileBrowserOperation("粘贴失败", "已粘贴到当前目录") { session ->
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.copyPrivate(
                    source = source.item,
                    destinationDir = session.currentPath.ifBlank { session.privateRootPath },
                )

                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.copyWorkspaceFile(
                        workspace = workspace,
                        source = source.item,
                        destinationDir = session.currentPath,
                    )
                }
            }
        }
    }

    fun useCurrentPrivateDirectory() {
        val current = _fileBrowserSession.value ?: return
        if (current.mode != FileBrowserMode.PRIVATE) return
        if (!canUseCurrentPrivateDirectory(current)) {
            toast("请先进入要使用的目录（不能选择私有根目录或 global）")
            return
        }
        if (current.busy) return
        val token = current.token
        _fileBrowserSession.value = current.copy(busy = true)
        viewModelScope.launch {
            try {
                val path = canonicalOrSelf(current.currentPath)
                val workspace = storageManager.registerPrivateWorkspace(path, current.pendingWorkspaceName)
                repository.saveWorkspace(workspace)
                if (_fileBrowserSession.value?.token == token) {
                    closeFileBrowser()
                }
                workspaceCheckTick.update { it + 1 }
                toast("已创建工作区：${workspace.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val now = _fileBrowserSession.value
                if (now != null && now.token == token) {
                    _fileBrowserSession.value = now.copy(busy = false)
                }
                toast("创建工作区失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun isFileBrowserTextItem(item: FileItem): Boolean =
        !item.isDirectory && classifyFile(item.name, item.mimeType.orEmpty()) == FileCategory.TEXT

    fun isFileBrowserImageItem(item: FileItem): Boolean =
        !item.isDirectory && classifyFile(item.name, item.mimeType.orEmpty()) == FileCategory.IMAGE

    fun isFileBrowserHtmlItem(item: FileItem): Boolean {
        if (item.isDirectory) return false
        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext == "html" || ext == "htm" || ext == "xhtml") return true
        val mime = item.mimeType?.lowercase(Locale.ROOT).orEmpty()
        return mime == "text/html" || mime == "application/xhtml+xml"
    }

    fun openH5BrowserForFileBrowserItem(context: Context, item: FileItem) {
        if (item.isDirectory) return
        val current = _fileBrowserSession.value ?: return
        try {
            val intent = when (current.mode) {
                FileBrowserMode.PRIVATE -> {
                    val privateRoot = canonicalOrSelf(current.privateRootPath)
                    val file = canonicalOrSelf(item.path)
                    val parent = File(file).parentFile?.let { canonicalOrSelf(it.absolutePath) }
                        ?: throw SecurityException("无法确定文件所在目录")
                    if (!isPathWithin(parent, privateRoot)) {
                        throw SecurityException("文件路径超出私有外部存储范围")
                    }
                    val hidden = if (parent == privateRoot) listOf(PRIVATE_HIDDEN_WEB_ENTRY) else emptyList()
                    H5BrowserActivity.fileRootIntent(
                        context = context,
                        rootPath = parent,
                        entryPath = File(file).name,
                        hiddenTopLevelNames = hidden,
                    )
                }

                FileBrowserMode.WORKSPACE -> {
                    val workspace = current.workspace ?: throw IllegalStateException("工作区不存在")
                    if (!workspace.treeUri.isNullOrBlank()) {
                        val relative = item.path.replace('\\', '/').trim('/')
                        if (relative.isEmpty()) throw IllegalArgumentException("文件路径为空")
                        val parentRelative = relative.substringBeforeLast('/', "")
                        val entryName = relative.substringAfterLast('/')
                        H5BrowserActivity.safRootIntent(
                            context = context,
                            treeUri = workspace.treeUri,
                            rootPrefix = parentRelative,
                            entryPath = entryName,
                        )
                    } else {
                        val root = canonicalOrSelf(workspace.rootPath)
                        val file = canonicalOrSelf(item.path)
                        if (!isPathWithin(file, root)) {
                            throw SecurityException("文件路径超出工作区范围")
                        }
                        val parent = File(file).parentFile?.let { canonicalOrSelf(it.absolutePath) }
                            ?: throw SecurityException("无法确定文件所在目录")
                        H5BrowserActivity.fileRootIntent(
                            context = context,
                            rootPath = parent,
                            entryPath = File(file).name,
                        )
                    }
                }
            }
            startH5Browser(context, intent)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            toast("无法打开调试浏览器：${t.message ?: "未知错误"}")
        }
    }

    fun openH5BrowserForCurrentDirectory(context: Context) {
        val current = _fileBrowserSession.value ?: return
        try {
            val intent = when (current.mode) {
                FileBrowserMode.PRIVATE -> {
                    val privateRoot = canonicalOrSelf(current.privateRootPath)
                    val dir = canonicalOrSelf(current.currentPath.ifBlank { current.privateRootPath })
                    if (!isPathWithin(dir, privateRoot) || isGlobalPrivatePath(privateRoot, dir)) {
                        throw SecurityException("当前目录不允许作为 Web 根目录")
                    }
                    if (!File(dir).isDirectory) {
                        throw IllegalStateException("当前目录不存在")
                    }
                    val hidden = if (dir == privateRoot) listOf(PRIVATE_HIDDEN_WEB_ENTRY) else emptyList()
                    H5BrowserActivity.fileRootIntent(
                        context = context,
                        rootPath = dir,
                        hiddenTopLevelNames = hidden,
                    )
                }

                FileBrowserMode.WORKSPACE -> {
                    val workspace = current.workspace ?: throw IllegalStateException("工作区不存在")
                    if (!workspace.treeUri.isNullOrBlank()) {
                        val prefix = current.currentPath.replace('\\', '/').trim('/')
                        H5BrowserActivity.safRootIntent(
                            context = context,
                            treeUri = workspace.treeUri,
                            rootPrefix = prefix,
                        )
                    } else {
                        val root = canonicalOrSelf(workspace.rootPath)
                        val currentPath = current.currentPath
                        val dir = when {
                            currentPath.isBlank() -> root
                            File(currentPath).isAbsolute -> canonicalOrSelf(currentPath)
                            else -> canonicalOrSelf(File(root, currentPath).absolutePath)
                        }
                        if (!isPathWithin(dir, root)) {
                            throw SecurityException("当前目录超出工作区范围")
                        }
                        if (!File(dir).isDirectory) {
                            throw IllegalStateException("当前目录不存在")
                        }
                        H5BrowserActivity.fileRootIntent(context = context, rootPath = dir)
                    }
                }
            }
            startH5Browser(context, intent)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            toast("无法打开调试浏览器：${t.message ?: "未知错误"}")
        }
    }

    fun openH5BrowserForWorkspace(context: Context, workspaceId: String) {
        viewModelScope.launch {
            try {
                val workspace = repository.getWorkspace(workspaceId)
                    ?: throw IllegalStateException("工作区不存在")
                val intent = if (!workspace.treeUri.isNullOrBlank()) {
                    H5BrowserActivity.safRootIntent(
                        context = context,
                        treeUri = workspace.treeUri,
                    )
                } else {
                    if (workspace.rootPath.isBlank()) {
                        throw IllegalStateException("工作区未配置本地路径")
                    }
                    H5BrowserActivity.fileRootIntent(
                        context = context,
                        rootPath = canonicalOrSelf(workspace.rootPath),
                    )
                }
                startH5Browser(context, intent)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("无法打开调试浏览器：${t.message ?: "未知错误"}")
            }
        }
    }

    private fun startH5Browser(context: Context, intent: Intent) {
        if (context !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun isPathWithin(path: String, root: String): Boolean {
        val candidate = canonicalOrSelf(path)
        val base = canonicalOrSelf(root)
        return candidate == base || candidate.startsWith(base + File.separator)
    }

    suspend fun readFileBrowserText(item: FileItem): String {
        val session = _fileBrowserSession.value ?: throw IllegalStateException("文件浏览器未打开")
        return withContext(Dispatchers.IO) {
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.readPrivateText(item)
                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.readWorkspaceText(workspace, item)
                }
            }
        }
    }

    suspend fun saveFileBrowserText(item: FileItem, content: String) {
        val session = _fileBrowserSession.value ?: throw IllegalStateException("文件浏览器未打开")
        withContext(Dispatchers.IO) {
            when (session.mode) {
                FileBrowserMode.PRIVATE -> fileBrowser.writePrivateText(item, content)
                FileBrowserMode.WORKSPACE -> {
                    val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                    fileBrowser.writeWorkspaceText(workspace, item, content)
                }
            }
        }
        val items = withContext(Dispatchers.IO) { loadFileBrowserItems(session) }
        val now = _fileBrowserSession.value
        if (now != null && now.token == session.token && now.currentPath == session.currentPath) {
            _fileBrowserSession.value = now.copy(items = items, error = null, busy = false)
        }
    }

    fun fileBrowserGitUnavailableMessage(session: FileBrowserSession): String? =
        resolveFileBrowserGitDirectory(session).exceptionOrNull()?.message

    fun submitGitAuthDecision(requestId: Long, decision: GitAuthDecision) {
        if (!gitAuthManager.submitDecision(requestId, decision)) {
            toast("Git 鉴权请求已结束或不存在")
        }
    }

    fun cancelGitAuthRequest(requestId: Long) {
        gitAuthManager.cancelRequest(requestId)
    }

    fun setGitCredentialAllowAi(id: String, allow: Boolean) {
        runCatching { gitAuthManager.setAllowAiAutoUse(id, allow) }
            .onFailure { toast("更新 Git 凭据权限失败：${it.message ?: "未知错误"}") }
    }

    fun updateGitCredential(
        id: String,
        username: String,
        newSecret: String?,
        allowAiAutoUse: Boolean? = null,
    ): Boolean {
        return runCatching {
            gitAuthManager.updateCredential(id, username, newSecret, allowAiAutoUse)
        }.onFailure {
            toast("更新 Git 凭据失败：${it.message ?: "未知错误"}")
        }.isSuccess
    }

    fun deleteGitCredential(id: String) {
        runCatching { gitAuthManager.deleteCredential(id) }
            .onSuccess { toast("已删除 Git 凭据") }
            .onFailure { toast("删除 Git 凭据失败：${it.message ?: "未知错误"}") }
    }

    fun clearGitCredentials() {
        runCatching { gitAuthManager.clearAllCredentials() }
            .onSuccess { toast("已清空所有 Git 凭据") }
            .onFailure { toast("清空 Git 凭据失败：${it.message ?: "未知错误"}") }
    }

    suspend fun executeFileBrowserGit(
        args: List<String>,
        timeoutMs: Long = GitCommandService.DEFAULT_TIMEOUT_MS,
    ): FileBrowserGitExecutionResult {
        val session = _fileBrowserSession.value
            ?: return FileBrowserGitExecutionResult(true, "文件浏览器未打开")
        val dir = resolveFileBrowserGitDirectory(session).getOrElse {
            return FileBrowserGitExecutionResult(true, it.message ?: "当前目录无法运行 Git")
        }
        val result = gitCommandService.execute(args, dir, timeoutMs)
        return FileBrowserGitExecutionResult(result.isError, result.output)
    }

    private fun resolveFileBrowserGitDirectory(session: FileBrowserSession): Result<File> {
        return when (session.mode) {
            FileBrowserMode.PRIVATE -> {
                val root = canonicalOrSelf(session.privateRootPath)
                val current = canonicalOrSelf(session.currentPath.ifBlank { session.privateRootPath })
                when {
                    current != root && !current.startsWith(root + File.separator) ->
                        Result.failure(IllegalStateException("当前目录超出私有存储范围"))
                    isGlobalPrivatePath(session.privateRootPath, current) ->
                        Result.failure(IllegalStateException("禁止在 global 目录运行 Git"))
                    !File(current).isDirectory ->
                        Result.failure(IllegalStateException("当前目录不存在"))
                    else -> Result.success(File(current))
                }
            }
            FileBrowserMode.WORKSPACE -> {
                val workspace = session.workspace
                    ?: return Result.failure(IllegalStateException("工作区不存在"))
                if (!workspace.treeUri.isNullOrBlank()) {
                    return Result.failure(
                        IllegalStateException("当前工作区通过 SAF 授权，无法直接运行 Git；请使用本地工作区目录")
                    )
                }
                if (workspace.rootPath.isBlank()) {
                    return Result.failure(IllegalStateException("工作区未配置本地路径"))
                }
                val root = canonicalOrSelf(workspace.rootPath)
                val currentPath = session.currentPath
                val current = when {
                    currentPath.isBlank() -> root
                    File(currentPath).isAbsolute -> canonicalOrSelf(currentPath)
                    else -> canonicalOrSelf(File(root, currentPath).absolutePath)
                }
                when {
                    current != root && !current.startsWith(root + File.separator) ->
                        Result.failure(IllegalStateException("当前目录超出工作区范围"))
                    !File(current).isDirectory ->
                        Result.failure(IllegalStateException("当前目录不存在"))
                    else -> Result.success(File(current))
                }
            }
        }
    }

    fun openFileBrowserItem(context: Context, item: FileItem, forceChooser: Boolean = false) {
        if (item.isDirectory) return
        val current = _fileBrowserSession.value ?: return
        viewModelScope.launch {
            try {
                val (uri, mime) = resolveBrowserItemUri(current, item)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newRawUri(item.name, uri)
                }
                val openIntent = if (forceChooser) {
                    Intent.createChooser(intent, "用其他应用打开 ${item.name}")
                } else {
                    intent
                }
                startExternalIntent(context, openIntent, "未找到可打开该文件的其他应用")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("打开文件失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun shareFileBrowserItem(context: Context, item: FileItem) {
        if (item.isDirectory) return
        val current = _fileBrowserSession.value ?: return
        viewModelScope.launch {
            try {
                val (uri, mime) = resolveBrowserItemUri(current, item)
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newRawUri(item.name, uri)
                }
                val chooser = Intent.createChooser(sendIntent, "分享 ${item.name}")
                startExternalIntent(context, chooser, "未找到可分享该文件的应用")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("分享文件失败：${t.message ?: "未知错误"}")
            }
        }
    }

    private suspend fun resolveBrowserItemUri(
        session: FileBrowserSession,
        item: FileItem,
    ): Pair<Uri, String> = withContext(Dispatchers.IO) {
        val uri = when (session.mode) {
            FileBrowserMode.PRIVATE -> fileBrowser.uriForPrivateFile(item)
            FileBrowserMode.WORKSPACE -> {
                val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                fileBrowser.uriForWorkspaceFile(workspace, item)
            }
        }
        val mime = item.mimeType?.takeIf { it.isNotBlank() }
            ?: mimeTypeForName(item.name)
            ?: "application/octet-stream"
        uri to mime
    }

    private fun withFileBrowserOperation(
        failurePrefix: String,
        successMessage: String? = null,
        onSuccess: (() -> Unit)? = null,
        operation: suspend (FileBrowserSession) -> Unit,
    ) {
        val current = _fileBrowserSession.value ?: return
        if (current.busy) return
        val token = current.token
        _fileBrowserSession.value = current.copy(busy = true)
        viewModelScope.launch {
            try {
                val session = _fileBrowserSession.value?.takeIf { it.token == token } ?: return@launch
                val items = withContext(Dispatchers.IO) {
                    operation(session)
                    loadFileBrowserItems(session)
                }
                val now = _fileBrowserSession.value?.takeIf {
                    it.token == token && it.currentPath == session.currentPath
                }
                if (now != null) {
                    _fileBrowserSession.value = now.copy(
                        items = items,
                        loading = false,
                        busy = false,
                        error = null,
                    )
                }
                onSuccess?.invoke()
                if (successMessage != null) toast(successMessage)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val now = _fileBrowserSession.value
                if (now != null && now.token == token) {
                    _fileBrowserSession.value = now.copy(busy = false)
                }
                toast("$failurePrefix：${t.message ?: "未知错误"}")
            }
        }
    }

    private suspend fun loadFileBrowserItems(session: FileBrowserSession): List<FileItem> {
        return when (session.mode) {
            FileBrowserMode.PRIVATE -> {
                val target = session.currentPath.ifBlank { session.privateRootPath }
                if (isGlobalPrivatePath(session.privateRootPath, target)) {
                    throw SecurityException("禁止访问 global 目录")
                }
                val globalPath = runCatching {
                    File(File(session.privateRootPath), "global").canonicalPath
                }.getOrNull()
                fileBrowser.listPrivate(target).filterNot { item ->
                    if (!item.isDirectory || globalPath == null) return@filterNot false
                    val canonical = runCatching { File(item.path).canonicalPath }.getOrNull()
                    canonical == globalPath || (item.name == "global" && canonical != null &&
                        canonical.startsWith(globalPath + File.separator))
                }
            }

            FileBrowserMode.WORKSPACE -> {
                val workspace = session.workspace ?: throw IllegalStateException("工作区不存在")
                fileBrowser.listWorkspace(workspace, session.currentPath)
            }
        }
    }

    private fun fileBrowserParentPath(session: FileBrowserSession): String? {
        return when (session.mode) {
            FileBrowserMode.PRIVATE -> {
                val root = canonicalOrSelf(session.privateRootPath)
                val current = canonicalOrSelf(session.currentPath)
                if (current == root) {
                    null
                } else {
                    val parent = File(current).parentFile?.let { canonicalOrSelf(it.absolutePath) }
                    when {
                        parent == null -> null
                        parent == root || !parent.startsWith(root + File.separator) -> root
                        else -> parent
                    }
                }
            }

            FileBrowserMode.WORKSPACE -> {
                val workspace = session.workspace ?: return null
                val current = session.currentPath
                if (!workspace.treeUri.isNullOrBlank()) {
                    if (current.isBlank()) null else current.substringBeforeLast('/', "")
                } else {
                    if (current.isBlank()) return null
                    val root = canonicalOrSelf(workspace.rootPath)
                    val currentPath = if (File(current).isAbsolute) {
                        canonicalOrSelf(current)
                    } else {
                        canonicalOrSelf(File(root, current).absolutePath)
                    }
                    if (currentPath == root) return null
                    val parent = File(currentPath).parentFile?.let { canonicalOrSelf(it.absolutePath) }
                    when {
                        parent == null -> ""
                        parent == root || !parent.startsWith(root + File.separator) -> ""
                        else -> parent
                    }
                }
            }
        }
    }

    private fun isGlobalPrivatePath(privateRootPath: String, path: String): Boolean {
        if (privateRootPath.isBlank() || path.isBlank()) return false
        val root = canonicalOrSelf(privateRootPath)
        val global = canonicalOrSelf(File(privateRootPath, "global").absolutePath)
        val candidate = canonicalOrSelf(path)
        val insideRoot = candidate == root || candidate.startsWith(root + File.separator)
        return insideRoot && (candidate == global || candidate.startsWith(global + File.separator))
    }

    private fun canonicalOrSelf(path: String): String {
        if (path.isBlank()) return path
        return runCatching { File(path).canonicalPath }.getOrDefault(path)
    }

    // endregion

    // region Markdown links

    fun openMarkdownLink(context: Context, link: String, workspace: Workspace?) {
        val trimmed = link.trim()
        if (trimmed.isEmpty()) {
            toast("链接为空")
            return
        }
        viewModelScope.launch {
            try {
                val scheme = runCatching { Uri.parse(trimmed).scheme }.getOrNull()?.lowercase(Locale.ROOT)
                when (scheme) {
                    "http", "https", "content" -> {
                        val uri = Uri.parse(trimmed)
                        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            if (scheme == "content") {
                                clipData = ClipData.newRawUri(trimmed, uri)
                            }
                        }
                        startExternalIntent(context, intent, "未找到可打开该链接的应用")
                    }

                    "file" -> {
                        val path = Uri.parse(trimmed).path
                            ?: throw IllegalArgumentException("文件链接缺少路径")
                        val (uri, mime) = resolveFileLink(context, path, workspace)
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, mime)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            clipData = ClipData.newRawUri(trimmed, uri)
                        }
                        startExternalIntent(context, intent, "未找到可打开该文件的应用")
                    }

                    null -> {
                        val (uri, mime) = resolveFileLink(context, trimmed, workspace)
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, mime)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            clipData = ClipData.newRawUri(trimmed, uri)
                        }
                        startExternalIntent(context, intent, "未找到可打开该文件的应用")
                    }

                    else -> toast("不支持的链接类型：$scheme")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("无法打开链接：${linkErrorMessage(t)}")
            }
        }
    }

    private fun linkErrorMessage(t: Throwable): String {
        val message = t.message?.takeIf { it.isNotBlank() } ?: "未知错误"
        return when {
            t is FileNotFoundException -> "文件不存在"
            message.contains("只能为文件生成") -> "不支持直接打开目录"
            else -> message
        }
    }

    private suspend fun resolveFileLink(
        context: Context,
        link: String,
        workspace: Workspace?,
    ): Pair<Uri, String> = withContext(Dispatchers.IO) {
        val clean = if (link.contains('%')) {
            runCatching { Uri.decode(link) }.getOrDefault(link)
        } else {
            link
        }
        val resolved: Pair<Uri, String>
        if (!clean.startsWith("/")) {
            val targetWorkspace = workspace
                ?: throw IllegalArgumentException("当前会话未关联工作区，无法打开相对路径")
            val item = FileItem(
                id = clean,
                name = clean.substringAfterLast('/').ifBlank { clean },
                path = clean,
                isDirectory = false,
            )
            val uri = fileBrowser.uriForWorkspaceFile(targetWorkspace, item)
            resolved = uri to resolveMime(context, uri, item.name)
        } else {
            val file = File(clean)
            val canonical = runCatching { file.canonicalFile }.getOrElse {
                throw IllegalArgumentException("路径无效：$clean")
            }
            if (canonical.isDirectory) {
                throw IllegalArgumentException("不支持直接打开目录")
            }
            var resolvedUri: Uri? = null
            if (workspace != null && workspace.rootPath.isNotBlank()) {
                val root = runCatching { File(workspace.rootPath).canonicalFile }.getOrNull()
                if (root != null && (canonical.path == root.path ||
                        canonical.path.startsWith(root.path + File.separator))
                ) {
                    val relative = canonical.path
                        .removePrefix(root.path)
                        .trimStart(File.separatorChar)
                        .replace(File.separatorChar, '/')
                    val itemPath = if (workspace.treeUri.isNullOrBlank()) {
                        canonical.absolutePath
                    } else {
                        relative
                    }
                    if (itemPath.isNotEmpty()) {
                        val item = FileItem(
                            id = canonical.absolutePath,
                            name = canonical.name,
                            path = itemPath,
                            isDirectory = false,
                            size = canonical.length(),
                            mimeType = mimeTypeForName(canonical.name),
                        )
                        resolvedUri = fileBrowser.uriForWorkspaceFile(workspace, item)
                    }
                }
            }
            if (resolvedUri == null) {
                val privateRoot = runCatching { File(fileBrowser.privateRootPath()).canonicalFile }.getOrNull()
                val insidePrivate = privateRoot != null &&
                    (canonical.path == privateRoot.path ||
                        canonical.path.startsWith(privateRoot.path + File.separator))
                if (insidePrivate) {
                    val item = FileItem(
                        id = canonical.absolutePath,
                        name = canonical.name,
                        path = canonical.absolutePath,
                        isDirectory = false,
                        size = canonical.length(),
                        mimeType = mimeTypeForName(canonical.name),
                    )
                    resolvedUri = fileBrowser.uriForPrivateFile(item)
                }
            }
            val uri = resolvedUri ?: fileBrowser.uriForFile(canonical)
            resolved = uri to resolveMime(context, uri, canonical.name)
        }
        resolved
    }

    private fun resolveMime(context: Context, uri: Uri, name: String): String {
        val fromResolver = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        return fromResolver?.takeIf { it.isNotBlank() }
            ?: mimeTypeForName(name)
            ?: "application/octet-stream"
    }

    private fun mimeTypeForName(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val extension = name.substring(dot + 1).lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    }

    private fun startExternalIntent(context: Context, intent: Intent, notFoundMessage: String) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            toast(notFoundMessage)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            toast("无法打开应用：${t.message ?: "未知错误"}")
        }
    }

    // endregion

    // region Providers and models

    fun setFontScalePreference(preference: FontScalePreference) {
        storageManager.saveFontScalePreference(preference)
    }

    fun setH5WebServerLanEnabled(enabled: Boolean) {
        storageManager.saveH5WebServerLanEnabled(enabled)
        toast(if (enabled) "已开启局域网监听：同局域网设备可访问 H5 目录网站" else "已关闭局域网监听：仅本机可访问 H5 目录网站")
    }

    fun setMaxToolSteps(steps: Int) {
        if (!ToolStepLimit.isValid(steps)) {
            toast("工具步骤上限必须在 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX} 之间（含边界）")
            return
        }
        runCatching { storageManager.saveMaxToolSteps(steps) }
            .onSuccess { toast("已设置工具步骤上限：$steps") }
            .onFailure { toast("保存工具步骤上限失败：${it.message ?: "未知错误"}") }
    }

    fun saveSubagentPreset(preset: SubagentPreset) {
        viewModelScope.launch {
            try {
                repository.saveSubagentPreset(preset)
                toast("Subagent 预设已保存")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("保存 Subagent 预设失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteSubagentPreset(presetId: String) {
        viewModelScope.launch {
            try {
                repository.deleteSubagentPreset(presetId)
                toast("Subagent 预设已删除")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("删除 Subagent 预设失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun setDefaultModel(modelId: String) {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) {
            toast("请选择默认模型")
            return
        }
        viewModelScope.launch {
            try {
                if (repository.getModel(trimmed) == null) {
                    throw IllegalArgumentException("所选模型不存在")
                }
                storageManager.saveDefaultModelId(trimmed)
                toast("已设置默认模型")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("设置默认模型失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun saveProvider(provider: ProviderConfig) {
        viewModelScope.launch {
            try {
                ModelRelayConfig.validateForSave(provider)?.let {
                    throw IllegalArgumentException(it)
                }
                val cleaned = ModelRelayConfig.normalize(provider)
                repository.saveProvider(cleaned)
                toast("已保存供应商：${cleaned.name}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("保存供应商失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteProvider(providerId: String) {
        viewModelScope.launch {
            try {
                val providerModels = repository.observeModels().first().filter { it.providerId == providerId }
                providerModels.forEach { repository.deleteModel(it.id) }
                repository.deleteProvider(providerId)
                toast("已删除供应商")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("删除供应商失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun saveModel(model: ModelConfig) {
        viewModelScope.launch {
            try {
                if (model.remoteId.isBlank()) throw IllegalArgumentException("请输入模型 remoteId")
                if (model.displayName.isBlank()) throw IllegalArgumentException("请输入模型显示名称")
                if (model.maxOutputTokens <= 0) throw IllegalArgumentException("maxOutput 必须大于 0")
                if (model.contextWindow <= 0) throw IllegalArgumentException("contextWindow 必须大于 0")
                if (repository.getProvider(model.providerId) == null) {
                    throw IllegalArgumentException("请先保存所属供应商")
                }
                repository.saveModel(
                    model.copy(
                        remoteId = model.remoteId.trim(),
                        displayName = model.displayName.trim(),
                        reasoningLevels = model.reasoningLevels.map { it.trim() }.filter { it.isNotEmpty() },
                    )
                )
                toast("已保存模型：${model.displayName.trim()}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("保存模型失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun deleteModel(modelId: String) {
        viewModelScope.launch {
            try {
                repository.deleteModel(modelId)
                toast("已删除模型")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("删除模型失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun fetchProviderModels(provider: ProviderConfig) {
        if (_loadingModelsProviderId.value != null) return
        _loadingModelsProviderId.value = provider.id
        viewModelScope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) {
                    gateway.listModels(provider)
                }
                _discoveredModels.value = DiscoveredModelsState(
                    providerId = provider.id,
                    providerName = provider.name.ifBlank { provider.id },
                    models = fetched.distinctBy { it.remoteId },
                )
                if (fetched.isEmpty()) {
                    toast("未获取到模型列表")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _errorDialog.value = "获取模型列表失败：${t.message ?: "未知错误"}"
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
        if (discovered.isEmpty()) {
            toast("请选择要保存的模型")
            return
        }
        _savingModels.value = true
        viewModelScope.launch {
            try {
                val existing = repository.observeModels().first()
                discovered.forEach { item ->
                    val match = existing.firstOrNull {
                        it.providerId == providerId && it.remoteId == item.remoteId
                    }
                    if (match != null) {
                        repository.saveModel(
                            match.copy(
                                displayName = match.displayName.ifBlank { item.displayName.ifBlank { item.remoteId } },
                                reasoningLevels = if (item.reasoningLevels.isNotEmpty()) item.reasoningLevels else match.reasoningLevels,
                                maxOutputTokens = item.maxOutputTokens,
                                contextWindow = item.contextWindow,
                                supportsImages = item.supportsImages,
                            )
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
                            )
                        )
                    }
                }
                _discoveredModels.value = null
                toast("已保存 ${discovered.size} 个模型")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("保存模型列表失败：${t.message ?: "未知错误"}")
            } finally {
                _savingModels.value = false
            }
        }
    }

    // endregion

    // region Web search

    fun clearWebSearchTestState() {
        if (_webSearchTestState.value !is WebSearchTestState.Running) {
            _webSearchTestState.value = WebSearchTestState.Idle
        }
    }

    fun saveWebSearchConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                val url = baseUrl.trim()
                val key = apiKey.trim()
                if (key.isEmpty()) throw IllegalArgumentException("请输入 API Key")
                EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)?.let {
                    throw IllegalArgumentException(it)
                }
                searchConfigStore.saveConfig(url, key, enabled)
                _webSearchTestState.value = WebSearchTestState.Idle
                toast("已保存网页搜索配置")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("保存网页搜索配置失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun testWebSearchConfig() {
        if (_webSearchTestState.value is WebSearchTestState.Running) return
        _webSearchTestState.value = WebSearchTestState.Running
        viewModelScope.launch {
            try {
                val status = searchConfigStore.getConfigStatus()
                val failure = when (status) {
                    WebSearchConfigStatus.NotConfigured ->
                        "尚未保存网页搜索配置，请先填写并保存后再测试连接。"
                    is WebSearchConfigStatus.DecryptionFailed -> status.message
                    is WebSearchConfigStatus.Ready -> {
                        val config = status.config
                        when {
                            config.apiKey.isBlank() ->
                                "网页搜索未配置 API Key：请前往“设置→网页搜索”填写 API Key 并保存。"
                            !isValidHttpUrl(config.baseUrl) ->
                                "网页搜索 API 地址无效：请在“设置→网页搜索”填写有效的 http/https 地址并保存。"
                            else -> EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(config.baseUrl)?.let {
                                "网页搜索 API 地址无效：$it。请前往“设置→网页搜索”修改并保存。"
                            }
                        }
                    }
                }
                if (failure != null) {
                    _webSearchTestState.value = WebSearchTestState.Failure(failure)
                    return@launch
                }
                val config = (status as WebSearchConfigStatus.Ready).config
                when (
                    val result = webSearchService.search(
                        baseUrl = config.baseUrl,
                        apiKey = config.apiKey,
                        query = "DeepSeek",
                        count = 1,
                        includeContent = false,
                        timeoutSeconds = 10,
                    )
                ) {
                    is WebSearchCallResult.Success -> {
                        val count = result.results.size
                        _webSearchTestState.value = WebSearchTestState.Success(
                            if (count == 0) "连接成功：搜索 API 返回 0 条结果" else "连接成功：搜索 API 返回 $count 条结果"
                        )
                    }
                    is WebSearchCallResult.Failure -> {
                        _webSearchTestState.value = WebSearchTestState.Failure(result.message)
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _webSearchTestState.value = WebSearchTestState.Failure(
                    "测试连接失败：${t.message ?: "未知错误"}"
                )
            }
        }
    }

    // endregion

    // region Web fetch

    fun clearWebFetchTestState() {
        if (_webFetchTestState.value !is WebFetchTestState.Running) {
            _webFetchTestState.value = WebFetchTestState.Idle
        }
    }

    fun saveWebFetchConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                val url = baseUrl.trim()
                val key = apiKey.trim()
                if (key.isEmpty()) throw IllegalArgumentException("请输入 API Key")
                EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)?.let {
                    throw IllegalArgumentException(it)
                }
                fetchConfigStore.saveConfig(url, key, enabled)
                _webFetchTestState.value = WebFetchTestState.Idle
                toast("已保存网页获取配置")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("保存网页获取配置失败：${t.message ?: "未知错误"}")
            }
        }
    }

    fun testWebFetchConfig() {
        if (_webFetchTestState.value is WebFetchTestState.Running) return
        _webFetchTestState.value = WebFetchTestState.Running
        viewModelScope.launch {
            try {
                val status = fetchConfigStore.getConfigStatus()
                val failure = when (status) {
                    WebFetchConfigStatus.NotConfigured ->
                        "尚未保存网页获取配置，请先填写并保存后再测试连接。"
                    is WebFetchConfigStatus.DecryptionFailed -> status.message
                    is WebFetchConfigStatus.Ready -> {
                        val config = status.config
                        when {
                            config.apiKey.isBlank() ->
                                "网页获取未配置 API Key：请前往“设置→网页获取”填写 API Key 并保存。"
                            !isValidHttpUrl(config.baseUrl) ->
                                "网页获取 API 地址无效：请在“设置→网页获取”填写有效的 http/https 地址并保存。"
                            else -> EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(config.baseUrl)?.let {
                                "网页获取 API 地址无效：$it。请前往“设置→网页获取”修改并保存。"
                            }
                        }
                    }
                }
                if (failure != null) {
                    _webFetchTestState.value = WebFetchTestState.Failure(failure)
                    return@launch
                }
                val config = (status as WebFetchConfigStatus.Ready).config
                when (
                    val result = webFetchService.fetch(
                        baseUrl = config.baseUrl,
                        apiKey = config.apiKey,
                        url = "https://example.com",
                        timeoutSeconds = 10,
                    )
                ) {
                    is WebFetchCallResult.Success -> {
                        val title = result.title?.trim().orEmpty()
                        val detail = if (title.isNotEmpty()) {
                            "网页获取 API 返回《$title》（${result.content.length} 字符 Markdown）"
                        } else {
                            "网页获取 API 返回 ${result.content.length} 字符 Markdown"
                        }
                        _webFetchTestState.value = WebFetchTestState.Success("连接成功：$detail")
                    }
                    is WebFetchCallResult.Failure -> {
                        _webFetchTestState.value = WebFetchTestState.Failure(result.message)
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _webFetchTestState.value = WebFetchTestState.Failure(
                    "测试连接失败：${t.message ?: "未知错误"}"
                )
            }
        }
    }

    // endregion

    // region Provider quotas

    fun setProviderQuotaVisible(visible: Boolean) {
        if (quotaVisible == visible) return
        quotaVisible = visible
        quotaPollingJob?.cancel()
        quotaPollingJob = null
        if (!visible) {
            quotaJobs.values.forEach { it.cancel() }
            quotaJobs.clear()
            quotaJobFingerprints.clear()
            _providerQuotas.update { map ->
                map.mapValues { (_, state) ->
                    if (state.loading) state.copy(loading = false) else state
                }
            }
            return
        }
        quotaPollingJob = viewModelScope.launch {
            launch {
                providers.collect { list ->
                    syncProviderQuotas(list)
                }
            }
            while (isActive) {
                val now = System.currentTimeMillis()
                val supported = providers.value.filter {
                    ProviderQuotaKind.fromProviderId(it.id) != null && !it.e2eRelayEnabled
                }
                var nextWake = now + QUOTA_REFRESH_INTERVAL_MS
                supported.forEach { provider ->
                    val fp = quotaFingerprint(provider)
                    val cached = quotaCache[provider.id]
                    if (cached == null || cached.fingerprint != fp) {
                        maybeRefreshProviderQuota(provider, manual = false)
                        nextWake = minOf(nextWake, now + QUOTA_REFRESH_INTERVAL_MS)
                    } else {
                        val dueAt = cached.fetchedAt + QUOTA_CACHE_MS
                        if (dueAt <= now) {
                            maybeRefreshProviderQuota(provider, manual = false)
                            nextWake = minOf(nextWake, now + QUOTA_REFRESH_INTERVAL_MS)
                        } else {
                            nextWake = minOf(nextWake, dueAt)
                        }
                    }
                }
                delay((nextWake - System.currentTimeMillis()).coerceAtLeast(1000L))
            }
        }
    }

    fun refreshProviderQuota(providerId: String) {
        if (!quotaVisible) return
        val provider = providers.value.firstOrNull { it.id == providerId } ?: return
        if (provider.e2eRelayEnabled) return
        maybeRefreshProviderQuota(provider, manual = true)
    }

    private fun syncProviderQuotas(list: List<ProviderConfig>) {
        val supported = list.filter {
            ProviderQuotaKind.fromProviderId(it.id) != null && !it.e2eRelayEnabled
        }
        val supportedIds = supported.map { it.id }.toSet()
        quotaCache.keys.retainAll(supportedIds)
        quotaJobs.keys.filter { it !in supportedIds }.forEach { id ->
            quotaJobs.remove(id)?.cancel()
            quotaJobFingerprints.remove(id)
        }
        _providerQuotas.update { current ->
            if (current.keys.all { it in supportedIds }) current else current.filterKeys { it in supportedIds }
        }
        supported.forEach { provider ->
            val fp = quotaFingerprint(provider)
            val cached = quotaCache[provider.id]
            if (cached != null && cached.fingerprint != fp) {
                quotaCache.remove(provider.id)
                _providerQuotas.update { it + (provider.id to ProviderQuotaUiState()) }
            }
            val activeJob = quotaJobs[provider.id]
            if (activeJob?.isActive == true && quotaJobFingerprints[provider.id] != fp) {
                activeJob.cancel()
                quotaJobs.remove(provider.id)
                quotaJobFingerprints.remove(provider.id)
            }
            maybeRefreshProviderQuota(provider, manual = false)
        }
    }

    private fun maybeRefreshProviderQuota(provider: ProviderConfig, manual: Boolean) {
        if (!quotaVisible) return
        if (provider.e2eRelayEnabled) return
        if (ProviderQuotaKind.fromProviderId(provider.id) == null) return
        val now = System.currentTimeMillis()
        val fp = quotaFingerprint(provider)
        val cached = quotaCache[provider.id]
        if (cached != null && cached.fingerprint != fp) {
            quotaCache.remove(provider.id)
            _providerQuotas.update { it + (provider.id to ProviderQuotaUiState()) }
        }
        val currentCache = quotaCache[provider.id]
        if (!manual && currentCache != null && now - currentCache.fetchedAt < QUOTA_CACHE_MS) {
            return
        }
        if (manual) {
            if (currentCache != null && now - currentCache.lastManualAttemptAt < QUOTA_MANUAL_DEBOUNCE_MS) {
                return
            }
            currentCache?.lastManualAttemptAt = now
        }
        if (quotaJobs[provider.id]?.isActive == true) return
        _providerQuotas.update { map ->
            val existing = map[provider.id] ?: ProviderQuotaUiState()
            map + (provider.id to existing.copy(loading = true))
        }
        var job: Job? = null
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = try {
                    providerQuotaService.query(provider)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    ProviderQuotaResult.Failure("额度查询失败：${t.message ?: "未知错误"}")
                }
                val fetchedAt = System.currentTimeMillis()
                val latest = providers.value.firstOrNull { it.id == provider.id }
                if (latest == null || quotaFingerprint(latest) != fp) {
                    return@launch
                }
                quotaCache[provider.id] = QuotaCacheEntry(
                    fingerprint = fp,
                    result = result,
                    fetchedAt = fetchedAt,
                    lastManualAttemptAt = if (manual) fetchedAt else currentCache?.lastManualAttemptAt ?: 0L,
                )
                _providerQuotas.update { map ->
                    val existing = map[provider.id] ?: ProviderQuotaUiState()
                    val updated = when (result) {
                        is ProviderQuotaResult.Success -> existing.copy(
                            loading = false,
                            data = result.data,
                            error = null,
                            updatedAt = fetchedAt,
                        )

                        is ProviderQuotaResult.Failure -> existing.copy(
                            loading = false,
                            error = result.message,
                            updatedAt = fetchedAt,
                        )
                    }
                    map + (provider.id to updated)
                }
            } finally {
                val current = job
                if (current != null && quotaJobs[provider.id] === current) {
                    quotaJobs.remove(provider.id)
                    quotaJobFingerprints.remove(provider.id)
                }
            }
        }
        quotaJobs[provider.id] = job
        quotaJobFingerprints[provider.id] = fp
        job.start()
    }

    private fun quotaFingerprint(provider: ProviderConfig): String {
        val headers = provider.headers.toSortedMap().entries
            .joinToString(";") { "${it.key}=${it.value}" }
        return listOf(
            provider.apiKey.trim(),
            provider.baseUrl.trim(),
            provider.modelsUrl.trim(),
            provider.userAgent.trim(),
            headers,
            provider.allowCleartext.toString(),
            provider.e2eRelayEnabled.toString(),
            provider.e2eRelayKey.trim(),
            provider.e2eRelayDeviceId.trim(),
        ).joinToString("\u0000")
    }

    // endregion

    companion object {
        private const val QUOTA_CACHE_MS = 90_000L
        private const val QUOTA_REFRESH_INTERVAL_MS = 90_000L
        private const val QUOTA_MANUAL_DEBOUNCE_MS = 5_000L
        private const val PRIVATE_HIDDEN_WEB_ENTRY = "global"
    }
}
