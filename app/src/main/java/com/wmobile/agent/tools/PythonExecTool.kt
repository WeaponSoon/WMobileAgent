package com.wmobile.agent.tools

import com.chaquo.python.Python
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

class PythonExecTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "python_exec",
        description = "在应用内通过 Chaquopy 执行 Python 3 脚本（进程内运行，不启动外部进程）。" +
            "脚本默认在工作区目录内执行；工作区目录为空或不存在时不切换工作目录，脚本可使用绝对路径，返回 JSON（含 ok/stdout/stderr/error）。" +
            "工作区仅通过 SAF 授权且未授予“所有文件访问权限”时，Python 无法直接访问工作区文件，会返回明确错误，请改用 SAF 文件工具。" +
            "内置文档库：Word 可用 python-docx（import docx）、docxtpl、docxcompose、mammoth；" +
            "Excel 可用 openpyxl、xlsxwriter、xlrd、xlwt（xlrd/xlwt 用于旧版 XLS）；" +
            "PowerPoint 可用 python-pptx（import pptx）；OpenDocument 可用 odfpy；" +
            "PDF 可用 pypdf（读取、合并、拆分）和 reportlab（生成）；Markdown 可用 markdown。" +
            "所有文档操作均在应用内执行，无需外部 Office 或命令行进程。",
        parameters = objectSchema(
            properties = mapOf(
                "script" to stringSchema("要执行的 Python 3 脚本源码"),
            ),
            required = listOf("script"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val script = arguments.requireString("script")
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

        val module = try {
            Python.getInstance().getModule("agent_bridge")
        } catch (e: IllegalStateException) {
            throw IllegalStateException(
                "Python 运行环境未初始化：${e.message ?: "请先在 Application 中调用 Python.start(AndroidPlatform(this))"}",
                e,
            )
        }

        val raw = module.callAttr("run_script", script, workspacePath).toString()
        val parsed = try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            return@runIoTool ToolResult("Python 返回了无法解析的结果：$raw", isError = true)
        }
        val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        ToolResult(raw, isError = !ok)
    }
}
