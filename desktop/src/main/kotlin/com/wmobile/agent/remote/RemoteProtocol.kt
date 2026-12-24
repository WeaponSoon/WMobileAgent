package com.wmobile.agent.remote

import kotlinx.serialization.Serializable

@Serializable
data class RemoteToolCallDto(
    val name: String = "",
    val argumentsJson: String = "",
)

@Serializable
data class RemoteMessageDto(
    val id: Long = 0,
    val role: String = "ASSISTANT",
    val content: String = "",
    val reasoning: String = "",
    val toolName: String? = null,
    val toolArguments: String? = null,
    val toolCalls: List<RemoteToolCallDto> = emptyList(),
    val status: String = "COMPLETE",
    val errorText: String? = null,
    val createdAt: Long = 0,
)

@Serializable
data class RemoteSessionDto(
    val id: String,
    val title: String,
    val workspaceId: String,
    val modelId: String,
    val archived: Boolean = false,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

@Serializable
data class RemoteWorkspaceDto(
    val id: String,
    val name: String,
)

@Serializable
data class RemoteModelDto(
    val id: String,
    val displayName: String,
    val remoteId: String,
    val providerId: String,
)
