package com.wmobile.agent.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.SessionHistoryPolicy
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.command.BackgroundTaskInfo
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.cacheHitRate
import com.wmobile.agent.domain.totalInputTokens
import com.wmobile.agent.tts.TtsOwnerKeys
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: AgentViewModel,
    sessionId: String,
) {
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val models by viewModel.models.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val activeSessionIds by viewModel.activeSessionIds.collectAsStateWithLifecycle()
    val titleGenerationSessionIds by viewModel.titleGenerationSessionIds.collectAsStateWithLifecycle()
    val composerText by viewModel.composerText.collectAsStateWithLifecycle()
    val composerAttachments by viewModel.composerAttachments.collectAsStateWithLifecycle()
    val isImporting by viewModel.isImportingAttachments.collectAsStateWithLifecycle()
    val pendingTextImport by viewModel.pendingTextImport.collectAsStateWithLifecycle()
    val contextUsage by viewModel.contextUsage.collectAsStateWithLifecycle()
    val backgroundTasks by viewModel.backgroundTasks.collectAsStateWithLifecycle()
    val activeTtsOwnerKey by remember(sessionId) {
        viewModel.ttsPlaybackState
            .map { state -> if (state.active) state.ownerKey else null }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val ttsAutoReadAnswers by viewModel.ttsAutoReadAnswers.collectAsStateWithLifecycle()

    DisposableEffect(sessionId) {
        onDispose {
            viewModel.stopTtsForOwnerPrefix(TtsOwnerKeys.chatSessionPrefix(sessionId))
        }
    }

    val session = sessions.firstOrNull { it.id == sessionId }
    if (session == null) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = { Text("会话") },
                navigationIcon = {
                    IconButton(onClick = { viewModel.selectSession(null) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }
        return
    }

    val workspace = workspaces.firstOrNull { it.id == session.workspaceId }
    val model = models.firstOrNull { it.id == session.modelId }
    val providerName = providers.firstOrNull { it.id == model?.providerId }?.name
    val isActive = sessionId in activeSessionIds
    val isGeneratingTitle = sessionId in titleGenerationSessionIds
    val isArchived = session.archived
    val ttsOpenedAt = remember(sessionId) { System.currentTimeMillis() }
    val ttsStreamingKeys = remember(sessionId) { mutableSetOf<String>() }
    val ttsSeenKeys = remember(sessionId) { mutableSetOf<String>() }
    val ttsSpokenKeys = remember(sessionId) { mutableSetOf<String>() }
    LaunchedEffect(sessionId, messages, ttsAutoReadAnswers, isArchived) {
        for (message in messages) {
            if (message.sessionId != sessionId) continue
            val key = messageKey(message)
            if (message.role == MessageRole.ASSISTANT && message.status == MessageStatus.STREAMING) {
                ttsStreamingKeys.add(key)
                continue
            }
            if (message.role != MessageRole.ASSISTANT) continue
            val wasStreaming = ttsStreamingKeys.remove(key)
            if (message.status != MessageStatus.COMPLETE || message.toolCalls.isNotEmpty()) continue
            val firstSeen = ttsSeenKeys.add(key)
            if (!firstSeen) continue
            if (message.content.isBlank()) continue
            if (!ttsAutoReadAnswers || isArchived) continue
            if (!wasStreaming && message.createdAt < ttsOpenedAt) continue
            if (!ttsSpokenKeys.add(key)) continue
            viewModel.speakAssistantMessage(sessionId, message)
        }
    }
    val sessionBackgroundTasks = remember(backgroundTasks, sessionId) {
        backgroundTasks.filter { it.sessionId == sessionId }
    }
    var showBackgroundTaskPanel by rememberSaveable(sessionId) { mutableStateOf(false) }
    var sessionKillTarget by remember { mutableStateOf<BackgroundTaskInfo?>(null) }
    var showEditDialog by rememberSaveable(sessionId) { mutableStateOf(false) }
    var editMessageTarget by remember(sessionId) { mutableStateOf<Message?>(null) }

    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val markdownLinkHandler = remember(viewModel, context, workspace) {
        { url: String -> viewModel.openMarkdownLink(context, url, workspace) }
    }
    val scope = rememberCoroutineScope()
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val picked = withContext(Dispatchers.IO) {
                    resolvePickedFiles(context, uris)
                }
                viewModel.onFilesPicked(picked)
            }
        }
    }
    var pendingCameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { captured ->
        val uri = pendingCameraUri
        val path = pendingCameraPath
        if (captured && uri != null && path != null) {
            viewModel.onFilesPicked(
                listOf(PickedFile(uri, File(path).name, "image/jpeg")),
            )
        } else if (path != null) {
            File(path).delete()
        }
        pendingCameraUri = null
        pendingCameraPath = null
    }

    LaunchedEffect(
        sessionId,
        session.modelId,
        session.contextStartMessageId,
        messages.size,
        messages.lastOrNull()?.status,
    ) {
        viewModel.refreshContextUsage(sessionId)
    }

    CompositionLocalProvider(LocalMarkdownLinkHandler provides markdownLinkHandler) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        TopAppBar(
            title = {
                Column {
                    Text(
                        text = session.title.ifBlank { "未命名会话" },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            append(workspace?.name ?: "未知工作区")
                            append(" · ")
                            append(model?.displayName ?: "未配置模型")
                            providerName?.let { append(" · ").append(it) }
                            session.reasoningLevel?.takeIf { it.isNotBlank() }?.let {
                                append(" · 思考强度 ").append(reasoningLevelLabel(it))
                            }
                            if (isArchived) append(" · 已归档")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = { viewModel.selectSession(null) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回会话列表")
                }
            },
            actions = {
                IconButton(onClick = { showBackgroundTaskPanel = !showBackgroundTaskPanel }) {
                    val runningCount = sessionBackgroundTasks.count { it.status == BackgroundTaskStatus.RUNNING }
                    val badgeText = when {
                        runningCount > 0 -> runningCount.toString()
                        sessionBackgroundTasks.isNotEmpty() -> sessionBackgroundTasks.size.toString()
                        else -> null
                    }
                    BadgedBox(
                        badge = {
                            if (badgeText != null) {
                                Badge { Text(badgeText) }
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Build,
                            contentDescription = if (showBackgroundTaskPanel) "收起本会话后台任务" else "查看本会话后台任务",
                        )
                    }
                }
                if (!isArchived) {
                    IconButton(onClick = { showEditDialog = true }) {
                        Icon(Icons.Default.Edit, contentDescription = "编辑会话设置")
                    }
                }
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = workspace?.rootPath ?: "未知工作区路径",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!isArchived) {
                TextButton(
                    onClick = { viewModel.compressSession(sessionId) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text("压缩上下文")
                }
                TextButton(
                    onClick = { viewModel.generateTitle(sessionId) },
                    enabled = !isGeneratingTitle,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    if (isGeneratingTitle) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("生成中…")
                    } else {
                        Text("生成标题")
                    }
                }
            }
        }

        contextUsage?.let { usage ->
            val ratio = if (usage.contextWindowTokens > 0) {
                usage.inputTokens.toDouble() / usage.contextWindowTokens.toDouble()
            } else {
                0.0
            }
            Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = buildString {
                            append("上下文 ")
                            append(usage.inputTokens)
                            append(" / ")
                            append(usage.contextWindowTokens)
                            append(" · ")
                            append(formatPercent(ratio))
                            append(
                                when {
                                    usage.providerBaselineTokens != null -> " · 供应商+增量估算"
                                    usage.estimated -> " · 估算"
                                    else -> " · 供应商"
                                },
                            )
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    usage.cacheHitRate?.let { hitRate ->
                        Text(
                            text = "缓存命中率 ${formatPercent(hitRate)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                LinearProgressIndicator(
                    progress = { ratio.toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (isActive) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "运行中 · 并行 ${activeSessionIds.size} 个会话",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { viewModel.stopSession(sessionId) }) {
                        Text("停止运行", color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            }
        }

        if (showBackgroundTaskPanel) {
            val runningCount = sessionBackgroundTasks.count { it.status == BackgroundTaskStatus.RUNNING }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "本会话后台任务（运行中 $runningCount · 共 ${sessionBackgroundTasks.size}）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { showBackgroundTaskPanel = false },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text("收起")
                        }
                    }
                    if (sessionBackgroundTasks.isEmpty()) {
                        Text(
                            text = "本会话暂无后台任务",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        sessionBackgroundTasks.forEach { task ->
                            key(task.id) {
                                BackgroundTaskCard(
                                    task = task,
                                    viewModel = viewModel,
                                    onKill = { sessionKillTarget = task },
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider()
        }

        MessageList(
            messages = messages,
            sessionId = sessionId,
            modifier = Modifier.weight(1f),
            actionsVisible = !isArchived,
            actionsEnabled = !isActive && !isArchived,
            onEditMessage = { editMessageTarget = it },
            onBranchMessage = { viewModel.branchSessionFromMessage(it) },
            activeTtsOwnerKey = activeTtsOwnerKey,
            onSpeakMessage = { message -> viewModel.speakAssistantMessage(sessionId, message) },
            onStopTts = { viewModel.stopTts() },
        )

        HorizontalDivider()

        if (isArchived) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "已归档，仅供查看",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
        } else {

        if (composerAttachments.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(composerAttachments) { index, attachment ->
                    ComposerAttachmentChip(
                        attachment = attachment,
                        onRemove = { viewModel.removeComposerAttachment(index) },
                    )
                }
            }
        }

        if (isImporting) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "正在导入附件…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (composerAttachments.any { it.kind == AttachmentKind.IMAGE } && model?.supportsImages == false) {
            Text(
                text = "当前模型不支持图片输入，发送时会将图片作为文件路径提供",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            IconButton(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                Icon(Icons.Default.AttachFile, contentDescription = "添加附件")
            }
            IconButton(
                onClick = {
                    runCatching {
                        val photoFile = File(context.cacheDir, "camera/photo_${System.currentTimeMillis()}.jpg")
                        check(photoFile.parentFile?.mkdirs() == true || photoFile.parentFile?.isDirectory == true)
                        val uri = FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.files",
                            photoFile,
                        )
                        pendingCameraUri = uri
                        pendingCameraPath = photoFile.absolutePath
                        cameraLauncher.launch(uri)
                    }.onFailure { error ->
                        pendingCameraUri = null
                        pendingCameraPath = null
                        Toast.makeText(context, "无法打开相机：${error.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
                    }
                },
            ) {
                Icon(Icons.Default.PhotoCamera, contentDescription = "拍照")
            }
            OutlinedTextField(
                value = composerText,
                onValueChange = viewModel::onComposerTextChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text("输入消息…") },
                maxLines = 6,
            )
            Spacer(Modifier.width(4.dp))
            IconButton(
                onClick = {
                    keyboardController?.hide()
                    viewModel.sendMessage()
                },
                enabled = !isImporting &&
                    pendingTextImport == null &&
                    (composerText.isNotBlank() || composerAttachments.isNotEmpty()),
            ) {
                Icon(Icons.Default.Send, contentDescription = "发送")
            }
        }
        }
    }
    }

    if (showEditDialog && !isArchived) {
        EditSessionDialog(
            session = session,
            models = models,
            providers = providers,
            titleGenerating = isGeneratingTitle,
            onDismiss = { showEditDialog = false },
            onSave = { title, modelId, threshold, reasoningLevel ->
                viewModel.updateSession(
                    sessionId,
                    title,
                    modelId,
                    threshold,
                    reasoningLevel,
                )
                showEditDialog = false
            },
        )
    }

    val editTarget = editMessageTarget
    if (editTarget != null && !isArchived) {
        EditMessageDialog(
            message = editTarget,
            messages = messages,
            sessionContextStartId = session.contextStartMessageId,
            enabled = !isActive && !isArchived,
            onDismiss = { editMessageTarget = null },
            onConfirm = { text ->
                editMessageTarget = null
                viewModel.editUserMessageAndRegenerate(editTarget, text)
            },
        )
    }

    val pendingText = pendingTextImport
    if (pendingText != null && !isArchived) {
        AlertDialog(
            onDismissRequest = { viewModel.skipPendingTextImport() },
            title = { Text("添加文本文件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "文件：${pendingText.file.displayName}",
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "加入路径：仅记录文件路径。\n加入内容：读取文本内容并加入上下文。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { viewModel.skipPendingTextImport() },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("取消")
                    }
                    TextButton(
                        onClick = { viewModel.resolvePendingTextImport(false) },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("加入路径")
                    }
                    TextButton(
                        onClick = { viewModel.resolvePendingTextImport(true) },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("加入内容")
                    }
                }
            },
        )
    }
    val taskToKill = sessionKillTarget
    if (taskToKill != null) {
        BackgroundTaskKillDialog(
            task = taskToKill,
            onDismiss = { sessionKillTarget = null },
            onConfirm = {
                viewModel.killBackgroundTask(taskToKill.id)
                sessionKillTarget = null
            },
        )
    }
}

@Composable
private fun MessageList(
    messages: List<Message>,
    sessionId: String,
    modifier: Modifier = Modifier,
    actionsVisible: Boolean = true,
    actionsEnabled: Boolean = true,
    onEditMessage: (Message) -> Unit = {},
    onBranchMessage: (Message) -> Unit = {},
    activeTtsOwnerKey: String? = null,
    onSpeakMessage: (Message) -> Unit = {},
    onStopTts: () -> Unit = {},
) {
    val listState = rememberLazyListState()
    var followBottom by remember(sessionId) { mutableStateOf(true) }
    var userScrolling by remember(sessionId) { mutableStateOf(false) }

    LaunchedEffect(listState, sessionId) {
        launch {
            listState.interactionSource.interactions.collect { interaction ->
                if (interaction is DragInteraction.Start) {
                    userScrolling = true
                }
            }
        }
        snapshotFlow {
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            val atBottom = layout.totalItemsCount == 0 ||
                (last != null &&
                    last.index >= layout.totalItemsCount - 1 &&
                    last.offset + last.size >= layout.viewportEndOffset - 4)
            Triple(listState.isScrollInProgress, userScrolling, atBottom)
        }.collect { (inProgress, scrollingByUser, atBottom) ->
            if (scrollingByUser) {
                followBottom = atBottom
                if (!inProgress) {
                    userScrolling = false
                }
            }
        }
    }

    val lastMessage = messages.lastOrNull()
    val contentTick = lastMessage?.let { message ->
        message.content.length +
            message.reasoning.length +
            message.attachments.size +
            message.toolCalls.sumOf { it.id.length + it.name.length + it.argumentsJson.length } +
            message.status.ordinal
    } ?: 0

    LaunchedEffect(messages.size, contentTick, sessionId) {
        if (messages.isNotEmpty() && followBottom) {
            listState.scrollToItem(messages.lastIndex)
            listState.scrollBy(100_000f)
        }
    }

    var previewSelection by remember(sessionId) { mutableStateOf<ImagePreviewKey?>(null) }
    val imageItems = remember(messages) { buildImagePreviewItems(messages) }

    if (messages.isEmpty()) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Icon(
                    imageVector = Icons.Default.Chat,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(16.dp).size(32.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = "开始新的对话",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "输入消息、拍照或添加附件\n支持 Markdown 显示",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(messages, key = { messageKey(it) }) { message ->
                MessageBubble(
                    message = message,
                    onImageClick = { attachmentIndex ->
                        previewSelection = ImagePreviewKey(messageKey(message), attachmentIndex)
                    },
                    showActions = actionsVisible,
                    actionsEnabled = actionsEnabled,
                    onEdit = { onEditMessage(message) },
                    onBranch = { onBranchMessage(message) },
                    activeTtsOwnerKey = activeTtsOwnerKey,
                    onSpeak = { onSpeakMessage(message) },
                    onStopTts = onStopTts,
                )
            }
        }
    }

    previewSelection?.let { selection ->
        ImagePreviewDialog(
            items = imageItems,
            initialKey = selection,
            onDismiss = { previewSelection = null },
        )
    }
}

internal fun messageKey(message: Message): String {
    return if (message.id != 0L) {
        "msg-${message.id}"
    } else {
        "tmp-${message.createdAt}-${message.role.name}-${message.toolCallId ?: ""}"
    }
}

@Composable
private fun EditMessageDialog(
    message: Message,
    messages: List<Message>,
    sessionContextStartId: Long?,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(message.id) { mutableStateOf(message.content) }
    val laterMessages = remember(messages, message.id) {
        messages.filter { it.id > message.id }
    }
    val removesCurrentSummary = sessionContextStartId != null &&
        laterMessages.any { it.id == sessionContextStartId }
    val removesAnySummary = laterMessages.any { it.role == MessageRole.SUMMARY }
    val attachmentCount = message.attachments.size
    val canConfirm = enabled && (text.isNotBlank() || attachmentCount > 0)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("修改消息") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = enabled,
                    placeholder = { Text("输入消息内容…") },
                    minLines = 3,
                    maxLines = 8,
                )
                val warning = if (laterMessages.isEmpty()) {
                    "保存后将重新生成回复。"
                } else {
                    "保存后将删除此消息之后的 ${laterMessages.size} 条消息并重新生成回复。"
                }
                Text(
                    text = warning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (removesCurrentSummary) {
                    Text(
                        text = "当前压缩摘要位于此消息之后，修改后会一并移除，新的上下文起点会自动回退到更早的摘要或完整历史。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (removesAnySummary) {
                    Text(
                        text = "后续消息中的上下文摘要也会被移除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (attachmentCount > 0) {
                    Text(
                        text = "原消息的 $attachmentCount 个附件会保留。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text) },
                enabled = canConfirm,
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Text("修改并重新生成")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun MessageBubble(
    message: Message,
    onImageClick: (Int) -> Unit,
    showActions: Boolean,
    actionsEnabled: Boolean,
    onEdit: () -> Unit,
    onBranch: () -> Unit,
    activeTtsOwnerKey: String? = null,
    onSpeak: () -> Unit = {},
    onStopTts: () -> Unit = {},
) {
    when (message.role) {
        MessageRole.USER -> UserBubble(
            message = message,
            onImageClick = onImageClick,
            showActions = showActions,
            actionsEnabled = actionsEnabled,
            onEdit = onEdit,
        )
        MessageRole.ASSISTANT -> AssistantBubble(
            message = message,
            onImageClick = onImageClick,
            showActions = showActions,
            actionsEnabled = actionsEnabled,
            onBranch = onBranch,
            activeTtsOwnerKey = activeTtsOwnerKey,
            onSpeak = onSpeak,
            onStopTts = onStopTts,
        )
        MessageRole.TOOL -> ToolResultBubble(message, onImageClick)
        MessageRole.SYSTEM -> SystemBubble(message, onImageClick)
        MessageRole.SUMMARY -> SummaryBubble(message, onImageClick)
        MessageRole.REMINDER -> ReminderBubble(message, onImageClick)
    }
}

@Composable
private fun UserBubble(
    message: Message,
    onImageClick: (Int) -> Unit,
    showActions: Boolean,
    actionsEnabled: Boolean,
    onEdit: () -> Unit,
) {
    val canEdit = SessionHistoryPolicy.isEditableUserMessage(message)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp),
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.widthIn(max = 360.dp),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (message.attachments.isNotEmpty()) {
                    AttachmentGallery(
                        attachments = message.attachments,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        onImageClick = onImageClick,
                    )
                }
                if (message.content.isNotBlank()) {
                    MarkdownText(
                        content = message.content,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
        if (showActions && canEdit) {
            Row(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canEdit) {
                    MessageActionButton(
                        label = "修改",
                        enabled = actionsEnabled,
                        onClick = onEdit,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageActionButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = contentColor,
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun AssistantBubble(
    message: Message,
    onImageClick: (Int) -> Unit,
    showActions: Boolean,
    actionsEnabled: Boolean,
    onBranch: () -> Unit,
    activeTtsOwnerKey: String? = null,
    onSpeak: () -> Unit = {},
    onStopTts: () -> Unit = {},
) {
    val stateKey = if (message.id != 0L) message.id else message.createdAt
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start,
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 20.dp),
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.widthIn(max = 380.dp),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (message.reasoning.isNotBlank()) {
                        ExpandableReasoning(
                            stateKey = stateKey,
                            reasoning = message.reasoning,
                            streaming = message.status == MessageStatus.STREAMING,
                        )
                    }
                    if (message.attachments.isNotEmpty()) {
                        AttachmentGallery(
                            attachments = message.attachments,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            onImageClick = onImageClick,
                        )
                    }
                    if (message.content.isNotBlank()) {
                        MarkdownText(
                            content = message.content,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (message.toolCalls.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            message.toolCalls.forEachIndexed { index, call ->
                                val callKey = call.id.ifBlank { "idx-$index" }
                                key(callKey) {
                                    ToolCallCard(
                                        stateKey = stateKey,
                                        callKey = callKey,
                                        call = call,
                                    )
                                }
                            }
                        }
                    }
                    message.tokenUsage?.let { usage ->
                        TokenUsageCacheStats(usage = usage)
                    }
                    when {
                        message.status == MessageStatus.STREAMING -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (message.content.isBlank() && message.reasoning.isBlank() && message.toolCalls.isEmpty()) {
                                        "正在生成…"
                                    } else {
                                        "生成中…"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        message.status == MessageStatus.ERROR -> {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "生成出错",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                message.errorText?.trim()?.takeIf { it.isNotEmpty() }?.let { error ->
                                    SelectionContainer {
                                        Text(
                                            text = error,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }

                        message.content.isBlank() && message.reasoning.isBlank() && message.toolCalls.isEmpty() -> {
                            Text(
                                text = "（无内容）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        val canBranch = SessionHistoryPolicy.canBranchFrom(message)
        val canRead = message.status == MessageStatus.COMPLETE &&
            message.toolCalls.isEmpty() &&
            message.content.isNotBlank()
        if (showActions && (canBranch || canRead)) {
            Row(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canBranch) {
                    MessageActionButton(
                        label = "分支",
                        enabled = actionsEnabled,
                        onClick = onBranch,
                    )
                }
                if (canRead) {
                    val ownerKey = TtsOwnerKeys.chat(message.sessionId, message.id)
                    val speaking = activeTtsOwnerKey == ownerKey
                    MessageActionButton(
                        label = if (speaking) "停止" else "朗读",
                        enabled = if (speaking) true else actionsEnabled,
                        onClick = {
                            if (speaking) {
                                onStopTts()
                            } else {
                                onSpeak()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ExpandableReasoning(
    stateKey: Long,
    reasoning: String,
    streaming: Boolean,
) {
    var expanded by rememberSaveable(stateKey, "reasoning") { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起思考" else "展开思考",
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "思考过程",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                )
                if (streaming) {
                    Text(
                        text = "思考中",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (expanded) {
                HorizontalDivider()
                SelectionContainer {
                    Text(
                        text = reasoning,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallCard(
    stateKey: Long,
    callKey: String,
    call: ToolCall,
) {
    var expanded by rememberSaveable(stateKey, callKey, "tool-call") { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Build,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "工具调用：${call.name}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起工具调用" else "展开工具调用",
                    modifier = Modifier.size(18.dp),
                )
            }
            if (expanded) {
                HorizontalDivider()
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "参数",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        SelectionContainer {
                            Text(
                                text = call.argumentsJson.ifBlank { "（无参数）" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolResultBubble(message: Message, onImageClick: (Int) -> Unit) {
    val stateKey = if (message.id != 0L) message.id else message.createdAt
    var expanded by rememberSaveable(stateKey, "tool-result") { mutableStateOf(false) }
    Row(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Build,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (message.status == MessageStatus.ERROR) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "工具结果${message.toolName?.let { "：$it" } ?: ""}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (message.status == MessageStatus.ERROR) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "收起工具结果" else "展开工具结果",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (expanded) {
                    HorizontalDivider()
                    if (message.attachments.isNotEmpty()) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            AttachmentGallery(
                                attachments = message.attachments,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                onImageClick = onImageClick,
                            )
                        }
                    }
                    SelectionContainer {
                        Text(
                            text = message.content.ifBlank { "（空结果）" },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemBubble(message: Message, onImageClick: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "系统",
                    style = MaterialTheme.typography.labelSmall,
                )
                if (message.attachments.isNotEmpty()) {
                    AttachmentGallery(
                        attachments = message.attachments,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        onImageClick = onImageClick,
                    )
                }
                if (message.content.isNotBlank()) {
                    MarkdownText(
                        content = message.content,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun formatPercent(ratio: Double): String = "%.1f%%".format((ratio * 100).coerceIn(0.0, 100.0))

@Composable
private fun TokenUsageCacheStats(usage: TokenUsage) {
    val parts = buildList {
        if (usage.cacheHitTokens > 0L) add("缓存命中 ${usage.cacheHitTokens}")
        if (usage.cacheWriteTokens > 0L) add("缓存写入 ${usage.cacheWriteTokens}")
        if (usage.cacheMissTokens > 0L) add("缓存未命中 ${usage.cacheMissTokens}")
        usage.cacheHitRate?.let { rate -> add("命中率 ${formatPercent(rate)}") }
        if (usage.totalInputTokens > 0L) add("输入 ${usage.totalInputTokens}")
    }
    if (parts.isNotEmpty()) {
        Text(
            text = parts.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ReminderBubble(message: Message, onImageClick: (Int) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "系统提醒",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                )
                if (message.attachments.isNotEmpty()) {
                    AttachmentGallery(
                        attachments = message.attachments,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        onImageClick = onImageClick,
                    )
                }
                if (message.content.isNotBlank()) {
                    MarkdownText(
                        content = message.content,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryBubble(message: Message, onImageClick: (Int) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "上下文摘要",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (message.attachments.isNotEmpty()) {
                    AttachmentGallery(
                        attachments = message.attachments,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        onImageClick = onImageClick,
                    )
                }
                MarkdownText(
                    content = message.content,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

@Composable
private fun AttachmentGallery(
    attachments: List<Attachment>,
    contentColor: androidx.compose.ui.graphics.Color,
    onImageClick: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        attachments.forEachIndexed { index, attachment ->
            when (attachment.kind) {
                AttachmentKind.IMAGE -> {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SubcomposeAsyncImage(
                            model = attachmentModel(attachment),
                            contentDescription = attachment.displayName,
                            modifier = Modifier
                                .widthIn(max = 240.dp)
                                .heightIn(max = 240.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onImageClick(index) },
                            loading = {
                                Box(
                                    modifier = Modifier.size(120.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            },
                            error = {
                                Box(
                                    modifier = Modifier
                                        .size(120.dp)
                                        .padding(8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "图片加载失败",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            },
                        )
                        Text(
                            text = attachment.displayName,
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                else -> {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f),
                        contentColor = contentColor,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.AttachFile,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Column {
                                Text(
                                    text = attachment.displayName,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = attachmentKindLabel(attachment.kind),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = contentColor.copy(alpha = 0.75f),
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
private fun ComposerAttachmentChip(
    attachment: Attachment,
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, top = 4.dp, bottom = 4.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (attachment.kind == AttachmentKind.IMAGE) {
                SubcomposeAsyncImage(
                    model = attachmentModel(attachment),
                    contentDescription = attachment.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(6.dp)),
                    loading = {
                        Box(
                            modifier = Modifier.size(36.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    },
                    error = {
                        Box(
                            modifier = Modifier.size(36.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.AttachFile,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                )
            } else {
                Icon(
                    imageVector = Icons.Default.AttachFile,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(6.dp))
            Column(modifier = Modifier.widthIn(max = 140.dp)) {
                Text(
                    text = attachment.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = attachmentKindLabel(attachment.kind),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
            IconButton(
                onClick = onRemove,
                modifier = Modifier.size(30.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "移除附件",
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun attachmentModel(attachment: Attachment): Any {
    return remember(attachment.path) {
        if (attachment.path.startsWith("content://") || attachment.path.startsWith("file://")) {
            Uri.parse(attachment.path)
        } else {
            File(attachment.path)
        }
    }
}

private fun attachmentKindLabel(kind: AttachmentKind): String = when (kind) {
    AttachmentKind.IMAGE -> "图片"
    AttachmentKind.TEXT_PATH -> "文本 · 路径"
    AttachmentKind.TEXT_CONTENT -> "文本 · 内容"
    AttachmentKind.OTHER_PATH -> "其他文件"
}

private fun resolvePickedFiles(context: Context, uris: List<Uri>): List<PickedFile> {
    return uris.map { uri ->
        val displayName = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "file"
        val mimeType = context.contentResolver.getType(uri)
            ?: guessMimeType(displayName)
        PickedFile(uri, displayName, mimeType)
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        }
    }.getOrNull()
}

private fun guessMimeType(displayName: String): String {
    val extension = displayName.substringAfterLast('.', "").lowercase()
    if (extension.isEmpty()) return "application/octet-stream"
    val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    if (mapped != null) return mapped
    val textExtensions = setOf(
        "txt", "md", "markdown", "json", "jsonl", "xml", "yaml", "yml", "csv", "tsv",
        "log", "ini", "conf", "toml", "properties", "gradle", "kts", "kt", "java",
        "py", "js", "jsx", "ts", "tsx", "html", "htm", "css", "scss", "sh", "bat",
        "sql", "c", "h", "cpp", "hpp", "go", "rs", "rb", "php", "swift", "dart", "vue",
    )
    return if (extension in textExtensions) "text/plain" else "application/octet-stream"
}
