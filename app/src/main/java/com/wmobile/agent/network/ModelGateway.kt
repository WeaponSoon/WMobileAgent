package com.wmobile.agent.network

import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.tools.ToolDefinition
import kotlinx.coroutines.flow.Flow

data class ApiMessage(
    val role: MessageRole,
    val content: String,
    val reasoning: String = "",
    val providerContentJson: String? = null,
    val attachments: List<Attachment> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
)

sealed interface ChatEvent {
    data class TextDelta(val text: String) : ChatEvent
    data class ReasoningDelta(val text: String) : ChatEvent
    data class ToolCallDelta(
        val index: Int,
        val id: String? = null,
        val name: String? = null,
        val argumentsDelta: String = "",
    ) : ChatEvent
    data class ProviderContent(val contentJson: String) : ChatEvent
    data class Usage(val usage: TokenUsage) : ChatEvent
    data class Finished(val reason: String? = null) : ChatEvent
}

interface ModelGateway {
    suspend fun listModels(provider: ProviderConfig): List<DiscoveredModel>
    fun streamChat(
        provider: ProviderConfig,
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        sessionId: String,
        reasoningLevel: String? = null,
    ): Flow<ChatEvent>
}
