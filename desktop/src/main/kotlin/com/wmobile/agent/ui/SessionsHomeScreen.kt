package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wmobile.agent.domain.Session
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SessionsHomeScreen(state: AppState) {
    val sessions by state.sessions.collectAsState()
    val workspaces by state.workspaces.collectAsState()
    val models by state.models.collectAsState()
    val activeIds by state.activeSessionIds.collectAsState()
    val generatingIds by state.titleGenerationSessionIds.collectAsState()
    val initializing by state.initializing.collectAsState()

    var query by remember { mutableStateOf("") }
    var settingsTarget by remember { mutableStateOf<Session?>(null) }
    var deleteTarget by remember { mutableStateOf<Session?>(null) }

    val workspaceNames = remember(workspaces) { workspaces.associate { it.id to it.name } }
    val modelNames = remember(models) { models.associate { it.id to it.displayName } }
    val filtered = remember(sessions, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) sessions
        else sessions.filter { s ->
            s.title.lowercase().contains(q) ||
                workspaceNames[s.workspaceId]?.lowercase()?.contains(q) == true ||
                modelNames[s.modelId]?.lowercase()?.contains(q) == true
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "会话",
            subtitle = buildString {
                append("共 ${sessions.size} 个")
                if (activeIds.isNotEmpty()) append(" · 并行运行 ${activeIds.size} 个")
                if (sessions.any { it.archived }) append(" · 已归档 ${sessions.count { it.archived }} 个")
            },
            actions = {
                Button(onClick = { state.requestCreateSessionDialog() }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("新建会话")
                }
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索会话标题、工作区或模型…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(12.dp))
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        when {
            initializing && sessions.isEmpty() -> LoadingRow("加载中…")
            sessions.isEmpty() -> EmptyState(
                icon = { Icon(Icons.Default.Chat, contentDescription = null, modifier = Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary) },
                title = "暂无会话",
                description = "选择工作区与模型后创建会话开始对话",
                action = {
                    Button(onClick = { state.requestCreateSessionDialog() }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("新建会话")
                    }
                },
            )
            filtered.isEmpty() -> EmptyState(
                icon = { Icon(Icons.Default.Chat, contentDescription = null, modifier = Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                title = "没有匹配的会话",
                description = "尝试更换搜索关键词",
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { it.id }) { session ->
                    SessionCard(
                        session = session,
                        workspaceName = workspaceNames[session.workspaceId] ?: "工作区缺失",
                        modelName = modelNames[session.modelId] ?: "模型缺失",
                        active = session.id in activeIds,
                        generatingTitle = session.id in generatingIds,
                        onOpen = { state.selectSession(session.id) },
                        onEdit = { settingsTarget = session },
                        onDelete = { deleteTarget = session },
                    )
                }
                item { Spacer(Modifier.height(20.dp)) }
            }
        }
        }
    }

    settingsTarget?.let { session ->
        SessionSettingsDialog(state, session, onDismiss = { settingsTarget = null })
    }
    deleteTarget?.let { session ->
        ConfirmDialog(
            title = "删除会话",
            text = "确定删除会话“${session.title}”及其全部消息记录吗？此操作不可撤销。",
            confirmLabel = "删除",
            destructive = true,
            onConfirm = { state.deleteSession(session.id) },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun SessionCard(
    session: Session,
    workspaceName: String,
    modelName: String,
    active: Boolean,
    generatingTitle: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        session.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (active) {
                        Spacer(Modifier.width(8.dp))
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(5.dp))
                        StatusPill("运行中")
                    }
                    if (session.archived) {
                        Spacer(Modifier.width(8.dp))
                        StatusPill("已归档")
                    }
                    if (generatingTitle) {
                        Spacer(Modifier.width(8.dp))
                        StatusPill("生成标题中")
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "工作区：$workspaceName · 模型：$modelName" +
                        (session.reasoningLevel?.let { " · 思考：$it" } ?: "") +
                        " · 压缩阈值 ${(session.compressionThreshold * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "更新于 ${formatDateTime(session.updatedAt)} · 创建于 ${formatDateTime(session.createdAt)}" +
                        (if (session.autoGenerateTitle && !session.autoTitleUsed) " · 自动标题待生成" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            TextButton(onClick = onOpen) { Text("打开") }
            TextButton(onClick = onEdit, enabled = !session.archived) { Text("设置") }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "删除会话", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun formatDateTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
