package com.wmobile.agent.tools

import com.wmobile.agent.runtime.SubagentLaunchRequest
import com.wmobile.agent.runtime.SubagentManager
import com.wmobile.agent.runtime.SubagentSnapshot
import com.wmobile.agent.runtime.SubagentStatus
import com.wmobile.agent.runtime.SubagentTaskInfo
import com.wmobile.agent.runtime.SubagentTimeoutAction
import com.wmobile.agent.runtime.SubagentTimeouts
import kotlinx.serialization.json.JsonObject

internal const val SUBAGENT_DEFAULT_MAX_CHARS = 20_000
internal const val SUBAGENT_MIN_MAX_CHARS = 1_000
internal const val SUBAGENT_MAX_MAX_CHARS = 200_000

private const val SUBAGENT_TASK_HEADER_MAX_CHARS = 500
private const val SUBAGENT_LIST_TASK_MAX_CHARS = 200
private const val SUBAGENT_LIST_RESULT_MAX_CHARS = 200

private val SUBAGENT_WHITESPACE_REGEX = Regex("\\s+")

internal fun subagentTools(manager: SubagentManager): List<AgentTool> = listOf(
    SubagentTool(manager),
    SubagentStatusTool(manager),
    SubagentWaitTool(manager),
    SubagentCancelTool(manager),
)

internal fun subagentStatusLabel(status: SubagentStatus): String = when (status) {
    SubagentStatus.RUNNING -> "运行中"
    SubagentStatus.COMPLETED -> "已完成"
    SubagentStatus.FAILED -> "失败"
    SubagentStatus.CANCELLED -> "已取消"
}

internal fun subagentModelLabel(info: SubagentTaskInfo): String = buildString {
    append(info.modelName.ifBlank { info.modelId })
    val reasoning = info.reasoningLevel?.trim().orEmpty()
    if (reasoning.isNotEmpty()) append("（思考档位：$reasoning）")
}

internal fun subagentElapsedMs(info: SubagentTaskInfo): Long =
    ((info.finishedAt ?: System.currentTimeMillis()) - info.startedAt).coerceAtLeast(0L)

internal fun formatSubagentHeader(info: SubagentTaskInfo): String = buildString {
    val statusText = subagentStatusLabel(info.status) + if (info.backgrounded) "（后台）" else ""
    append("子代理ID：${info.id}")
    append("\n预设：${info.presetName}")
    append("\n模型：${subagentModelLabel(info)}")
    append("\n状态：$statusText")
    append("\n任务：${truncateSubagentText(info.task, SUBAGENT_TASK_HEADER_MAX_CHARS)}")
    if (info.status == SubagentStatus.RUNNING) {
        val progress = info.progress?.trim().orEmpty()
        if (progress.isNotEmpty()) append("\n进度：$progress")
    }
    append("\n耗时：${subagentElapsedMs(info)} ms")
}

internal fun formatSubagentSnapshot(
    snapshot: SubagentSnapshot,
    maxChars: Int = SUBAGENT_DEFAULT_MAX_CHARS,
): String {
    val info = snapshot.info
    return buildString {
        appendLine(formatSubagentHeader(info))
        when (info.status) {
            SubagentStatus.RUNNING -> {
                append("结果：子代理运行中，暂无最终结果（可使用 subagent_wait 等待完成）。")
            }

            SubagentStatus.COMPLETED -> {
                val result = snapshot.result?.trim().orEmpty().ifEmpty { "（子代理未返回结果内容）" }
                appendLine("结果：")
                append(truncateSubagentOutput(result, maxChars, "结果"))
            }

            SubagentStatus.FAILED -> {
                val error = snapshot.error?.trim().orEmpty().ifEmpty { "子代理执行失败（无错误详情）" }
                appendLine("错误：")
                append(truncateSubagentOutput(error, maxChars, "错误信息"))
            }

            SubagentStatus.CANCELLED -> {
                val error = snapshot.error?.trim().orEmpty()
                append("取消说明：")
                append(error.ifEmpty { "子代理已取消，未完成任务。" })
                val partial = snapshot.result?.trim().orEmpty()
                if (partial.isNotEmpty()) {
                    appendLine()
                    appendLine("已产生的内容：")
                    append(truncateSubagentOutput(partial, maxChars, "结果"))
                }
            }
        }
    }.trimEnd()
}

internal fun truncateSubagentText(text: String, maxChars: Int): String {
    val trimmed = text.trim()
    if (trimmed.length <= maxChars) return trimmed
    return trimmed.take(maxChars) + "…（已截断，共 ${trimmed.length} 字符）"
}

private fun truncateSubagentOutput(text: String, maxChars: Int, label: String): String =
    if (text.length <= maxChars) {
        text
    } else {
        text.take(maxChars) + "\n…（${label}已截断，共 ${text.length} 字符，可用 subagent_status 查看）"
    }

private fun compactSubagentText(text: String, maxChars: Int): String {
    val compact = text.replace(SUBAGENT_WHITESPACE_REGEX, " ").trim()
    return if (compact.length <= maxChars) {
        compact
    } else {
        compact.take(maxChars) + "…（已截断，共 ${compact.length} 字符）"
    }
}

private fun formatSubagentListEntry(snapshot: SubagentSnapshot): String {
    val info = snapshot.info
    return buildString {
        val statusText = subagentStatusLabel(info.status) + if (info.backgrounded) "（后台）" else ""
        append("【${info.id}】状态：$statusText")
        append("｜预设：${info.presetName}")
        append("｜模型：${subagentModelLabel(info)}")
        append("｜耗时：${subagentElapsedMs(info)} ms")
        appendLine()
        appendLine("任务：${truncateSubagentText(info.task, SUBAGENT_LIST_TASK_MAX_CHARS)}")
        if (info.status == SubagentStatus.RUNNING && !info.progress.isNullOrBlank()) {
            appendLine("进度：${info.progress.trim()}")
        }
        when (info.status) {
            SubagentStatus.COMPLETED -> {
                val result = snapshot.result?.trim().orEmpty()
                if (result.isNotEmpty()) {
                    append("结果摘要：${compactSubagentText(result, SUBAGENT_LIST_RESULT_MAX_CHARS)}")
                }
            }

            SubagentStatus.FAILED -> {
                val error = snapshot.error?.trim().orEmpty().ifEmpty { "未知错误" }
                append("错误摘要：${compactSubagentText(error, SUBAGENT_LIST_RESULT_MAX_CHARS)}")
            }

            SubagentStatus.CANCELLED -> {
                val error = snapshot.error?.trim().orEmpty()
                append(
                    if (error.isEmpty()) {
                        "已取消"
                    } else {
                        "已取消：${compactSubagentText(error, SUBAGENT_LIST_RESULT_MAX_CHARS)}"
                    },
                )
            }

            SubagentStatus.RUNNING -> Unit
        }
    }.trimEnd()
}

private fun parseSubagentLaunchTimeout(arguments: JsonObject): Long {
    val timeoutMs = arguments.optionalInt("timeoutMs")?.toLong() ?: SubagentTimeouts.DEFAULT_LAUNCH_TIMEOUT_MS
    if (timeoutMs !in SubagentTimeouts.MIN_LAUNCH_TIMEOUT_MS..SubagentTimeouts.MAX_LAUNCH_TIMEOUT_MS) {
        throw IllegalArgumentException(
            "timeoutMs 必须在 ${SubagentTimeouts.MIN_LAUNCH_TIMEOUT_MS}～${SubagentTimeouts.MAX_LAUNCH_TIMEOUT_MS} 之间",
        )
    }
    return timeoutMs
}

private fun parseSubagentWaitTimeout(arguments: JsonObject): Long {
    val timeoutMs = arguments.optionalInt("timeoutMs")?.toLong() ?: SubagentTimeouts.DEFAULT_WAIT_TIMEOUT_MS
    if (timeoutMs !in SubagentTimeouts.MIN_WAIT_TIMEOUT_MS..SubagentTimeouts.MAX_WAIT_TIMEOUT_MS) {
        throw IllegalArgumentException(
            "timeoutMs 必须在 ${SubagentTimeouts.MIN_WAIT_TIMEOUT_MS}～${SubagentTimeouts.MAX_WAIT_TIMEOUT_MS} 之间",
        )
    }
    return timeoutMs
}

private fun parseSubagentMaxChars(arguments: JsonObject): Int {
    val maxChars = arguments.optionalInt("maxChars") ?: SUBAGENT_DEFAULT_MAX_CHARS
    if (maxChars !in SUBAGENT_MIN_MAX_CHARS..SUBAGENT_MAX_MAX_CHARS) {
        throw IllegalArgumentException("maxChars 必须在 $SUBAGENT_MIN_MAX_CHARS～$SUBAGENT_MAX_MAX_CHARS 之间")
    }
    return maxChars
}

private fun formatSubagentFinishedResult(snapshot: SubagentSnapshot): ToolResult {
    val isError = snapshot.info.status != SubagentStatus.COMPLETED
    return ToolResult(formatSubagentSnapshot(snapshot), isError = isError)
}

class SubagentTool(
    private val manager: SubagentManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "subagent",
        description = "启动一个独立子代理执行指定任务并等待结果。子代理拥有独立上下文，只能使用基础工具（文件、Python、Git、网络、后台任务等），" +
            "不能派生其他子代理；按指定预设的系统提示词与模型配置自主完成任务并直接返回最终结果。" +
            "preset 不传或留空使用 Default 预设并继承父会话模型与思考档位；" +
            "timeoutMs 为本次等待上限（默认 ${SubagentTimeouts.DEFAULT_LAUNCH_TIMEOUT_MS} 毫秒，" +
            "${SubagentTimeouts.MIN_LAUNCH_TIMEOUT_MS}～${SubagentTimeouts.MAX_LAUNCH_TIMEOUT_MS}）。" +
            "onTimeout 控制等待超时后的行为：cancel（默认）取消并终止子代理并返回错误；" +
            "background 转入后台继续运行并立即返回子代理ID与当前状态，后续可用 subagent_status / subagent_wait / subagent_cancel 操作。",
        parameters = objectSchema(
            properties = mapOf(
                "task" to stringSchema("交给子代理完成的任务说明与预期结果，需具体、完整、自包含"),
                "preset" to stringSchema("Subagent 预设名称；不传或留空使用 Default 预设"),
                "timeoutMs" to integerSchema(
                    "等待子代理完成的最长时间（毫秒），默认 ${SubagentTimeouts.DEFAULT_LAUNCH_TIMEOUT_MS}",
                    minimum = SubagentTimeouts.MIN_LAUNCH_TIMEOUT_MS.toInt(),
                    maximum = SubagentTimeouts.MAX_LAUNCH_TIMEOUT_MS.toInt(),
                ),
                "onTimeout" to stringEnumSchema(
                    "等待超时后的行为：cancel 取消并终止子代理（默认）；background 转入后台继续运行并立即返回子代理ID",
                    listOf("cancel", "background"),
                ),
            ),
            required = listOf("task"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val task = arguments.requireString("task").trim()
        if (task.isEmpty()) throw IllegalArgumentException("任务内容不能为空")
        val presetName = arguments.optionalString("preset")?.trim()?.takeIf { it.isNotEmpty() }
        val timeoutMs = parseSubagentLaunchTimeout(arguments)
        val timeoutAction = SubagentTimeoutAction.parse(arguments.optionalString("onTimeout"))

        val started = manager.start(
            SubagentLaunchRequest(
                presetName = presetName,
                task = task,
                parentSessionId = context.sessionId,
                workspace = context.workspace,
                timeoutMs = timeoutMs,
                timeoutAction = timeoutAction,
            ),
        )
        val snapshot = manager.waitFor(started.info.id, timeoutMs)
            ?: return@runIoTool ToolResult("子代理启动后无法查询状态：${started.info.id}", isError = true)
        if (snapshot.finished) {
            return@runIoTool formatSubagentFinishedResult(snapshot)
        }
        when (timeoutAction) {
            SubagentTimeoutAction.CANCEL -> {
                val cancelled = manager.cancel(started.info.id) ?: started
                val content = buildString {
                    appendLine("子代理在 $timeoutMs 毫秒内未完成，已按 onTimeout=cancel 取消。")
                    append(formatSubagentSnapshot(cancelled))
                }.trimEnd()
                ToolResult(content, isError = true)
            }

            SubagentTimeoutAction.BACKGROUND -> {
                val backgrounded = manager.markBackgrounded(started.info.id) ?: started
                if (backgrounded.finished) {
                    formatSubagentFinishedResult(backgrounded)
                } else {
                    val info = backgrounded.info
                    val content = buildString {
                        appendLine("子代理在 $timeoutMs 毫秒内未完成，已按 onTimeout=background 转入后台继续运行。")
                        appendLine("子代理ID：${info.id}")
                        appendLine("预设：${info.presetName}")
                        appendLine("模型：${subagentModelLabel(info)}")
                        appendLine("状态：${subagentStatusLabel(info.status)}（后台）")
                        appendLine("任务：${truncateSubagentText(info.task, SUBAGENT_TASK_HEADER_MAX_CHARS)}")
                        append("后续可使用 subagent_status 查看状态、subagent_wait 等待完成、subagent_cancel 取消。")
                    }
                    ToolResult(content)
                }
            }
        }
    }
}

class SubagentStatusTool(
    private val manager: SubagentManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "subagent_status",
        description = "查看子代理任务状态与结果。传入 taskId 查看指定子代理的状态、进度、耗时及最终结果或错误" +
            "（maxChars 控制结果/错误文本最大字符数，默认 $SUBAGENT_DEFAULT_MAX_CHARS，最大 $SUBAGENT_MAX_MAX_CHARS）；" +
            "不传 taskId 则列出全部子代理任务的摘要（ID、状态、是否后台、预设、模型、耗时、任务与结果摘要）。",
        parameters = objectSchema(
            properties = mapOf(
                "taskId" to stringSchema("子代理 ID（例如 sa-xxxxxxxx）；不传则列出全部子代理任务摘要"),
                "maxChars" to integerSchema(
                    "返回结果/错误文本的最大字符数，默认 $SUBAGENT_DEFAULT_MAX_CHARS",
                    minimum = SUBAGENT_MIN_MAX_CHARS,
                    maximum = SUBAGENT_MAX_MAX_CHARS,
                ),
            ),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val maxChars = parseSubagentMaxChars(arguments)
        val taskId = arguments.optionalString("taskId")?.trim()?.takeIf { it.isNotEmpty() }
        if (taskId != null) {
            val snapshot = manager.get(taskId)
                ?: return@runIoTool ToolResult("子代理不存在：$taskId", isError = true)
            return@runIoTool ToolResult(formatSubagentSnapshot(snapshot, maxChars))
        }
        val snapshots = manager.list()
        if (snapshots.isEmpty()) {
            return@runIoTool ToolResult("暂无子代理任务。")
        }
        val content = snapshots
            .map { formatSubagentListEntry(it) }
            .joinToString("\n\n")
        ToolResult(content)
    }
}

class SubagentWaitTool(
    private val manager: SubagentManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "subagent_wait",
        description = "等待指定子代理完成（或等待超时返回当前状态）。等待超时不会取消子代理。" +
            "返回子代理状态、预设、模型、任务、耗时、运行进度以及完成后的最终结果或错误；" +
            "默认等待 ${SubagentTimeouts.DEFAULT_WAIT_TIMEOUT_MS} 毫秒，可通过 timeoutMs 调整" +
            "（${SubagentTimeouts.MIN_WAIT_TIMEOUT_MS}～${SubagentTimeouts.MAX_WAIT_TIMEOUT_MS}）；" +
            "maxChars 控制结果/错误文本最大字符数（默认 $SUBAGENT_DEFAULT_MAX_CHARS，最大 $SUBAGENT_MAX_MAX_CHARS）。",
        parameters = objectSchema(
            properties = mapOf(
                "taskId" to stringSchema("子代理 ID（例如 sa-xxxxxxxx）"),
                "timeoutMs" to integerSchema(
                    "最大等待时间（毫秒），默认 ${SubagentTimeouts.DEFAULT_WAIT_TIMEOUT_MS}",
                    minimum = SubagentTimeouts.MIN_WAIT_TIMEOUT_MS.toInt(),
                    maximum = SubagentTimeouts.MAX_WAIT_TIMEOUT_MS.toInt(),
                ),
                "maxChars" to integerSchema(
                    "返回结果/错误文本的最大字符数，默认 $SUBAGENT_DEFAULT_MAX_CHARS",
                    minimum = SUBAGENT_MIN_MAX_CHARS,
                    maximum = SUBAGENT_MAX_MAX_CHARS,
                ),
            ),
            required = listOf("taskId"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val taskId = arguments.requireString("taskId").trim()
        val timeoutMs = parseSubagentWaitTimeout(arguments)
        val maxChars = parseSubagentMaxChars(arguments)
        val snapshot = manager.waitFor(taskId, timeoutMs)
            ?: return@runIoTool ToolResult("子代理不存在：$taskId", isError = true)
        val content = buildString {
            if (!snapshot.finished) {
                appendLine("等待 $timeoutMs 毫秒后子代理仍在运行。")
            }
            append(formatSubagentSnapshot(snapshot, maxChars))
        }.trimEnd()
        ToolResult(content)
    }
}

class SubagentCancelTool(
    private val manager: SubagentManager,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "subagent_cancel",
        description = "取消一个正在运行的子代理任务并返回其最终状态。若子代理已完成、失败或已取消，则直接返回当前状态而不会报错。",
        parameters = objectSchema(
            properties = mapOf(
                "taskId" to stringSchema("子代理 ID（例如 sa-xxxxxxxx）"),
            ),
            required = listOf("taskId"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val taskId = arguments.requireString("taskId").trim()
        val before = manager.get(taskId)
            ?: return@runIoTool ToolResult("子代理不存在：$taskId", isError = true)
        if (before.info.status != SubagentStatus.RUNNING) {
            val content = buildString {
                appendLine("子代理 ${before.info.id} 当前状态为：${subagentStatusLabel(before.info.status)}，无需取消。")
                append(formatSubagentSnapshot(before))
            }.trimEnd()
            return@runIoTool ToolResult(content)
        }
        val after = manager.cancel(taskId) ?: before
        val content = buildString {
            if (after.info.status == SubagentStatus.CANCELLED) {
                appendLine("已取消子代理 ${after.info.id}。")
            } else {
                appendLine(
                    "子代理 ${after.info.id} 在取消前已结束，当前状态为：" +
                        "${subagentStatusLabel(after.info.status)}。",
                )
            }
            append(formatSubagentSnapshot(after))
        }.trimEnd()
        ToolResult(content)
    }
}
