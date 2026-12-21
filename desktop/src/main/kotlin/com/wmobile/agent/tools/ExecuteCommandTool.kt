package com.wmobile.agent.tools

import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.command.CommandTaskOutcome
import com.wmobile.agent.command.CommandTaskSpec
import com.wmobile.agent.command.NativeProcessResult
import com.wmobile.agent.command.TaskTimeoutBehavior
import com.wmobile.agent.command.formatCommandResultOutput
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 桌面端统一的命令执行工具：直接通过 /bin/zsh 执行任意命令/b脚本，
 * Python、Git、编译、测试、构建等全部直接走此工具，不再单独包装 python_exec / git 工具。
 */
class ExecuteCommandTool(
    private val taskManager: CommandTaskManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "execute_command",
        description = "在本机直接执行 shell 命令（/bin/zsh -lc），这是唯一的命令执行工具：" +
            "python3、git、brew、node、npm、xcodebuild、curl 等命令都直接通过本工具运行，不再有单独的 Python 或 Git 工具。" +
            "工作目录默认为工作区根目录，可用 cwd 指定相对工作区路径或任意本机绝对路径。" +
            "以当前用户权限运行（可访问工作区外文件与网络），非交互式执行。" +
            "返回退出码、耗时以及 stdout/stderr（过长时截断）。" +
            "timeoutSeconds 默认 $DEFAULT_TIMEOUT_SECONDS 秒（范围 $MIN_TIMEOUT_SECONDS～$MAX_TIMEOUT_SECONDS）；" +
            "onTimeout=terminate（默认）会在超时后终止整个进程树，" +
            "onTimeout=background 会在超时后转入后台继续执行并返回任务ID。" +
            "background=true 会立即在后台运行并返回任务ID，" +
            "后台任务可用 background_task_wait / background_task_output / background_task_kill 操作，" +
            "完成后系统会自动向当前会话插入消息通知结果。" +
            "stdin 可选，用于向命令标准输入写入文本；需要管道/重定向请直接写在 command 中。",
        parameters = objectSchema(
            properties = mapOf(
                "command" to stringSchema("要执行的 shell 命令（由 /bin/zsh -lc 执行，支持管道、重定向、变量、脚本等）"),
                "cwd" to stringSchema("工作目录：省略时使用工作区根目录；相对路径相对于工作区根目录；也支持任意本机绝对路径"),
                "stdin" to stringSchema("可选：写入命令标准输入（stdin）的文本"),
                "timeoutSeconds" to integerSchema(
                    "超时时间（秒），默认 $DEFAULT_TIMEOUT_SECONDS，范围 $MIN_TIMEOUT_SECONDS～$MAX_TIMEOUT_SECONDS",
                    minimum = MIN_TIMEOUT_SECONDS,
                    maximum = MAX_TIMEOUT_SECONDS,
                ),
                "onTimeout" to stringEnumSchema(
                    "超时行为：terminate 终止进程树（默认）；background 转入后台继续执行并立即返回任务ID",
                    listOf("terminate", "background"),
                ),
                "background" to booleanSchema(
                    "是否立即在后台运行，默认 false。为 true 时忽略 timeoutSeconds/onTimeout，任务会持续运行直到结束或被终止",
                ),
            ),
            required = listOf("command"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val command = arguments.requireString("command").trim()
        if (command.isEmpty()) throw IllegalArgumentException("参数 command 不能为空")
        val timeoutSeconds = arguments.optionalInt("timeoutSeconds") ?: DEFAULT_TIMEOUT_SECONDS
        if (timeoutSeconds !in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) {
            throw IllegalArgumentException(
                "timeoutSeconds 必须在 $MIN_TIMEOUT_SECONDS～$MAX_TIMEOUT_SECONDS 之间（当前 $timeoutSeconds）",
            )
        }
        val timeoutBehavior = TaskTimeoutBehavior.parse(arguments.optionalString("onTimeout"))
        val background = arguments.optionalBoolean("background") ?: false
        val stdin = arguments.optionalString("stdin")?.toByteArray(Charsets.UTF_8)

        val workingDir = resolveWorkingDir(arguments.optionalString("cwd"), context)
        val environment = buildEnvironment(context)
        val spec = CommandTaskSpec(
            sessionId = context.sessionId,
            toolName = definition.name,
            description = summarizeCommand(command),
            executable = File(ZSH_PATH),
            args = listOf("-lc", command),
            environment = environment,
            workingDir = workingDir,
            stdin = stdin,
            timeoutMs = timeoutSeconds * 1000L,
            timeoutBehavior = timeoutBehavior,
            outputLimitBytes = OUTPUT_LIMIT_BYTES,
            outputFormatter = { formatShellTaskOutput(it, timeoutSeconds * 1000L) },
        )

        if (background) {
            when (val outcome = taskManager.startBackground(spec)) {
                is CommandTaskOutcome.Failed -> ToolResult("后台命令启动失败：${outcome.message}", isError = true)
                is CommandTaskOutcome.Backgrounded -> ToolResult(
                    buildString {
                        appendLine("命令已在后台启动。")
                        appendLine("后台任务ID：${outcome.task.id}")
                        appendLine("任务描述：${outcome.task.description}")
                        appendLine("工作目录：${workingDir.absolutePath}")
                        appendLine("命令：$command")
                        appendLine("状态：运行中")
                        val partial = outcome.partialOutput.trim()
                        appendLine("当前输出：${partial.ifEmpty { "（暂无输出）" }}")
                        append("后续可使用 background_task_wait / background_task_output / background_task_kill 操作该任务；" +
                            "任务完成后系统会自动向当前会话插入通知。")
                    },
                )
                is CommandTaskOutcome.Completed -> handleCompleted(outcome.result, timeoutSeconds * 1000L)
            }
        } else {
            when (val outcome = taskManager.execute(spec)) {
                is CommandTaskOutcome.Failed -> ToolResult("命令执行失败：${outcome.message}", isError = true)
                is CommandTaskOutcome.Backgrounded -> ToolResult(
                    formatBackgroundedTaskResult(
                        toolLabel = "命令",
                        timeoutMs = timeoutSeconds * 1000L,
                        task = outcome.task,
                        partialOutput = outcome.partialOutput,
                        maxChars = INLINE_OUTPUT_LIMIT_CHARS,
                    ),
                )
                is CommandTaskOutcome.Completed -> handleCompleted(outcome.result, timeoutSeconds * 1000L)
            }
        }
    }

    private fun handleCompleted(result: NativeProcessResult, timeoutMs: Long): ToolResult {
        result.failureMessage?.let { failure ->
            return ToolResult(
                "命令执行失败：$failure\n${formatShellTaskOutput(result, timeoutMs)}",
                isError = true,
            )
        }
        val content = formatShellTaskOutput(result, timeoutMs)
        val failed = result.timedOut || result.outputLimitExceeded || result.exitCode != 0
        return ToolResult(content, isError = failed)
    }

    private fun resolveWorkingDir(cwd: String?, context: ToolContext): File {
        val raw = cwd?.trim()?.takeIf { it.isNotEmpty() }
        val workspaceRoot = context.workspace.rootPath.takeIf { it.isNotBlank() }?.let {
            runCatching { File(it).canonicalFile }.getOrNull()
        }
        val dir = if (raw == null) {
            workspaceRoot ?: throw IllegalArgumentException("当前工作区未配置有效目录，请指定 cwd")
        } else {
            val candidate = File(raw)
            val resolved = if (candidate.isAbsolute) candidate else {
                val root = workspaceRoot ?: throw IllegalArgumentException("工作区目录无效，无法解析相对 cwd：$raw")
                File(root, raw)
            }
            runCatching { resolved.canonicalFile }.getOrElse {
                throw IllegalArgumentException("cwd 路径无效：$raw")
            }
        }
        if (!dir.exists()) throw IllegalArgumentException("工作目录不存在：${dir.absolutePath}")
        if (!dir.isDirectory) throw IllegalArgumentException("cwd 不是目录：${dir.absolutePath}")
        return dir
    }

    private fun buildEnvironment(context: ToolContext): Map<String, String> {
        val env = LinkedHashMap(System.getenv())
        val path = env["PATH"].orEmpty()
        val prefixes = listOf("/opt/homebrew/bin", "/opt/homebrew/sbin", "/usr/local/bin")
        val missing = prefixes.filter { prefix -> path.split(':').none { it == prefix } }
        env["PATH"] = (missing + listOf(path).filter { it.isNotBlank() }).joinToString(":").ifBlank {
            "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
        }
        env["HOME"] = env["HOME"] ?: (System.getProperty("user.home") ?: "")
        env["WMOBILE_WORKSPACE"] = context.workspace.rootPath
        env["WMOBILE_SESSION_ID"] = context.sessionId
        env["PAGER"] = "cat"
        env["GIT_PAGER"] = "cat"
        env["GIT_TERMINAL_PROMPT"] = "0"
        env["TERM"] = env["TERM"]?.takeIf { it.isNotBlank() } ?: "dumb"
        if (env["LANG"].isNullOrBlank()) env["LANG"] = "en_US.UTF-8"
        return env
    }

    private fun summarizeCommand(command: String): String {
        val singleLine = command.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length <= 120) singleLine else singleLine.take(117) + "…"
    }

    private fun formatShellTaskOutput(result: NativeProcessResult, timeoutMs: Long): String = buildString {
        appendLine("退出码：${result.exitCode}")
        if (result.timedOut) {
            appendLine("状态：执行超时（${timeoutMs / 1000} 秒），已终止进程树")
        }
        if (result.outputLimitExceeded) {
            appendLine("状态：输出超过 ${OUTPUT_LIMIT_BYTES / 1024 / 1024} MB 上限，进程已被终止")
        }
        if (!result.failureMessage.isNullOrBlank()) {
            appendLine("失败原因：${result.failureMessage}")
        }
        appendLine("耗时：${result.elapsedMs} ms")
        val stdout = result.stdout.trimEnd()
        val stderr = result.stderr.trimEnd()
        val combined = buildString {
            if (stdout.isNotEmpty()) {
                appendLine("stdout:")
                appendLine(stdout)
            }
            if (stderr.isNotEmpty()) {
                appendLine("stderr:")
                appendLine(stderr)
            }
        }.trimEnd()
        if (combined.isEmpty()) {
            append("输出：\n（无输出）")
        } else {
            append("输出：\n")
            append(truncateInline(combined, INLINE_OUTPUT_LIMIT_CHARS))
        }
    }.trimEnd()

    private fun truncateInline(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val suffix = "\n…（输出已截断，共 ${text.length} 字符，仅显示前 $limit 字符；后台任务可用 background_task_output 获取更多输出）"
        val take = (limit - suffix.length).coerceAtLeast(0)
        return text.take(take) + suffix
    }

    companion object {
        const val ZSH_PATH = "/bin/zsh"
        const val MIN_TIMEOUT_SECONDS = 1
        const val DEFAULT_TIMEOUT_SECONDS = 120
        const val MAX_TIMEOUT_SECONDS = 1800
        const val OUTPUT_LIMIT_BYTES = 4 * 1024 * 1024
        const val INLINE_OUTPUT_LIMIT_CHARS = 30_000
    }
}
