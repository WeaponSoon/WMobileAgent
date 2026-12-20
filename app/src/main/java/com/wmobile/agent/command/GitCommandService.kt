package com.wmobile.agent.command

import android.content.Context
import java.io.File

class GitCommandService(
    context: Context,
    private val taskManager: CommandTaskManager,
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
        val outcome = taskManager.execute(
            CommandTaskSpec(
                sessionId = "file-browser",
                toolName = "git",
                description = "手动 Git：${args.firstOrNull().orEmpty()}",
                executable = rt.executable,
                args = listOf("-c", "safe.directory=*") + args,
                environment = env,
                workingDir = workingDir,
                timeoutMs = timeoutMs,
                timeoutBehavior = TaskTimeoutBehavior.TERMINATE,
                outputLimitBytes = OUTPUT_LIMIT_BYTES,
                outputFormatter = ::formatCommandResultOutput,
            )
        )
        return when (outcome) {
            is CommandTaskOutcome.Failed -> Result(true, outcome.message)
            is CommandTaskOutcome.Backgrounded -> Result(true, "内部错误：手动 Git 操作不应转入后台")
            is CommandTaskOutcome.Completed -> formatResult(outcome.result)
        }
    }

    private fun formatResult(result: NativeProcessResult): Result {
        result.failureMessage?.let { return Result(true, it) }
        val combined = formatCommandResultOutput(result).trim()
        return when {
            result.timedOut -> Result(true, "Git 命令执行超时（${DEFAULT_TIMEOUT_MS} ms）\n$combined")
            result.outputLimitExceeded -> Result(true, "Git 输出超过限制，已终止\n$combined")
            result.exitCode != 0 -> Result(
                true,
                (if (combined.isBlank() || combined == "（无输出）") "Git 命令失败（exit=${result.exitCode}）" else "Git 命令失败（exit=${result.exitCode}）\n$combined"),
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
