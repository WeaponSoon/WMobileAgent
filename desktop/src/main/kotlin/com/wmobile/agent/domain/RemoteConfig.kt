package com.wmobile.agent.domain

import kotlinx.coroutines.flow.Flow

data class RemoteConfig(
    val relayUrl: String,
    val deviceId: String = DEFAULT_REMOTE_DEVICE_ID,
    val token: String = "",
    val e2eKey: String = "",
    val enabled: Boolean = false,
)

sealed interface RemoteConfigStatus {
    data object NotConfigured : RemoteConfigStatus
    data class Ready(val config: RemoteConfig) : RemoteConfigStatus
    data class DecryptionFailed(
        val relayUrl: String,
        val deviceId: String,
        val enabled: Boolean,
        val message: String,
    ) : RemoteConfigStatus
}

interface RemoteConfigStore {
    fun observeConfig(): Flow<RemoteConfigStatus>
    suspend fun getConfigStatus(): RemoteConfigStatus
    suspend fun saveConfig(relayUrl: String, deviceId: String, token: String, e2eKey: String, enabled: Boolean)
}

const val DEFAULT_REMOTE_DEVICE_ID = "pc"

private val remoteDeviceIdRegex = Regex("^[A-Za-z0-9._-]{1,64}$")

fun normalizeRemoteRelayUrl(raw: String): String = raw.trim().trimEnd('/')

fun validateRemoteRelayUrl(raw: String): String? {
    val value = normalizeRemoteRelayUrl(raw)
    if (value.isEmpty()) return "请输入中继服务器地址"
    if (!isValidHttpUrl(value)) return "中继服务器地址必须是 http:// 或 https:// 开头的合法 URL"
    return null
}

fun validateRemoteDeviceId(raw: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return "请输入设备 ID（默认 pc）"
    if (!remoteDeviceIdRegex.matches(value)) return "设备 ID 只能包含字母、数字、点、下划线和连字符，最长 64 个字符"
    return null
}
