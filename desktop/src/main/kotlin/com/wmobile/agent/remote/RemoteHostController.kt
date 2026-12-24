package com.wmobile.agent.remote

import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.runtime.SessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 桌面端远程控制请求处理器：接收来自手机的长轮询命令，直接操作本机仓库与会话管理器，
 * 并把会话列表与当前会话消息快照推送给手机。所有模型调用与工具执行都在本进程完成。
 */
class RemoteHostController(
    private val repository: AgentRepository,
    private val sessionManager: SessionManager,
    private val scope: CoroutineScope,
    private val defaultModelIdProvider: () -> String? = { null },
    private val deviceName: String = "WMobileAgent Desktop",
    private val send: suspend (JsonObject) -> Unit,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val handleMutex = Mutex()
    private val dedupLock = Any()
    private val recentResponses = object : LinkedHashMap<String, JsonObject>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonObject>?): Boolean =
            size > 128
    }
    private val subscriptions = ConcurrentHashMap<String, Job>()
    private val controllerJob: Job = scope.launch {
        combine(repository.observeSessions(), sessionManager.activeSessionIds) { sessions, active ->
            sessions to active
        }.conflate().collect { (sessions, activeIds) ->
            sendSafely(sessionsEvent(sessions, activeIds))
            delay(200)
        }
    }

    fun announceHost() {
        scope.launch {
            sendSafely(
                buildJsonObject {
                    put("type", "event")
                    put("event", "host")
                    put("data", buildJsonObject {
                        put("deviceName", deviceName)
                        put("version", "1.0.0")
                    })
                },
            )
        }
    }

    suspend fun handle(payload: JsonObject) {
        handleMutex.withLock {
            val type = payload.string("type")
            val requestId = payload.string("id")
            if (type.isNullOrBlank()) {
                sendSafely(errorResponse(requestId, "缺少请求类型"))
                return
            }
            if (requestId != null) {
                synchronized(dedupLock) { recentResponses[requestId] }?.let { cached ->
                    sendSafely(cached)
                    return
                }
            }
            val response = try {
                dispatch(type, requestId, payload)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                errorResponse(requestId, t.message ?: "请求处理失败")
            }
            if (requestId != null && response.bool("ok") == true) {
                synchronized(dedupLock) { recentResponses[requestId] = response }
            }
            sendSafely(response)
        }
    }

    fun close() {
        controllerJob.cancel()
        subscriptions.values.forEach { it.cancel() }
        subscriptions.clear()
    }

    private suspend fun dispatch(type: String, requestId: String?, payload: JsonObject): JsonObject =
        when (type) {
            "ping" -> dataResponse(requestId, buildJsonObject { put("pong", true) })
            "meta.get" -> {
                val workspaces = repository.observeWorkspaces().first()
                val models = repository.observeModels().first()
                dataResponse(
                    requestId,
                    buildJsonObject {
                        putJsonArray("workspaces") {
                            workspaces.forEach { workspace ->
                                add(json.encodeToJsonElement(RemoteWorkspaceDto.serializer(), workspace.toRemoteDto()))
                            }
                        }
                        putJsonArray("models") {
                            models.forEach { model ->
                                add(json.encodeToJsonElement(RemoteModelDto.serializer(), model.toRemoteDto()))
                            }
                        }
                        put("defaultModelId", defaultModelIdProvider())
                    },
                )
            }

            "sessions.list" -> {
                val sessions = repository.observeSessions().first()
                val active = sessionManager.activeSessionIds.value
                dataResponse(
                    requestId,
                    buildJsonObject {
                        putJsonArray("sessions") {
                            sessions.forEach { session ->
                                add(json.encodeToJsonElement(RemoteSessionDto.serializer(), session.toRemoteDto()))
                            }
                        }
                        putJsonArray("activeSessionIds") {
                            active.sorted().forEach { add(JsonPrimitive(it)) }
                        }
                    },
                )
            }

            "session.messages" -> {
                val sessionId = requireSessionId(payload)
                if (repository.getSession(sessionId) == null) throw IllegalArgumentException("会话不存在")
                val messages = repository.getMessages(sessionId)
                dataResponse(
                    requestId,
                    buildJsonObject {
                        put("sessionId", sessionId)
                        put("messages", messagesJson(messages))
                        put("active", sessionId in sessionManager.activeSessionIds.value)
                    },
                )
            }

            "session.subscribe" -> {
                val sessionId = requireSessionId(payload)
                if (repository.getSession(sessionId) == null) throw IllegalArgumentException("会话不存在")
                subscribe(sessionId)
                dataResponse(requestId, buildJsonObject { put("subscribed", true); put("sessionId", sessionId) })
            }

            "session.unsubscribe" -> {
                val sessionId = requireSessionId(payload)
                subscriptions.remove(sessionId)?.cancel()
                dataResponse(requestId, buildJsonObject { put("unsubscribed", true) })
            }

            "chat.send" -> {
                val sessionId = requireSessionId(payload)
                val text = payload.string("text")?.trim().orEmpty()
                if (text.isEmpty()) throw IllegalArgumentException("消息内容不能为空")
                if (text.length > 60_000) throw IllegalArgumentException("消息内容过长（最多 60000 字符）")
                val session = repository.getSession(sessionId) ?: throw IllegalArgumentException("会话不存在")
                if (session.archived) throw IllegalArgumentException("会话已归档，仅供查看")
                sessionManager.sendMessage(
                    sessionId = sessionId,
                    draft = UserMessageDraft(text = text),
                )
                dataResponse(requestId, buildJsonObject { put("accepted", true); put("sessionId", sessionId) })
            }

            "chat.stop" -> {
                val sessionId = requireSessionId(payload)
                if (repository.getSession(sessionId) == null) throw IllegalArgumentException("会话不存在")
                sessionManager.stop(sessionId)
                dataResponse(requestId, buildJsonObject { put("stopped", true); put("sessionId", sessionId) })
            }

            "session.create" -> {
                val workspaceId = payload.string("workspaceId")?.trim().orEmpty()
                val modelId = payload.string("modelId")?.trim().orEmpty()
                if (workspaceId.isEmpty()) throw IllegalArgumentException("请选择工作区")
                if (modelId.isEmpty()) throw IllegalArgumentException("请选择模型")
                if (repository.getWorkspace(workspaceId) == null) throw IllegalArgumentException("所选工作区不存在")
                repository.getModel(modelId) ?: throw IllegalArgumentException("所选模型不存在")
                val now = System.currentTimeMillis()
                val placeholder = "新会话 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
                val customTitle = payload.string("title")?.trim().orEmpty()
                val effectiveTitle = customTitle.ifEmpty { placeholder }
                val customized = customTitle.isNotEmpty()
                val session = Session(
                    id = UUID.randomUUID().toString(),
                    title = effectiveTitle,
                    workspaceId = workspaceId,
                    modelId = modelId,
                    reasoningLevel = null,
                    compressionThreshold = 0.8f,
                    autoGenerateTitle = !customized,
                    autoTitleUsed = customized,
                    titleCustomized = customized,
                    titleLocked = customized,
                    createdAt = now,
                    updatedAt = now,
                )
                repository.saveSession(session)
                dataResponse(
                    requestId,
                    buildJsonObject {
                        put("session", json.encodeToJsonElement(RemoteSessionDto.serializer(), session.toRemoteDto()))
                    },
                )
            }

            else -> throw IllegalArgumentException("不支持的请求类型：$type")
        }

    private fun subscribe(sessionId: String) {
        subscriptions.remove(sessionId)?.cancel()
        val job = scope.launch {
            combine(
                repository.observeMessages(sessionId),
                sessionManager.activeSessionIds,
            ) { messages, activeIds ->
                messages to (sessionId in activeIds)
            }.conflate().collect { (messages, active) ->
                sendSafely(sessionMessagesEvent(sessionId, messages, active))
                delay(80)
            }
        }
        subscriptions[sessionId] = job
    }

    private fun sessionsEvent(sessions: List<Session>, activeIds: Set<String>): JsonObject =
        buildJsonObject {
            put("type", "event")
            put("event", "sessions")
            put("data", buildJsonObject {
                putJsonArray("sessions") {
                    sessions.forEach { session ->
                        add(json.encodeToJsonElement(RemoteSessionDto.serializer(), session.toRemoteDto()))
                    }
                }
                putJsonArray("activeSessionIds") {
                    activeIds.sorted().forEach { add(JsonPrimitive(it)) }
                }
            })
        }

    private fun sessionMessagesEvent(sessionId: String, messages: List<Message>, active: Boolean): JsonObject =
        buildJsonObject {
            put("type", "event")
            put("event", "session.messages")
            put("sessionId", sessionId)
            put("data", buildJsonObject {
                put("sessionId", sessionId)
                put("messages", messagesJson(messages))
                put("active", active)
            })
        }

    private fun messagesJson(messages: List<Message>): JsonArray = buildJsonArray {
        messages.forEach { message ->
            add(json.encodeToJsonElement(RemoteMessageDto.serializer(), message.toRemoteDto()))
        }
    }

    private fun dataResponse(requestId: String?, data: JsonObject): JsonObject = buildJsonObject {
        put("type", "response")
        requestId?.let { put("id", it) }
        put("ok", true)
        put("data", data)
    }

    private fun errorResponse(requestId: String?, message: String): JsonObject = buildJsonObject {
        put("type", "response")
        requestId?.let { put("id", it) }
        put("ok", false)
        put("error", message)
    }

    private suspend fun sendSafely(payload: JsonObject) {
        try {
            send(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // 中继暂时离线时丢弃事件；手机重连后会重新同步。
        }
    }

    private fun requireSessionId(payload: JsonObject): String {
        val sessionId = payload.string("sessionId")?.trim().orEmpty()
        if (sessionId.isEmpty()) throw IllegalArgumentException("缺少 sessionId")
        return sessionId
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonObject.bool(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.booleanOrNull

    private fun Session.toRemoteDto() = RemoteSessionDto(
        id = id,
        title = title,
        workspaceId = workspaceId,
        modelId = modelId,
        archived = archived,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun com.wmobile.agent.domain.Workspace.toRemoteDto() = RemoteWorkspaceDto(id = id, name = name)

    private fun ModelConfig.toRemoteDto() = RemoteModelDto(
        id = id,
        displayName = displayName,
        remoteId = remoteId,
        providerId = providerId,
    )

    private fun Message.toRemoteDto() = RemoteMessageDto(
        id = id,
        role = role.name,
        content = content,
        reasoning = reasoning,
        toolName = toolName,
        toolArguments = toolArguments,
        toolCalls = toolCalls.map { RemoteToolCallDto(name = it.name, argumentsJson = it.argumentsJson) },
        status = status.name,
        errorText = errorText,
        createdAt = createdAt,
    )
}
