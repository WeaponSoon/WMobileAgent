package com.wmobile.agent.domain

import kotlinx.coroutines.flow.Flow

interface AgentRepository {
    fun observeWorkspaces(): Flow<List<Workspace>>
    fun observeSessions(): Flow<List<Session>>
    fun observeMessages(sessionId: String): Flow<List<Message>>
    fun observeProviders(): Flow<List<ProviderConfig>>
    fun observeModels(): Flow<List<ModelConfig>>

    suspend fun ensureDefaults()
    suspend fun getWorkspace(id: String): Workspace?
    suspend fun getSession(id: String): Session?
    suspend fun getProvider(id: String): ProviderConfig?
    suspend fun getModel(id: String): ModelConfig?
    suspend fun getMessages(sessionId: String): List<Message>

    suspend fun saveWorkspace(workspace: Workspace)
    suspend fun deleteWorkspace(id: String)
    suspend fun saveSession(session: Session)
    suspend fun deleteSession(id: String)
    suspend fun saveProvider(provider: ProviderConfig)
    suspend fun deleteProvider(id: String)
    suspend fun saveModel(model: ModelConfig)
    suspend fun deleteModel(id: String)

    suspend fun appendMessage(message: Message): Long
    suspend fun updateMessage(message: Message)
    suspend fun deleteMessagesFromAndSaveSession(session: Session, fromMessageId: Long)
    suspend fun saveBranchSessionWithMessages(session: Session, messages: List<Message>): Session

    fun observeSubagentPresets(): Flow<List<SubagentPreset>>
    suspend fun getSubagentPresets(): List<SubagentPreset>
    suspend fun getSubagentPreset(id: String): SubagentPreset?
    suspend fun getSubagentPresetByName(name: String): SubagentPreset?
    suspend fun saveSubagentPreset(preset: SubagentPreset)
    suspend fun deleteSubagentPreset(id: String)
}
