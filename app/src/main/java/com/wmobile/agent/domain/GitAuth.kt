package com.wmobile.agent.domain

/**
 * 一个需要 HTTP(S) 鉴权的 Git 远程站点。
 * 仅做协议 + 主机 + 端口的精确匹配，不做子域或通配符匹配。
 */
data class GitAuthTarget(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    val key: String
        get() = "${scheme.lowercase()}:${host.lowercase()}:$port"

    val isHttps: Boolean
        get() = scheme.equals("https", ignoreCase = true)

    val isHttp: Boolean
        get() = scheme.equals("http", ignoreCase = true)

    val displayOrigin: String
        get() {
            val normalizedScheme = scheme.lowercase()
            val normalizedHost = host.lowercase()
            val defaultPort = when (normalizedScheme) {
                "https" -> 443
                "http" -> 80
                else -> -1
            }
            val hostForDisplay = if (normalizedHost.contains(':') && !normalizedHost.startsWith("[")) {
                "[$normalizedHost]"
            } else {
                normalizedHost
            }
            return if (port == defaultPort) {
                "$normalizedScheme://$hostForDisplay"
            } else {
                "$normalizedScheme://$hostForDisplay:$port"
            }
        }
}

data class GitCredentialSecret(
    val username: String,
    val secret: String,
)

data class GitCredentialSummary(
    val id: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String,
    val allowAiAutoUse: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long? = null,
) {
    val target: GitAuthTarget
        get() = GitAuthTarget(scheme, host, port)

    val displayOrigin: String
        get() = target.displayOrigin
}

enum class GitAuthSource { MANUAL, AI_TOOL }

enum class GitAuthReason {
    MISSING_CREDENTIAL,
    CONFIRM_SAVED_CREDENTIAL,
    SAVED_CREDENTIAL_REJECTED,
}

enum class GitAuthScope {
    ONCE,
    SESSION,
    ALWAYS,
}

data class GitAuthRequest(
    val id: Long,
    val source: GitAuthSource,
    val reason: GitAuthReason,
    val target: GitAuthTarget,
    val remoteDisplay: String,
    val operationLabel: String,
    val repoPath: String?,
    val sessionId: String? = null,
    val existingCredential: GitCredentialSummary? = null,
    val usernameHint: String? = null,
    val failureMessage: String? = null,
    val providerHint: String? = null,
    val httpWarning: Boolean = target.isHttp,
    val allowRemember: Boolean = target.isHttps,
) {
    val sourceLabel: String
        get() = if (source == GitAuthSource.AI_TOOL) "AI 工具调用" else "手动 Git"
}

sealed interface GitAuthDecision {
    data object Cancelled : GitAuthDecision

    data class UseSaved(val scope: GitAuthScope) : GitAuthDecision

    data class Provided(
        val username: String,
        val secret: String,
        val remember: Boolean,
        val allowAiAutoUse: Boolean,
    ) : GitAuthDecision
}
