package com.wmobile.agent.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.runtime.SessionManager
import com.wmobile.agent.data.StorageManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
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

private data class ComposerDraft(
    val text: String,
    val attachments: List<Attachment>,
)

private data class PendingPublicWorkspace(
    val name: String,
    val requestedPath: String,
)

class AgentViewModel(
    private val repository: AgentRepository,
    private val sessionManager: SessionManager,
    private val storageManager: StorageManager,
    private val gateway: ModelGateway,
) : ViewModel() {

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

    val activeSessionIds: StateFlow<Set<String>> = sessionManager.activeSessionIds

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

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

    private val _discoveredModels = MutableStateFlow<DiscoveredModelsState?>(null)
    val discoveredModels: StateFlow<DiscoveredModelsState?> = _discoveredModels.asStateFlow()

    private val _loadingModelsProviderId = MutableStateFlow<String?>(null)
    val loadingModelsProviderId: StateFlow<String?> = _loadingModelsProviderId.asStateFlow()

    private val _savingModels = MutableStateFlow(false)
    val savingModels: StateFlow<Boolean> = _savingModels.asStateFlow()

    private val drafts = mutableMapOf<String, ComposerDraft>()
    private val textImportQueue = ArrayDeque<PendingTextImport>()
    private var activeImportCount = 0
    private var pendingPublicWorkspace: PendingPublicWorkspace? = null
    private var creatingPublicWorkspace = false
    private var permissionRequestCounter = 0L

    init {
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
        val pending = pendingPublicWorkspace ?: return
        val hasPermission = runCatching { storageManager.hasPublicStoragePermission() }.getOrDefault(false)
        if (legacyGranted == true || hasPermission) {
            pendingPublicWorkspace = null
            createPublicWorkspace(pending.name, pending.requestedPath)
        } else {
            pendingPublicWorkspace = null
            _errorDialog.value = "未获得公共存储权限，无法创建公共工作区"
        }
    }

    fun onAppResumed() {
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

    // endregion

    // region Sessions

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
    ) {
        viewModelScope.launch {
            try {
                if (repository.getWorkspace(workspaceId) == null) {
                    throw IllegalArgumentException("所选工作区不存在")
                }
                val model = repository.getModel(modelId)
                    ?: throw IllegalArgumentException("所选模型不存在")
                val now = System.currentTimeMillis()
                val title = "新会话 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
                val session = Session(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    workspaceId = workspaceId,
                    modelId = modelId,
                    reasoningLevel = resolveReasoningLevel(model, reasoningLevel),
                    compressionThreshold = compressionThreshold.coerceIn(0.2f, 0.95f),
                    createdAt = now,
                    updatedAt = now,
                )
                repository.saveSession(session)
                selectSession(session.id)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _errorDialog.value = "创建会话失败：${t.message ?: "未知错误"}"
            }
        }
    }

    fun updateSession(
        sessionId: String,
        modelId: String,
        compressionThreshold: Float,
        reasoningLevel: String?,
    ) {
        viewModelScope.launch {
            try {
                val session = repository.getSession(sessionId)
                    ?: throw IllegalStateException("会话不存在")
                val model = repository.getModel(modelId)
                    ?: throw IllegalArgumentException("所选模型不存在")
                repository.saveSession(
                    session.copy(
                        modelId = modelId,
                        reasoningLevel = resolveReasoningLevel(model, reasoningLevel),
                        compressionThreshold = compressionThreshold.coerceIn(0.2f, 0.95f),
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                toast("会话设置已更新")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _snackbarEvents.tryEmit("更新会话失败：${t.message ?: "未知错误"}")
            }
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

    fun compressSession(sessionId: String) {
        runCatching { sessionManager.compress(sessionId) }
            .onSuccess { toast("正在压缩会话上下文") }
            .onFailure { toast("压缩上下文失败：${it.message ?: "未知错误"}") }
    }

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
        try {
            sessionManager.sendMessage(
                sessionId = sessionId,
                draft = UserMessageDraft(text = text.trim(), attachments = attachments),
            )
            _composerText.value = ""
            _composerAttachments.value = emptyList()
            drafts.remove(sessionId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            _snackbarEvents.tryEmit("发送失败：${t.message ?: "未知错误"}")
        }
    }

    fun onFilesPicked(files: List<PickedFile>) {
        val sessionId = _selectedSessionId.value
        if (sessionId == null) {
            toast("请先选择会话")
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

    private fun classifyFile(file: PickedFile): FileCategory {
        val mime = file.mimeType.lowercase()
        val extension = file.displayName.substringAfterLast('.', "").lowercase()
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
            "txt", "md", "markdown", "json", "jsonl", "xml", "yaml", "yml", "csv", "tsv",
            "log", "ini", "conf", "toml", "properties", "gradle", "kts", "kt", "java",
            "py", "js", "jsx", "ts", "tsx", "html", "htm", "css", "scss", "sh", "bat",
            "sql", "c", "h", "cpp", "hpp", "go", "rs", "rb", "php", "swift", "dart", "vue",
        )
        return if (mime.startsWith("text/") || mime in textMimes || extension in textExtensions) {
            FileCategory.TEXT
        } else {
            FileCategory.OTHER
        }
    }

    private enum class FileCategory { IMAGE, TEXT, OTHER }

    // endregion

    // region Providers and models

    fun saveProvider(provider: ProviderConfig) {
        viewModelScope.launch {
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
                        .mapValues { it.value.trim() },
                )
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
}
