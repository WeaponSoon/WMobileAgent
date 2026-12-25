package com.wmobile.agent.data

import com.wmobile.agent.domain.RemoteConfig
import com.wmobile.agent.domain.RemoteConfigStatus
import com.wmobile.agent.domain.RemoteConfigStore
import com.wmobile.agent.domain.WebFetchConfig
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.WebSearchConfig
import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStore
import com.wmobile.agent.domain.DEFAULT_REMOTE_DEVICE_ID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val configJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

@Serializable
private data class StoredWebConfig(
    val baseUrl: String = "",
    val encryptedApiKey: String = "",
    val enabled: Boolean = false,
)

private fun readStoredConfig(path: java.nio.file.Path): StoredWebConfig? {
    val raw = AtomicFiles.readTextOrNull(path) ?: return null
    return runCatching { configJson.decodeFromString<StoredWebConfig>(raw) }.getOrNull()
}

private fun writeStoredConfig(path: java.nio.file.Path, config: StoredWebConfig) {
    AtomicFiles.writeText(path, configJson.encodeToString(config))
}

class JsonWebFetchConfigStore(
    private val paths: AppPaths,
    private val cipher: SecretCipher = AesGcmSecretCipher.default(paths.dataDir),
) : WebFetchConfigStore {
    private val _status = MutableStateFlow(loadStatus())

    override fun observeConfig(): Flow<WebFetchConfigStatus> = _status.asStateFlow()

    override suspend fun getConfigStatus(): WebFetchConfigStatus = _status.value

    override suspend fun saveConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        val stored = StoredWebConfig(
            baseUrl = baseUrl.trim(),
            encryptedApiKey = cipher.encrypt(apiKey.trim()),
            enabled = enabled,
        )
        writeStoredConfig(paths.webFetchConfigFile, stored)
        _status.value = decode(stored)
    }

    private fun loadStatus(): WebFetchConfigStatus {
        val stored = readStoredConfig(paths.webFetchConfigFile) ?: return WebFetchConfigStatus.NotConfigured
        return decode(stored)
    }

    private fun decode(stored: StoredWebConfig): WebFetchConfigStatus = try {
        WebFetchConfigStatus.Ready(
            WebFetchConfig(
                id = "deepseek",
                baseUrl = stored.baseUrl,
                apiKey = cipher.decrypt(stored.encryptedApiKey),
                enabled = stored.enabled,
            ),
        )
    } catch (e: Exception) {
        WebFetchConfigStatus.DecryptionFailed(
            baseUrl = stored.baseUrl,
            enabled = stored.enabled,
            message = "网页获取 API Key 读取失败：${e.message ?: "解密失败"}。" +
                "请前往“设置 → 网页与浏览器（网页获取）”重新填写 API Key。",
        )
    }

    internal fun reload() {
        _status.value = loadStatus()
    }
}

@Serializable
private data class StoredRemoteConfig(
    val relayUrl: String = "",
    val deviceId: String = DEFAULT_REMOTE_DEVICE_ID,
    val encryptedToken: String = "",
    val encryptedE2eKey: String = "",
    val enabled: Boolean = false,
)

class JsonRemoteConfigStore(
    private val paths: AppPaths,
    private val cipher: SecretCipher = AesGcmSecretCipher.default(paths.dataDir),
) : RemoteConfigStore {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val _status = MutableStateFlow(loadStatus())

    override fun observeConfig(): Flow<RemoteConfigStatus> = _status.asStateFlow()

    override suspend fun getConfigStatus(): RemoteConfigStatus = _status.value

    override suspend fun saveConfig(relayUrl: String, deviceId: String, token: String, e2eKey: String, enabled: Boolean) {
        val stored = StoredRemoteConfig(
            relayUrl = relayUrl.trim().trimEnd('/'),
            deviceId = deviceId.trim().ifEmpty { DEFAULT_REMOTE_DEVICE_ID },
            encryptedToken = cipher.encrypt(token.trim()),
            encryptedE2eKey = cipher.encrypt(e2eKey.trim()),
            enabled = enabled,
        )
        AtomicFiles.writeText(paths.remoteConfigFile, json.encodeToString(stored))
        _status.value = decode(stored)
    }

    private fun loadStatus(): RemoteConfigStatus {
        val raw = AtomicFiles.readTextOrNull(paths.remoteConfigFile) ?: return RemoteConfigStatus.NotConfigured
        val stored = runCatching { json.decodeFromString<StoredRemoteConfig>(raw) }.getOrNull()
            ?: return RemoteConfigStatus.NotConfigured
        return decode(stored)
    }

    private fun decode(stored: StoredRemoteConfig): RemoteConfigStatus = try {
        RemoteConfigStatus.Ready(
            RemoteConfig(
                relayUrl = stored.relayUrl,
                deviceId = stored.deviceId.ifBlank { DEFAULT_REMOTE_DEVICE_ID },
                token = cipher.decrypt(stored.encryptedToken),
                e2eKey = cipher.decrypt(stored.encryptedE2eKey),
                enabled = stored.enabled,
            ),
        )
    } catch (e: Exception) {
        RemoteConfigStatus.DecryptionFailed(
            relayUrl = stored.relayUrl,
            deviceId = stored.deviceId.ifBlank { DEFAULT_REMOTE_DEVICE_ID },
            enabled = stored.enabled,
            message = "远程控制加密配置读取失败：${e.message ?: "解密失败"}。" +
                "请前往“设置 → 工具与通用（远程控制）”重新填写访问令牌与端到端密钥。",
        )
    }

    internal fun reload() {
        _status.value = loadStatus()
    }
}

class JsonWebSearchConfigStore(
    private val paths: AppPaths,
    private val cipher: SecretCipher = AesGcmSecretCipher.default(paths.dataDir),
) : WebSearchConfigStore {
    private val _status = MutableStateFlow(loadStatus())

    override fun observeConfig(): Flow<WebSearchConfigStatus> = _status.asStateFlow()

    override suspend fun getConfigStatus(): WebSearchConfigStatus = _status.value

    override suspend fun saveConfig(baseUrl: String, apiKey: String, enabled: Boolean) {
        val stored = StoredWebConfig(
            baseUrl = baseUrl.trim(),
            encryptedApiKey = cipher.encrypt(apiKey.trim()),
            enabled = enabled,
        )
        writeStoredConfig(paths.webSearchConfigFile, stored)
        _status.value = decode(stored)
    }

    private fun loadStatus(): WebSearchConfigStatus {
        val stored = readStoredConfig(paths.webSearchConfigFile) ?: return WebSearchConfigStatus.NotConfigured
        return decode(stored)
    }

    private fun decode(stored: StoredWebConfig): WebSearchConfigStatus = try {
        WebSearchConfigStatus.Ready(
            WebSearchConfig(
                id = "deepseek",
                baseUrl = stored.baseUrl,
                apiKey = cipher.decrypt(stored.encryptedApiKey),
                enabled = stored.enabled,
            ),
        )
    } catch (e: Exception) {
        WebSearchConfigStatus.DecryptionFailed(
            baseUrl = stored.baseUrl,
            enabled = stored.enabled,
            message = "网页搜索 API Key 读取失败：${e.message ?: "解密失败"}。" +
                "请前往“设置 → 网页与浏览器（网页搜索）”重新填写 API Key。",
        )
    }

    internal fun reload() {
        _status.value = loadStatus()
    }
}
