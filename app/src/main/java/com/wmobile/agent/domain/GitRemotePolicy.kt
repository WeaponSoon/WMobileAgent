package com.wmobile.agent.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * 原生 Git 的网络远程地址策略。
 *
 * - 允许本地路径 / file:// 本地路径；
 * - 允许 HTTPS（走 libcurl 标准证书校验 + 内置 CA bundle）；
 * - HTTP 明文仅在显式 allowCleartext=true 且目标为本机/局域网地址时允许；
 * - 当前不内置 SSH 客户端，ssh/scp/git/ftp 等远程协议直接拒绝。
 */
object GitRemotePolicy {
    private val SCHEME_URL = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://.*""")
    private val SCP_LIKE = Regex("""^(?:[^@/\s]+@)?[^/:\s]+:.+$""")

    fun isLocalPath(raw: String): Boolean {
        val value = raw.trim()
        return value == "." || value == ".." ||
            value.startsWith("/") ||
            value.startsWith("./") ||
            value.startsWith("../")
    }

    fun isUrlLike(raw: String): Boolean {
        val value = raw.trim()
        return SCHEME_URL.matches(value) || SCP_LIKE.matches(value)
    }

    fun isRemoteUrl(raw: String): Boolean {
        val value = raw.trim()
        return SCHEME_URL.matches(value) || SCP_LIKE.matches(value)
    }

    /**
     * 提取 HTTP(S) 远程地址的精确鉴权站点（协议 + 主机 + 端口）。
     * 本地路径、file://、SSH 等无法通过应用凭据管理器鉴权的地址返回 null。
     */
    fun authTarget(raw: String): GitAuthTarget? {
        val value = raw.trim()
        if (value.isEmpty() || !SCHEME_URL.matches(value)) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && scheme != "http") return null
        val defaultPort = if (scheme == "https") 443 else 80
        val authority = uri.rawAuthority ?: return null
        val hostPort = authority.substringAfterLast('@', authority)
        if (hostPort.isBlank()) return null
        val parsed = parseHostPort(hostPort, scheme, defaultPort) ?: return null
        return GitAuthTarget(scheme, parsed.first, parsed.second)
    }

    /**
     * 是否在 HTTP(S) URL 中内嵌了用户名/密码/访问令牌。
     * 这类 URL 会被拒绝，避免凭据写入 .git/config、命令行输出或日志。
     */
    fun hasEmbeddedCredentials(raw: String): Boolean {
        val value = raw.trim()
        if (!SCHEME_URL.matches(value)) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return uri.rawUserInfo != null
    }

    fun usernameFromUrl(raw: String): String? {
        val value = raw.trim()
        if (!SCHEME_URL.matches(value)) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val rawUser = uri.rawUserInfo?.substringBefore(':')?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { URLDecoder.decode(rawUser, "UTF-8") }.getOrDefault(rawUser)
    }

    private fun parseHostPort(
        hostPort: String,
        scheme: String,
        defaultPort: Int,
    ): Pair<String, Int>? {
        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close <= 1) return null
            host = hostPort.substring(1, close)
            if (close + 1 < hostPort.length) {
                if (hostPort[close + 1] != ':') return null
                port = hostPort.substring(close + 2).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else {
                port = defaultPort
            }
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon >= 0 && hostPort.indexOf(':') == colon) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else {
                host = hostPort
                port = defaultPort
            }
        }
        val normalizedHost = host.trim().removeSuffix(".").lowercase(Locale.ROOT)
        if (normalizedHost.isEmpty()) return null
        // 简单的合法性检查，避免把空白/控制字符带入 askpass 宿主匹配。
        if (normalizedHost.any { it.isWhitespace() || it == '/' || it == '\\' }) return null
        return normalizedHost to port
    }

    suspend fun validate(raw: String, allowCleartext: Boolean): String? {
        val value = raw.trim()
        if (value.isEmpty()) return "Git 远程地址不能为空"
        if (value.any { it.isWhitespace() }) return "Git 远程地址不能包含空白字符"
        if (value.startsWith("-")) return "Git 远程地址不能以 - 开头"
        if (value.contains('\u0000')) return "Git 远程地址包含非法字符"
        if (hasEmbeddedCredentials(value)) {
            return "Git 远程地址不能包含内嵌的用户名、密码或 Token，请移除后通过 Git 鉴权窗口输入"
        }

        if (isLocalPath(value)) return null
        if (value.equals("file:", ignoreCase = true) || value.startsWith("file:", ignoreCase = true) && !value.startsWith("file://")) {
            return null
        }

        if (!SCHEME_URL.matches(value)) {
            if (SCP_LIKE.matches(value)) {
                return "暂不支持 SSH/SCP 形式的 Git 远程地址（当前仅内置 HTTPS、局域网 HTTP 和本地路径）：${sanitizeForMessage(value)}"
            }
            // 普通相对路径/目录名，按本地路径处理
            return null
        }

        val uri = try {
            URI(value)
        } catch (_: Exception) {
            return "Git 远程地址格式无效：${sanitizeForMessage(value)}"
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        return when (scheme) {
            "https" -> {
                if (uri.host.isNullOrBlank()) "HTTPS Git 远程地址缺少主机名" else null
            }
            "http" -> {
                val host = uri.host?.takeIf { it.isNotBlank() }
                    ?: return "HTTP Git 远程地址缺少主机名"
                if (!allowCleartext) {
                    return "检测到 HTTP 明文 Git 远程地址：请改用 HTTPS，或设置 allowCleartext=true 仅用于可信局域网/本机"
                }
                validatePrivateHttpHost(host)
            }
            "file" -> {
                val host = uri.host
                if (!host.isNullOrBlank() && !EndpointSecurityPolicy.isLocalHost(host)) {
                    "file:// Git 远程地址仅允许本机"
                } else if (uri.path.isNullOrBlank()) {
                    "file:// Git 远程地址缺少路径"
                } else {
                    null
                }
            }
            "ssh", "git", "ftp", "ftps" -> {
                "暂不支持 $scheme:// Git 远程协议（当前仅内置 HTTPS、局域网 HTTP 和本地路径）"
            }
            else -> "不支持的 Git 远程协议：$scheme"
        }
    }

    private suspend fun validatePrivateHttpHost(host: String): String? {
        val normalized = host.trim().removePrefix("[").removeSuffix("]")
        if (EndpointSecurityPolicy.isIpLiteralHost(normalized)) {
            return if (EndpointSecurityPolicy.isPrivateOrLocalHost(normalized)) {
                null
            } else {
                "HTTP 明文 Git 远程仅允许局域网或本机地址：$host 不是局域网地址"
            }
        }
        if (normalized.equals("localhost", ignoreCase = true)) return null
        val addresses = withContext(Dispatchers.IO) {
            runCatching { InetAddress.getAllByName(normalized).toList() }.getOrNull()
        }
        if (addresses.isNullOrEmpty()) return "无法解析 Git 远程主机：$host"
        if (addresses.any { !EndpointSecurityPolicy.isPrivateOrLocalAddress(it) }) {
            return "HTTP 明文 Git 远程仅允许解析到局域网或本机地址：$host"
        }
        return null
    }

    fun sanitizeForMessage(value: String): String {
        // 避免在错误信息中暴露 URL 内嵌的用户名/密码以及查询参数中的敏感信息
        val withoutSensitiveTail = value.trim()
            .substringBefore('#')
            .substringBefore('?')
            .take(400)
        return withoutSensitiveTail.replace(Regex("""://[^/@\s]+@"""), "://<credentials>@")
    }

}
