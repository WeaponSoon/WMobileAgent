package com.wmobile.agent.domain

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * 统一的端点安全策略。
 *
 * - 所有网络客户端默认拒绝明文 HTTP；
 * - 模型供应商只有在显式开启 allowCleartext 后，才允许通过 HTTP 连接局域网/本机地址；
 * - 其他服务（网页搜索、网页获取、额度查询、WebView 等）仅保留本机地址的 HTTP 兼容。
 */
object EndpointSecurityPolicy {
    private val IPV4_PATTERN = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val IPV6_CHARS = Regex("""^[0-9a-fA-F:.]+$""")

    fun isHttpScheme(rawUrl: String): Boolean = schemeOf(rawUrl) == "http"

    fun isHttpsScheme(rawUrl: String): Boolean = schemeOf(rawUrl) == "https"

    private fun schemeOf(rawUrl: String): String? {
        val value = rawUrl.trim()
        if (!isValidHttpUrl(value)) return null
        return runCatching { URI(value).scheme?.lowercase(Locale.ROOT) }.getOrNull()
    }

    /**
     * 校验模型供应商端点。返回 null 表示允许，否则返回中文错误提示。
     */
    fun validateProviderEndpoint(rawUrl: String, allowCleartext: Boolean): String? {
        val value = rawUrl.trim()
        if (value.isEmpty()) return "请输入 API 地址"
        if (!isValidHttpUrl(value)) return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        val uri = try {
            URI(value)
        } catch (e: URISyntaxException) {
            return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme == "https") return null
        if (scheme != "http") return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        val host = uri.host
            ?: return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        return providerCleartextError(host, allowCleartext)
    }

    /**
     * 校验网页搜索/网页获取等服务端点：保持原有行为，仅允许 HTTPS 或本机 HTTP。
     */
    fun validateHttpsOrLocalhostEndpoint(rawUrl: String): String? {
        val value = rawUrl.trim()
        if (value.isEmpty()) return "请输入 API 地址"
        if (!isValidHttpUrl(value)) return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        val uri = try {
            URI(value)
        } catch (e: URISyntaxException) {
            return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme == "https") return null
        if (scheme != "http") return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        val host = uri.host ?: return "API 地址必须是以 http:// 或 https:// 开头的有效 URL"
        if (isLocalHost(host)) return null
        return "HTTP 明文仅允许连接本机地址，请改用 HTTPS"
    }

    fun providerCleartextError(host: String, allowCleartext: Boolean): String? {
        if (!allowCleartext) {
            return "检测到 HTTP 明文地址：请改用 HTTPS，或在供应商设置中开启“允许局域网明文连接”"
        }
        val normalized = normalizeHost(host)
        if (isIpLiteralHost(normalized) && !isPrivateOrLocalHost(normalized)) {
            return "HTTP 明文仅允许连接局域网或本机地址：$host 不是局域网地址"
        }
        return null
    }

    fun isLocalHost(host: String): Boolean {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return false
        if (normalized == "localhost") return true
        val address = parseIpLiteral(normalized) ?: return false
        return isLoopbackAddress(address)
    }

    /**
     * 仅当 host 是 localhost 或私网/本机 IP 字面量时返回 true。
     * 普通主机名返回 false，调用方需要在 DNS 解析后校验解析结果。
     */
    fun isPrivateOrLocalHost(host: String): Boolean {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return false
        if (normalized == "localhost") return true
        val address = parseIpLiteral(normalized) ?: return false
        return isPrivateOrLocalAddress(address)
    }

    fun isIpLiteralHost(host: String): Boolean = parseIpLiteral(normalizeHost(host)) != null

    fun isPrivateOrLocalAddress(address: InetAddress): Boolean {
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPrivateV4(bytes)
            16 -> isPrivateV6(bytes)
            else -> false
        }
    }

    private fun isLoopbackAddress(address: InetAddress): Boolean {
        val bytes = address.address
        return when (bytes.size) {
            4 -> (bytes[0].toInt() and 0xFF) == 127
            16 -> {
                val mapped = mappedV4(bytes)
                if (mapped != null) return (mapped[0].toInt() and 0xFF) == 127
                bytes.take(15).all { it == 0.toByte() } && bytes[15] == 1.toByte()
            }
            else -> false
        }
    }

    private fun isPrivateV6(bytes: ByteArray): Boolean {
        val mapped = mappedV4(bytes)
        if (mapped != null) return isPrivateV4(mapped)
        if (bytes.all { it == 0.toByte() }) return false // ::
        if (isLoopbackAddressFromV6(bytes)) return true
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        if (first == 0xFF) return false // multicast
        if ((first and 0xFE) == 0xFC) return true // fc00::/7 ULA
        if (first == 0xFE && (second and 0xC0) == 0x80) return true // fe80::/10 link-local
        if (first == 0xFE && (second and 0xC0) == 0xC0) return true // fec0::/10 site-local
        return false
    }

    private fun isLoopbackAddressFromV6(bytes: ByteArray): Boolean =
        bytes.take(15).all { it == 0.toByte() } && bytes[15] == 1.toByte()

    private fun mappedV4(bytes: ByteArray): ByteArray? {
        if (bytes.size != 16) return null
        for (i in 0 until 10) {
            if (bytes[i] != 0.toByte()) return null
        }
        if (bytes[10] != 0xFF.toByte() || bytes[11] != 0xFF.toByte()) return null
        return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
    }

    private fun isPrivateV4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return when {
            b0 == 0 -> false // 0.0.0.0/8
            b0 == 127 -> true // loopback
            b0 == 10 -> true // 10.0.0.0/8
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16
            b0 == 100 && b1 in 64..127 -> true // 100.64.0.0/10 CGNAT
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local
            b0 >= 224 -> false // multicast / reserved / broadcast
            else -> false
        }
    }

    private fun normalizeHost(host: String): String {
        return host.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .removeSuffix(".")
            .lowercase(Locale.ROOT)
    }

    private fun parseIpLiteral(host: String): InetAddress? {
        if (host.isEmpty()) return null
        if (host.contains(':')) {
            if (!IPV6_CHARS.matches(host)) return null
            val raw = host.removePrefix("[").removeSuffix("]")
            return runCatching { InetAddress.getByName(raw) }.getOrNull()
        }
        val match = IPV4_PATTERN.matchEntire(host) ?: return null
        val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        return runCatching {
            InetAddress.getByAddress(byteArrayOf(
                octets[0].toByte(),
                octets[1].toByte(),
                octets[2].toByte(),
                octets[3].toByte(),
            ))
        }.getOrNull()
    }
}
