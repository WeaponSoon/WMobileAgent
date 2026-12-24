package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(
    viewModel: AgentViewModel,
    onOpenRemote: () -> Unit = {},
) {
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val models by viewModel.models.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val activeSessionIds by viewModel.activeSessionIds.collectAsStateWithLifecycle()
    val selectedSessionId by viewModel.selectedSessionId.collectAsStateWithLifecycle()
    val defaultModelId by viewModel.defaultModelId.collectAsStateWithLifecycle()
    val initializing by viewModel.initializing.collectAsStateWithLifecycle()

    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<Session?>(null) }

    if (selectedSessionId != null) {
        ChatScreen(
            viewModel = viewModel,
            sessionId = selectedSessionId!!,
        )
        return
    }

    val workspaceNames = remember(workspaces) { workspaces.associate { it.id to it.name } }
    val modelNames = remember(models) { models.associate { it.id to it.displayName } }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("会话")
                    Text(
                        text = if (activeSessionIds.isEmpty()) {
                            "共 ${sessions.size} 个"
                        } else {
                            "共 ${sessions.size} 个 · 并行运行 ${activeSessionIds.size} 个"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            actions = {
                IconButton(onClick = onOpenRemote) {
                    Icon(Icons.Default.Devices, contentDescription = "远程电脑")
                }
                IconButton(onClick = { showCreateDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = "新建会话")
                }
            },
        )

        if (activeSessionIds.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "并行运行中：${activeSessionIds.size} 个会话",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        when {
            initializing && sessions.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("加载中…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            sessions.isEmpty() -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Chat,
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("暂无会话", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "选择工作区与模型后创建会话开始对话",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { showCreateDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("新建会话")
                    }
                }
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(sessions, key = { it.id }) { session ->
                        val active = session.id in activeSessionIds
                        SessionCard(
                            session = session,
                            workspaceName = workspaceNames[session.workspaceId] ?: "未知工作区",
                            modelName = modelNames[session.modelId] ?: "未配置模型",
                            isActive = active,
                            onOpen = { viewModel.selectSession(session.id) },
                            onStop = { viewModel.stopSession(session.id) },
                            onDelete = { deleteTarget = session },
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateSessionDialog(
            workspaces = workspaces,
            models = models,
            providers = providers,
            defaultModelId = defaultModelId,
            onDismiss = { showCreateDialog = false },
            onCreate = { workspaceId, modelId, threshold, reasoningLevel, autoGenerateTitle, customTitle ->
                viewModel.createSession(
                    workspaceId,
                    modelId,
                    threshold,
                    reasoningLevel,
                    autoGenerateTitle,
                    customTitle,
                )
                showCreateDialog = false
            },
        )
    }

    val target = deleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除会话") },
            text = { Text("确定删除会话“${target.title}”及其消息记录吗？") },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteSession(target.id)
                        deleteTarget = null
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun SessionCard(
    session: Session,
    workspaceName: String,
    modelName: String,
    isActive: Boolean,
    onOpen: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Icon(
                        imageVector = Icons.Default.Chat,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(11.dp).size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = session.title.ifBlank { "未命名会话" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = workspaceName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "删除会话",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.SmartToy,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = modelName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "阈值 ${formatThreshold(session.compressionThreshold)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (session.archived || isActive || !session.reasoningLevel.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (session.archived) {
                        SessionStatusChip(label = "已归档", active = false)
                    }
                    if (isActive) {
                        SessionStatusChip(label = "运行中", active = true)
                        TextButton(
                            onClick = onStop,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text("停止")
                        }
                    }
                    session.reasoningLevel?.takeIf { it.isNotBlank() }?.let { level ->
                        Text(
                            text = "思考 $level",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionStatusChip(label: String, active: Boolean) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            },
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
fun CreateSessionDialog(
    workspaces: List<com.wmobile.agent.domain.Workspace>,
    models: List<ModelConfig>,
    providers: List<ProviderConfig>,
    onDismiss: () -> Unit,
    onCreate: (
        workspaceId: String,
        modelId: String,
        threshold: Float,
        reasoningLevel: String?,
        autoGenerateTitle: Boolean,
        customTitle: String,
    ) -> Unit,
    defaultModelId: String? = null,
) {
    var workspaceId by rememberSaveable { mutableStateOf(workspaces.firstOrNull()?.id ?: "") }
    var modelId by rememberSaveable {
        mutableStateOf(resolveInitialModelId(models, defaultModelId))
    }
    var modelManuallySelected by rememberSaveable { mutableStateOf(false) }
    var threshold by rememberSaveable { mutableFloatStateOf(0.8f) }
    var reasoningChoice by rememberSaveable { mutableStateOf("") }
    var autoGenerateTitle by rememberSaveable { mutableStateOf(true) }
    var customTitle by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(workspaces) {
        if (workspaceId.isBlank() || workspaces.none { it.id == workspaceId }) {
            workspaceId = workspaces.firstOrNull()?.id ?: ""
        }
    }
    LaunchedEffect(models, defaultModelId) {
        val fallback = resolveInitialModelId(models, defaultModelId)
        if (!modelManuallySelected) {
            modelId = fallback
        } else if (modelId.isBlank() || models.none { it.id == modelId }) {
            modelId = fallback
        }
    }

    val providerNames = remember(providers) { providers.associate { it.id to it.name } }
    val selectedWorkspace = workspaces.firstOrNull { it.id == workspaceId }
    val selectedModel = models.firstOrNull { it.id == modelId }
    val reasoningLevels = selectedModel?.reasoningLevels.orEmpty()

    LaunchedEffect(reasoningLevels) {
        if (reasoningChoice.isNotBlank() && reasoningChoice !in reasoningLevels) {
            reasoningChoice = ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建会话") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (workspaces.isEmpty()) {
                    Text(
                        text = "还没有工作区，请先在工作区页面创建。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                DropdownSelector(
                    label = "工作区",
                    selectedText = selectedWorkspace?.let { "${it.name} · ${it.rootPath}" } ?: "",
                    options = workspaces,
                    optionLabel = { "${it.name} · ${it.rootPath}" },
                    onSelect = { workspaceId = it.id },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = workspaces.isNotEmpty(),
                    emptyText = "暂无工作区",
                )
                if (models.isEmpty()) {
                    Text(
                        text = "还没有模型，请先在供应商页面获取或添加模型。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                DropdownSelector(
                    label = "模型",
                    selectedText = selectedModel?.let { model ->
                        "${model.displayName} · ${providerNames[model.providerId] ?: "未知供应商"}"
                    } ?: "",
                    options = models,
                    optionLabel = { model ->
                        "${model.displayName} · ${providerNames[model.providerId] ?: "未知供应商"}"
                    },
                    onSelect = {
                        modelManuallySelected = true
                        modelId = it.id
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = models.isNotEmpty(),
                    emptyText = "暂无模型",
                )
                ReasoningLevelSelector(
                    levels = reasoningLevels,
                    selected = reasoningChoice.takeIf { it.isNotBlank() },
                    onSelect = { reasoningChoice = it ?: "" },
                )
                ThresholdSlider(
                    value = threshold,
                    onValueChange = { threshold = it },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = autoGenerateTitle,
                        onCheckedChange = { autoGenerateTitle = it },
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "自动生成标题（首轮后仅生成一次）",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (!autoGenerateTitle) {
                    OutlinedTextField(
                        value = customTitle,
                        onValueChange = { customTitle = it },
                        label = { Text("会话标题（可选）") },
                        placeholder = { Text("留空则使用默认时间标题") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onCreate(
                        workspaceId,
                        modelId,
                        threshold,
                        reasoningChoice.takeIf { it.isNotBlank() },
                        autoGenerateTitle,
                        customTitle,
                    )
                },
                enabled = workspaceId.isNotBlank() && modelId.isNotBlank(),
            ) {
                Text("创建")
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
fun EditSessionDialog(
    session: Session,
    models: List<ModelConfig>,
    providers: List<ProviderConfig>,
    titleGenerating: Boolean,
    onDismiss: () -> Unit,
    onSave: (
        title: String,
        modelId: String,
        threshold: Float,
        reasoningLevel: String?,
    ) -> Unit,
) {
    var title by rememberSaveable(session.id) { mutableStateOf(session.title) }
    var modelId by rememberSaveable(session.id) { mutableStateOf(session.modelId) }
    var threshold by rememberSaveable(session.id) { mutableFloatStateOf(session.compressionThreshold) }
    var reasoningChoice by rememberSaveable(session.id) {
        mutableStateOf(session.reasoningLevel.orEmpty())
    }

    val providerNames = remember(providers) { providers.associate { it.id to it.name } }
    val selectedModel = models.firstOrNull { it.id == modelId }
    val reasoningLevels = selectedModel?.reasoningLevels.orEmpty()

    LaunchedEffect(reasoningLevels) {
        if (reasoningChoice.isNotBlank() && reasoningChoice !in reasoningLevels) {
            reasoningChoice = ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑会话设置") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("会话标题") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !titleGenerating,
                )
                if (titleGenerating) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "正在生成标题，请稍候…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                DropdownSelector(
                    label = "模型",
                    selectedText = selectedModel?.let { model ->
                        "${model.displayName} · ${providerNames[model.providerId] ?: "未知供应商"}"
                    } ?: "请选择模型",
                    options = models,
                    optionLabel = { model ->
                        "${model.displayName} · ${providerNames[model.providerId] ?: "未知供应商"}"
                    },
                    onSelect = { modelId = it.id },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = models.isNotEmpty(),
                    emptyText = "暂无模型",
                )
                ReasoningLevelSelector(
                    levels = reasoningLevels,
                    selected = reasoningChoice.takeIf { it.isNotBlank() },
                    onSelect = { reasoningChoice = it ?: "" },
                )
                ThresholdSlider(
                    value = threshold,
                    onValueChange = { threshold = it },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        title,
                        modelId,
                        threshold,
                        reasoningChoice.takeIf { it.isNotBlank() },
                    )
                },
                enabled = !titleGenerating && modelId.isNotBlank() && title.isNotBlank(),
            ) {
                Text("保存")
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
private fun ReasoningLevelSelector(
    levels: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
) {
    if (levels.isEmpty()) return
    val options = remember(levels) { listOf<String?>(null) + levels }
    DropdownSelector(
        label = "思考强度",
        selectedText = reasoningLevelLabel(selected),
        options = options,
        optionLabel = { reasoningLevelLabel(it) },
        onSelect = onSelect,
        modifier = Modifier.fillMaxWidth(),
    )
}

fun reasoningLevelLabel(level: String?): String =
    level?.takeIf { it.isNotBlank() } ?: "供应商默认"

@Composable
fun ThresholdSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "上下文压缩阈值",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatThreshold(value),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value.coerceIn(0.2f, 0.95f),
            onValueChange = { onValueChange(it.coerceIn(0.2f, 0.95f)) },
            valueRange = 0.2f..0.95f,
        )
        Text(
            text = "上下文占用达到该比例时自动压缩会话历史（范围 0.20 - 0.95）",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

fun formatThreshold(value: Float): String = String.format(Locale.US, "%.2f", value)

private fun resolveInitialModelId(models: List<ModelConfig>, defaultModelId: String?): String {
    val preferred = defaultModelId?.takeIf { id -> models.any { it.id == id } }
    return preferred ?: models.firstOrNull()?.id ?: ""
}
