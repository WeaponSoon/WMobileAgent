package com.wmobile.agent.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.wmobile.agent.domain.WebSearchConfig
import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@Entity(tableName = "web_search_configs")
data class WebSearchConfigEntity(
    @PrimaryKey val id: String,
    val baseUrl: String,
    val encryptedApiKey: String,
    val enabled: Boolean,
)

@Dao
interface WebSearchConfigDao {
    @Query("SELECT * FROM web_search_configs WHERE id = :id LIMIT 1")
    fun observe(id: String): Flow<WebSearchConfigEntity?>

    @Query("SELECT * FROM web_search_configs WHERE id = :id LIMIT 1")
    suspend fun get(id: String): WebSearchConfigEntity?

    @Upsert
    suspend fun upsert(entity: WebSearchConfigEntity)
}

class RoomWebSearchConfigStore(
    context: Context,
    private val database: AgentDatabase = AgentDatabase.getInstance(context),
) : WebSearchConfigStore {
    private val cipher = ApiKeyCipher()
    private val dao = database.webSearchConfigDao()

    override fun observeConfig(): Flow<WebSearchConfigStatus> =
        dao.observe(CONFIG_ID)
            .map { row -> if (row == null) WebSearchConfigStatus.NotConfigured else decodeRow(row) }
            .flowOn(Dispatchers.IO)

    override suspend fun getConfigStatus(): WebSearchConfigStatus = withContext(Dispatchers.IO) {
        val row = dao.get(CONFIG_ID)
        if (row == null) WebSearchConfigStatus.NotConfigured else decodeRow(row)
    }

    override suspend fun saveConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            dao.upsert(
                WebSearchConfigEntity(
                    id = CONFIG_ID,
                    baseUrl = baseUrl.trim(),
                    encryptedApiKey = cipher.encrypt(apiKey.trim()),
                    enabled = enabled,
                )
            )
        }
    }

    private fun decodeRow(row: WebSearchConfigEntity): WebSearchConfigStatus {
        return try {
            WebSearchConfigStatus.Ready(
                WebSearchConfig(
                    id = row.id,
                    baseUrl = row.baseUrl,
                    apiKey = cipher.decrypt(row.encryptedApiKey),
                    enabled = row.enabled,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WebSearchConfigStatus.DecryptionFailed(
                baseUrl = row.baseUrl,
                enabled = row.enabled,
                message = "网页搜索 API Key 读取失败：${e.message ?: "解密失败"}。" +
                    "请前往“设置→网页搜索”重新填写 API Key。",
            )
        }
    }

    private companion object {
        const val CONFIG_ID = "deepseek"
    }
}
