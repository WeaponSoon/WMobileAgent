package com.wmobile.agent.tools

import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.command.CommandTaskManager
import kotlinx.serialization.json.JsonObject

class BackgroundTaskWaitTool(
    private val taskManager: CommandTaskManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "background_task_wait",
        description = "等待一个后台任务结束（或等待超时返回当前状态）。" +
            "返回任务状态、退出码、耗时和截止当前的输出；若等待超时任务仍在运行，返回当前输出供稍后继续查询。" +
            "等待超时不会终止后台任务。默认等待 30000 毫秒，可通过 timeoutMs 调整（1000～600000）。" +
            "可用 maxChars 控制返回输出最大字符数（默认 20000，最大 200000）。",
        parameters = objectSchema(
            properties = mapOf(
                "taskId" to stringSchema("后台任务 ID（例如 bg-xxxxxxxx）"),
                "timeoutMs" to integerSchema("最大等待时间（毫秒），默认 30000", minimum = 1_000, maximum = 600_000),
                "maxChars" to integerSchema("返回输出的最大字符数，默认 20000", minimum = 1_000, maximum = CommandTaskManager.MAX_DISPLAY_CHARS),
            ),
            required = listOf("taskId"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val taskId = arguments.requireString("taskId").trim()
        val timeoutMs = (arguments.optionalInt("timeoutMs")?.toLong() ?: DEFAULT_WAIT_MS).also {
            if (it !in MIN_WAIT_MS..MAX_WAIT_MS) {
                throw IllegalArgumentException("timeoutMs 必须在 $MIN_WAIT_MS～$MAX_WAIT_MS 之间")
            }
        }
        val maxChars = parseMaxChars(arguments)
        val result = taskManager.waitForTask(taskId, timeoutMs, maxChars)
            ?: return@runIoTool ToolResult("后台任务不存在：$taskId", isError = true)
        val content = buildString {
            if (!result.finished) {
                appendLine("等待 ${timeoutMs} 毫秒后任务仍在运行。")
            }
            append(formatBackgroundTaskOutput(result.info, result.output, result.truncated, result.totalChars))
        }.trimEnd()
        ToolResult(content)
    }

    private fun parseMaxChars(arguments: JsonObject): Int {
        val maxChars = arguments.optionalInt("maxChars") ?: CommandTaskManager.DEFAULT_DISPLAY_CHARS
        if (maxChars !in 1_000..CommandTaskManager.MAX_DISPLAY_CHARS) {
            throw IllegalArgumentException("maxChars 必须在 1000～${CommandTaskManager.MAX_DISPLAY_CHARS} 之间")
        }
        return maxChars
    }

    companion object {
        const val DEFAULT_WAIT_MS = 30_000L
        const val MIN_WAIT_MS = 1_000L
        const val MAX_WAIT_MS = 600_000L
    }
}

class BackgroundTaskOutputTool(
    private val taskManager: CommandTaskManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "background_task_output",
        description = "查看后台任务当前输出（任务运行中可看到实时输出，结束后看到最终格式化结果）。" +
            "返回任务ID、状态、退出码、耗时和输出文本；maxChars 控制最大字符数（默认 20000，最大 200000）。",
        parameters = objectSchema(
            properties = mapOf(
                "taskId" to stringSchema("后台任务 ID（例如 bg-xxxxxxxx）"),
                "maxChars" to integerSchema("返回输出的最大字符数，默认 20000", minimum = 1_000, maximum = CommandTaskManager.MAX_DISPLAY_CHARS),
            ),
            required = listOf("taskId"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val taskId = arguments.requireString("taskId").trim()
        val maxChars = arguments.optionalInt("maxChars") ?: CommandTaskManager.DEFAULT_DISPLAY_CHARS
        if (maxChars !in 1_000..CommandTaskManager.MAX_DISPLAY_CHARS) {
            throw IllegalArgumentException("maxChars 必须在 1000～${CommandTaskManager.MAX_DISPLAY_CHARS} 之间")
        }
        val result = taskManager.getTaskOutput(taskId, maxChars)
            ?: return@runIoTool ToolResult("后台任务不存在：$taskId", isError = true)
        ToolResult(
            formatBackgroundTaskOutput(result.info, result.output, result.truncated, result.totalChars)
        )
    }
}

class BackgroundTaskKillTool(
    private val taskManager: CommandTaskManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "background_task_kill",
        description = "终止指定的后台任务（杀掉整个进程组）。任务已结束时返回当前状态而不会报错。",
        parameters = objectSchema(
            properties = mapOf(
                "taskId" to stringSchema("后台任务 ID（例如 bg-xxxxxxxx）"),
            ),
            required = listOf("taskId"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val taskId = arguments.requireString("taskId").trim()
        val before = taskManager.getTaskInfo(taskId)
            ?: return@runIoTool ToolResult("后台任务不存在：$taskId", isError = true)
        if (before.status != BackgroundTaskStatus.RUNNING) {
            return@runIoTool ToolResult(
                "后台任务 ${before.id} 当前状态为：${backgroundTaskStatusLabel(before.status)}，无需终止。\n" +
                    formatBackgroundTaskHeader(before)
            )
        }
        val after = taskManager.killTask(taskId)
            ?: return@runIoTool ToolResult("后台任务不存在：$taskId", isError = true)
        ToolResult(
            buildString {
                appendLine("已请求终止后台任务 ${after.id}。")
                append(formatBackgroundTaskHeader(after))
            }.trimEnd()
        )
    }
}
