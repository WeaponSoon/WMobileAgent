package com.wmobile.agent.browser

import com.wmobile.agent.domain.EndpointSecurityPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.URLDecoder
import java.util.Locale

/**
 * 桌面端无头浏览器与 web_fetch 的 URL 安全策略：
 * - 主文档与请求仅允许 https、本机 http（localhost / 127.0.0.0/8 / ::1）；
 * - file:// 仅允许当前工作区根目录内的普通文件（主文档与子资源都校验规范路径）；
 * - 子资源额外允许 data/blob/about，阻止 content/javascript/chrome 等协议；
 * - 不支持包含用户名或密码的 URL。
 */
object WebFetchRenderPolicy {
    private val IPV6_CHARS = Regex("^[0-9a-fA-F:.]+$")
    private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    fun schemeOf(url: String?): String? {
        val value = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val index = value.indexOf(':')
        if (index <= 0) return null
        val scheme = value.substring(0, index).lowercase(Locale.ROOT)
        return scheme.takeIf { it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.' } }
    }

    fun isHttpUrlAllowed(url: String?): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (raw.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
        val parsed = raw.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        if (parsed.isHttps) return true
        return EndpointSecurityPolicy.isLocalHost(parsed.host)
    }

    fun isHttpsOrLocalHttp(url: String?): Boolean = isHttpUrlAllowed(url)

    fun isSubresourceAllowed(url: String?, allowedFileRoot: String? = null): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return when (schemeOf(raw)) {
            "http", "https" -> isHttpUrlAllowed(raw)
            "data", "blob", "about" -> true
            "file" -> isWorkspaceFileAllowed(raw, allowedFileRoot)
            else -> false
        }
    }

    fun isMainFrameUrlAllowed(url: String?, allowedFileRoot: String? = null): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (raw.equals("about:blank", ignoreCase = true)) return true
        return when (schemeOf(raw)) {
            "http", "https" -> isHttpUrlAllowed(raw)
            "file" -> isWorkspaceFileAllowed(raw, allowedFileRoot)
            else -> false
        }
    }

    fun isWebSocketUrlAllowed(url: String?): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (raw.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
        return try {
            val uri = java.net.URI(raw)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (uri.rawUserInfo != null) return false
            val host = uri.host ?: return false
            when (scheme) {
                "wss" -> true
                "ws" -> EndpointSecurityPolicy.isLocalHost(host)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 将 file:// 地址解析为规范本地文件路径。支持：
     * - file:///absolute/path
     * - file://localhost/absolute/path
     * - file:/absolute/path
     * - 未编码空格与 UTF-8 百分号编码；拒绝远程主机名、相对路径、NUL 字节和非法转义。
     */
    fun resolveFileUrl(url: String?): File? {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!raw.startsWith("file:", ignoreCase = true)) return null
        var rest = raw.substring(5)
        if (rest.any { it == '\u0000' || it == '\r' || it == '\n' }) return null
        rest = rest.substringBefore('#').substringBefore('?')
        val pathPart: String
        if (rest.startsWith("//")) {
            val afterSlashes = rest.substring(2)
            val slash = afterSlashes.indexOf('/')
            val authority = if (slash >= 0) afterSlashes.substring(0, slash) else afterSlashes
            if (authority.isNotEmpty() && !authority.equals("localhost", ignoreCase = true)) return null
            pathPart = if (slash >= 0) afterSlashes.substring(slash) else "/"
        } else if (rest.startsWith("/")) {
            pathPart = rest
        } else {
            return null
        }
        if (pathPart.isEmpty() || !pathPart.startsWith("/")) return null
        val decoded = try {
            URLDecoder.decode(pathPart.replace("+", "%2B"), Charsets.UTF_8.name())
        } catch (_: Exception) {
            return null
        }
        if (decoded.isEmpty() || !decoded.startsWith("/") || decoded.any { it.code < 0x20 || it.code == 0x7F }) {
            return null
        }
        return try {
            File(decoded).canonicalFile
        } catch (_: Exception) {
            null
        }
    }

    fun isWithinRoot(file: File, root: File): Boolean {
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return false
        val filePath = canonicalFile.path
        val rootPath = canonicalRoot.path
        return filePath == rootPath || filePath.startsWith(rootPath + File.separator)
    }

    fun isWorkspaceFileAllowed(url: String?, allowedFileRoot: String?): Boolean {
        val rootRaw = allowedFileRoot?.takeIf { it.isNotBlank() } ?: return false
        val root = runCatching { File(rootRaw).canonicalFile }.getOrNull() ?: return false
        if (!root.isDirectory) return false
        val file = resolveFileUrl(url) ?: return false
        if (!file.exists() || !file.isFile) return false
        return isWithinRoot(file, root)
    }

    /** 返回 null 表示允许，否则返回中文拒绝原因。 */
    fun validateNavigationUrl(url: String?, allowedFileRoot: String?): String? {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return "URL 不能为空"
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return "URL 包含非法控制字符"
        return when (schemeOf(raw)) {
            "http", "https" -> {
                val parsed = raw.toHttpUrlOrNull()
                    ?: return "URL 不是合法的 http/https 地址"
                if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                    return "不支持包含用户名或密码的 URL"
                }
                if (!parsed.isHttps && !EndpointSecurityPolicy.isLocalHost(parsed.host)) {
                    return "仅支持 https:// 地址，或本机地址的 http://（当前主机：${parsed.host}）"
                }
                null
            }
            "file" -> when {
                allowedFileRoot.isNullOrBlank() -> "当前请求不允许访问 file:// 本地文件"
                resolveFileUrl(raw) == null -> "file:// 地址无效（必须是绝对路径）"
                !isWorkspaceFileAllowed(raw, allowedFileRoot) -> "file:// 文件不在当前工作区范围内或不存在"
                else -> null
            }
            null -> "URL 缺少协议（仅支持 http/https 或工作区内的 file://）"
            else -> "不支持的协议：${schemeOf(raw)}（仅支持 http/https 或工作区内的 file://）"
        }
    }

    /** 路由拦截器使用的请求判定。返回 null 表示允许。 */
    fun validateRequest(url: String?, allowedFileRoot: String?, isMainFrame: Boolean): String? {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return "请求 URL 为空"
        val scheme = schemeOf(raw) ?: return "请求 URL 无效"
        if (raw.equals("about:blank", ignoreCase = true)) return null
        return when (scheme) {
            "http", "https" -> if (isHttpUrlAllowed(raw)) {
                null
            } else {
                "已拦截不安全的 HTTP(S) 请求（仅允许 HTTPS 或本机 HTTP）：${trimUrl(raw)}"
            }
            "file" -> if (isWorkspaceFileAllowed(raw, allowedFileRoot)) {
                null
            } else {
                "已拦截工作区外或无效的本地文件：${trimUrl(raw)}"
            }
            "data", "blob" -> if (isMainFrame) {
                "已拦截 data/blob 主文档导航"
            } else {
                null
            }
            "about" -> null
            else -> "已拦截不支持的请求协议 $scheme：${trimUrl(raw)}"
        }
    }

    private fun trimUrl(url: String): String = if (url.length > 300) url.take(300) + "…" else url
}
