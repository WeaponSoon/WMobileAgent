package com.wmobile.agent.command

import com.wmobile.agent.domain.GitAuthTarget
import com.wmobile.agent.domain.GitRemotePolicy
import java.util.Locale

data class GitAuthDetection(
    val isAuthFailure: Boolean,
    val rejected: Boolean,
    val required: Boolean,
    val target: GitAuthTarget?,
    val remoteUrl: String?,
    val usernameHint: String?,
    val failureSummary: String?,
    val permissionDenied: Boolean,
)

object GitAuthFailureDetector {
    private val URL_REGEX = Regex("""https?://[^\s'"<>]+""", RegexOption.IGNORE_CASE)

    private val REQUIRED_PATTERNS = listOf(
        "could not read username",
        "could not read password",
        "terminal prompts disabled",
    )

    private val REJECTED_PATTERNS = listOf(
        "authentication failed",
        "invalid username or password",
        "http basic: access denied",
        "returned error: 401",
        "returned error: 403",
        "401 unauthorized",
        "403 forbidden",
        "support for password authentication was removed",
        "write access to repository not granted",
    )

    fun analyze(
        output: String,
        knownTargets: List<GitAuthTarget> = emptyList(),
    ): GitAuthDetection {
        val lower = output.lowercase(Locale.ROOT)
        val required = REQUIRED_PATTERNS.any { lower.contains(it) }
        val rejectedSignal = REJECTED_PATTERNS.any { lower.contains(it) }
        val rejected = rejectedSignal
        val isAuthFailure = required || rejectedSignal
        if (!isAuthFailure) {
            return GitAuthDetection(
                isAuthFailure = false,
                rejected = false,
                required = false,
                target = null,
                remoteUrl = null,
                usernameHint = null,
                failureSummary = null,
                permissionDenied = false,
            )
        }

        val (rawUrl, target) = extractRemote(output, knownTargets)
        val usernameHint = rawUrl?.let { GitRemotePolicy.usernameFromUrl(it) }
        val permissionDenied = lower.contains("returned error: 403") ||
            lower.contains("403 forbidden") ||
            lower.contains("permission to ") && lower.contains("denied") ||
            lower.contains("write access to repository not granted") ||
            lower.contains("permission denied")
        return GitAuthDetection(
            isAuthFailure = true,
            rejected = rejected,
            required = required && !rejectedSignal,
            target = target,
            remoteUrl = rawUrl,
            usernameHint = usernameHint,
            failureSummary = extractFailureSummary(output),
            permissionDenied = permissionDenied,
        )
    }

    private fun extractRemote(
        output: String,
        knownTargets: List<GitAuthTarget>,
    ): Pair<String?, GitAuthTarget?> {
        val urls = URL_REGEX.findAll(output)
            .map { match ->
                match.value.trimEnd('.', ',', ';', ')', ']', '}')
            }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .toList()
        for (url in urls) {
            val target = GitRemotePolicy.authTarget(url)
            if (target != null) return url to target
        }
        val known = knownTargets.singleOrNull()
        return null to known
    }

    private fun extractFailureSummary(output: String): String? {
        val lines = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { line ->
                val lower = line.lowercase(Locale.ROOT)
                lower.contains("fatal:") ||
                    lower.contains("remote:") ||
                    lower.contains("error:") ||
                    lower.contains("authentication") ||
                    lower.contains("permission") ||
                    lower.contains("denied") ||
                    lower.contains("url returned error")
            }
            .toList()
            .takeLast(2)
        if (lines.isEmpty()) return null
        val joined = lines.joinToString("\n")
        val redactedUrls = URL_REGEX.replace(joined) { match ->
            GitRemotePolicy.sanitizeForMessage(match.value)
        }
        return redactedUrls
            .replace(Regex("""//[^/@\s]+@"""), "//<credentials>@")
            .take(400)
    }

    fun providerHint(target: GitAuthTarget?): String? {
        val host = target?.host?.lowercase(Locale.ROOT) ?: return null
        return when {
            host == "github.com" -> (
                "GitHub 提示：密码处请填写 Personal Access Token，不要填 GitHub 登录密码。" +
                    "Classic PAT 通常需要 repo 权限；Fine-grained PAT 需要目标仓库的 Contents Read and write 权限；" +
                    "组织仓库如果启用了 SAML SSO，还需要授权该令牌。"
                )
            host.endsWith(".github.com") || host.startsWith("github.") -> (
                "GitHub Enterprise 提示：请使用 Personal Access Token；检查令牌权限以及组织 SSO 授权。"
            )
            else -> "提示：请优先使用网站提供的访问令牌或应用专用密码，不建议填写账号主密码。"
        }
    }

    fun failureHint(
        target: GitAuthTarget?,
        detection: GitAuthDetection?,
        allowCleartext: Boolean,
    ): String? {
        val parts = mutableListOf<String>()
        if (detection?.permissionDenied == true) {
            parts += "服务器返回 403：可能是令牌权限不足、SAML SSO 未授权、账号没有仓库写权限或分支受保护。"
        } else if (detection?.rejected == true) {
            parts += "远程仓库拒绝了当前凭据，请检查用户名/访问令牌是否正确，以及令牌是否已过期或被撤销。"
        }
        val githubHost = target?.host?.lowercase(Locale.ROOT)
        if (githubHost == "github.com") {
            parts += "GitHub 密码处应填写 Personal Access Token；Classic PAT 需要 repo 权限，Fine-grained PAT 需要 Contents Read and write。"
            if (detection?.permissionDenied == true) {
                parts += "如果组织启用了 SAML SSO，还需要在 GitHub 授权该令牌。"
            }
        } else if (target != null && target.isHttp) {
            parts += "当前使用明文 HTTP，凭据将以明文传输，仅建议用于可信局域网或本机。"
        }
        if (target != null && target.isHttp && !allowCleartext) {
            parts += "当前操作未允许 HTTP 明文 Git 连接。"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    fun redactSecrets(text: String, secrets: Collection<String>): String {
        if (text.isEmpty()) return text
        var result = text
        for (secret in secrets) {
            if (secret.isNotEmpty()) {
                result = result.replace(secret, "***")
            }
        }
        // 防止任何意外回显的 Authorization 头或 URL 内嵌凭据泄露
        result = result.replace(Regex("""(?i)(Authorization:\s*)[^\r\n]+""")) { match ->
            "${match.groupValues[1]}***"
        }
        result = result.replace(Regex("""(?i)(https?://)[^/@\s]+@""")) { match ->
            "${match.groupValues[1]}<credentials>@"
        }
        return result
    }
}
