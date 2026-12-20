package com.wmobile.agent.command

import android.content.Context
import com.wmobile.agent.domain.GitAuthSource
import com.wmobile.agent.domain.GitRemotePolicy
import java.io.File

class GitCommandService(
    context: Context,
    private val taskManager: CommandTaskManager,
    private val authManager: GitAuthManager,
) {
    private val runtime = NativeRuntime.get(context.applicationContext)

    data class Result(
        val isError: Boolean,
        val output: String,
    )

    suspend fun execute(
        args: List<String>,
        workingDir: File,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Result {
        if (!workingDir.isDirectory) {
            return Result(true, "工作目录不存在：${workingDir.absolutePath}")
        }
        GitAuthPolicy.validateArgs(args)?.let { error ->
            return Result(true, error)
        }
        GitAuthPolicy.validateUrls(args, allowCleartext = true)?.let { error ->
            return Result(true, error)
        }
        val knownTargets = GitAuthPolicy.extractTargets(args)
        val knownRemoteUrls = GitAuthPolicy.extractUrls(args).mapNotNull { url ->
            GitRemotePolicy.authTarget(url)?.let { target -> target to url }
        }.toMap()
        val operationLabel = buildOperationLabel(args)
        val authResult = authManager.runWithAuth(
            caller = GitCaller(GitAuthSource.MANUAL),
            operationLabel = operationLabel,
            repoDisplayPath = workingDir.absolutePath,
            knownTargets = knownTargets,
            knownRemoteUrls = knownRemoteUrls,
            allowCleartext = true,
        ) { session ->
            val outcome = executeOnce(args, workingDir, timeoutMs, session)
            val rawOutput = when (outcome) {
                is CommandTaskOutcome.Completed -> rawResultOutput(outcome.result)
                is CommandTaskOutcome.Failed -> outcome.message
                is CommandTaskOutcome.Backgrounded -> outcome.partialOutput
            }
            GitAuthAttempt(
                value = outcome,
                output = rawOutput,
                failed = outcome is CommandTaskOutcome.Completed && !outcome.result.succeeded,
                skipAuthInspection = outcome !is CommandTaskOutcome.Completed,
            )
        }
        if (authResult.cancelled) {
            val origin = authResult.cancelledTarget?.displayOrigin
            val suffix = if (origin != null) "（$origin）" else ""
            return Result(true, "Git 身份验证已取消或等待超时$suffix：未提供凭据")
        }
        val formatted = when (val outcome = authResult.value) {
            is CommandTaskOutcome.Failed -> Result(true, outcome.message)
            is CommandTaskOutcome.Backgrounded -> Result(true, "内部错误：手动 Git 操作不应转入后台")
            is CommandTaskOutcome.Completed -> formatResult(outcome.result, timeoutMs)
        }
        val sanitized = GitAuthFailureDetector.redactSecrets(formatted.output, authResult.sensitiveValues)
        val finalOutput = if (authResult.failureHint != null && formatted.isError) {
            "$sanitized\n${authResult.failureHint}"
        } else {
            sanitized
        }
        return formatted.copy(output = finalOutput)
    }

    private suspend fun executeOnce(
        args: List<String>,
        workingDir: File,
        timeoutMs: Long,
        session: AskpassSession,
    ): CommandTaskOutcome {
        val rt = runtime.gitRuntime()
        val env = HashMap<String, String>(rt.environment)
        env.putAll(
            mapOf(
                "GIT_AUTHOR_NAME" to DEFAULT_AUTHOR,
                "GIT_AUTHOR_EMAIL" to DEFAULT_EMAIL,
                "GIT_COMMITTER_NAME" to DEFAULT_AUTHOR,
                "GIT_COMMITTER_EMAIL" to DEFAULT_EMAIL,
                "GIT_EDITOR" to "true",
                "GIT_SEQUENCE_EDITOR" to "true",
            )
        )
        env.putAll(session.extraEnv)
        val cleanup = session.handOff()
        return try {
            taskManager.execute(
                CommandTaskSpec(
                    sessionId = "file-browser",
                    toolName = "git",
                    description = "手动 Git：${args.firstOrNull().orEmpty()}",
                    executable = rt.executable,
                    args = listOf("-c", "safe.directory=*", "-c", "credential.helper=") + args,
                    environment = env,
                    workingDir = workingDir,
                    timeoutMs = timeoutMs,
                    timeoutBehavior = TaskTimeoutBehavior.TERMINATE,
                    outputLimitBytes = OUTPUT_LIMIT_BYTES,
                    outputFormatter = ::formatCommandResultOutput,
                    onFinished = cleanup,
                )
            )
        } catch (t: Throwable) {
            cleanup()
            throw t
        }
    }

    private fun buildOperationLabel(args: List<String>): String {
        if (args.isEmpty()) return "git"
        val visible = args.joinToString(" ")
        return if (visible.length > 200) visible.take(197) + "..." else visible
    }

    private fun rawResultOutput(result: NativeProcessResult): String = buildString {
        result.failureMessage?.takeIf { it.isNotBlank() }?.let { appendLine("失败：$it") }
        if (result.stdout.isNotBlank()) appendLine(result.stdout)
        if (result.stderr.isNotBlank()) appendLine(result.stderr)
        if (result.timedOut) appendLine("timed out")
    }

    private fun formatResult(result: NativeProcessResult, timeoutMs: Long): Result {
        result.failureMessage?.let { return Result(true, it) }
        val combined = formatCommandResultOutput(result).trim()
        return when {
            result.timedOut -> Result(true, "Git 命令执行超时（${timeoutMs} ms）\n$combined")
            result.outputLimitExceeded -> Result(true, "Git 输出超过限制，已终止\n$combined")
            result.exitCode != 0 -> Result(
                true,
                if (combined.isBlank() || combined == "（无输出）") {
                    "Git 命令失败（exit=${result.exitCode}）"
                } else {
                    "Git 命令失败（exit=${result.exitCode}）\n$combined"
                },
            )
            combined.isBlank() || combined == "（无输出）" -> Result(false, "操作完成（无输出）")
            else -> Result(false, combined)
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val OUTPUT_LIMIT_BYTES = 2 * 1024 * 1024
        const val DEFAULT_AUTHOR = "WMobile Agent"
        const val DEFAULT_EMAIL = "agent@wmobile.local"
    }
}
