package com.wmobile.agent.tools

import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.command.BackgroundTaskStatus

internal fun backgroundTaskStatusLabel(status: BackgroundTaskStatus): String = when (status) {
    BackgroundTaskStatus.RUNNING -> "运行中"
    BackgroundTaskStatus.COMPLETED -> "已完成"
    BackgroundTaskStatus.FAILED -> "失败"
    BackgroundTaskStatus.KILLED -> "已终止"
}

internal fun formatBackgroundedTaskResult(
    toolLabel: String,
    timeoutMs: Long,
    task: BackgroundTaskInfo,
    partialOutput: String,
    maxChars: Int = 20_000,
): String {
    val cleaned = partialOutput.trim()
    val outputText = when {
        cleaned.isEmpty() -> "（暂无输出）"
        cleaned.length > maxChars ->
            cleaned.take(maxChars) + "\n…（当前输出已截断，共 ${cleaned.length} 字符，可用 background_task_output 查看）"
        else -> cleaned
    }
    return buildString {
        appendLine("${toolLabel} 执行超过 ${timeoutMs} 毫秒，已按 onTimeout=background 转入后台执行。")
        appendLine("后台任务ID：${task.id}")
        appendLine("工具：${task.toolName}")
        appendLine("任务描述：${task.description}")
        appendLine("状态：运行中")
        appendLine("截止目前的输出：")
        appendLine(outputText)
        append("后续可使用 background_task_wait / background_task_output / background_task_kill 操作该任务；任务完成后系统会自动向当前会话插入用户消息通知结果。")
    }.trimEnd()
}

internal fun formatBackgroundTaskHeader(info: BackgroundTaskInfo): String = buildString {
    append("任务ID：${info.id}")
    append("\n工具：${info.toolName}")
    if (info.description.isNotBlank()) append("（${info.description}）")
    append("\n状态：${backgroundTaskStatusLabel(info.status)}")
    info.exitCode?.let { append("\n退出码：$it") }
    if (info.outputLimitExceeded) append("\n注意：输出超过上限，进程已被终止")
    val elapsed = (info.finishedAt ?: System.currentTimeMillis()) - info.startedAt
    append("\n耗时：${elapsed.coerceAtLeast(0)} ms")
}

internal fun formatBackgroundTaskOutput(
    info: BackgroundTaskInfo,
    output: String,
    truncated: Boolean,
    totalChars: Int,
): String = buildString {
    appendLine(formatBackgroundTaskHeader(info))
    appendLine("输出：")
    val trimmed = output.trim()
    if (trimmed.isEmpty()) {
        append("（暂无输出）")
    } else {
        append(trimmed)
        if (truncated) {
            append("\n…（输出已截断，已显示 ${output.length} / $totalChars 字符）")
        }
    }
}.trimEnd()
