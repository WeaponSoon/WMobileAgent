package com.wmobile.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.data.SharedFile
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.Workspace
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareReceiveScreen(viewModel: AgentViewModel) {
    val state by viewModel.incomingShare.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val models by viewModel.models.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val defaultModelId by viewModel.defaultModelId.collectAsStateWithLifecycle()

    val share = state ?: return
    var showCreateSessionDialog by rememberSaveable { mutableStateOf(false) }

    val activeSessions = remember(sessions) { sessions.filterNot { it.archived } }
    val workspaceNames = remember(workspaces) { workspaces.associate { it.id to it.name } }
    val canSelect = !share.staging && !share.busy && share.files.isNotEmpty()
    val totalSize = remember(share.files) { share.files.sumOf { it.size } }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("接收分享文件")
                    if (share.files.isNotEmpty()) {
                        Text(
                            text = "共 ${share.files.size} 个 · ${formatSharedSize(totalSize)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            navigationIcon = {
                IconButton(onClick = { viewModel.cancelIncomingShare() }) {
                    Icon(Icons.Default.Close, contentDescription = "取消分享")
                }
            },
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (share.staging || share.busy) {
                item(key = "share-progress") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = share.statusText ?: if (share.staging) {
                                "正在暂存分享文件…"
                            } else {
                                "正在处理…"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            val error = share.error
            if (error != null) {
                item(key = "share-error") {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }

            if (share.files.isNotEmpty()) {
                item(key = "share-files") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        tonalElevation = 1.dp,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "待处理文件（${share.files.size}）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                            )
                            share.files.forEach { file ->
                                SharedFileRow(file = file)
                            }
                        }
                    }
                }
            }

            item(key = "target-session-header") {
                ShareSectionHeader(
                    title = "添加到会话",
                    description = "导入全部文件并加入所选会话的输入区，随后可继续编辑并发送。",
                )
            }

            item(key = "new-session") {
                OutlinedButton(
                    onClick = { showCreateSessionDialog = true },
                    enabled = canSelect,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("新建会话")
                }
            }

            if (activeSessions.isEmpty()) {
                item(key = "no-sessions") {
                    Text(
                        text = if (share.staging) "正在加载会话…" else "暂无可用会话，可新建会话",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(activeSessions, key = { "session-${it.id}" }) { session ->
                    SessionTargetCard(
                        session = session,
                        workspaceName = workspaceNames[session.workspaceId] ?: "未知工作区",
                        enabled = canSelect,
                        onClick = { viewModel.addIncomingShareToSession(session.id) },
                    )
                }
            }

            item(key = "target-workspace-header") {
                ShareSectionHeader(
                    title = "保存到工作区",
                    description = "将全部文件保存到工作区根目录，保留原文件名，重名时自动使用唯一名称。",
                )
            }

            if (workspaces.isEmpty()) {
                item(key = "no-workspaces") {
                    Text(
                        text = if (share.staging) "正在加载工作区…" else "暂无工作区，请先创建或授权工作区",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(workspaces, key = { "workspace-${it.id}" }) { workspace ->
                    WorkspaceTargetCard(
                        workspace = workspace,
                        enabled = canSelect,
                        onClick = { viewModel.saveIncomingShareToWorkspace(workspace.id) },
                    )
                }
            }
        }
    }

    if (showCreateSessionDialog && canSelect) {
        CreateSessionDialog(
            workspaces = workspaces,
            models = models,
            providers = providers,
            defaultModelId = defaultModelId,
            onDismiss = { showCreateSessionDialog = false },
            onCreate = { workspaceId, modelId, threshold, reasoningLevel, autoGenerateTitle, customTitle ->
                viewModel.createSession(
                    workspaceId = workspaceId,
                    modelId = modelId,
                    compressionThreshold = threshold,
                    reasoningLevel = reasoningLevel,
                    autoGenerateTitle = autoGenerateTitle,
                    customTitle = customTitle,
                    onCreated = { session ->
                        viewModel.addIncomingShareToSession(session.id)
                    },
                )
                showCreateSessionDialog = false
            },
        )
    }
}

@Composable
private fun ShareSectionHeader(
    title: String,
    description: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = description,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SharedFileRow(file: SharedFile) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.AttachFile,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.originalName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${formatSharedSize(file.size)} · ${file.mimeType}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SessionTargetCard(
    session: Session,
    workspaceName: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Chat,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = session.title.ifBlank { "未命名会话" },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "工作区：$workspaceName",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceTargetCard(
    workspace: Workspace,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = workspace.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        workspace.rootPath.isNotBlank() -> workspace.rootPath
                        !workspace.treeUri.isNullOrBlank() -> "系统目录授权（SAF）"
                        else -> "（未配置路径）"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (workspace.isPublic) "公共" else "私有",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatSharedSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}
