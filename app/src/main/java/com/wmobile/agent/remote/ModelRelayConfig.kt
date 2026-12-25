package com.wmobile.agent.remote

import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.ProviderConfig

/**
 * 端到端加密模型中转的纯 JVM 配置校验/规范化工具。
 */
object ModelRelayConfig {
    const val DEFAULT_DEVICE_ID = "pc"
    const val HOST_OFFLINE_MESSAGE = "电脑端模型宿主未连接，请确认 Mac 端模型宿主已启动"
    const val DEVICE_ERROR_MESSAGE = "设备 ID 格式无效：仅支持字母、数字、点、下划线、连字符，长度 1-64"
    const val PROTOCOL_ERROR_MESSAGE = "端到端加密中转仅支持 OpenAI 协议"
    const val TOKEN_REQUIRED_MESSAGE = "请输入中继客户端令牌（API Key）"

    /**
     * 从供应商 Base URL 得到中继服务器根地址：去掉末尾 /，若末尾是 /v1 再去掉。
     */
    fun relayBaseUrl(baseUrl: String): String {
        var value = baseUrl.trim().trimEnd('/')
        if (value.endsWith("/v1")) {
            value = value.removeSuffix("/v1").trimEnd('/')
        }
        return value
    }

    fun effectiveModelsUrl(provider: ProviderConfig): String {
        val explicit = provider.modelsUrl.trim()
        if (explicit.isNotEmpty()) return explicit
        return provider.baseUrl.trim().trimEnd('/') + "/models"
    }

    fun normalize(provider: ProviderConfig): ProviderConfig {
        val baseUrl = provider.baseUrl.trim()
        val e2eEnabled = provider.e2eRelayEnabled
        val modelsUrl = if (e2eEnabled) {
            val explicit = provider.modelsUrl.trim()
            if (explicit.isEmpty() && baseUrl.isNotEmpty()) {
                baseUrl.trimEnd('/') + "/models"
            } else {
                explicit
            }
        } else {
            provider.modelsUrl.trim()
        }
        val cleanedKey = if (provider.e2eRelayKey.isBlank()) {
            ""
        } else {
            ModelRelayE2E.normalizeKey(provider.e2eRelayKey)
        }
        return provider.copy(
            name = provider.name.trim(),
            baseUrl = baseUrl,
            modelsUrl = modelsUrl,
            apiKey = provider.apiKey.trim(),
            headers = provider.headers
                .mapKeys { it.key.trim() }
                .filterKeys { it.isNotEmpty() }
                .mapValues { it.value.trim() },
            userAgent = provider.userAgent.trim().ifBlank { "WMobileAgent/1.0" },
            e2eRelayKey = cleanedKey,
            e2eRelayDeviceId = provider.e2eRelayDeviceId.trim(),
        )
    }

    /**
     * 端到端中转模式入口校验（未开启时返回 null）。
     */
    fun validate(provider: ProviderConfig): String? {
        if (!provider.e2eRelayEnabled) return null
        if (provider.protocol != ApiProtocol.OPENAI) return PROTOCOL_ERROR_MESSAGE
        if (provider.baseUrl.isBlank()) return "请输入中转服务器地址"
        EndpointSecurityPolicy.validateProviderEndpoint(provider.baseUrl, provider.allowCleartext)?.let {
            return "中转服务器地址：$it"
        }
        if (provider.apiKey.isBlank()) return TOKEN_REQUIRED_MESSAGE
        ModelRelayE2E.validateKey(provider.e2eRelayKey)?.let { return it }
        val deviceId = provider.e2eRelayDeviceId.trim()
        if (deviceId.isEmpty() || !ModelRelayE2E.DEVICE_PATTERN.matches(deviceId)) {
            return DEVICE_ERROR_MESSAGE
        }
        return null
    }

    /**
     * 供应商保存校验（ProviderEditor 与 AgentViewModel 共用）。
     */
    fun validateForSave(raw: ProviderConfig): String? {
        val provider = normalize(raw)
        if (provider.name.isBlank()) return "请输入供应商名称"
        if (provider.e2eRelayEnabled) {
            return validate(provider)
        }
        if (provider.baseUrl.isBlank()) return "请输入 Base URL"
        if (provider.modelsUrl.isBlank()) return "请输入 Models URL"
        EndpointSecurityPolicy.validateProviderEndpoint(provider.baseUrl, provider.allowCleartext)?.let {
            return "Base URL：$it"
        }
        EndpointSecurityPolicy.validateProviderEndpoint(provider.modelsUrl, provider.allowCleartext)?.let {
            return "Models URL：$it"
        }
        return null
    }
}

data class ModelRelayPairingPayload(
    val relayUrl: String? = null,
    val deviceId: String? = null,
    val token: String? = null,
    val e2eKey: String? = null,
)

/**
 * 解析 Mac 宿主导出的模型中转配对二维码：
 * wmobile-model://connect?url=...&device=...&token=...&key=...
 */
object ModelRelayPairing {
    const val URI_PREFIX = "wmobile-model://connect?"

    fun parse(raw: String): ModelRelayPairingPayload? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith(URI_PREFIX)) {
            val query = text.removePrefix(URI_PREFIX)
            val params = HashMap<String, String>()
            for (pair in query.split("&")) {
                if (pair.isEmpty()) continue
                val index = pair.indexOf('=')
                if (index <= 0) continue
                val key = decodeComponent(pair.substring(0, index)) ?: return null
                val value = decodeComponent(pair.substring(index + 1)) ?: return null
                params[key] = value
            }
            val key = params["key"]?.let(ModelRelayE2E::normalizeKey)?.takeIf {
                it.isNotEmpty() && ModelRelayE2E.decodeKey(it) != null
            } ?: return null
            return ModelRelayPairingPayload(
                relayUrl = params["url"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() },
                deviceId = params["device"]?.trim()?.takeIf { it.isNotEmpty() },
                token = params["token"]?.trim()?.takeIf { it.isNotEmpty() },
                e2eKey = key,
            )
        }
        val key = ModelRelayE2E.normalizeKey(text)
        if (key.isNotEmpty() && ModelRelayE2E.decodeKey(key) != null) {
            return ModelRelayPairingPayload(e2eKey = key)
        }
        return null
    }

    private fun decodeComponent(raw: String): String? = runCatching {
        java.net.URLDecoder.decode(raw, java.nio.charset.StandardCharsets.UTF_8)
    }.getOrNull()
}
