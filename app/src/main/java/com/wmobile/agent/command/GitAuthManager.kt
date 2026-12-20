package com.wmobile.agent.command

import android.content.Context
import android.system.Os
import com.wmobile.agent.data.GitCredentialStore
import com.wmobile.agent.domain.GitAuthDecision
import com.wmobile.agent.domain.GitAuthReason
import com.wmobile.agent.domain.GitAuthRequest
import com.wmobile.agent.domain.GitAuthScope
import com.wmobile.agent.domain.GitAuthSource
import com.wmobile.agent.domain.GitAuthTarget
import com.wmobile.agent.domain.GitCredentialSecret
import com.wmobile.agent.domain.GitCredentialSummary
import com.wmobile.agent.domain.GitRemotePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class GitCaller(
    val source: GitAuthSource,
    val sessionId: String? = null,
)

class AskpassSession internal constructor(
    val extraEnv: Map<String, String>,
    val sensitiveValues: List<String>,
    private val file: File?,
) {
    private val handedOff = AtomicBoolean(false)
    private val cleaned = AtomicBoolean(false)

    fun handOff(): () -> Unit {
        handedOff.set(true)
        return ::cleanup
    }

    fun cleanupIfNotHandedOff() {
        if (!handedOff.get()) cleanup()
    }

    fun cleanup() {
        if (!cleaned.compareAndSet(false, true)) return
        val target = file ?: return
        runCatching {
            if (target.isFile) {
                val length = target.length().toInt().coerceIn(0, MAX_SCRUB_BYTES)
                if (length > 0) {
                    RandomAccessFile(target, "rw").use { raf ->
                        raf.seek(0)
                        raf.write(ByteArray(length))
                        raf.fd.sync()
                    }
                }
                target.delete()
            }
        }
    }

    private companion object {
        const val MAX_SCRUB_BYTES = 1024 * 1024
    }
}

data class GitAuthAttempt<T>(
    val value: T,
    val output: String,
    val failed: Boolean,
    val skipAuthInspection: Boolean = false,
)

data class GitAuthRunResult<T>(
    val value: T,
    val cancelled: Boolean = false,
    val cancelledTarget: GitAuthTarget? = null,
    val authFailedTarget: GitAuthTarget? = null,
    val failureHint: String? = null,
    val sensitiveValues: List<String> = emptyList(),
)

class GitAuthManager(
    context: Context,
    private val store: GitCredentialStore,
) {
    private val runtime = NativeRuntime.get(context.applicationContext)
    private val lock = Any()
    private val waiters = mutableMapOf<Long, CompletableDeferred<GitAuthDecision>>()
    private val sessionTrust = mutableSetOf<String>()
    private var requestCounter = 0L

    private val _pendingRequests = MutableStateFlow<List<GitAuthRequest>>(emptyList())
    val pendingRequests: StateFlow<List<GitAuthRequest>> = _pendingRequests.asStateFlow()

    val credentials: StateFlow<List<GitCredentialSummary>> = store.credentials

    fun submitDecision(requestId: Long, decision: GitAuthDecision): Boolean {
        val waiter: CompletableDeferred<GitAuthDecision>
        synchronized(lock) {
            waiter = waiters.remove(requestId) ?: return false
            _pendingRequests.value = _pendingRequests.value.filterNot { it.id == requestId }
        }
        waiter.complete(decision)
        return true
    }

    fun cancelRequest(requestId: Long): Boolean = submitDecision(requestId, GitAuthDecision.Cancelled)

    fun deleteCredential(id: String) = store.delete(id)

    fun clearAllCredentials() = store.clearAll()

    fun setAllowAiAutoUse(id: String, allow: Boolean) = store.setAllowAiAutoUse(id, allow)

    fun updateCredential(
        id: String,
        username: String,
        newSecret: String?,
        allowAiAutoUse: Boolean? = null,
    ): GitCredentialSummary = store.updateCredential(id, username, newSecret, allowAiAutoUse)

    fun createAskpassSession(
        credentials: Map<GitAuthTarget, GitCredentialSecret>,
    ): AskpassSession {
        if (credentials.isEmpty()) {
            return AskpassSession(emptyMap(), emptyList(), null)
        }
        val helper = runtime.askpassHelper
        if (!helper.isFile) {
            throw IllegalStateException("Git 凭据助手缺失：${helper.absolutePath}")
        }
        val dir = File(runtime.rootDir, "tmp").apply { mkdirs() }
        val file = File(dir, "${NativeRuntime.GIT_ASKPASS_PREFIX}${UUID.randomUUID()}.cred")
        val body = buildString {
            appendLine("WMGIT1")
            for ((target, credential) in credentials) {
                validateAskpassField("主机", target.host)
                validateAskpassField("用户名", credential.username)
                validateAskpassField("密码/访问令牌", credential.secret)
                appendLine("entry")
                appendLine("scheme=${target.scheme.lowercase(Locale.ROOT)}")
                appendLine("host=${target.host.lowercase(Locale.ROOT)}")
                appendLine("port=${target.port}")
                appendLine("username=${credential.username}")
                appendLine("password=${credential.secret}")
                appendLine("end")
            }
        }
        file.writeText(body, Charsets.UTF_8)
        runCatching { Os.chmod(file.absolutePath, 384) }
        val env = mapOf(
            "GIT_ASKPASS" to helper.absolutePath,
            "WMOBILE_GIT_ASKPASS_FILE" to file.absolutePath,
            "GIT_TERMINAL_PROMPT" to "0",
        )
        val sensitive = credentials.values.map { it.secret }.filter { it.isNotEmpty() }.distinct()
        return AskpassSession(env, sensitive, file)
    }

    /**
     * 执行一次 Git 操作，并在需要时暂停等待用户输入凭据。
     *
     * 约束：
     * - 已保存且被允许的凭据会预先注入；
     * - 手动操作对已保存凭据自动重试；
     * - AI 使用已保存凭据前，如果没有“始终允许”，会先请求用户确认；
     * - 用户手动提供的新凭据每个站点最多尝试一次，失败后不再循环弹窗。
     */
    suspend fun <T> runWithAuth(
        caller: GitCaller,
        operationLabel: String,
        repoDisplayPath: String?,
        knownTargets: List<GitAuthTarget>,
        knownRemoteUrls: Map<GitAuthTarget, String> = emptyMap(),
        allowCleartext: Boolean,
        runAttempt: suspend (AskpassSession) -> GitAuthAttempt<T>,
    ): GitAuthRunResult<T> {
        val credentials = LinkedHashMap<GitAuthTarget, GitCredentialSecret>()
        val initialTargets = knownTargets.distinctBy { it.key }
        for (target in initialTargets) {
            val summary = store.findForTarget(target) ?: continue
            if (caller.source == GitAuthSource.AI_TOOL && !isAiAllowed(caller, target, summary)) continue
            val secret = runCatching { store.decrypt(summary) }.getOrNull() ?: continue
            credentials[target] = secret
            store.markUsed(summary.id)
        }

        val sensitiveValues = mutableListOf<String>()
        val interactiveTargetKeys = mutableSetOf<String>()
        var attempts = 0

        while (true) {
            val session = createAskpassSession(credentials)
            sensitiveValues += session.sensitiveValues
            val attempt = try {
                runAttempt(session)
            } catch (t: Throwable) {
                session.cleanupIfNotHandedOff()
                throw t
            } finally {
                session.cleanupIfNotHandedOff()
            }

            if (!attempt.failed || attempt.skipAuthInspection) {
                return GitAuthRunResult(
                    value = attempt.value,
                    sensitiveValues = sensitiveValues.distinct(),
                )
            }

            val redactedOutput = GitAuthFailureDetector.redactSecrets(attempt.output, session.sensitiveValues)
            val detection = GitAuthFailureDetector.analyze(redactedOutput, initialTargets)
            if (!detection.isAuthFailure) {
                return GitAuthRunResult(
                    value = attempt.value,
                    sensitiveValues = sensitiveValues.distinct(),
                )
            }

            val target = detection.target ?: initialTargets.singleOrNull() ?: credentials.keys.singleOrNull()
            if (target == null) {
                return GitAuthRunResult(
                    value = attempt.value,
                    failureHint = GitAuthFailureDetector.failureHint(null, detection, allowCleartext),
                    sensitiveValues = sensitiveValues.distinct(),
                )
            }

            val cleartextError = cleartextError(target, allowCleartext)
            if (cleartextError != null) {
                return GitAuthRunResult(
                    value = attempt.value,
                    authFailedTarget = target,
                    failureHint = cleartextError,
                    sensitiveValues = sensitiveValues.distinct(),
                )
            }

            if (target.key in interactiveTargetKeys || attempts >= MAX_AUTH_ATTEMPTS) {
                return GitAuthRunResult(
                    value = attempt.value,
                    authFailedTarget = target,
                    failureHint = GitAuthFailureDetector.failureHint(target, detection, allowCleartext),
                    sensitiveValues = sensitiveValues.distinct(),
                )
            }

            val supplied = credentials[target]
            val lookup = findCredential(target, detection.usernameHint ?: supplied?.username)
            val remoteDisplay = remoteDisplayFor(target, knownRemoteUrls, detection.remoteUrl)

            if (supplied == null) {
                // 手动 Git：发现已保存凭据后静默重试一次，不打扰用户。
                if (caller.source == GitAuthSource.MANUAL && lookup != null) {
                    val secret = runCatching { store.decrypt(lookup) }.getOrNull()
                    if (secret != null) {
                        credentials[target] = secret
                        store.markUsed(lookup.id)
                        attempts++
                        continue
                    }
                    val request = createRequest(
                        caller = caller,
                        reason = GitAuthReason.SAVED_CREDENTIAL_REJECTED,
                        target = target,
                        remoteDisplay = remoteDisplay,
                        operationLabel = operationLabel,
                        repoDisplayPath = repoDisplayPath,
                        existing = lookup,
                        usernameHint = lookup.username,
                        failureMessage = "已保存的凭据无法解密，请重新输入访问令牌。",
                        detection = detection,
                        allowCleartext = allowCleartext,
                    )
                    val decision = awaitDecision(request)
                    val resolved = resolveDecision(request, decision, caller)
                        ?: return cancelledResult(attempt.value, target, sensitiveValues)
                    credentials[target] = resolved
                    interactiveTargetKeys += target.key
                    attempts++
                    continue
                }

                // AI：已有保存凭据但未授权给 AI 使用时，先确认是否使用。
                if (caller.source == GitAuthSource.AI_TOOL && lookup != null) {
                    if (!isAiAllowed(caller, target, lookup)) {
                        val savedSecret = runCatching { store.decrypt(lookup) }.getOrNull()
                        if (savedSecret != null) {
                            val request = createRequest(
                                caller = caller,
                                reason = GitAuthReason.CONFIRM_SAVED_CREDENTIAL,
                                target = target,
                                remoteDisplay = remoteDisplay,
                                operationLabel = operationLabel,
                                repoDisplayPath = repoDisplayPath,
                                existing = lookup,
                                usernameHint = lookup.username,
                                failureMessage = null,
                                detection = detection,
                                allowCleartext = allowCleartext,
                            )
                            val decision = awaitDecision(request)
                            val resolved = resolveDecision(request, decision, caller)
                                ?: return cancelledResult(attempt.value, target, sensitiveValues)
                            credentials[target] = resolved
                            attempts++
                            continue
                        }
                    } else {
                        // 理论上已在预加载阶段注入；若因用户名提示变化走到这里，尝试静默使用。
                        val savedSecret = runCatching { store.decrypt(lookup) }.getOrNull()
                        if (savedSecret != null) {
                            credentials[target] = savedSecret
                            store.markUsed(lookup.id)
                            attempts++
                            continue
                        }
                    }
                    // 已保存凭据无法解密：要求用户重新输入并更新该记录。
                    val request = createRequest(
                        caller = caller,
                        reason = GitAuthReason.SAVED_CREDENTIAL_REJECTED,
                        target = target,
                        remoteDisplay = remoteDisplay,
                        operationLabel = operationLabel,
                        repoDisplayPath = repoDisplayPath,
                        existing = lookup,
                        usernameHint = lookup.username,
                        failureMessage = "已保存的凭据无法解密，请重新输入访问令牌。",
                        detection = detection,
                        allowCleartext = allowCleartext,
                    )
                    val decision = awaitDecision(request)
                    val resolved = resolveDecision(request, decision, caller)
                        ?: return cancelledResult(attempt.value, target, sensitiveValues)
                    credentials[target] = resolved
                    interactiveTargetKeys += target.key
                    attempts++
                    continue
                }

                val request = createRequest(
                    caller = caller,
                    reason = GitAuthReason.MISSING_CREDENTIAL,
                    target = target,
                    remoteDisplay = remoteDisplay,
                    operationLabel = operationLabel,
                    repoDisplayPath = repoDisplayPath,
                    existing = null,
                    usernameHint = detection.usernameHint ?: lookup?.username,
                    failureMessage = null,
                    detection = detection,
                    allowCleartext = allowCleartext,
                )
                val decision = awaitDecision(request)
                val resolved = resolveDecision(request, decision, caller)
                    ?: return cancelledResult(attempt.value, target, sensitiveValues)
                credentials[target] = resolved
                interactiveTargetKeys += target.key
                attempts++
                continue
            }

            // 已经提供了凭据但仍被拒绝：最多让用户更新一次。
            val existingForUpdate = lookup ?: findCredential(target, supplied.username)
            val request = createRequest(
                caller = caller,
                reason = if (existingForUpdate != null) {
                    GitAuthReason.SAVED_CREDENTIAL_REJECTED
                } else {
                    GitAuthReason.MISSING_CREDENTIAL
                },
                target = target,
                remoteDisplay = remoteDisplay,
                operationLabel = operationLabel,
                repoDisplayPath = repoDisplayPath,
                existing = existingForUpdate,
                usernameHint = supplied.username,
                failureMessage = detection.failureSummary,
                detection = detection,
                allowCleartext = allowCleartext,
            )
            val decision = awaitDecision(request)
            val resolved = resolveDecision(request, decision, caller)
                ?: return cancelledResult(attempt.value, target, sensitiveValues)
            credentials[target] = resolved
            interactiveTargetKeys += target.key
            attempts++
        }
    }

    private suspend fun cleartextError(target: GitAuthTarget, allowCleartext: Boolean): String? {
        if (!target.isHttp) return null
        val error = GitRemotePolicy.validate(target.displayOrigin + "/", allowCleartext)
        return if (error != null) "Git 远程地址未通过安全策略：$error" else null
    }

    private fun findCredential(target: GitAuthTarget, username: String?): GitCredentialSummary? {
        return store.findForTarget(target, username)
            ?: if (!username.isNullOrBlank()) store.findForTarget(target, null) else null
    }

    private fun isAiAllowed(
        caller: GitCaller,
        target: GitAuthTarget,
        summary: GitCredentialSummary,
    ): Boolean {
        if (caller.source != GitAuthSource.AI_TOOL) return true
        if (summary.allowAiAutoUse) return true
        val sessionId = caller.sessionId ?: return false
        return synchronized(lock) {
            "${sessionId}|${target.key}" in sessionTrust
        }
    }

    private fun addSessionTrust(sessionId: String?, target: GitAuthTarget) {
        if (sessionId.isNullOrBlank()) return
        synchronized(lock) {
            sessionTrust.add("${sessionId}|${target.key}")
        }
    }

    private fun remoteDisplayFor(
        target: GitAuthTarget,
        knownRemoteUrls: Map<GitAuthTarget, String>,
        detectionUrl: String?,
    ): String {
        val raw = knownRemoteUrls[target] ?: detectionUrl
        return raw?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { GitRemotePolicy.sanitizeForMessage(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: target.displayOrigin
    }

    private fun createRequest(
        caller: GitCaller,
        reason: GitAuthReason,
        target: GitAuthTarget,
        remoteDisplay: String,
        operationLabel: String,
        repoDisplayPath: String?,
        existing: GitCredentialSummary?,
        usernameHint: String?,
        failureMessage: String?,
        detection: GitAuthDetection,
        allowCleartext: Boolean,
    ): GitAuthRequest {
        val id = synchronized(lock) { ++requestCounter }
        return GitAuthRequest(
            id = id,
            source = caller.source,
            reason = reason,
            target = target,
            remoteDisplay = remoteDisplay,
            operationLabel = operationLabel.take(200).ifBlank { "git" },
            repoPath = repoDisplayPath,
            sessionId = caller.sessionId,
            existingCredential = existing,
            usernameHint = usernameHint ?: existing?.username,
            failureMessage = if (reason == GitAuthReason.SAVED_CREDENTIAL_REJECTED) {
                (failureMessage ?: detection.failureSummary)?.take(400)
            } else {
                null
            },
            providerHint = GitAuthFailureDetector.providerHint(target),
            httpWarning = target.isHttp,
            allowRemember = target.isHttps,
        )
    }

    private suspend fun awaitDecision(request: GitAuthRequest): GitAuthDecision {
        val deferred = CompletableDeferred<GitAuthDecision>()
        synchronized(lock) {
            waiters[request.id] = deferred
            _pendingRequests.value = _pendingRequests.value + request
        }
        return try {
            withTimeoutOrNull(GIT_AUTH_WAIT_TIMEOUT_MS) { deferred.await() }
                ?: GitAuthDecision.Cancelled
        } catch (e: CancellationException) {
            throw e
        } finally {
            synchronized(lock) {
                waiters.remove(request.id)
                _pendingRequests.value = _pendingRequests.value.filterNot { it.id == request.id }
            }
        }
    }

    private fun resolveDecision(
        request: GitAuthRequest,
        decision: GitAuthDecision,
        caller: GitCaller,
    ): GitCredentialSecret? {
        return when (decision) {
            GitAuthDecision.Cancelled -> null
            is GitAuthDecision.UseSaved -> {
                val existing = request.existingCredential ?: return null
                if (request.reason != GitAuthReason.CONFIRM_SAVED_CREDENTIAL) return null
                if (decision.scope == GitAuthScope.ALWAYS) {
                    store.setAllowAiAutoUse(existing.id, true)
                } else if (decision.scope == GitAuthScope.SESSION) {
                    addSessionTrust(caller.sessionId, request.target)
                }
                val summary = store.credentials.value.firstOrNull { it.id == existing.id } ?: existing
                val secret = runCatching { store.decrypt(summary) }.getOrNull() ?: return null
                store.markUsed(existing.id)
                secret
            }

            is GitAuthDecision.Provided -> {
                val username = decision.username.trim()
                val secret = decision.secret.trim()
                if (username.isEmpty() || secret.isEmpty()) return null
                val existing = request.existingCredential
                val forcedUpdate = request.reason == GitAuthReason.SAVED_CREDENTIAL_REJECTED && existing != null
                val shouldSave = request.allowRemember && (decision.remember || forcedUpdate)
                val allowAi = if (caller.source == GitAuthSource.AI_TOOL) {
                    decision.allowAiAutoUse
                } else {
                    existing?.allowAiAutoUse == true
                }
                if (shouldSave && request.allowRemember) {
                    val saved = store.save(
                        target = request.target,
                        username = username,
                        secret = secret,
                        allowAiAutoUse = allowAi,
                        existingId = existing?.id,
                    )
                    store.markUsed(saved.id)
                }
                GitCredentialSecret(username, secret)
            }
        }
    }

    private fun <T> cancelledResult(
        value: T,
        target: GitAuthTarget,
        sensitive: List<String>,
    ): GitAuthRunResult<T> {
        return GitAuthRunResult(
            value = value,
            cancelled = true,
            cancelledTarget = target,
            sensitiveValues = sensitive.distinct(),
        )
    }

    private fun validateAskpassField(label: String, raw: String) {
        if (raw.isEmpty()) throw IllegalArgumentException("$label 不能为空")
        if (raw.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            throw IllegalArgumentException("$label 不能包含换行或控制字符")
        }
    }

    companion object {
        const val GIT_AUTH_WAIT_TIMEOUT_MS = 10 * 60 * 1000L
        private const val MAX_AUTH_ATTEMPTS = 6
    }
}
