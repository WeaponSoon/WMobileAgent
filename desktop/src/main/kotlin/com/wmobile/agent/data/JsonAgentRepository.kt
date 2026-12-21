package com.wmobile.agent.data

import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Serializable
private data class PersistedState(
    val workspaces: List<Workspace> = emptyList(),
    val sessions: List<Session> = emptyList(),
    val providers: List<StoredProvider> = emptyList(),
    val models: List<ModelConfig> = emptyList(),
    val nextMessageId: Long = 1,
)

@Serializable
private data class StoredProvider(
    val id: String,
    val name: String,
    val protocol: String,
    val baseUrl: String,
    val modelsUrl: String,
    val encryptedApiKey: String = "",
    val headers: Map<String, String> = emptyMap(),
    val userAgent: String = "WMobileAgent/1.0",
    val allowCleartext: Boolean = false,
)

/**
 * 基于 JSON 文件的本地持久化实现：
 * - 状态（工作区、会话配置、供应商、模型）原子写入 state.json；
 * - 每个会话的消息单独存放于 messages/<sessionId>.json，避免流式更新重写全部数据；
 * - 供应商 API Key 经 AES-GCM 加密后落盘。
 */
class JsonAgentRepository(
    private val paths: AppPaths,
    private val cipher: SecretCipher = AesGcmSecretCipher.default(paths.dataDir),
) : AgentRepository {
    interface DecryptionErrorSource {
        val providerDecryptionErrors: StateFlow<Map<String, String>>
    }

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val mutex = Mutex()

    private var persisted = PersistedState()
    private var nextMessageId: Long = 1

    private val _workspaces = MutableStateFlow<List<Workspace>>(emptyList())
    private val _sessions = MutableStateFlow<List<Session>>(emptyList())
    private val _providers = MutableStateFlow<List<ProviderConfig>>(emptyList())
    private val _models = MutableStateFlow<List<ModelConfig>>(emptyList())
    private val _providerDecryptionErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val providerDecryptionErrors: StateFlow<Map<String, String>> = _providerDecryptionErrors.asStateFlow()

    private val messageFlows = ConcurrentHashMap<String, MutableStateFlow<List<Message>>>()
    private val messagesLoaded = ConcurrentHashMap.newKeySet<String>()

    init {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        val raw = AtomicFiles.readTextOrNull(paths.stateFile)
        persisted = if (raw.isNullOrBlank()) {
            PersistedState()
        } else {
            try {
                json.decodeFromString<PersistedState>(raw)
            } catch (t: Throwable) {
                // 损坏的状态文件：保留备份避免用户数据被直接覆盖丢失
                val backup = paths.stateFile.resolveSibling("state.corrupt-${System.currentTimeMillis()}.json")
                runCatching { Files.copy(paths.stateFile, backup) }
                PersistedState()
            }
        }
        nextMessageId = persisted.nextMessageId.coerceAtLeast(1)
        _workspaces.value = persisted.workspaces.sortedByDescending { it.createdAt }
        _sessions.value = persisted.sessions.sortedByDescending { it.updatedAt }
        _models.value = persisted.models.sortedBy { it.displayName.lowercase() }

        val errors = LinkedHashMap<String, String>()
        val providers = persisted.providers.map { stored ->
            val (key, error) = decryptStoredKey(stored)
            if (error != null) errors[stored.id] = error
            stored.toDomain(key)
        }.sortedBy { it.name.lowercase() }
        _providers.value = providers
        _providerDecryptionErrors.value = errors

        loadAllMessages()
    }

    private fun decryptStoredKey(stored: StoredProvider): Pair<String, String?> {
        return try {
            cipher.decrypt(stored.encryptedApiKey) to null
        } catch (e: Exception) {
            "" to "供应商“${stored.name}”（${stored.id}）的 API Key 读取失败：${e.message ?: "解密失败"}。" +
                "请打开供应商设置重新填写 API Key 并保存。"
        }
    }

    private fun loadAllMessages() {
        val dir = paths.messagesDir
        if (!Files.isDirectory(dir)) return
        val listSerializer = ListSerializer(Message.serializer())
        runCatching {
            Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                    .forEach { file ->
                        val sessionId = file.fileName.toString().removeSuffix(".json")
                        val messages = runCatching {
                            json.decodeFromString(listSerializer, Files.readString(file))
                        }.getOrDefault(emptyList()).sortedBy { it.id }
                        if (messages.isNotEmpty()) {
                            messageFlows[sessionId] = MutableStateFlow(messages)
                            messagesLoaded.add(sessionId)
                            val maxId = messages.maxOfOrNull { it.id } ?: 0L
                            if (maxId >= nextMessageId) nextMessageId = maxId + 1
                        }
                    }
            }
        }
    }

    private fun persistStateLocked() {
        val snapshot = persisted.copy(
            workspaces = _workspaces.value,
            sessions = _sessions.value,
            providers = _providers.value.map { it.toStored() },
            models = _models.value,
            nextMessageId = nextMessageId,
        )
        persisted = snapshot
        AtomicFiles.writeText(paths.stateFile, json.encodeToString(snapshot))
    }

    private fun ProviderConfig.toStored(): StoredProvider = StoredProvider(
        id = id,
        name = name,
        protocol = protocol.name,
        baseUrl = baseUrl,
        modelsUrl = modelsUrl,
        encryptedApiKey = cipher.encrypt(apiKey),
        headers = headers,
        userAgent = userAgent,
        allowCleartext = allowCleartext,
    )

    private fun StoredProvider.toDomain(apiKey: String): ProviderConfig = ProviderConfig(
        id = id,
        name = name,
        protocol = runCatching { ApiProtocol.valueOf(protocol) }.getOrDefault(ApiProtocol.OPENAI),
        baseUrl = baseUrl,
        modelsUrl = modelsUrl,
        apiKey = apiKey,
        headers = headers,
        userAgent = userAgent,
        allowCleartext = allowCleartext,
    )

    private fun messageFlow(sessionId: String): MutableStateFlow<List<Message>> =
        messageFlows.computeIfAbsent(sessionId) { MutableStateFlow(emptyList()) }

    private fun persistMessages(sessionId: String, messages: List<Message>) {
        val serializer = ListSerializer(Message.serializer())
        AtomicFiles.writeText(paths.messageFile(sessionId), json.encodeToString(serializer, messages))
    }

    override fun observeWorkspaces(): Flow<List<Workspace>> = _workspaces
    override fun observeSessions(): Flow<List<Session>> = _sessions
    override fun observeMessages(sessionId: String): Flow<List<Message>> = messageFlow(sessionId)
    override fun observeProviders(): Flow<List<ProviderConfig>> = _providers
    override fun observeModels(): Flow<List<ModelConfig>> = _models

    override suspend fun ensureDefaults() = mutex.withLock {
        withContext(Dispatchers.IO) {
            var changed = false
            val existingIds = _providers.value.map { it.id }.toMutableSet()
            val added = ArrayList<ProviderConfig>()
            ProviderTemplates.defaults.forEach { provider ->
                if (existingIds.add(provider.id)) {
                    added.add(provider)
                    changed = true
                }
            }
            if (changed) {
                _providers.value = (_providers.value + added).sortedBy { it.name.lowercase() }
                persistStateLocked()
            }
        }
    }

    override suspend fun getWorkspace(id: String): Workspace? = _workspaces.value.firstOrNull { it.id == id }
    override suspend fun getSession(id: String): Session? = _sessions.value.firstOrNull { it.id == id }
    override suspend fun getProvider(id: String): ProviderConfig? = _providers.value.firstOrNull { it.id == id }
    override suspend fun getModel(id: String): ModelConfig? = _models.value.firstOrNull { it.id == id }

    override suspend fun getMessages(sessionId: String): List<Message> = messageFlow(sessionId).value

    override suspend fun saveWorkspace(workspace: Workspace) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val list = _workspaces.value.filterNot { it.id == workspace.id } + workspace
            _workspaces.value = list.sortedByDescending { it.createdAt }
            persistStateLocked()
        }
    }

    override suspend fun deleteWorkspace(id: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            _workspaces.value = _workspaces.value.filterNot { it.id == id }
            persistStateLocked()
        }
    }

    override suspend fun saveSession(session: Session) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val list = _sessions.value.filterNot { it.id == session.id } + session
            _sessions.value = list.sortedByDescending { it.updatedAt }
            persistStateLocked()
        }
    }

    override suspend fun deleteSession(id: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            _sessions.value = _sessions.value.filterNot { it.id == id }
            persistStateLocked()
            messageFlows.remove(id)
            messagesLoaded.remove(id)
            runCatching { Files.deleteIfExists(paths.messageFile(id)) }
            Unit
        }
    }

    override suspend fun saveProvider(provider: ProviderConfig) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val list = _providers.value.filterNot { it.id == provider.id } + provider
            _providers.value = list.sortedBy { it.name.lowercase() }
            _providerDecryptionErrors.value = _providerDecryptionErrors.value - provider.id
            persistStateLocked()
        }
    }

    override suspend fun deleteProvider(id: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            _providers.value = _providers.value.filterNot { it.id == id }
            _providerDecryptionErrors.value = _providerDecryptionErrors.value - id
            persistStateLocked()
        }
    }

    override suspend fun saveModel(model: ModelConfig) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val list = _models.value.filterNot { it.id == model.id } + model
            _models.value = list.sortedBy { it.displayName.lowercase() }
            persistStateLocked()
        }
    }

    override suspend fun deleteModel(id: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            _models.value = _models.value.filterNot { it.id == id }
            persistStateLocked()
        }
    }

    override suspend fun appendMessage(message: Message): Long = mutex.withLock {
        withContext(Dispatchers.IO) {
            val id = if (message.id > 0) message.id else nextMessageId++
            if (id >= nextMessageId) nextMessageId = id + 1
            val withId = message.copy(id = id)
            val flow = messageFlow(message.sessionId)
            val updated = (flow.value + withId).sortedBy { it.id }
            flow.value = updated
            messagesLoaded.add(message.sessionId)
            persistMessages(message.sessionId, updated)
            // 会话 updatedAt 由 sessionManager 显式更新；这里不隐式修改以免打乱排序语义
            id
        }
    }

    override suspend fun updateMessage(message: Message) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val flow = messageFlow(message.sessionId)
            val current = flow.value
            val index = current.indexOfFirst { it.id == message.id }
            if (index < 0) {
                val updated = (current + message).sortedBy { it.id }
                flow.value = updated
                persistMessages(message.sessionId, updated)
                return@withContext
            }
            if (message.id >= nextMessageId) nextMessageId = message.id + 1
            val updated = current.toMutableList().also { it[index] = message }
            flow.value = updated
            persistMessages(message.sessionId, updated)
        }
    }

    /** 用于备份/导入后重载（需在无并发访问时调用）。 */
    internal fun reloadFromDisk() {
        messageFlows.clear()
        messagesLoaded.clear()
        loadFromDisk()
    }

    internal fun stateFileForBackup(): Path = paths.stateFile
}
