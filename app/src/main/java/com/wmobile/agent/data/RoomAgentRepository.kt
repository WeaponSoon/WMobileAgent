package com.wmobile.agent.data

import android.content.Context
import androidx.room.withTransaction
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.SessionHistoryPolicy
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.SubagentPreset
import com.wmobile.agent.domain.SubagentPresetRules
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

class RoomAgentRepository(
    context: Context,
    private val database: AgentDatabase = AgentDatabase.getInstance(context),
) : AgentRepository {
    private val cipher = ApiKeyCipher()
    private val workspaceDao = database.workspaceDao()
    private val sessionDao = database.sessionDao()
    private val messageDao = database.messageDao()
    private val providerDao = database.providerDao()
    private val modelDao = database.modelDao()
    private val subagentPresetDao = database.subagentPresetDao()

    override fun observeWorkspaces(): Flow<List<Workspace>> =
        workspaceDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override fun observeSessions(): Flow<List<Session>> =
        sessionDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override fun observeMessages(sessionId: String): Flow<List<Message>> =
        messageDao.observeBySession(sessionId).map { rows -> rows.map { it.toDomain() } }

    override fun observeProviders(): Flow<List<ProviderConfig>> =
        providerDao.observeAll().map { rows ->
            rows.map { it.toDomain(decryptApiKey(it), decryptE2eRelayKey(it)) }
        }

    override fun observeModels(): Flow<List<ModelConfig>> =
        modelDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun ensureDefaults() {
        ProviderTemplates.defaults.forEach { provider ->
            providerDao.insertIgnore(
                provider.toEntity(
                    encryptedApiKey = cipher.encrypt(provider.apiKey),
                    encryptedE2eRelayKey = cipher.encrypt(provider.e2eRelayKey),
                ),
            )
        }
        subagentPresetDao.insertIgnore(SubagentPresetRules.defaultPreset().toEntity())
    }

    override suspend fun getWorkspace(id: String): Workspace? = workspaceDao.get(id)?.toDomain()

    override suspend fun getSession(id: String): Session? = sessionDao.get(id)?.toDomain()

    override suspend fun getProvider(id: String): ProviderConfig? = providerDao.get(id)?.let { row ->
        row.toDomain(decryptApiKey(row), decryptE2eRelayKey(row))
    }

    override suspend fun getModel(id: String): ModelConfig? = modelDao.get(id)?.toDomain()

    override suspend fun getMessages(sessionId: String): List<Message> =
        messageDao.getBySession(sessionId).map { it.toDomain() }

    override suspend fun saveWorkspace(workspace: Workspace) {
        workspaceDao.upsert(workspace.toEntity())
    }

    override suspend fun deleteWorkspace(id: String) {
        workspaceDao.delete(id)
    }

    override suspend fun saveSession(session: Session) {
        sessionDao.upsert(session.toEntity())
    }

    override suspend fun deleteSession(id: String) {
        sessionDao.delete(id)
    }

    override suspend fun saveProvider(provider: ProviderConfig) {
        providerDao.upsert(
            provider.toEntity(
                encryptedApiKey = cipher.encrypt(provider.apiKey),
                encryptedE2eRelayKey = cipher.encrypt(provider.e2eRelayKey),
            ),
        )
    }

    override suspend fun deleteProvider(id: String) {
        providerDao.delete(id)
    }

    override suspend fun saveModel(model: ModelConfig) {
        modelDao.upsert(model.toEntity())
    }

    override suspend fun deleteModel(id: String) {
        modelDao.delete(id)
    }

    override suspend fun appendMessage(message: Message): Long {
        return messageDao.insert(message.toEntity())
    }

    override suspend fun updateMessage(message: Message) {
        messageDao.update(message.toEntity())
    }

    override suspend fun deleteMessagesFromAndSaveSession(session: Session, fromMessageId: Long) {
        database.withTransaction {
            messageDao.deleteFrom(session.id, fromMessageId)
            sessionDao.upsert(session.toEntity())
        }
    }

    override suspend fun saveBranchSessionWithMessages(
        session: Session,
        messages: List<Message>,
    ): Session {
        return database.withTransaction {
            sessionDao.upsert(session.copy(contextStartMessageId = null).toEntity())
            val insertedIds = ArrayList<Long>(messages.size)
            messages.forEach { message ->
                val status = if (message.status == MessageStatus.STREAMING) {
                    MessageStatus.COMPLETE
                } else {
                    message.status
                }
                val insertedId = messageDao.insert(
                    message.copy(
                        id = 0,
                        sessionId = session.id,
                        status = status,
                    ).toEntity(),
                )
                insertedIds.add(insertedId)
            }
            val summaryIndex = SessionHistoryPolicy.latestSummaryIndex(messages)
            val contextStartMessageId = if (summaryIndex != null && summaryIndex in insertedIds.indices) {
                insertedIds[summaryIndex]
            } else {
                null
            }
            val saved = session.copy(contextStartMessageId = contextStartMessageId)
            sessionDao.upsert(saved.toEntity())
            saved
        }
    }

    override fun observeSubagentPresets(): Flow<List<SubagentPreset>> =
        subagentPresetDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getSubagentPresets(): List<SubagentPreset> =
        subagentPresetDao.getAll().map { it.toDomain() }

    override suspend fun getSubagentPreset(id: String): SubagentPreset? =
        subagentPresetDao.get(id)?.toDomain()

    override suspend fun getSubagentPresetByName(name: String): SubagentPreset? =
        subagentPresetDao.getByName(name.trim())?.toDomain()

    override suspend fun saveSubagentPreset(preset: SubagentPreset) {
        val existing = subagentPresetDao.getAll().map { it.toDomain() }
        val normalized = SubagentPresetRules.normalize(preset)
        SubagentPresetRules.validate(normalized, existing)?.let { throw IllegalArgumentException(it) }
        subagentPresetDao.upsert(normalized.toEntity())
    }

    override suspend fun deleteSubagentPreset(id: String) {
        if (id == SubagentPresetRules.DEFAULT_ID) {
            throw IllegalArgumentException("内置 Default 预设不可删除")
        }
        subagentPresetDao.delete(id)
    }

    private fun decryptApiKey(row: ProviderEntity): String {
        return try {
            cipher.decrypt(row.encryptedApiKey)
        } catch (e: ApiKeyDecryptionException) {
            throw ApiKeyDecryptionException(
                "供应商“${row.name}”（${row.id}）的 ${e.message}",
                e.cause ?: e,
            )
        }
    }

    private fun decryptE2eRelayKey(row: ProviderEntity): String {
        return try {
            cipher.decrypt(row.encryptedE2eRelayKey)
        } catch (e: ApiKeyDecryptionException) {
            val detail = (e.message ?: "端到端密钥解密失败").replace("API 密钥", "端到端密钥")
            throw ApiKeyDecryptionException(
                "供应商“${row.name}”（${row.id}）的 $detail",
                e.cause ?: e,
            )
        }
    }

    private fun Workspace.toEntity() = WorkspaceEntity(
        id = id,
        name = name,
        rootPath = rootPath,
        treeUri = treeUri,
        isPublic = isPublic,
        createdAt = createdAt,
    )

    private fun WorkspaceEntity.toDomain() = Workspace(
        id = id,
        name = name,
        rootPath = rootPath,
        treeUri = treeUri,
        isPublic = isPublic,
        createdAt = createdAt,
    )

    private fun Session.toEntity() = SessionEntity(
        id = id,
        title = title,
        workspaceId = workspaceId,
        modelId = modelId,
        reasoningLevel = reasoningLevel,
        compressionThreshold = compressionThreshold,
        contextStartMessageId = contextStartMessageId,
        instructionHashesJson = instructionHashesJson,
        archived = archived,
        autoGenerateTitle = autoGenerateTitle,
        autoTitleUsed = autoTitleUsed,
        titleCustomized = titleCustomized,
        titleLocked = titleLocked,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun SessionEntity.toDomain() = Session(
        id = id,
        title = title,
        workspaceId = workspaceId,
        modelId = modelId,
        reasoningLevel = reasoningLevel,
        compressionThreshold = compressionThreshold,
        contextStartMessageId = contextStartMessageId,
        instructionHashesJson = instructionHashesJson,
        archived = archived,
        autoGenerateTitle = autoGenerateTitle,
        autoTitleUsed = autoTitleUsed,
        titleCustomized = titleCustomized,
        titleLocked = titleLocked,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun ProviderConfig.toEntity(
        encryptedApiKey: String,
        encryptedE2eRelayKey: String,
    ) = ProviderEntity(
        id = id,
        name = name,
        protocol = protocol.name,
        baseUrl = baseUrl,
        modelsUrl = modelsUrl,
        encryptedApiKey = encryptedApiKey,
        headersJson = json.encodeToString(headerSerializer, headers),
        userAgent = userAgent,
        allowCleartext = allowCleartext,
        e2eRelayEnabled = e2eRelayEnabled,
        encryptedE2eRelayKey = encryptedE2eRelayKey,
        e2eRelayDeviceId = e2eRelayDeviceId.ifBlank { "pc" },
    )

    private fun ProviderEntity.toDomain(apiKey: String, e2eRelayKey: String) = ProviderConfig(
        id = id,
        name = name,
        protocol = decodeProtocol(protocol),
        baseUrl = baseUrl,
        modelsUrl = modelsUrl,
        apiKey = apiKey,
        headers = decodeHeaders(headersJson),
        userAgent = userAgent,
        allowCleartext = allowCleartext,
        e2eRelayEnabled = e2eRelayEnabled,
        e2eRelayKey = e2eRelayKey,
        e2eRelayDeviceId = e2eRelayDeviceId.ifBlank { "pc" },
    )

    private fun ModelConfig.toEntity() = ModelEntity(
        id = id,
        providerId = providerId,
        remoteId = remoteId,
        displayName = displayName,
        reasoningLevelsJson = json.encodeToString(stringListSerializer, reasoningLevels),
        maxOutputTokens = maxOutputTokens,
        contextWindow = contextWindow,
        supportsImages = supportsImages,
        supportsAudio = supportsAudio,
        supportsVideo = supportsVideo,
    )

    private fun ModelEntity.toDomain() = ModelConfig(
        id = id,
        providerId = providerId,
        remoteId = remoteId,
        displayName = displayName,
        reasoningLevels = decodeStringList(reasoningLevelsJson),
        maxOutputTokens = maxOutputTokens,
        contextWindow = contextWindow,
        supportsImages = supportsImages,
        supportsAudio = supportsAudio,
        supportsVideo = supportsVideo,
    )

    private fun SubagentPreset.toEntity() = SubagentPresetEntity(
        id = id,
        name = name,
        description = description,
        modelId = modelId,
        reasoningLevel = reasoningLevel,
        systemPrompt = systemPrompt,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun SubagentPresetEntity.toDomain() = SubagentPreset(
        id = id,
        name = name,
        description = description,
        modelId = modelId,
        reasoningLevel = reasoningLevel,
        systemPrompt = systemPrompt,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun Message.toEntity() = MessageEntity(
        id = id,
        sessionId = sessionId,
        role = role.name,
        content = content,
        reasoning = reasoning,
        providerContentJson = providerContentJson,
        tokenUsageJson = tokenUsage?.let { json.encodeToString(TokenUsage.serializer(), it) },
        attachmentsJson = json.encodeToString(attachmentListSerializer, attachments),
        toolCallsJson = json.encodeToString(toolCallListSerializer, toolCalls),
        toolCallId = toolCallId,
        toolName = toolName,
        toolArguments = toolArguments,
        status = status.name,
        errorText = errorText,
        createdAt = createdAt,
    )

    private fun MessageEntity.toDomain() = Message(
        id = id,
        sessionId = sessionId,
        role = decodeRole(role),
        content = content,
        reasoning = reasoning,
        providerContentJson = providerContentJson,
        tokenUsage = decodeTokenUsage(tokenUsageJson),
        attachments = decodeAttachments(attachmentsJson),
        toolCalls = decodeToolCalls(toolCallsJson),
        toolCallId = toolCallId,
        toolName = toolName,
        toolArguments = toolArguments,
        status = decodeStatus(status),
        errorText = errorText,
        createdAt = createdAt,
    )

    private fun decodeProtocol(value: String): ApiProtocol =
        runCatching { ApiProtocol.valueOf(value) }.getOrDefault(ApiProtocol.OPENAI)

    private fun decodeRole(value: String): MessageRole =
        runCatching { MessageRole.valueOf(value) }.getOrDefault(MessageRole.USER)

    private fun decodeStatus(value: String): MessageStatus =
        runCatching { MessageStatus.valueOf(value) }.getOrDefault(MessageStatus.COMPLETE)

    private fun decodeHeaders(value: String): Map<String, String> =
        runCatching { json.decodeFromString(headerSerializer, value) }.getOrDefault(emptyMap())

    private fun decodeStringList(value: String): List<String> =
        runCatching { json.decodeFromString(stringListSerializer, value) }.getOrDefault(emptyList())

    private fun decodeAttachments(value: String): List<Attachment> =
        runCatching { json.decodeFromString(attachmentListSerializer, value) }.getOrDefault(emptyList())

    private fun decodeToolCalls(value: String): List<ToolCall> =
        runCatching { json.decodeFromString(toolCallListSerializer, value) }.getOrDefault(emptyList())

    private fun decodeTokenUsage(value: String?): TokenUsage? {
        if (value.isNullOrBlank()) return null
        return runCatching { json.decodeFromString(TokenUsage.serializer(), value) }.getOrNull()
    }

    private companion object {
        val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
        val headerSerializer = MapSerializer(String.serializer(), String.serializer())
        val stringListSerializer = ListSerializer(String.serializer())
        val attachmentListSerializer = ListSerializer(Attachment.serializer())
        val toolCallListSerializer = ListSerializer(ToolCall.serializer())
    }
}
