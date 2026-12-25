package com.wmobile.agent.remote

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class RemotePairingPayload(
    val relayUrl: String? = null,
    val deviceId: String? = null,
    val token: String? = null,
    val e2eKey: String? = null,
)

object RemotePairing {
    const val URI_PREFIX = "wmobile-pair://connect?"

    fun encode(
        relayUrl: String,
        deviceId: String,
        token: String,
        e2eKey: String,
    ): String {
        val params = listOf(
            "url" to relayUrl.trim().trimEnd('/'),
            "device" to deviceId.trim(),
            "token" to token.trim(),
            "key" to RemoteE2E.normalizeKey(e2eKey),
        )
        return URI_PREFIX + params.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")}"
        }
    }

    fun parse(raw: String): RemotePairingPayload? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith(URI_PREFIX)) {
            val query = text.removePrefix(URI_PREFIX)
            val params = HashMap<String, String>()
            for (pair in query.split("&")) {
                if (pair.isEmpty()) continue
                val index = pair.indexOf('=')
                if (index <= 0) continue
                val key = pair.substring(0, index)
                val value = runCatching {
                    URLDecoder.decode(pair.substring(index + 1), StandardCharsets.UTF_8)
                }.getOrNull() ?: return null
                params[key] = value
            }
            val key = params["key"]?.let(RemoteE2E::normalizeKey)?.takeIf { RemoteE2E.decodeKey(it) != null }
                ?: return null
            return RemotePairingPayload(
                relayUrl = params["url"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() },
                deviceId = params["device"]?.trim()?.takeIf { it.isNotEmpty() },
                token = params["token"]?.trim()?.takeIf { it.isNotEmpty() },
                e2eKey = key,
            )
        }
        val key = RemoteE2E.normalizeKey(text)
        if (RemoteE2E.decodeKey(key) != null) {
            return RemotePairingPayload(e2eKey = key)
        }
        return null
    }
}
