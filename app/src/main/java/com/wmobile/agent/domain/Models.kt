package com.wmobile.agent.domain

import kotlinx.serialization.Serializable

@Serializable
enum class ApiProtocol { OPENAI, ANTHROPIC }

@Serializable
data class ProviderConfig(
    val id: String,
    val name: String,
    val protocol: ApiProtocol,
    val baseUrl: String,
    val modelsUrl: String,
    val apiKey: String = "",
    val headers: Map<String, String> = emptyMap(),
    val userAgent: String = "WMobileAgent/1.0",
    val allowCleartext: Boolean = false,
    val e2eRelayEnabled: Boolean = false,
    val e2eRelayKey: String = "",
    val e2eRelayDeviceId: String = "pc",
)

@Serializable
data class ModelConfig(
    val id: String,
    val providerId: String,
    val remoteId: String,
    val displayName: String,
    val reasoningLevels: List<String> = emptyList(),
    val maxOutputTokens: Int = 8192,
    val contextWindow: Int = 128000,
    val supportsImages: Boolean = false,
    val supportsAudio: Boolean = false,
    val supportsVideo: Boolean = false,
)

@Serializable
data class Workspace(
    val id: String,
    val name: String,
    val rootPath: String,
    val treeUri: String? = null,
    val isPublic: Boolean,
    val createdAt: Long,
)

@Serializable
data class Session(
    val id: String,
    val title: String,
    val workspaceId: String,
    val modelId: String,
    val reasoningLevel: String? = null,
    val compressionThreshold: Float = 0.8f,
    val contextStartMessageId: Long? = null,
    val instructionHashesJson: String = "{}",
    val archived: Boolean = false,
    val autoGenerateTitle: Boolean = true,
    val autoTitleUsed: Boolean = false,
    val titleCustomized: Boolean = false,
    val titleLocked: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
enum class MessageRole { SYSTEM, USER, ASSISTANT, TOOL, SUMMARY, REMINDER }

@Serializable
enum class MessageStatus { STREAMING, COMPLETE, ERROR }

@Serializable
enum class AttachmentKind { IMAGE, TEXT_PATH, TEXT_CONTENT, OTHER_PATH }

@Serializable
data class Attachment(
    val displayName: String,
    val path: String,
    val mimeType: String,
    val kind: AttachmentKind,
    val textContent: String? = null,
)

@Serializable
data class Message(
    val id: Long = 0,
    val sessionId: String,
    val role: MessageRole,
    val content: String = "",
    val reasoning: String = "",
    val providerContentJson: String? = null,
    val tokenUsage: TokenUsage? = null,
    val attachments: List<Attachment> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolArguments: String? = null,
    val status: MessageStatus = MessageStatus.COMPLETE,
    val errorText: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class TokenUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheHitTokens: Long = 0,
    val cacheMissTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val requestFingerprint: String? = null,
)

val TokenUsage.totalInputTokens: Long
    get() = maxOf(inputTokens, cacheHitTokens + cacheMissTokens + cacheWriteTokens)

val TokenUsage.cacheHitRate: Double?
    get() {
        val total = totalInputTokens
        if (total <= 0L || (cacheHitTokens == 0L && cacheMissTokens == 0L && cacheWriteTokens == 0L)) {
            return null
        }
        return cacheHitTokens.toDouble() / total.toDouble()
    }

@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

@Serializable
data class UserMessageDraft(
    val text: String,
    val attachments: List<Attachment> = emptyList(),
)

data class DiscoveredModel(
    val remoteId: String,
    val displayName: String,
    val contextWindow: Int = 128000,
    val maxOutputTokens: Int = 8192,
    val supportsImages: Boolean = false,
    val reasoningLevels: List<String> = emptyList(),
)
