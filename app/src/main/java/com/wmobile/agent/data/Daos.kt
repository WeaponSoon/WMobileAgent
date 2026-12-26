package com.wmobile.agent.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface WorkspaceDao {
    @Query("SELECT * FROM workspaces ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<WorkspaceEntity>>

    @Query("SELECT * FROM workspaces WHERE id = :id LIMIT 1")
    suspend fun get(id: String): WorkspaceEntity?

    @Upsert
    suspend fun upsert(entity: WorkspaceEntity)

    @Query("DELETE FROM workspaces WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface SessionDao {
    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE id = :id LIMIT 1")
    suspend fun get(id: String): SessionEntity?

    @Upsert
    suspend fun upsert(entity: SessionEntity)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY id ASC")
    fun observeBySession(sessionId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY id ASC")
    suspend fun getBySession(sessionId: String): List<MessageEntity>

    @Insert
    suspend fun insert(entity: MessageEntity): Long

    @Update
    suspend fun update(entity: MessageEntity)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId AND id >= :fromMessageId")
    suspend fun deleteFrom(sessionId: String, fromMessageId: Long)
}

@Dao
interface ProviderDao {
    @Query("SELECT * FROM providers ORDER BY name ASC")
    fun observeAll(): Flow<List<ProviderEntity>>

    @Query("SELECT * FROM providers WHERE id = :id LIMIT 1")
    suspend fun get(id: String): ProviderEntity?

    @Upsert
    suspend fun upsert(entity: ProviderEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: ProviderEntity)

    @Query("DELETE FROM providers WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface ModelDao {
    @Query("SELECT * FROM models ORDER BY displayName ASC")
    fun observeAll(): Flow<List<ModelEntity>>

    @Query("SELECT * FROM models WHERE id = :id LIMIT 1")
    suspend fun get(id: String): ModelEntity?

    @Upsert
    suspend fun upsert(entity: ModelEntity)

    @Query("DELETE FROM models WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface SubagentPresetDao {
    @Query(
        "SELECT * FROM subagent_presets " +
            "ORDER BY CASE WHEN id = 'default' THEN 0 ELSE 1 END, name COLLATE NOCASE ASC",
    )
    fun observeAll(): Flow<List<SubagentPresetEntity>>

    @Query(
        "SELECT * FROM subagent_presets " +
            "ORDER BY CASE WHEN id = 'default' THEN 0 ELSE 1 END, name COLLATE NOCASE ASC",
    )
    suspend fun getAll(): List<SubagentPresetEntity>

    @Query("SELECT * FROM subagent_presets WHERE id = :id LIMIT 1")
    suspend fun get(id: String): SubagentPresetEntity?

    @Query("SELECT * FROM subagent_presets WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun getByName(name: String): SubagentPresetEntity?

    @Upsert
    suspend fun upsert(entity: SubagentPresetEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: SubagentPresetEntity)

    @Query("DELETE FROM subagent_presets WHERE id = :id")
    suspend fun delete(id: String)
}
