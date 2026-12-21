package com.wmobile.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.Workspace
import kotlin.math.roundToInt

@Composable
fun CreateSessionDialog(
    state: AppState,
    onDismiss: () -> Unit,
    onCreated: ((Session) -> Unit)? = null,
) {
    val workspaces by state.workspaces.collectAsState()
    val models by state.models.collectAsState()
    val providers by state.providers.collectAsState()
    val settings by state.settings.collectAsState()
    val selectedWorkspaceId by state.selectedWorkspaceId.collectAsState()

    var workspaceId by remember {
        mutableStateOf(
            selectedWorkspaceId?.takeIf { id -> workspaces.any { it.id == id } }
                ?: workspaces.firstOrNull()?.id,
        )
    }
    var modelId by remember {
        mutableStateOf(
            settings.defaultModelId?.takeIf { id -> models.any { it.id == id } }
                ?: models.firstOrNull()?.id,
        )
    }
    var title by remember { mutableStateOf("") }
    var autoTitle by remember { mutableStateOf(true) }
    var threshold by remember { mutableStateOf(0.8f) }
    var reasoningLevel by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(workspaces) {
        if (workspaceId == null || workspaces.none { it.id == workspaceId }) {
            workspaceId = workspaces.firstOrNull()?.id
        }
    }
    LaunchedEffect(models) {
        if (modelId == null || models.none { it.id == modelId }) {
            modelId = settings.defaultModelId?.takeIf { id -> models.any { it.id == id } } ?: models.firstOrNull()?.id
        }
    }
    val selectedModel = models.firstOrNull { it.id == modelId }
    LaunchedEffect(selectedModel?.id) {
        if (selectedModel != null && reasoningLevel !in selectedModel.reasoningLevels) {
            reasoningLevel = null
        }
    }

    val providerNames = remember(providers) { providers.associate { it.id to it.name } }
    val modelLabel: (ModelConfig) -> String = { model ->
        val p = providerNames[model.providerId]?.takeIf { it.isNotBlank() }
        if (p != null) "${model.displayName}（$p）" else model.displayName
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建会话") },
        text = {
            Column(
                modifier = Modifier
                    .width(520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (workspaces.isEmpty()) {
                    Text(
                        "还没有工作区。请先到“工作区”页面新建一个本地目录工作区。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    DropdownSelector(
                        label = "工作区",
                        selected = workspaces.firstOrNull { it.id == workspaceId },
                        options = workspaces,
                        optionLabel = { it.name },
                        onSelect = { workspaceId = it.id },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    workspaces.firstOrNull { it.id == workspaceId }?.let { ws ->
                        Text(
                            ws.rootPath,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                }
                if (models.isEmpty()) {
                    Text(
                        "尚未配置模型。请先到“设置 → 模型与供应商”添加供应商并获取/添加模型。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    DropdownSelector(
                        label = "模型",
                        selected = selectedModel,
                        options = models,
                        optionLabel = modelLabel,
                        onSelect = { modelId = it.id },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (selectedModel != null && selectedModel.reasoningLevels.isNotEmpty()) {
                        val levels = listOf("") + selectedModel.reasoningLevels
                        DropdownSelector(
                            label = "思考档位",
                            selected = reasoningLevel ?: "",
                            options = levels,
                            optionLabel = { if (it.isEmpty()) "默认（不设置）" else it },
                            onSelect = { reasoningLevel = it.ifEmpty { null } },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("自动生成标题", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "首次对话完成后由模型自动提炼标题",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = autoTitle, onCheckedChange = { autoTitle = it })
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(if (autoTitle) "会话标题（可选，自动生成时忽略）" else "会话标题（可选）") },
                    placeholder = { Text("留空使用默认时间标题") },
                    enabled = !autoTitle,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column {
                    Text(
                        "自动压缩阈值：${(threshold * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Slider(
                        value = threshold,
                        onValueChange = { threshold = it },
                        valueRange = 0.2f..0.95f,
                        steps = 14,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val ws = workspaceId ?: return@Button
                    val model = modelId ?: return@Button
                    state.createSession(
                        workspaceId = ws,
                        modelId = model,
                        title = title,
                        autoGenerateTitle = autoTitle,
                        compressionThreshold = threshold,
                        reasoningLevel = reasoningLevel,
                        onCreated = { session -> onCreated?.invoke(session) },
                    )
                    onDismiss()
                },
                enabled = workspaceId != null && modelId != null,
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
fun SessionSettingsDialog(
    state: AppState,
    session: Session,
    onDismiss: () -> Unit,
) {
    val workspaces by state.workspaces.collectAsState()
    val models by state.models.collectAsState()
    val providers by state.providers.collectAsState()
    val generatingIds by state.titleGenerationSessionIds.collectAsState()

    var title by remember(session.id) { mutableStateOf(session.title) }
    var modelId by remember(session.id) { mutableStateOf(session.modelId) }
    var threshold by remember(session.id) { mutableStateOf(session.compressionThreshold) }
    var reasoningLevel by remember(session.id) { mutableStateOf(session.reasoningLevel) }

    val selectedModel = models.firstOrNull { it.id == modelId }
    LaunchedEffect(modelId) {
        val model = models.firstOrNull { it.id == modelId }
        if (model != null && reasoningLevel !in model.reasoningLevels) reasoningLevel = null
    }
    val providerNames = remember(providers) { providers.associate { it.id to it.name } }
    val modelLabel: (ModelConfig) -> String = { model ->
        val p = providerNames[model.providerId]?.takeIf { it.isNotBlank() }
        if (p != null) "${model.displayName}（$p）" else model.displayName
    }
    val workspace = workspaces.firstOrNull { it.id == session.workspaceId }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("会话设置") },
        text = {
            Column(
                modifier = Modifier
                    .width(520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("会话标题") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column {
                    Text("工作区", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        workspace?.let { "${it.name} · ${it.rootPath}" } ?: "（工作区不存在）",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                DropdownSelector(
                    label = "模型",
                    selected = selectedModel,
                    options = models,
                    optionLabel = modelLabel,
                    onSelect = { modelId = it.id },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "未选择模型",
                )
                if (selectedModel != null && selectedModel.reasoningLevels.isNotEmpty()) {
                    val levels = listOf("") + selectedModel.reasoningLevels
                    DropdownSelector(
                        label = "思考档位",
                        selected = reasoningLevel ?: "",
                        options = levels,
                        optionLabel = { if (it.isEmpty()) "默认（不设置）" else it },
                        onSelect = { reasoningLevel = it.ifEmpty { null } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Column {
                    Text(
                        "自动压缩阈值：${(threshold * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Slider(
                        value = threshold,
                        onValueChange = { threshold = it },
                        valueRange = 0.2f..0.95f,
                        steps = 14,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (session.id in generatingIds) {
                    Text("正在生成标题，请稍候…", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (title.isBlank() || modelId.isBlank()) return@Button
                    state.updateSession(
                        sessionId = session.id,
                        title = title,
                        modelId = modelId,
                        compressionThreshold = threshold,
                        reasoningLevel = reasoningLevel,
                    )
                    onDismiss()
                },
                enabled = title.isNotBlank() && modelId.isNotBlank() && session.id !in generatingIds,
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
