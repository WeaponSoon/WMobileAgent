package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.cacheHitRate
import com.wmobile.agent.domain.totalInputTokens
import com.wmobile.agent.runtime.ContextUsageSnapshot
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private data class ImageTarget(
    val title: String,
    val path: String? = null,
    val bytes: ByteArray? = null,
)

@Composable
fun ChatScreen(state: AppState, sessionId: String) {
    val sessions by state.sessions.collectAsState()
    val workspaces by state.workspaces.collectAsState()
    val models by state.models.collectAsState()
    val providers by state.providers.collectAsState()
    val messages by state.messages.collectAsState()
    val activeIds by state.activeSessionIds.collectAsState()
    val generatingIds by state.titleGenerationSessionIds.collectAsState()
    val contextUsage by state.contextUsage.collectAsState()
    val backgroundTasks by state.backgroundTasks.collectAsState()

    val session = sessions.firstOrNull { it.id == sessionId } ?: return
    val workspace = workspaces.firstOrNull { it.id == session.workspaceId }
    val model = models.firstOrNull { it.id == session.modelId }
    val provider = model?.let { m -> providers.firstOrNull { it.id == m.providerId } }
    val isActive = sessionId in activeIds
    val isGeneratingTitle = sessionId in generatingIds
    val sessionBackgroundTasks = remember(backgroundTasks, sessionId) {
        backgroundTasks.filter { it.sessionId == sessionId }
    }

    var showSettings by remember(sessionId) { mutableStateOf(false) }
    var showDeleteConfirm by remember(sessionId) { mutableStateOf(false) }
    var showBackgroundTaskPanel by remember(sessionId) { mutableStateOf(false) }
    var sessionKillTarget by remember { mutableStateOf<BackgroundTaskInfo?>(null) }
    var imageTarget by remember { mutableStateOf<ImageTarget?>(null) }

    val onLinkClick: (String) -> Unit = { raw ->
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            FileDialogs.openUrlInSystemBrowser(trimmed)
        } else {
            val resolved = resolveChatLink(trimmed, workspace?.rootPath)
            when {
                resolved == null -> state.toast("无法打开链接：$raw")
                !resolved.exists() -> state.toast("文件不存在：${resolved.path}")
                FileDialogs.isImageFile(resolved) -> imageTarget = ImageTarget(resolved.name, path = resolved.absolutePath)
                else -> FileDialogs.openWithDefaultApp(resolved)
            }
        }
    }

    LaunchedEffect(sessionId, messages.size, messages.lastOrNull()?.status) {
        state.refreshContextUsage(sessionId)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ChatHeader(
            state = state,
            session = session,
            workspace = workspace,
            modelName = model?.displayName,
            providerName = provider?.name,
            contextUsage = contextUsage,
            isActive = isActive,
            isGeneratingTitle = isGeneratingTitle,
            sessionBackgroundTasks = sessionBackgroundTasks,
            showBackgroundTaskPanel = showBackgroundTaskPanel,
            onToggleBackgroundTasks = { showBackgroundTaskPanel = !showBackgroundTaskPanel },
            onEditSettings = { showSettings = true },
            onDelete = { showDeleteConfirm = true },
        )
        val workspaceMissing = workspace == null || workspace.rootPath.isBlank() ||
            !runCatching { File(workspace.rootPath).isDirectory }.getOrDefault(false)
        if (session.archived) {
            BannerRow(
                text = "此会话已归档，仅供查看。所选工作区被删除时，其会话会自动归档。",
                container = MaterialTheme.colorScheme.tertiaryContainer,
                content = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
        if (workspaceMissing) {
            BannerRow(
                text = if (workspace == null) "会话所属工作区已不存在，文件与命令工具可能无法正常工作。"
                else "工作区目录不存在：${workspace.rootPath}（请到“工作区”修复或重建）。",
                container = MaterialTheme.colorScheme.errorContainer,
                content = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
        if (model == null) {
            BannerRow(
                text = "当前会话模型不存在，请点击“设置”重新选择模型。",
                container = MaterialTheme.colorScheme.errorContainer,
                content = MaterialTheme.colorScheme.onErrorContainer,
            )
        } else if (provider == null) {
            BannerRow(
                text = "模型所属供应商不存在，请前往“设置 → 模型与供应商”检查配置。",
                container = MaterialTheme.colorScheme.errorContainer,
                content = MaterialTheme.colorScheme.onErrorContainer,
            )
        }

        if (showBackgroundTaskPanel) {
            SessionBackgroundTasksPanel(
                state = state,
                tasks = sessionBackgroundTasks,
                onCollapse = { showBackgroundTaskPanel = false },
                onKill = { sessionKillTarget = it },
            )
        }

        if (messages.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                EmptyState(
                    icon = { Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(34.dp), tint = MaterialTheme.colorScheme.primary) },
                    title = "开始对话",
                    description = "已连接工作区：${workspace?.rootPath ?: "（未配置）"}\n" +
                        "可用 execute_command 直接运行 python3 / git / shell，文件工具管理当前目录，browser 与 web_fetch 调试网页。",
                )
            }
        } else {
            MessageList(
                messages = messages,
                modifier = Modifier.weight(1f),
                onLinkClick = onLinkClick,
                onImageClick = { attachment ->
                    imageTarget = ImageTarget(attachment.displayName, path = attachment.path)
                },
                onFileClick = { attachment ->
                    val f = File(attachment.path)
                    if (f.exists()) FileDialogs.openWithDefaultApp(f) else state.toast("文件不存在：${attachment.path}")
                },
            )
        }

        ChatComposer(
            state = state,
            session = session,
            workspace = workspace,
            isActive = isActive,
            onImageClick = {
                imageTarget = ImageTarget(it.displayName, path = it.path)
            },
        )
    }

    if (showSettings) {
        SessionSettingsDialog(state, session, onDismiss = { showSettings = false })
    }
    if (showDeleteConfirm) {
        ConfirmDialog(
            title = "删除会话",
            text = "确定删除会话“${session.title}”及其全部消息记录吗？此操作不可撤销。",
            confirmLabel = "删除",
            destructive = true,
            onConfirm = { state.deleteSession(sessionId) },
            onDismiss = { showDeleteConfirm = false },
        )
    }
    sessionKillTarget?.let { task ->
        ConfirmDialog(
            title = "结束后台任务",
            text = "确定结束后台任务 ${task.id}（${task.description}）吗？\n会立即终止该任务及其全部子进程。",
            confirmLabel = "结束任务",
            destructive = true,
            onConfirm = { state.killBackgroundTask(task.id) },
            onDismiss = { sessionKillTarget = null },
        )
    }
    imageTarget?.let { target ->
        ImageViewerDialog(
            title = target.title,
            bytes = target.bytes,
            path = target.path,
            onClose = { imageTarget = null },
        )
    }
}

private fun resolveChatLink(raw: String, workspaceRoot: String?): File? {
    val value = raw.trim()
    if (value.startsWith("file:", ignoreCase = true)) {
        return runCatching { File(java.net.URI(value)) }.getOrNull()
    }
    val rawPath = value.substringBefore('#').substringBefore('?')
    val file = if (rawPath.startsWith("/")) File(rawPath) else {
        val root = workspaceRoot?.takeIf { it.isNotBlank() } ?: return null
        File(root, rawPath)
    }
    return file
}

@Composable
private fun ChatHeader(
    state: AppState,
    session: Session,
    workspace: Workspace?,
    modelName: String?,
    providerName: String?,
    contextUsage: ContextUsageSnapshot?,
    isActive: Boolean,
    isGeneratingTitle: Boolean,
    sessionBackgroundTasks: List<BackgroundTaskInfo>,
    showBackgroundTaskPanel: Boolean,
    onToggleBackgroundTasks: () -> Unit,
    onEditSettings: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            session.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isActive) {
                            Spacer(Modifier.width(8.dp))
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        }
                        if (session.archived) {
                            Spacer(Modifier.width(8.dp))
                            StatusPill("已归档")
                        }
                        if (isGeneratingTitle) {
                            Spacer(Modifier.width(8.dp))
                            StatusPill("生成标题中")
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        buildString {
                            append(workspace?.name ?: "工作区缺失")
                            workspace?.rootPath?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                            append(" · ")
                            append(modelName ?: "模型缺失")
                            providerName?.takeIf { it.isNotBlank() }?.let { append("（").append(it).append("）") }
                            session.reasoningLevel?.takeIf { it.isNotBlank() }?.let { append(" · 思考:").append(it) }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (contextUsage != null) {
                    Spacer(Modifier.width(16.dp))
                    ContextUsageBar(contextUsage)
                }
                Spacer(Modifier.width(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val runningCount = sessionBackgroundTasks.count { it.status == BackgroundTaskStatus.RUNNING }
                    val badgeText = when {
                        runningCount > 0 -> runningCount.toString()
                        sessionBackgroundTasks.isNotEmpty() -> sessionBackgroundTasks.size.toString()
                        else -> null
                    }
                    IconButton(
                        onClick = onToggleBackgroundTasks,
                        modifier = Modifier.testTag("session-background-tasks-toggle"),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.Build,
                                contentDescription = if (showBackgroundTaskPanel) "收起本会话后台任务" else "查看本会话后台任务",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (badgeText != null) {
                                Surface(
                                    color = if (runningCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = if (runningCount > 0) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.align(Alignment.TopEnd).offset(x = 7.dp, y = (-5).dp),
                                ) {
                                    Text(
                                        badgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 9.sp,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    TextButton(onClick = onEditSettings, enabled = !session.archived) { Text("设置") }
                    TextButton(
                        onClick = { state.generateTitle(session.id) },
                        enabled = !session.archived && !isGeneratingTitle,
                    ) { Text("生成标题") }
                    TextButton(
                        onClick = { state.compressSession(session.id) },
                        enabled = !session.archived && !isGeneratingTitle,
                    ) { Text("压缩") }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "删除会话", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun ContextUsageBar(usage: ContextUsageSnapshot) {
    val window = usage.contextWindowTokens.coerceAtLeast(1)
    val ratio = (usage.inputTokens.toFloat() / window.toFloat()).coerceIn(0f, 1f)
    val warn = ratio >= 0.85f
    Column(modifier = Modifier.width(190.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "上下文${if (usage.estimated) "（估算）" else ""}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${formatCount(usage.inputTokens)} / ${formatCount(usage.contextWindowTokens.toLong())} · ${(ratio * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { ratio },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
        val cacheRate = usage.cacheHitRate
        if (cacheRate != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                "缓存命中 ${(cacheRate * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BannerRow(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.ErrorOutline, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MessageList(
    messages: List<Message>,
    modifier: Modifier = Modifier,
    onLinkClick: (String) -> Unit,
    onImageClick: (Attachment) -> Unit,
    onFileClick: (Attachment) -> Unit,
) {
    val listState = rememberLazyListState()
    val lastLength = messages.lastOrNull()?.content?.length ?: 0
    val lastReasoningLength = messages.lastOrNull()?.reasoning?.length ?: 0
    LaunchedEffect(messages.size, lastLength, lastReasoningLength) {
        if (messages.isNotEmpty()) {
            runCatching { listState.scrollToItem(messages.lastIndex) }
        }
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth().testTag("chat_messages"),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(messages, key = { it.id }) { message ->
            MessageRow(
                message = message,
                onLinkClick = onLinkClick,
                onImageClick = onImageClick,
                onFileClick = onFileClick,
            )
        }
    }
}

@Composable
private fun MessageRow(
    message: Message,
    onLinkClick: (String) -> Unit,
    onImageClick: (Attachment) -> Unit,
    onFileClick: (Attachment) -> Unit,
) {
    when (message.role) {
        MessageRole.USER -> UserBubble(message, onLinkClick, onImageClick, onFileClick)
        MessageRole.ASSISTANT -> AssistantBubble(message, onLinkClick)
        MessageRole.TOOL -> ToolResultBubble(message, onLinkClick)
        MessageRole.SYSTEM -> SystemBubble(message, onLinkClick)
        MessageRole.REMINDER -> CollapsibleReminder(message, onLinkClick)
        MessageRole.SUMMARY -> SummaryBubble(message, onLinkClick)
    }
}

@Composable
private fun UserBubble(
    message: Message,
    onLinkClick: (String) -> Unit,
    onImageClick: (Attachment) -> Unit,
    onFileClick: (Attachment) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 820.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (message.content.isNotBlank()) {
                    MarkdownText(
                        markdown = message.content,
                        onLinkClick = onLinkClick,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                if (message.attachments.isNotEmpty()) {
                    if (message.content.isNotBlank()) Spacer(Modifier.height(8.dp))
                    AttachmentGallery(message.attachments, onLinkClick, onImageClick, onFileClick)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    formatTime(message.createdAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.65f),
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }
}

@Composable
private fun AssistantBubble(
    message: Message,
    onLinkClick: (String) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.widthIn(max = 960.dp).fillMaxWidth(0.92f),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (message.reasoning.isNotBlank()) {
                    ReasoningSection(message)
                    if (message.content.isNotBlank() || message.toolCalls.isNotEmpty()) Spacer(Modifier.height(8.dp))
                }
                if (message.content.isNotBlank()) {
                    MarkdownText(
                        markdown = message.content,
                        onLinkClick = onLinkClick,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (message.toolCalls.isNotEmpty()) {
                    if (message.content.isNotBlank()) Spacer(Modifier.height(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        message.toolCalls.forEach { call -> ToolCallCard(call) }
                    }
                }
                if (message.status == MessageStatus.STREAMING) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (message.content.isEmpty() && message.reasoning.isNotEmpty()) "思考中…" else "生成中…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!message.errorText.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(Icons.Default.ErrorOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(message.errorText, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (message.tokenUsage != null || message.status == MessageStatus.COMPLETE) {
                    Spacer(Modifier.height(7.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        message.tokenUsage?.let { usage ->
                            TokenStats(usage, Modifier.weight(1f))
                        }
                        if (message.tokenUsage == null) Spacer(Modifier.weight(1f))
                        Text(
                            formatTime(message.createdAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReasoningSection(message: Message) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (message.status == MessageStatus.STREAMING) "思考中…（${message.reasoning.length} 字符）" else "思考过程（${message.reasoning.length} 字符）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                SelectionContainer {
                    Text(
                        message.reasoning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallCard(call: ToolCall) {
    var expanded by remember(call.id) { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill("工具调用", containerColor = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer)
                Spacer(Modifier.width(8.dp))
                Text(
                    call.name,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    call.id.take(18),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    modifier = Modifier.size(18.dp),
                )
            }
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                val prettyArgs = remember(call.argumentsJson) { prettyJson(call.argumentsJson) }
                SelectionContainer {
                    Text(
                        prettyArgs,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (call.argumentsJson.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    call.argumentsJson.replace(Regex("\\s+"), " ").take(160),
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
private fun ToolResultBubble(message: Message, onLinkClick: (String) -> Unit) {
    val longContent = message.content.length > 1400
    var expanded by remember(message.id) { mutableStateOf(!longContent) }
    val shown = if (expanded || message.content.length <= 1400) message.content else message.content.take(1200) + "\n…（已截断，点击展开查看全部 ${message.content.length} 字符）"
    val isPlainOutput = message.toolName in setOf(
        "execute_command", "read_text", "write_text", "append_text", "replace_text", "delete_file",
        "list_files", "background_task_wait", "background_task_output", "background_task_kill",
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.widthIn(max = 960.dp).fillMaxWidth(0.92f),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        "工具结果 · ${message.toolName ?: "unknown"}",
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    CopyButton(message.content)
                }
                Spacer(Modifier.height(5.dp))
                if (isPlainOutput) {
                    SelectionContainer {
                        Text(
                            shown,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                } else {
                    MarkdownText(
                        markdown = shown,
                        onLinkClick = onLinkClick,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (longContent) {
                    TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text(if (expanded) "收起" else "展开全部（${message.content.length} 字符）", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemBubble(message: Message, onLinkClick: (String) -> Unit) {
    val isError = message.status == MessageStatus.ERROR ||
        message.content.contains("失败") || message.content.contains("错误")
    Surface(
        color = if (isError) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f) else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                if (isError) Icons.Default.ErrorOutline else Icons.Default.Info,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("系统", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                MarkdownText(
                    markdown = message.content,
                    onLinkClick = onLinkClick,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Unspecified,
                    selectable = true,
                )
            }
            Text(
                formatTime(message.createdAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CollapsibleReminder(message: Message, onLinkClick: (String) -> Unit) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "系统提醒 / 工作区指令（${message.content.length} 字符）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                MarkdownText(
                    markdown = message.content,
                    onLinkClick = onLinkClick,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SummaryBubble(message: Message, onLinkClick: (String) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("上下文摘要", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Text(formatTime(message.createdAt), style = MaterialTheme.typography.labelSmall)
            }
            Spacer(Modifier.height(6.dp))
            MarkdownText(
                markdown = message.content,
                onLinkClick = onLinkClick,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

@Composable
private fun AttachmentGallery(
    attachments: List<Attachment>,
    onLinkClick: (String) -> Unit,
    onImageClick: (Attachment) -> Unit,
    onFileClick: (Attachment) -> Unit,
) {
    val images = attachments.filter { it.kind == AttachmentKind.IMAGE }
    val files = attachments.filter { it.kind != AttachmentKind.IMAGE }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (images.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                images.forEach { attachment ->
                    Column(
                        modifier = Modifier
                            .width(170.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onImageClick(attachment) },
                    ) {
                        FileImage(
                            path = attachment.path,
                            contentDescription = attachment.displayName,
                            modifier = Modifier.fillMaxWidth().height(115.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            attachment.displayName,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        files.forEach { attachment ->
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.clickable { onFileClick(attachment) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f, fill = false)) {
                        Text(attachment.displayName, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            when (attachment.kind) {
                                AttachmentKind.TEXT_CONTENT -> "文本内容（${attachment.textContent?.length ?: 0} 字符）· ${attachment.path}"
                                AttachmentKind.TEXT_PATH -> "文本文件 · ${attachment.path}"
                                else -> "文件 · ${attachment.path}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TokenStats(usage: TokenUsage, modifier: Modifier = Modifier) {
    val parts = buildList {
        add("输入 ${formatCount(usage.totalInputTokens)}")
        add("输出 ${formatCount(usage.outputTokens)}")
        usage.cacheHitRate?.let { rate -> add("缓存命中 ${(rate * 100).roundToInt()}%") }
    }
    Text(
        parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

@Composable
private fun ChatComposer(
    state: AppState,
    session: Session,
    workspace: Workspace?,
    isActive: Boolean,
    onImageClick: (Attachment) -> Unit,
) {
    val text by state.composerText.collectAsState()
    val attachments by state.composerAttachments.collectAsState()

    Surface(color = MaterialTheme.colorScheme.surface) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (session.archived) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "此会话已归档，仅供查看；无法继续发送消息。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                if (attachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        attachments.forEachIndexed { index, attachment ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 6.dp, end = 2.dp, top = 5.dp, bottom = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (attachment.kind == AttachmentKind.IMAGE) {
                                        FileImage(
                                            path = attachment.path,
                                            contentDescription = attachment.displayName,
                                            modifier = Modifier.size(42.dp).clip(RoundedCornerShape(6.dp)).clickable { onImageClick(attachment) },
                                            contentScale = ContentScale.Crop,
                                        )
                                        Spacer(Modifier.width(7.dp))
                                    } else {
                                        Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    Column(modifier = Modifier.widthIn(max = 190.dp)) {
                                        Text(attachment.displayName, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            when (attachment.kind) {
                                                AttachmentKind.IMAGE -> attachment.mimeType
                                                AttachmentKind.TEXT_CONTENT -> "文本 · ${attachment.textContent?.length ?: 0} 字符"
                                                AttachmentKind.TEXT_PATH -> "文本文件"
                                                else -> attachment.mimeType.ifBlank { "文件" }
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                    IconButton(
                                        onClick = { state.removeComposerAttachment(index) },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "移除附件", modifier = Modifier.size(15.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    IconButton(
                        onClick = {
                            val files = FileDialogs.chooseFiles(
                                title = "添加附件",
                                allowMultiple = true,
                                initialDir = workspace?.rootPath?.takeIf { it.isNotBlank() }?.let { File(it) },
                            )
                            if (files.isNotEmpty()) state.addAttachmentFiles(files)
                        },
                    ) {
                        Icon(Icons.Default.AttachFile, contentDescription = "添加文件附件")
                    }
                    IconButton(onClick = { state.addClipboardImage() }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = "粘贴剪贴板图片")
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { state.onComposerTextChange(it) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 56.dp)
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown &&
                                    event.key == Key.Enter &&
                                    (event.isMetaPressed || event.isCtrlPressed)
                                ) {
                                    if (!isActive) state.sendMessage()
                                    true
                                } else {
                                    false
                                }
                            },
                        placeholder = { Text("输入消息…（⌘↵ 发送，Enter 换行）") },
                        maxLines = 8,
                    )
                    Spacer(Modifier.width(10.dp))
                    if (isActive) {
                        OutlinedButton(
                            onClick = { state.stopSession(session.id) },
                            modifier = Modifier.height(56.dp),
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("停止")
                        }
                    } else {
                        Button(
                            onClick = { state.sendMessage() },
                            enabled = text.isNotBlank() || attachments.isNotEmpty(),
                            modifier = Modifier.height(56.dp),
                        ) {
                            Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("发送")
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "⌘↵ 发送 · Enter 换行 · 支持图片/文本附件与剪贴板图片；内容由当前模型流式生成。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
    }
}

private fun formatCount(value: Long): String = when {
    value >= 1_000_000 -> String.format(Locale.ROOT, "%.1fM", value / 1_000_000.0)
    value >= 1_000 -> String.format(Locale.ROOT, "%.1fk", value / 1_000.0)
    else -> value.toString()
}

private fun formatTime(millis: Long): String =
    SimpleTime.format(millis)

private object SimpleTime {
    private val format = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
    fun format(millis: Long): String = synchronized(format) { format.format(java.util.Date(millis)) }
}

private fun prettyJson(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "{}"
    return runCatching {
        val element = Json.parseToJsonElement(trimmed)
        Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), element)
    }.getOrDefault(trimmed)
}
