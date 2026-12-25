package com.wmobile.agent.remote

import com.wmobile.agent.domain.EndpointSecurityPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

const val REMOTE_DEFAULT_DEVICE_ID = "pc"

data class RemoteRelayConfig(
    val relayUrl: String = "",
    val deviceId: String = REMOTE_DEFAULT_DEVICE_ID,
    val token: String = "",
    val e2eKey: String = "",
)

fun normalizeRemoteRelayUrl(raw: String): String = raw.trim().trimEnd('/')

fun validateRemoteRelayUrl(raw: String): String? {
    val value = normalizeRemoteRelayUrl(raw)
    if (value.isEmpty()) return "请输入中继服务器地址"
    EndpointSecurityPolicy.validateProviderEndpoint(value, allowCleartext = true)?.let { error ->
        return "中继服务器地址无效：$error"
    }
    return null
}

fun validateRemoteDeviceId(raw: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return "请输入设备 ID（默认 pc）"
    if (!Regex("^[A-Za-z0-9._-]{1,64}$").matches(value)) {
        return "设备 ID 只能包含字母、数字、点、下划线和连字符，最长 64 个字符"
    }
    return null
}

data class RemotePollEntry(
    val seq: Long,
    val payload: JsonObject,
)

data class RemotePollResponse(
    val head: Long,
    val gap: Boolean,
    val hostOnline: Boolean,
    val messages: List<RemotePollEntry>,
)

data class RemoteSessionItem(
    val id: String,
    val title: String,
    val workspaceId: String,
    val modelId: String,
    val archived: Boolean = false,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

data class RemoteWorkspaceItem(
    val id: String,
    val name: String,
)

data class RemoteModelItem(
    val id: String,
    val displayName: String,
    val remoteId: String,
    val providerId: String,
)

data class RemoteToolCallItem(
    val name: String = "",
    val argumentsJson: String = "",
)

data class RemoteMessageItem(
    val id: Long = 0,
    val role: String = "ASSISTANT",
    val content: String = "",
    val reasoning: String = "",
    val toolName: String? = null,
    val toolArguments: String? = null,
    val toolCalls: List<RemoteToolCallItem> = emptyList(),
    val status: String = "COMPLETE",
    val errorText: String? = null,
    val createdAt: Long = 0,
)

data class RemoteMetaData(
    val workspaces: List<RemoteWorkspaceItem> = emptyList(),
    val models: List<RemoteModelItem> = emptyList(),
    val defaultModelId: String? = null,
)

data class RemoteMessagesData(
    val messages: List<RemoteMessageItem> = emptyList(),
    val active: Boolean = false,
)

data class RemoteSessionsData(
    val sessions: List<RemoteSessionItem> = emptyList(),
    val activeSessionIds: Set<String> = emptySet(),
)

object RemoteAgentProtocol {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun parsePollResponse(text: String): RemotePollResponse {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (t: Throwable) {
            throw IllegalStateException("中继响应格式无效", t)
        }
        if (root.bool("ok") != true) {
            throw IllegalStateException(root.string("error") ?: "中继请求失败")
        }
        val head = root["head"]?.let { (it as? JsonPrimitive)?.longOrNull } ?: 0L
        val gap = root.bool("gap") ?: false
        val hostOnline = root.bool("hostOnline") ?: false
        val messages = (root["messages"] as? JsonArray)?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val seq = item["seq"]?.let { (it as? JsonPrimitive)?.longOrNull } ?: return@mapNotNull null
            val payload = item["payload"] as? JsonObject ?: return@mapNotNull null
            RemotePollEntry(seq = seq, payload = payload)
        }.orEmpty()
        return RemotePollResponse(head = head, gap = gap, hostOnline = hostOnline, messages = messages)
    }

    fun parseSessionsData(data: JsonObject): RemoteSessionsData = RemoteSessionsData(
        sessions = (data["sessions"] as? JsonArray)?.mapNotNull { element ->
            (element as? JsonObject)?.let(::parseSession)
        }.orEmpty(),
        activeSessionIds = (data["activeSessionIds"] as? JsonArray)?.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull
        }.orEmpty().toSet(),
    )

    fun parseSession(obj: JsonObject): RemoteSessionItem? {
        val id = obj.string("id")?.takeIf { it.isNotBlank() } ?: return null
        return RemoteSessionItem(
            id = id,
            title = obj.string("title").orEmpty().ifBlank { "未命名会话" },
            workspaceId = obj.string("workspaceId").orEmpty(),
            modelId = obj.string("modelId").orEmpty(),
            archived = obj.bool("archived") ?: false,
            createdAt = obj.long("createdAt") ?: 0L,
            updatedAt = obj.long("updatedAt") ?: 0L,
        )
    }

    fun parseMetaData(data: JsonObject): RemoteMetaData = RemoteMetaData(
        workspaces = (data["workspaces"] as? JsonArray)?.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.string("id") ?: return@mapNotNull null
            RemoteWorkspaceItem(id = id, name = obj.string("name").orEmpty().ifBlank { id })
        }.orEmpty(),
        models = (data["models"] as? JsonArray)?.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.string("id") ?: return@mapNotNull null
            RemoteModelItem(
                id = id,
                displayName = obj.string("displayName").orEmpty().ifBlank { id },
                remoteId = obj.string("remoteId").orEmpty(),
                providerId = obj.string("providerId").orEmpty(),
            )
        }.orEmpty(),
        defaultModelId = data.string("defaultModelId")?.takeIf { it.isNotBlank() },
    )

    fun parseMessagesData(data: JsonObject): RemoteMessagesData = RemoteMessagesData(
        messages = (data["messages"] as? JsonArray)?.mapNotNull { element ->
            (element as? JsonObject)?.let(::parseMessage)
        }.orEmpty(),
        active = data.bool("active") ?: false,
    )

    fun parseMessage(obj: JsonObject): RemoteMessageItem = RemoteMessageItem(
        id = obj.long("id") ?: 0L,
        role = obj.string("role").orEmpty().ifBlank { "ASSISTANT" },
        content = obj.string("content").orEmpty(),
        reasoning = obj.string("reasoning").orEmpty(),
        toolName = obj.string("toolName")?.takeIf { it.isNotBlank() },
        toolArguments = obj.string("toolArguments")?.takeIf { it.isNotBlank() },
        toolCalls = (obj["toolCalls"] as? JsonArray)?.mapNotNull { element ->
            val call = element as? JsonObject ?: return@mapNotNull null
            RemoteToolCallItem(
                name = call.string("name").orEmpty(),
                argumentsJson = call.string("argumentsJson").orEmpty(),
            )
        }.orEmpty(),
        status = obj.string("status").orEmpty().ifBlank { "COMPLETE" },
        errorText = obj.string("errorText")?.takeIf { it.isNotBlank() },
        createdAt = obj.long("createdAt") ?: 0L,
    )

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.contentOrNull != null }?.contentOrNull

    private fun JsonObject.bool(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.long(name: String): Long? =
        (this[name] as? JsonPrimitive)?.longOrNull
}
