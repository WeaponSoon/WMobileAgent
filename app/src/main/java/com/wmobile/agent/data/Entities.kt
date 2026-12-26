package com.wmobile.agent.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "workspaces")
data class WorkspaceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val rootPath: String,
    val treeUri: String? = null,
    val isPublic: Boolean,
    val createdAt: Long,
)

@Entity(
    tableName = "sessions",
    indices = [Index("workspaceId")],
)
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val workspaceId: String,
    val modelId: String,
    val reasoningLevel: String? = null,
    val compressionThreshold: Float,
    val contextStartMessageId: Long?,
    @ColumnInfo(defaultValue = "'{}'")
    val instructionHashesJson: String = "{}",
    @ColumnInfo(defaultValue = "0")
    val archived: Boolean = false,
    @ColumnInfo(defaultValue = "1")
    val autoGenerateTitle: Boolean = true,
    @ColumnInfo(defaultValue = "1")
    val autoTitleUsed: Boolean = false,
    @ColumnInfo(defaultValue = "1")
    val titleCustomized: Boolean = false,
    @ColumnInfo(defaultValue = "1")
    val titleLocked: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sessionId")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val role: String,
    val content: String,
    val reasoning: String,
    val providerContentJson: String?,
    val tokenUsageJson: String?,
    val attachmentsJson: String,
    val toolCallsJson: String,
    val toolCallId: String?,
    val toolName: String?,
    val toolArguments: String?,
    val status: String,
    val createdAt: Long,
    val errorText: String? = null,
)

@Entity(tableName = "providers")
data class ProviderEntity(
    @PrimaryKey val id: String,
    val name: String,
    val protocol: String,
    val baseUrl: String,
    val modelsUrl: String,
    val encryptedApiKey: String,
    val headersJson: String,
    val userAgent: String,
    @ColumnInfo(defaultValue = "0")
    val allowCleartext: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val e2eRelayEnabled: Boolean = false,
    @ColumnInfo(defaultValue = "''")
    val encryptedE2eRelayKey: String = "",
    @ColumnInfo(defaultValue = "'pc'")
    val e2eRelayDeviceId: String = "pc",
)

@Entity(
    tableName = "models",
    foreignKeys = [
        ForeignKey(
            entity = ProviderEntity::class,
            parentColumns = ["id"],
            childColumns = ["providerId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("providerId")],
)
data class ModelEntity(
    @PrimaryKey val id: String,
    val providerId: String,
    val remoteId: String,
    val displayName: String,
    val reasoningLevelsJson: String,
    val maxOutputTokens: Int,
    val contextWindow: Int,
    val supportsImages: Boolean,
    val supportsAudio: Boolean,
    val supportsVideo: Boolean,
)

@Entity(tableName = "subagent_presets")
data class SubagentPresetEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val modelId: String? = null,
    val reasoningLevel: String? = null,
    val systemPrompt: String,
    val createdAt: Long,
    val updatedAt: Long,
)
