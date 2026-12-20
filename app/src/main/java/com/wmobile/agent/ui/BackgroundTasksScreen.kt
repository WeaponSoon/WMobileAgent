package com.wmobile.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.tools.formatBackgroundTaskOutput
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun BackgroundTasksCard(
    tasks: List<BackgroundTaskInfo>,
    onClick: () -> Unit,
) {
    val running = tasks.count { it.status == BackgroundTaskStatus.RUNNING }
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Build,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "后台任务",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = if (tasks.isEmpty()) {
                        "暂无后台任务"
                    } else {
                        "运行中 $running · 共 ${tasks.size}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (running > 0) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackgroundTasksScreen(
    viewModel: AgentViewModel,
    onBack: () -> Unit,
) {
    val tasks by viewModel.backgroundTasks.collectAsStateWithLifecycle()
    var killTarget by remember { mutableStateOf<BackgroundTaskInfo?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("后台任务")
                    Text(
                        text = "运行中 ${tasks.count { it.status == BackgroundTaskStatus.RUNNING }} · 共 ${tasks.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
        )
        if (tasks.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Build,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(12.dp))
                Text("暂无后台任务", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.size(4.dp))
                Text(
                    text = "命令超时后选择 background，或任务完成后会自动在这里显示",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(tasks, key = { it.id }) { task ->
                    BackgroundTaskCard(
                        task = task,
                        viewModel = viewModel,
                        onKill = { killTarget = task },
                    )
                }
            }
        }
    }

    val target = killTarget
    if (target != null) {
        BackgroundTaskKillDialog(
            task = target,
            onDismiss = { killTarget = null },
            onConfirm = {
                viewModel.killBackgroundTask(target.id)
                killTarget = null
            },
        )
    }
}

@Composable
internal fun BackgroundTaskKillDialog(
    task: BackgroundTaskInfo,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("结束后台任务") },
        text = {
            Text(
                "确定结束后台任务 ${task.id}（${task.description}）吗？\n" +
                    "会立即终止该任务及其全部子进程。"
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("结束任务")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@Composable
internal fun BackgroundTaskCard(
    task: BackgroundTaskInfo,
    viewModel: AgentViewModel,
    onKill: () -> Unit,
) {
    var expanded by rememberSaveable(task.id) { mutableStateOf(false) }
    var outputText by remember(task.id) { mutableStateOf<String?>(null) }
    val statusColor = when (task.status) {
        BackgroundTaskStatus.RUNNING -> MaterialTheme.colorScheme.primary
        BackgroundTaskStatus.COMPLETED -> MaterialTheme.colorScheme.primary
        BackgroundTaskStatus.FAILED -> MaterialTheme.colorScheme.error
        BackgroundTaskStatus.KILLED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val statusLabel = when (task.status) {
        BackgroundTaskStatus.RUNNING -> "运行中"
        BackgroundTaskStatus.COMPLETED -> "已完成"
        BackgroundTaskStatus.FAILED -> "失败"
        BackgroundTaskStatus.KILLED -> "已终止"
    }

    LaunchedEffect(task.id, task.status, expanded) {
        if (!expanded) return@LaunchedEffect
        while (true) {
            val output = viewModel.getBackgroundTaskOutput(task.id, 50_000)
            outputText = if (output == null) {
                "任务不存在"
            } else {
                formatBackgroundTaskOutput(output.info, output.output, output.truncated, output.totalChars)
            }
            if (task.status != BackgroundTaskStatus.RUNNING) break
            delay(1000)
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Build,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${task.toolName} · ${task.description}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = task.id,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                )
            }
            Text(
                text = buildString {
                    append("开始：")
                    append(formatTime(task.startedAt))
                    append(" · 耗时：")
                    append(formatElapsed(task))
                    task.exitCode?.let { append(" · 退出码：$it") }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (task.outputLimitExceeded) {
                Text(
                    text = "输出超过上限，进程已终止",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (expanded) "收起输出" else "查看输出")
                }
                Spacer(Modifier.weight(1f))
                if (task.status == BackgroundTaskStatus.RUNNING) {
                    OutlinedButton(
                        onClick = onKill,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text("结束任务", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (expanded) {
                HorizontalDivider()
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = outputText ?: "加载中…",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    )
                }
            }
        }
    }
}

private fun formatTime(timestamp: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

private fun formatElapsed(task: BackgroundTaskInfo): String {
    val elapsedMs = ((task.finishedAt ?: System.currentTimeMillis()) - task.startedAt).coerceAtLeast(0)
    return if (elapsedMs < 1000) "${elapsedMs}ms" else "%.1fs".format(elapsedMs / 1000.0)
}
