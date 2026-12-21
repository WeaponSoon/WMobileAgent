package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.command.BackgroundTaskOutput
import com.wmobile.agent.command.BackgroundTaskStatus
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackgroundTasksScreen(state: AppState) {
    val tasks by state.backgroundTasks.collectAsState()
    val sessions by state.sessions.collectAsState()
    val runningCount by state.runningTaskCount.collectAsState()
    var selectedId by remember { mutableStateOf<String?>(null) }
    var output by remember { mutableStateOf<BackgroundTaskOutput?>(null) }

    val selected = tasks.firstOrNull { it.id == selectedId } ?: tasks.firstOrNull()
    LaunchedEffect(tasks, selectedId) {
        if (selectedId == null && tasks.isNotEmpty()) selectedId = tasks.first().id
        if (selectedId != null && tasks.none { it.id == selectedId }) selectedId = tasks.firstOrNull()?.id
    }
    LaunchedEffect(selected?.id, selected?.status) {
        val id = selected?.id
        if (id == null) {
            output = null
            return@LaunchedEffect
        }
        while (true) {
            output = state.container.commandTaskManager.getTaskOutput(id, 200_000)
            if (selected.status != BackgroundTaskStatus.RUNNING) break
            delay(500)
        }
    }
    val sessionTitles = remember(sessions) { sessions.associate { it.id to it.title } }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "后台任务",
            subtitle = "共 ${tasks.size} 个 · 运行中 $runningCount 个（后台命令在窗口关闭后继续运行）",
            actions = {
                OutlinedButton(
                    onClick = { state.clearFinishedBackgroundTasks() },
                    enabled = tasks.any { it.status != BackgroundTaskStatus.RUNNING },
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("清除已完成")
                }
            },
        )
        if (tasks.isEmpty()) {
            EmptyState(
                icon = { Icon(Icons.Default.TaskAlt, contentDescription = null, modifier = Modifier.size(34.dp), tint = MaterialTheme.colorScheme.primary) },
                title = "暂无后台任务",
                description = "execute_command 使用 background=true（或超时 onTimeout=background）运行的长命令会显示在这里，完成后自动通知会话。",
            )
        } else {
            Row(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 16.dp)) {
                Surface(
                    modifier = Modifier.width(390.dp).fillMaxHeight(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    LazyColumn(
                        contentPadding = PaddingValues(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(tasks, key = { it.id }) { task ->
                            TaskCard(
                                task = task,
                                sessionTitle = sessionTitles[task.sessionId],
                                selected = task.id == selected?.id,
                                onClick = { selectedId = task.id },
                            )
                        }
                    }
                }
                Spacer(Modifier.width(16.dp))
                Surface(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    if (selected == null) {
                        LoadingRow("请选择后台任务")
                    } else {
                        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        selected.description.ifBlank { selected.toolName },
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "任务ID：${selected.id} · 工具：${selected.toolName} · 会话：${sessionTitles[selected.sessionId] ?: selected.sessionId}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        buildString {
                                            append("开始：${formatTaskTime(selected.startedAt)}")
                                            selected.finishedAt?.let { append(" · 结束：${formatTaskTime(it)}") }
                                            val elapsed = ((selected.finishedAt ?: System.currentTimeMillis()) - selected.startedAt).coerceAtLeast(0)
                                            append(" · 耗时：${formatDuration(elapsed)}")
                                            selected.exitCode?.let { append(" · 退出码：$it") }
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TaskStatusPill(selected.status)
                                Spacer(Modifier.width(8.dp))
                                if (selected.status == BackgroundTaskStatus.RUNNING) {
                                    Button(
                                        onClick = { state.killBackgroundTask(selected.id) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.error,
                                            contentColor = MaterialTheme.colorScheme.onError,
                                        ),
                                    ) { Text("结束任务") }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "输出${if (selected.status == BackgroundTaskStatus.RUNNING) "（实时，每 0.5 秒刷新）" else ""}",
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                output?.takeIf { it.output.isNotEmpty() }?.let { CopyButton(it.output) }
                            }
                            Spacer(Modifier.height(6.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            ) {
                                val scroll = rememberScrollState()
                                Box(modifier = Modifier.fillMaxSize().verticalScroll(scroll).padding(12.dp)) {
                                    SelectionContainer {
                                        Text(
                                            output?.output?.takeIf { it.isNotEmpty() } ?: "（暂无输出）",
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                            output?.takeIf { it.truncated }?.let { out ->
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "输出已截断：显示 ${out.output.length} / ${out.totalChars} 字符",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskCard(
    task: BackgroundTaskInfo,
    sessionTitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            if (selected) 1.5.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    task.description.ifBlank { task.toolName },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                TaskStatusPill(task.status)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                "${task.id} · ${sessionTitle ?: task.sessionId}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    append(formatTaskTime(task.startedAt))
                    val elapsed = ((task.finishedAt ?: System.currentTimeMillis()) - task.startedAt).coerceAtLeast(0)
                    append(" · ").append(formatDuration(elapsed))
                    task.exitCode?.let { append(" · exit=").append(it) }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TaskStatusPill(status: BackgroundTaskStatus) {
    val (text, container, content) = when (status) {
        BackgroundTaskStatus.RUNNING -> Triple("运行中", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
        BackgroundTaskStatus.COMPLETED -> Triple("已完成", Color(0xFFD8F0E2), Color(0xFF145A32))
        BackgroundTaskStatus.FAILED -> Triple("失败", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        BackgroundTaskStatus.KILLED -> Triple("已终止", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    StatusPill(text, containerColor = container, contentColor = content)
}

private fun formatTaskTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

private fun formatDuration(ms: Long): String {
    val seconds = ms / 1000
    return when {
        seconds < 60 -> "${ms} ms"
        seconds < 3600 -> "${seconds / 60} 分 ${seconds % 60} 秒"
        else -> "${seconds / 3600} 时 ${(seconds % 3600) / 60} 分"
    }
}
