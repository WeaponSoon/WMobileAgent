package com.wmobile.agent.tools

import android.content.Context
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.command.CommandTaskOutcome
import com.wmobile.agent.command.CommandTaskSpec
import com.wmobile.agent.command.NativeProcessResult
import com.wmobile.agent.command.NativeRuntime
import com.wmobile.agent.command.TaskTimeoutBehavior
import com.wmobile.agent.command.formatCommandResultOutput
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

class PythonExecTool(
    context: Context,
    private val taskManager: CommandTaskManager,
) : AgentTool {
    private val runtime = NativeRuntime.get(context.applicationContext)

    override val definition: ToolDefinition = ToolDefinition(
        name = "python_exec",
        description = "在独立原生 Python 3.14 子进程中执行 Python 脚本，支持超时时间与超时行为、输出上限、后台任务。" +
            "脚本默认在工作区目录内执行；工作区目录为空或不存在时不切换工作目录，脚本可使用绝对路径，返回 JSON（含 ok/stdout/stderr/error）。" +
            "工作区仅通过 SAF 授权且未授予“所有文件访问权限”时，Python 无法直接访问工作区文件，会返回明确错误，请改用 SAF 文件工具。" +
            "子进程与 App 同权限运行（可按应用权限访问文件与网络，支持脚本自行启动子进程；超时/取消/父进程死亡时会清理整个进程组）；" +
            "并发池上限 ${CommandTaskManager.MAX_CONCURRENT_TASKS}，超时默认 ${DEFAULT_TIMEOUT_MS} 毫秒，可通过 timeoutMs 调整（$MIN_TIMEOUT_MS～$MAX_TIMEOUT_MS）。" +
            "onTimeout 控制超时行为：terminate（默认）会终止整个进程组并返回超时错误；background 会转入后台继续执行，" +
            "本次调用立即返回后台任务ID和截止当前输出，后续可用 background_task_wait / background_task_output / background_task_kill 操作，" +
            "任务完成后系统会自动插入用户消息通知结果。" +
            "内置文档库：Word 可用 python-docx（import docx）、docxtpl、docxcompose、mammoth；" +
            "Excel 可用 openpyxl、xlsxwriter、xlrd、xlwt（xlrd/xlwt 用于旧版 XLS）；" +
            "PowerPoint 可用 python-pptx（import pptx）；OpenDocument 可用 odfpy；" +
            "PDF 可用 pypdf（读取、合并、拆分）和 reportlab（生成）；Markdown 可用 markdown；" +
            "视频/图像可用 FFmpeg 9.1（ffmpeg、ffprobe 可在 PATH 中通过 subprocess 调用，支持常见格式解码、转码、裁剪、拼接、抽帧）、" +
            "numpy、imageio（imageio.v3）与 Pillow；" +
            "另有内置 video_tools 模块（import video_tools）：probe() 读取元数据，extract_frames() 抽帧，grid_images() 拼图，" +
            "contact_sheet() 生成带时间戳的网格拼图，images_to_video()/compose_frames_to_video() 将图片序列合成视频，trim() 裁剪，concat() 拼接。" +
            "要让 AI 理解视频，推荐先用 video_tools.contact_sheet(video, 'sheet.jpg', count=12, cols=4) 生成拼图，" +
            "再用 read_image 查看；需要单帧细节时用 extract_frames() 抽帧后 read_image 查看。" +
            "网络能力：内置标准库 socket（_socket）、ssl、select、asyncio、urllib、http.client、http.server、smtplib、ftplib 等，" +
            "以及 requests、urllib3、httpx（含 h2 HTTP/2 支持）、websockets、websocket-client、PySocks、paramiko、asyncssh、scp、invoke、cryptography、cffi、bcrypt、PyNaCl 等第三方库，" +
            "可用于 HTTP/HTTPS、WebSocket、TCP/UDP、SSH/SFTP/SCP 等网络操作；" +
            "HTTPS 默认使用内置 CA 根证书（SSL_CERT_FILE / REQUESTS_CA_BUNDLE 已配置）；" +
            "SSH 库默认校验主机密钥，连接新主机前请准备 known_hosts 或显式设置主机密钥策略。",
        parameters = objectSchema(
            properties = mapOf(
                "script" to stringSchema("要执行的 Python 3 脚本源码"),
                "timeoutMs" to integerSchema(
                    "超时时间（毫秒），默认 $DEFAULT_TIMEOUT_MS",
                    minimum = MIN_TIMEOUT_MS.toInt(),
                    maximum = MAX_TIMEOUT_MS.toInt(),
                ),
                "onTimeout" to stringEnumSchema(
                    "超时后的行为：terminate 终止进程组（默认）；background 转入后台继续执行并立即返回任务ID",
                    listOf("terminate", "background"),
                ),
            ),
            required = listOf("script"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val script = arguments.requireString("script")
        val timeoutMs = parseTimeout(arguments)
        val timeoutBehavior = TaskTimeoutBehavior.parse(arguments.optionalString("onTimeout"))
        if (!context.workspace.treeUri.isNullOrBlank()) {
            val blocked = directFileAccessBlockedMessage(context.appContext, context.workspace, "python_exec")
            if (blocked != null) throw IllegalStateException(blocked)
        }
        val workspacePath = context.workspace.rootPath
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { File(it).canonicalFile }.getOrNull() }
            ?.takeIf { it.isDirectory }
            ?.path
            .orEmpty()

        val rt = runtime.pythonRuntime()
        val payload = buildRequestPayload(script, workspacePath)
        val workingDir = workspacePath
            .takeIf { it.isNotBlank() }
            ?.let { File(it) }
            ?.takeIf { it.isDirectory }
            ?: File("/")
        val outcome = taskManager.execute(
            CommandTaskSpec(
                sessionId = context.sessionId,
                toolName = "python_exec",
                description = "Python 脚本",
                executable = rt.executable,
                args = listOf(rt.runnerScript.absolutePath),
                environment = rt.environment,
                workingDir = workingDir,
                stdin = payload,
                timeoutMs = timeoutMs,
                timeoutBehavior = timeoutBehavior,
                outputLimitBytes = OUTPUT_LIMIT_BYTES,
                outputFormatter = ::formatPythonTaskResult,
            )
        )

        when (outcome) {
            is CommandTaskOutcome.Failed -> ToolResult("Python 子进程执行失败：${outcome.message}", isError = true)
            is CommandTaskOutcome.Backgrounded -> ToolResult(
                formatBackgroundedTaskResult(
                    toolLabel = "Python 脚本",
                    timeoutMs = timeoutMs,
                    task = outcome.task,
                    partialOutput = outcome.partialOutput,
                )
            )
            is CommandTaskOutcome.Completed -> handleCompleted(result = outcome.result, timeoutMs = timeoutMs)
        }
    }

    private fun handleCompleted(result: NativeProcessResult, timeoutMs: Long): ToolResult {
        result.failureMessage?.let { failure ->
            return ToolResult("Python 子进程执行失败：$failure", isError = true)
        }
        if (result.timedOut) {
            val extra = formatProcessDiagnostic(result.stderr, result.stdout)
            return ToolResult(
                "Python 脚本执行超时（${timeoutMs} 毫秒），已终止整个进程组。$extra",
                isError = true,
            )
        }
        if (result.outputLimitExceeded) {
            val extra = formatProcessDiagnostic(result.stderr, result.stdout)
            return ToolResult(
                "Python 输出超过 $OUTPUT_LIMIT_BYTES 字节上限，已终止整个进程组。$extra",
                isError = true,
            )
        }

        val raw = result.stdout
        val parsed = try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (_: Exception) {
            val diagnostic = formatProcessDiagnostic(result.stderr, raw)
            val exitInfo = if (result.exitCode != 0) "（exit=${result.exitCode}）" else ""
            return ToolResult(
                "Python 返回了无法解析的结果$exitInfo：$raw$diagnostic",
                isError = true,
            )
        }
        val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        val exitFailed = result.exitCode != 0
        if (exitFailed && ok) {
            val diagnostic = formatProcessDiagnostic(result.stderr, raw)
            return ToolResult(
                "Python 子进程异常退出（exit=${result.exitCode}）：$diagnostic",
                isError = true,
            )
        }
        return ToolResult(raw, isError = !ok || exitFailed)
    }

    private fun parseTimeout(arguments: JsonObject): Long {
        val timeoutMs = arguments.optionalInt("timeoutMs")?.toLong() ?: DEFAULT_TIMEOUT_MS
        if (timeoutMs !in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
            throw IllegalArgumentException("timeoutMs 必须在 $MIN_TIMEOUT_MS～$MAX_TIMEOUT_MS 之间")
        }
        return timeoutMs
    }

    private fun formatProcessDiagnostic(stderr: String, fallback: String): String {
        val text = stderr.trim().ifEmpty { fallback.trim() }
        if (text.isEmpty()) return ""
        val limited = if (text.length > 4000) text.take(4000) + "…（已截断）" else text
        return "\n$limited"
    }

    private fun formatPythonTaskResult(result: NativeProcessResult): String {
        val raw = result.stdout
        val parsed = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        if (parsed != null) {
            val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull
            val stdout = jsonString(parsed, "stdout")
            val stderr = jsonString(parsed, "stderr")
            val error = jsonString(parsed, "error")
            return buildString {
                appendLine("Python 任务结束（exit=${result.exitCode}）")
                ok?.let { appendLine("ok: $it") }
                if (stdout.isNotBlank()) appendLine("stdout:\n${stdout.trimEnd()}")
                if (stderr.isNotBlank()) appendLine("stderr:\n${stderr.trimEnd()}")
                if (error.isNotBlank()) appendLine("error: $error")
                if (result.outputLimitExceeded) appendLine("输出超过上限，进程已被终止")
                if (!result.failureMessage.isNullOrBlank()) appendLine("失败：${result.failureMessage}")
            }.trimEnd().ifBlank { formatCommandResultOutput(result) }
        }
        val combined = formatCommandResultOutput(result)
        if (result.outputLimitExceeded) {
            return "输出超过上限，进程已被终止（exit=${result.exitCode}）\n$combined"
        }
        if (result.exitCode != 0 && result.stderr.isBlank()) {
            return "Python 任务失败（exit=${result.exitCode}）\n$combined"
        }
        return combined
    }

    private fun jsonString(obj: JsonObject, key: String): String {
        val primitive = obj[key] as? JsonPrimitive ?: return ""
        if (primitive is JsonNull) return ""
        return primitive.content
    }

    private fun buildRequestPayload(script: String, workspacePath: String): ByteArray =
        kotlinx.serialization.json.buildJsonObject {
            put("script", kotlinx.serialization.json.JsonPrimitive(script))
            put("workspace", kotlinx.serialization.json.JsonPrimitive(workspacePath))
        }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val MIN_TIMEOUT_MS = 1_000L
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val MAX_TIMEOUT_MS = 600_000L
        const val OUTPUT_LIMIT_BYTES = 4 * 1024 * 1024
    }
}
