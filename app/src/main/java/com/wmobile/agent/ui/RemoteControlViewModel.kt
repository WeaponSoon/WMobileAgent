package com.wmobile.agent.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wmobile.agent.data.ApiKeyCipher
import com.wmobile.agent.remote.REMOTE_DEFAULT_DEVICE_ID
import com.wmobile.agent.remote.RemoteAgentProtocol
import com.wmobile.agent.remote.RemoteE2E
import com.wmobile.agent.remote.RemoteE2EKeyMismatchException
import com.wmobile.agent.remote.RemoteE2ERequiredException
import com.wmobile.agent.remote.RemoteMessageItem
import com.wmobile.agent.remote.RemoteMetaData
import com.wmobile.agent.remote.RemoteModelItem
import com.wmobile.agent.remote.RemotePhoneDecryptResult
import com.wmobile.agent.remote.RemotePhoneE2ECodec
import com.wmobile.agent.remote.RemotePollResponse
import com.wmobile.agent.remote.RemoteRelayClient
import com.wmobile.agent.remote.RemoteRelayConfig
import com.wmobile.agent.remote.RemoteSessionItem
import com.wmobile.agent.remote.RemoteUnauthorizedException
import com.wmobile.agent.remote.RemoteWorkspaceItem
import com.wmobile.agent.remote.normalizeRemoteRelayUrl
import com.wmobile.agent.remote.validateRemoteDeviceId
import com.wmobile.agent.remote.validateRemoteRelayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class RemoteLinkPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

data class RemoteControlUiState(
    val configLoaded: Boolean = false,
    val config: RemoteRelayConfig = RemoteRelayConfig(),
    val showConnectionSettings: Boolean = false,
    val linkPhase: RemoteLinkPhase = RemoteLinkPhase.DISCONNECTED,
    val linkMessage: String? = null,
    val connecting: Boolean = false,
    val hostOnline: Boolean = false,
    val sessions: List<RemoteSessionItem> = emptyList(),
    val activeSessionIds: Set<String> = emptySet(),
    val workspaces: List<RemoteWorkspaceItem> = emptyList(),
    val models: List<RemoteModelItem> = emptyList(),
    val defaultModelId: String? = null,
    val loadingSessions: Boolean = false,
    val selectedSessionId: String? = null,
    val selectedSessionTitle: String? = null,
    val messages: List<RemoteMessageItem> = emptyList(),
    val sessionActive: Boolean = false,
    val loadingMessages: Boolean = false,
    val sending: Boolean = false,
    val errorMessage: String? = null,
)

class RemoteControlViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = ApiKeyCipher()
    private val _uiState = MutableStateFlow(RemoteControlUiState())
    val uiState: StateFlow<RemoteControlUiState> = _uiState.asStateFlow()

    private var client: RemoteRelayClient? = null
    private var e2eCodec: RemotePhoneE2ECodec? = null
    private var pollJob: Job? = null
    private var resyncJob: Job? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val requestCounter = AtomicLong(0)
    private val e2eSeqLock = Any()

    init {
        val url = prefs.getString(KEY_RELAY_URL, "").orEmpty()
        val device = prefs.getString(KEY_DEVICE_ID, REMOTE_DEFAULT_DEVICE_ID).orEmpty().ifBlank { REMOTE_DEFAULT_DEVICE_ID }
        val encryptedToken = prefs.getString(KEY_ENCRYPTED_TOKEN, "").orEmpty()
        val token = if (encryptedToken.isBlank()) "" else runCatching { cipher.decrypt(encryptedToken) }.getOrElse { "" }
        val encryptedE2eKey = prefs.getString(KEY_ENCRYPTED_E2E_KEY, "").orEmpty()
        val e2eKey = if (encryptedE2eKey.isBlank()) "" else runCatching { cipher.decrypt(encryptedE2eKey) }.getOrElse { "" }
        val config = RemoteRelayConfig(url, device, token, e2eKey)
        val valid = validateRemoteRelayUrl(url) == null &&
            validateRemoteDeviceId(device) == null &&
            token.isNotBlank() &&
            RemoteE2E.validateKey(e2eKey) == null
        _uiState.value = RemoteControlUiState(
            configLoaded = true,
            config = config,
            showConnectionSettings = !valid,
            linkPhase = RemoteLinkPhase.DISCONNECTED,
        )
        if (valid) connectInternal(config)
    }

    fun connect(relayUrl: String, deviceId: String, token: String, e2eKey: String): Boolean {
        val normalizedUrl = normalizeRemoteRelayUrl(relayUrl)
        val normalizedDevice = deviceId.trim().ifEmpty { REMOTE_DEFAULT_DEVICE_ID }
        val normalizedToken = token.trim()
        val normalizedE2eKey = RemoteE2E.normalizeKey(e2eKey)
        val error = validateRemoteRelayUrl(normalizedUrl)
            ?: validateRemoteDeviceId(normalizedDevice)
            ?: (if (normalizedToken.isEmpty()) "请输入访问令牌" else null)
            ?: RemoteE2E.validateKey(normalizedE2eKey)
        if (error != null) {
            _uiState.update { it.copy(errorMessage = error, showConnectionSettings = true) }
            return false
        }
        val config = RemoteRelayConfig(normalizedUrl, normalizedDevice, normalizedToken, normalizedE2eKey)
        saveConfig(config)
        _uiState.update {
            it.copy(
                config = config,
                showConnectionSettings = false,
                errorMessage = null,
                sessions = emptyList(),
                activeSessionIds = emptySet(),
                workspaces = emptyList(),
                models = emptyList(),
                defaultModelId = null,
                selectedSessionId = null,
                selectedSessionTitle = null,
                messages = emptyList(),
                sessionActive = false,
                loadingSessions = false,
                loadingMessages = false,
                sending = false,
            )
        }
        connectInternal(config)
        return true
    }

    fun disconnect() {
        cleanupConnection()
        _uiState.update {
            it.copy(
                linkPhase = RemoteLinkPhase.DISCONNECTED,
                linkMessage = null,
                connecting = false,
                hostOnline = false,
                sessions = emptyList(),
                activeSessionIds = emptySet(),
                selectedSessionId = null,
                selectedSessionTitle = null,
                messages = emptyList(),
                sessionActive = false,
                loadingSessions = false,
                loadingMessages = false,
                sending = false,
                showConnectionSettings = true,
            )
        }
    }

    fun openConnectionSettings() {
        _uiState.update { it.copy(showConnectionSettings = true) }
    }

    fun closeConnectionSettings() {
        if (_uiState.value.configLoaded) {
            _uiState.update { it.copy(showConnectionSettings = false) }
        }
    }

    fun refreshSessions() {
        resyncAll()
    }

    fun openSession(session: RemoteSessionItem) {
        val old = _uiState.value.selectedSessionId
        _uiState.update {
            it.copy(
                selectedSessionId = session.id,
                selectedSessionTitle = session.title,
                messages = emptyList(),
                sessionActive = session.id in it.activeSessionIds,
                loadingMessages = true,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            if (old != null && old != session.id) {
                runCatching {
                    request("session.unsubscribe") { put("sessionId", old) }
                }
            }
            try {
                request("session.subscribe") { put("sessionId", session.id) }
                val data = request("session.messages") { put("sessionId", session.id) }
                if (_uiState.value.selectedSessionId == session.id) {
                    val parsed = RemoteAgentProtocol.parseMessagesData(data)
                    _uiState.update {
                        it.copy(
                            messages = parsed.messages,
                            sessionActive = parsed.active,
                            loadingMessages = false,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (_uiState.value.selectedSessionId == session.id) {
                    _uiState.update {
                        it.copy(
                            loadingMessages = false,
                            errorMessage = "加载会话消息失败：${t.message ?: "未知错误"}",
                        )
                    }
                }
            }
        }
    }

    fun closeSession() {
        val old = _uiState.value.selectedSessionId ?: return
        _uiState.update {
            it.copy(
                selectedSessionId = null,
                selectedSessionTitle = null,
                messages = emptyList(),
                sessionActive = false,
                loadingMessages = false,
            )
        }
        viewModelScope.launch {
            runCatching { request("session.unsubscribe") { put("sessionId", old) } }
        }
    }

    fun sendMessage(text: String, onResult: (Boolean) -> Unit = {}) {
        val state = _uiState.value
        val sessionId = state.selectedSessionId
        val content = text.trim()
        if (sessionId == null || content.isEmpty() || state.sending) {
            onResult(false)
            return
        }
        if (!state.hostOnline) {
            _uiState.update { it.copy(errorMessage = "电脑端离线，无法发送消息") }
            onResult(false)
            return
        }
        _uiState.update { it.copy(sending = true, errorMessage = null) }
        viewModelScope.launch {
            val success = try {
                request("chat.send") {
                    put("sessionId", sessionId)
                    put("text", content)
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorMessage = "发送失败：${t.message ?: "未知错误"}") }
                false
            } finally {
                _uiState.update { it.copy(sending = false) }
            }
            onResult(success)
        }
    }

    fun stopSession() {
        val sessionId = _uiState.value.selectedSessionId ?: return
        viewModelScope.launch {
            runCatching {
                request("chat.stop") { put("sessionId", sessionId) }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _uiState.update { it.copy(errorMessage = "停止失败：${error.message ?: "未知错误"}") }
            }
        }
    }

    fun createSession(
        workspaceId: String,
        modelId: String,
        title: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            try {
                val data = request("session.create") {
                    put("workspaceId", workspaceId)
                    put("modelId", modelId)
                    if (title.isNotBlank()) put("title", title.trim())
                }
                val sessionObj = data["session"] as? JsonObject
                val session = sessionObj?.let(RemoteAgentProtocol::parseSession)
                    ?: throw IllegalStateException("电脑端返回的会话数据无效")
                _uiState.update { state ->
                    state.copy(
                        sessions = (listOf(session) + state.sessions.filterNot { it.id == session.id })
                            .sortedByDescending { it.updatedAt },
                        errorMessage = null,
                    )
                }
                openSession(session)
                onResult(true)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorMessage = "创建会话失败：${t.message ?: "未知错误"}") }
                onResult(false)
            }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        cleanupConnection()
        super.onCleared()
    }

    private fun connectInternal(config: RemoteRelayConfig) {
        cleanupConnection()
        val codec = runCatching { createE2ECodec(config) }.getOrElse { error ->
            _uiState.update {
                it.copy(
                    linkPhase = RemoteLinkPhase.ERROR,
                    linkMessage = error.message ?: "初始化端到端加密失败",
                    errorMessage = error.message ?: "初始化端到端加密失败",
                    showConnectionSettings = true,
                    connecting = false,
                )
            }
            return
        }
        val newClient = runCatching { RemoteRelayClient(config) }.getOrElse { error ->
            _uiState.update {
                it.copy(
                    linkPhase = RemoteLinkPhase.ERROR,
                    linkMessage = error.message ?: "初始化中继客户端失败",
                    errorMessage = error.message ?: "初始化中继客户端失败",
                    connecting = false,
                )
            }
            return
        }
        e2eCodec = codec
        client = newClient
        _uiState.update {
            it.copy(
                linkPhase = RemoteLinkPhase.CONNECTING,
                linkMessage = "正在连接中继服务器…",
                connecting = true,
                hostOnline = false,
                selectedSessionId = null,
                selectedSessionTitle = null,
                messages = emptyList(),
                sessionActive = false,
            )
        }
        pollJob = viewModelScope.launch(Dispatchers.IO) { pollLoop(newClient) }
    }

    private fun cleanupConnection() {
        pollJob?.cancel()
        pollJob = null
        resyncJob?.cancel()
        resyncJob = null
        pending.values.forEach { it.cancel() }
        pending.clear()
        runCatching { client?.close() }
        client = null
        e2eCodec = null
    }

    private fun createE2ECodec(config: RemoteRelayConfig): RemotePhoneE2ECodec {
        val key = RemoteE2E.normalizeKey(config.e2eKey)
        val kid = RemoteE2E.keyFingerprint(key) ?: throw IllegalArgumentException("端到端密钥无效")
        val clientId = ensureClientId()
        val storedKid = prefs.getString(KEY_HOST_LAST_KID, "").orEmpty()
        if (storedKid != kid) {
            prefs.edit()
                .putString(KEY_HOST_LAST_KID, kid)
                .putLong(KEY_HOST_LAST_SEQ, 0L)
                .apply()
        }
        return RemotePhoneE2ECodec(
            deviceId = config.deviceId,
            e2eKey = key,
            clientId = clientId,
            nextOutboundSeq = {
                synchronized(e2eSeqLock) {
                    val next = prefs.getLong(KEY_PHONE_SEQ, 0L) + 1L
                    prefs.edit().putLong(KEY_PHONE_SEQ, next).commit()
                    next
                }
            },
            hostLastSeq = { prefs.getLong(KEY_HOST_LAST_SEQ, 0L) },
            saveHostLastSeq = { seq -> prefs.edit().putLong(KEY_HOST_LAST_SEQ, seq).apply() },
        )
    }

    private fun ensureClientId(): String {
        val existing = prefs.getString(KEY_CLIENT_ID, "").orEmpty()
        if (CLIENT_ID_PATTERN.matches(existing)) return existing
        val generated = RemoteE2E.generateClientId()
        prefs.edit().putString(KEY_CLIENT_ID, generated).apply()
        return generated
    }

    private suspend fun pollLoop(activeClient: RemoteRelayClient) {
        var seq = -1L
        var attempt = 0
        var lastOnline: Boolean? = null
        try {
            while (currentCoroutineContext().isActive) {
                try {
                    val waitSeconds = if (seq < 0) 0 else 15
                    val response = activeClient.poll(if (seq < 0) null else seq.toString(), waitSeconds)
                    attempt = 0
                    if (seq < 0) {
                        seq = response.head
                        lastOnline = response.hostOnline
                        _uiState.update {
                            it.copy(
                                linkPhase = RemoteLinkPhase.CONNECTED,
                                linkMessage = null,
                                connecting = false,
                                hostOnline = response.hostOnline,
                            )
                        }
                        if (response.hostOnline) resyncAll()
                        continue
                    }
                    if (response.head < seq) {
                        seq = -1L
                        continue
                    }
                    handlePollMessages(response, e2eCodec)
                    seq = maxOf(seq, response.head)
                    val onlineNow = response.hostOnline
                    val onlineChanged = lastOnline != onlineNow
                    lastOnline = onlineNow
                    _uiState.update {
                        it.copy(
                            linkPhase = RemoteLinkPhase.CONNECTED,
                            linkMessage = null,
                            connecting = false,
                            hostOnline = onlineNow,
                        )
                    }
                    if (response.gap || (onlineChanged && onlineNow)) {
                        resyncAll()
                    }
                    if (onlineChanged && !onlineNow) {
                        failPendingRequests("电脑端已离线")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RemoteE2EKeyMismatchException) {
                    val message = e.message ?: "端到端密钥不匹配"
                    failPendingRequests(message)
                    _uiState.update {
                        it.copy(
                            linkPhase = RemoteLinkPhase.ERROR,
                            linkMessage = message,
                            errorMessage = message,
                            connecting = false,
                            hostOnline = false,
                            showConnectionSettings = true,
                            loadingSessions = false,
                            loadingMessages = false,
                        )
                    }
                    return
                } catch (e: RemoteE2ERequiredException) {
                    val message = "电脑端要求端到端加密，请更新电脑端或检查远程控制配置"
                    failPendingRequests(message)
                    _uiState.update {
                        it.copy(
                            linkPhase = RemoteLinkPhase.ERROR,
                            linkMessage = message,
                            errorMessage = message,
                            connecting = false,
                            hostOnline = false,
                            showConnectionSettings = true,
                            loadingSessions = false,
                            loadingMessages = false,
                        )
                    }
                    return
                } catch (e: RemoteUnauthorizedException) {
                    _uiState.update {
                        it.copy(
                            linkPhase = RemoteLinkPhase.ERROR,
                            linkMessage = "访问令牌无效，请检查连接设置",
                            errorMessage = "访问令牌无效，请检查中继令牌",
                            connecting = false,
                            hostOnline = false,
                        )
                    }
                    return
                } catch (t: Throwable) {
                    if (!currentCoroutineContext().isActive) break
                    attempt++
                    lastOnline = null
                    _uiState.update {
                        it.copy(
                            linkPhase = RemoteLinkPhase.RECONNECTING,
                            linkMessage = "连接中断，正在重连：${t.message ?: "网络错误"}",
                            connecting = true,
                            hostOnline = false,
                        )
                    }
                    failPendingRequests("连接中继失败")
                    delay(minOf(3_000L, 1_000L * attempt))
                }
            }
        } finally {
            if (_uiState.value.linkPhase == RemoteLinkPhase.RECONNECTING) {
                _uiState.update { it.copy(linkPhase = RemoteLinkPhase.DISCONNECTED, connecting = false) }
            }
        }
    }

    private fun handlePollMessages(response: RemotePollResponse, codec: RemotePhoneE2ECodec?) {
        if (codec == null) return
        for (entry in response.messages) {
            when (val result = codec.decrypt(entry.payload)) {
                is RemotePhoneDecryptResult.Payload -> handlePayload(result.payload)
                is RemotePhoneDecryptResult.KeyMismatch -> throw RemoteE2EKeyMismatchException(result.remoteKid)
                is RemotePhoneDecryptResult.E2ERequired -> throw RemoteE2ERequiredException(result.remoteKid)
                RemotePhoneDecryptResult.Incomplete, RemotePhoneDecryptResult.Ignored -> Unit
            }
        }
    }

    private fun handlePayload(payload: JsonObject) {
        val type = (payload["type"] as? JsonPrimitive)?.contentOrNull ?: return
        when (type) {
            "response" -> {
                val id = (payload["id"] as? JsonPrimitive)?.contentOrNull ?: return
                pending.remove(id)?.complete(payload)
            }

            "event" -> handleEvent(payload)
        }
    }

    private fun handleEvent(payload: JsonObject) {
        when ((payload["event"] as? JsonPrimitive)?.contentOrNull) {
            "sessions" -> {
                val data = payload["data"] as? JsonObject ?: return
                val parsed = RemoteAgentProtocol.parseSessionsData(data)
                _uiState.update { state ->
                    val selected = state.selectedSessionId?.takeIf { id -> parsed.sessions.any { it.id == id } }
                    state.copy(
                        sessions = parsed.sessions,
                        activeSessionIds = parsed.activeSessionIds,
                        selectedSessionId = selected,
                        selectedSessionTitle = selected?.let { id -> parsed.sessions.firstOrNull { it.id == id }?.title },
                        messages = if (selected == null) emptyList() else state.messages,
                        sessionActive = selected?.let { it in parsed.activeSessionIds } ?: false,
                    )
                }
            }

            "session.messages" -> {
                val sessionId = (payload["sessionId"] as? JsonPrimitive)?.contentOrNull
                    ?: (payload["data"] as? JsonObject)?.let { (it["sessionId"] as? JsonPrimitive)?.contentOrNull }
                    ?: return
                if (sessionId != _uiState.value.selectedSessionId) return
                val data = payload["data"] as? JsonObject ?: return
                val parsed = RemoteAgentProtocol.parseMessagesData(data)
                _uiState.update {
                    it.copy(
                        messages = parsed.messages,
                        sessionActive = parsed.active,
                        loadingMessages = false,
                    )
                }
            }

            "host" -> {
                _uiState.update { it.copy(hostOnline = true) }
                resyncAll()
            }
        }
    }

    private fun resyncAll() {
        if (_uiState.value.linkPhase != RemoteLinkPhase.CONNECTED) return
        resyncJob?.cancel()
        resyncJob = viewModelScope.launch {
            try {
                _uiState.update { it.copy(loadingSessions = true) }
                val metaData = runCatching { request("meta.get") }.getOrNull()
                    ?.let { RemoteAgentProtocol.parseMetaData(it) }
                if (metaData != null) {
                    _uiState.update {
                        it.copy(
                            workspaces = metaData.workspaces,
                            models = metaData.models,
                            defaultModelId = metaData.defaultModelId,
                        )
                    }
                }
                val sessionsData = runCatching { request("sessions.list") }.getOrNull()
                if (sessionsData != null) {
                    val parsed = RemoteAgentProtocol.parseSessionsData(sessionsData)
                    _uiState.update { state ->
                        val selected = state.selectedSessionId?.takeIf { id -> parsed.sessions.any { it.id == id } }
                        state.copy(
                            sessions = parsed.sessions,
                            activeSessionIds = parsed.activeSessionIds,
                            selectedSessionId = selected,
                            selectedSessionTitle = selected?.let { id -> parsed.sessions.firstOrNull { it.id == id }?.title },
                            sessionActive = selected?.let { it in parsed.activeSessionIds } ?: state.sessionActive,
                        )
                    }
                }
                val selected = _uiState.value.selectedSessionId
                if (selected != null) {
                    runCatching { request("session.subscribe") { put("sessionId", selected) } }
                    runCatching { request("session.messages") { put("sessionId", selected) } }
                        .getOrNull()?.let { data ->
                            if (_uiState.value.selectedSessionId == selected) {
                                val parsed = RemoteAgentProtocol.parseMessagesData(data)
                                _uiState.update {
                                    it.copy(
                                        messages = parsed.messages,
                                        sessionActive = parsed.active,
                                        loadingMessages = false,
                                    )
                                }
                            }
                        }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                _uiState.update { it.copy(loadingSessions = false) }
            }
        }
    }

    private suspend fun request(
        type: String,
        timeoutMs: Long = 15_000,
        build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ): JsonObject {
        val activeClient = client ?: throw IOException("尚未连接中继服务器")
        val codec = e2eCodec ?: throw IOException("端到端加密尚未初始化")
        val id = "m-${requestCounter.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}"
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        try {
            val payload = buildJsonObject {
                put("type", type)
                put("id", id)
                build()
            }
            val envelopes = codec.encrypt(payload)
            for (envelope in envelopes) {
                activeClient.send(envelope)
            }
            val response = withTimeout(timeoutMs) { deferred.await() }
            val ok = (response["ok"] as? JsonPrimitive)?.booleanOrNull == true
            if (!ok) {
                val error = (response["error"] as? JsonPrimitive)?.contentOrNull ?: "电脑端请求失败"
                throw IllegalStateException(error)
            }
            return (response["data"] as? JsonObject) ?: JsonObject(emptyMap())
        } finally {
            pending.remove(id)
        }
    }

    private fun failPendingRequests(message: String) {
        val error = IOException(message)
        val keys = pending.keys.toList()
        for (key in keys) {
            pending.remove(key)?.completeExceptionally(error)
        }
    }

    private fun saveConfig(config: RemoteRelayConfig) {
        val encrypted = runCatching { cipher.encrypt(config.token) }.getOrDefault("")
        val encryptedE2e = runCatching { cipher.encrypt(config.e2eKey) }.getOrDefault("")
        prefs.edit()
            .putString(KEY_RELAY_URL, config.relayUrl)
            .putString(KEY_DEVICE_ID, config.deviceId)
            .putString(KEY_ENCRYPTED_TOKEN, encrypted)
            .putString(KEY_ENCRYPTED_E2E_KEY, encryptedE2e)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "remote_control_prefs"
        const val KEY_RELAY_URL = "relay_url"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_ENCRYPTED_TOKEN = "encrypted_token"
        const val KEY_ENCRYPTED_E2E_KEY = "encrypted_e2e_key"
        const val KEY_CLIENT_ID = "e2e_client_id"
        const val KEY_PHONE_SEQ = "e2e_phone_seq"
        const val KEY_HOST_LAST_SEQ = "e2e_host_last_seq"
        const val KEY_HOST_LAST_KID = "e2e_host_last_kid"
        val CLIENT_ID_PATTERN = Regex("^[0-9a-f]{32}$")
    }
}
