package com.wmobile.agent.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.wmobile.agent.domain.WebFetchConfig
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebFetchConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@Entity(tableName = "web_fetch_configs")
data class WebFetchConfigEntity(
    @PrimaryKey val id: String,
    val baseUrl: String,
    val encryptedApiKey: String,
    val enabled: Boolean,
)

@Dao
interface WebFetchConfigDao {
    @Query("SELECT * FROM web_fetch_configs WHERE id = :id LIMIT 1")
    fun observe(id: String): Flow<WebFetchConfigEntity?>

    @Query("SELECT * FROM web_fetch_configs WHERE id = :id LIMIT 1")
    suspend fun get(id: String): WebFetchConfigEntity?

    @Upsert
    suspend fun upsert(entity: WebFetchConfigEntity)
}

class RoomWebFetchConfigStore(
    context: Context,
    private val database: AgentDatabase = AgentDatabase.getInstance(context),
) : WebFetchConfigStore {
    private val cipher = ApiKeyCipher()
    private val dao = database.webFetchConfigDao()

    override fun observeConfig(): Flow<WebFetchConfigStatus> =
        dao.observe(CONFIG_ID)
            .map { row -> if (row == null) WebFetchConfigStatus.NotConfigured else decodeRow(row) }
            .flowOn(Dispatchers.IO)

    override suspend fun getConfigStatus(): WebFetchConfigStatus = withContext(Dispatchers.IO) {
        val row = dao.get(CONFIG_ID)
        if (row == null) WebFetchConfigStatus.NotConfigured else decodeRow(row)
    }

    override suspend fun saveConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            dao.upsert(
                WebFetchConfigEntity(
                    id = CONFIG_ID,
                    baseUrl = baseUrl.trim(),
                    encryptedApiKey = cipher.encrypt(apiKey.trim()),
                    enabled = enabled,
                )
            )
        }
    }

    private fun decodeRow(row: WebFetchConfigEntity): WebFetchConfigStatus {
        return try {
            WebFetchConfigStatus.Ready(
                WebFetchConfig(
                    id = row.id,
                    baseUrl = row.baseUrl,
                    apiKey = cipher.decrypt(row.encryptedApiKey),
                    enabled = row.enabled,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WebFetchConfigStatus.DecryptionFailed(
                baseUrl = row.baseUrl,
                enabled = row.enabled,
                message = "网页获取 API Key 读取失败：${e.message ?: "解密失败"}。" +
                    "请前往“设置→网页获取”重新填写 API Key。",
            )
        }
    }

    private companion object {
        const val CONFIG_ID = "deepseek"
    }
}
