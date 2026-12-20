package com.wmobile.agent.tools

import android.content.Context
import com.wmobile.agent.native.PythonProcessManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

class PythonExecTool(context: Context) : AgentTool {
    private val manager = PythonProcessManager(context.applicationContext)

    override val definition: ToolDefinition = ToolDefinition(
        name = "python_exec",
        description = "在独立原生 Python 3.14 子进程中执行 Python 脚本，支持超时强制终止和输出上限。" +
            "脚本默认在工作区目录内执行；工作区目录为空或不存在时不切换工作目录，脚本可使用绝对路径，返回 JSON（含 ok/stdout/stderr/error）。" +
            "工作区仅通过 SAF 授权且未授予“所有文件访问权限”时，Python 无法直接访问工作区文件，会返回明确错误，请改用 SAF 文件工具。" +
            "子进程与 App 同权限运行（可按应用权限访问文件与网络，支持脚本自行启动子进程；超时/取消/父进程死亡时会清理整个进程组）；" +
            "并发池上限 ${PythonProcessManager.MAX_CONCURRENT}，超时默认 ${PythonProcessManager.DEFAULT_TIMEOUT_MS} 毫秒，" +
            "可通过 timeoutMs 参数调整（${PythonProcessManager.MIN_TIMEOUT_MS}～${PythonProcessManager.MAX_TIMEOUT_MS}）。" +
            "内置文档库：Word 可用 python-docx（import docx）、docxtpl、docxcompose、mammoth；" +
            "Excel 可用 openpyxl、xlsxwriter、xlrd、xlwt（xlrd/xlwt 用于旧版 XLS）；" +
            "PowerPoint 可用 python-pptx（import pptx）；OpenDocument 可用 odfpy；" +
            "PDF 可用 pypdf（读取、合并、拆分）和 reportlab（生成）；Markdown 可用 markdown。",
        parameters = objectSchema(
            properties = mapOf(
                "script" to stringSchema("要执行的 Python 3 脚本源码"),
                "timeoutMs" to integerSchema(
                    "执行超时时间（毫秒），默认 ${PythonProcessManager.DEFAULT_TIMEOUT_MS}",
                    minimum = PythonProcessManager.MIN_TIMEOUT_MS.toInt(),
                    maximum = PythonProcessManager.MAX_TIMEOUT_MS.toInt(),
                ),
            ),
            required = listOf("script"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val script = arguments.requireString("script")
        val timeoutMs = parseTimeout(arguments)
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

        val result = manager.execute(script, workspacePath, timeoutMs)
        result.failureMessage?.let { failure ->
            return@runIoTool ToolResult("Python 子进程执行失败：$failure", isError = true)
        }
        if (result.timedOut) {
            val extra = formatProcessDiagnostic(result.stderr, result.stdout)
            return@runIoTool ToolResult(
                "Python 脚本执行超时（${timeoutMs} 毫秒），已终止整个进程组。$extra",
                isError = true,
            )
        }
        if (result.outputLimitExceeded) {
            val extra = formatProcessDiagnostic(result.stderr, result.stdout)
            return@runIoTool ToolResult(
                "Python 输出超过 ${PythonProcessManager.OUTPUT_LIMIT_BYTES} 字节上限，已终止整个进程组。$extra",
                isError = true,
            )
        }

        val raw = result.stdout
        val parsed = try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (_: Exception) {
            val diagnostic = formatProcessDiagnostic(result.stderr, raw)
            val exitInfo = if (result.exitCode != 0) "（exit=${result.exitCode}）" else ""
            return@runIoTool ToolResult(
                "Python 返回了无法解析的结果$exitInfo：$raw$diagnostic",
                isError = true,
            )
        }
        val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        val exitFailed = result.exitCode != 0
        if (exitFailed && ok) {
            val diagnostic = formatProcessDiagnostic(result.stderr, raw)
            return@runIoTool ToolResult(
                "Python 子进程异常退出（exit=${result.exitCode}）：$diagnostic",
                isError = true,
            )
        }
        ToolResult(raw, isError = !ok || exitFailed)
    }

    private fun parseTimeout(arguments: JsonObject): Long {
        val timeoutMs = arguments.optionalInt("timeoutMs")?.toLong()
            ?: PythonProcessManager.DEFAULT_TIMEOUT_MS
        if (timeoutMs !in PythonProcessManager.MIN_TIMEOUT_MS..PythonProcessManager.MAX_TIMEOUT_MS) {
            throw IllegalArgumentException(
                "timeoutMs 必须在 ${PythonProcessManager.MIN_TIMEOUT_MS}～${PythonProcessManager.MAX_TIMEOUT_MS} 之间"
            )
        }
        return timeoutMs
    }

    private fun formatProcessDiagnostic(stderr: String, fallback: String): String {
        val text = stderr.trim().ifEmpty { fallback.trim() }
        if (text.isEmpty()) return ""
        val limited = if (text.length > 4000) text.take(4000) + "…（已截断）" else text
        return "\n$limited"
    }
}
