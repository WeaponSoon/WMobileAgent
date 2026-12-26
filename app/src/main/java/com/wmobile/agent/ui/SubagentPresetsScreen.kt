package com.wmobile.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import com.wmobile.agent.domain.SubagentPreset
import com.wmobile.agent.domain.SubagentPresetRules
import java.util.UUID

@Composable
internal fun SubagentPresetsCard(
    presets: List<SubagentPreset>,
    onClick: () -> Unit,
) {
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
                imageVector = Icons.Default.SmartToy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Subagent 预设",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "共 ${presets.size} 个 · Default 为内置预设（不可删除）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "配置子代理的名称、描述、模型、思考档位与系统提示词",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
internal fun SubagentPresetsScreen(
    viewModel: AgentViewModel,
    onBack: () -> Unit,
) {
    val presets by viewModel.subagentPresets.collectAsStateWithLifecycle()
    val models by viewModel.models.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    var editingPresetId by rememberSaveable { mutableStateOf<String?>(null) }
    var creatingNew by rememberSaveable { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SubagentPreset?>(null) }

    BackHandler(onBack = onBack)

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("Subagent 预设")
                    Text(
                        text = "共 ${presets.size} 个 · Default 不可删除",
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
            actions = {
                IconButton(onClick = { creatingNew = true }) {
                    Icon(Icons.Default.Add, contentDescription = "新建预设")
                }
            },
        )
        if (presets.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.SmartToy,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(12.dp))
                Text("暂无预设", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.size(4.dp))
                Text(
                    text = "点击右上角 + 新建 Subagent 预设",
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
                items(presets, key = { it.id }) { preset ->
                    SubagentPresetCard(
                        preset = preset,
                        models = models,
                        providers = providers,
                        onEdit = { editingPresetId = preset.id },
                        onDelete = { deleteTarget = preset },
                    )
                }
            }
        }
    }

    val editingPreset = editingPresetId?.let { id -> presets.firstOrNull { it.id == id } }
    if (creatingNew) {
        key("new-preset") {
            SubagentPresetEditorDialog(
                preset = null,
                existingPresets = presets,
                models = models,
                providers = providers,
                onDismiss = { creatingNew = false },
                onSave = { normalized ->
                    viewModel.saveSubagentPreset(normalized)
                    creatingNew = false
                },
            )
        }
    } else if (editingPreset != null) {
        key(editingPreset.id) {
            SubagentPresetEditorDialog(
                preset = editingPreset,
                existingPresets = presets,
                models = models,
                providers = providers,
                onDismiss = { editingPresetId = null },
                onSave = { normalized ->
                    viewModel.saveSubagentPreset(normalized)
                    editingPresetId = null
                },
            )
        }
    }

    val target = deleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除 Subagent 预设") },
            text = {
                Text("确定删除预设“${target.name}”吗？此操作不可撤销。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteSubagentPreset(target.id)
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
private fun SubagentPresetCard(
    preset: SubagentPreset,
    models: List<ModelConfig>,
    providers: List<ProviderConfig>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val isDefaultPreset = preset.id == SubagentPresetRules.DEFAULT_ID
    val modelSummary = when {
        preset.modelId.isNullOrBlank() -> "模型：继承父会话"
        else -> {
            val model = models.firstOrNull { it.id == preset.modelId }
            if (model == null) {
                "模型已失效"
            } else {
                val providerName = providers.firstOrNull { it.id == model.providerId }?.name
                if (providerName.isNullOrBlank()) {
                    "模型：${model.displayName}"
                } else {
                    "模型：${model.displayName} · $providerName"
                }
            }
        }
    }
    val reasoningSummary = preset.reasoningLevel
        ?.takeIf { it.isNotBlank() }
        ?.let { "思考档位：$it" }
        ?: "思考档位：继承父会话"
    val promptSummary = if (preset.systemPrompt.isBlank()) {
        "系统提示词：使用内置基础提示词"
    } else {
        "系统提示词：${preset.systemPrompt.length} 字符"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = preset.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isDefaultPreset) {
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    text = "内置默认",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = preset.description.ifBlank { "（无描述）" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "编辑预设")
                }
                if (!isDefaultPreset) {
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "删除预设")
                    }
                }
            }
            Text(
                text = modelSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = reasoningSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = promptSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SubagentPresetEditorDialog(
    preset: SubagentPreset?,
    existingPresets: List<SubagentPreset>,
    models: List<ModelConfig>,
    providers: List<ProviderConfig>,
    onDismiss: () -> Unit,
    onSave: (SubagentPreset) -> Unit,
) {
    val newDraftId = rememberSaveable { UUID.randomUUID().toString() }
    val initial = remember(preset, newDraftId) {
        preset ?: SubagentPreset(
            id = newDraftId,
            name = "",
        )
    }
    val isDefaultPreset = initial.id == SubagentPresetRules.DEFAULT_ID
    var name by rememberSaveable(initial.id) {
        mutableStateOf(
            if (isDefaultPreset) SubagentPresetRules.DEFAULT_NAME else initial.name,
        )
    }
    var description by rememberSaveable(initial.id) { mutableStateOf(initial.description) }
    var modelId by rememberSaveable(initial.id) { mutableStateOf(initial.modelId) }
    var reasoningLevel by rememberSaveable(initial.id) { mutableStateOf(initial.reasoningLevel) }
    var systemPrompt by rememberSaveable(initial.id) { mutableStateOf(initial.systemPrompt) }
    var errorText by rememberSaveable(initial.id) { mutableStateOf<String?>(null) }
    var showModelPicker by rememberSaveable(initial.id) { mutableStateOf(false) }
    var showReasoningPicker by rememberSaveable(initial.id) { mutableStateOf(false) }

    val providerNames = remember(providers) { providers.associate { it.id to it.name } }

    val modelFieldText = if (modelId.isNullOrBlank()) {
        "继承父会话"
    } else {
        models.firstOrNull { it.id == modelId }?.displayName ?: modelId!!
    }

    val reasoningOptions = remember(models, modelId, reasoningLevel) {
        val base = if (!modelId.isNullOrBlank()) {
            models.firstOrNull { it.id == modelId }?.reasoningLevels.orEmpty()
        } else {
            models.flatMap { it.reasoningLevels }
        }
        (base + listOfNotNull(reasoningLevel))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    val reasoningFieldText = reasoningLevel
        ?.takeIf { it.isNotBlank() }
        ?: "继承父会话"

    fun applyModelSelection(selectedModelId: String?) {
        val normalizedId = selectedModelId?.trim()?.takeIf { it.isNotEmpty() }
        modelId = normalizedId
        val options = if (normalizedId != null) {
            models.firstOrNull { it.id == normalizedId }
                ?.reasoningLevels
                .orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        } else {
            models
                .flatMap { it.reasoningLevels }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }
        val currentReasoning = reasoningLevel?.trim()
        if (!currentReasoning.isNullOrEmpty() && currentReasoning !in options) {
            reasoningLevel = null
        }
        errorText = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (preset == null) "新建 Subagent 预设" else "编辑 Subagent 预设")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = if (isDefaultPreset) SubagentPresetRules.DEFAULT_NAME else name,
                    onValueChange = {
                        if (!isDefaultPreset) {
                            name = it
                            errorText = null
                        }
                    },
                    label = { Text("名称") },
                    enabled = !isDefaultPreset,
                    singleLine = true,
                    supportingText = {
                        Text(
                            if (isDefaultPreset) {
                                "Default 为内置预设，名称不可修改"
                            } else {
                                "最多 ${SubagentPresetRules.MAX_NAME_LENGTH} 个字符"
                            }
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = {
                        description = it
                        errorText = null
                    },
                    label = { Text("描述") },
                    minLines = 2,
                    maxLines = 4,
                    supportingText = {
                        Text(
                            "可选 · 最多 ${SubagentPresetRules.MAX_DESCRIPTION_LENGTH} 个字符" +
                                "（${description.length}/${SubagentPresetRules.MAX_DESCRIPTION_LENGTH}）"
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showModelPicker = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "模型",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = modelFieldText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showReasoningPicker = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "思考档位",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = reasoningFieldText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = {
                        systemPrompt = it
                        errorText = null
                    },
                    label = { Text("系统提示词") },
                    minLines = 4,
                    maxLines = 8,
                    supportingText = {
                        Text("留空则不附加预设指令，使用内置子代理基础提示词")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = "Default 预设可以编辑描述、模型、思考档位与系统提示词，但不可删除、名称固定。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val error = errorText
                if (error != null) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val now = System.currentTimeMillis()
                    val draft = SubagentPreset(
                        id = initial.id,
                        name = if (isDefaultPreset) SubagentPresetRules.DEFAULT_NAME else name,
                        description = description,
                        modelId = modelId,
                        reasoningLevel = reasoningLevel,
                        systemPrompt = systemPrompt,
                        createdAt = initial.createdAt,
                        updatedAt = now,
                    )
                    val normalized = SubagentPresetRules.normalize(draft, now)
                    val validationError = SubagentPresetRules.validate(normalized, existingPresets)
                    if (validationError != null) {
                        errorText = validationError
                    } else {
                        onSave(normalized)
                    }
                },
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

    if (showModelPicker) {
        AlertDialog(
            onDismissRequest = { showModelPicker = false },
            title = { Text("选择模型") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    PickerOptionRow(
                        title = "继承父会话（留空）",
                        subtitle = null,
                        selected = modelId.isNullOrBlank(),
                        onClick = {
                            applyModelSelection(null)
                            showModelPicker = false
                        },
                    )
                    if (models.isEmpty()) {
                        Text(
                            text = "暂无可用模型",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        models.forEach { model ->
                            PickerOptionRow(
                                title = model.displayName,
                                subtitle = providerNames[model.providerId] ?: "未知供应商",
                                selected = model.id == modelId,
                                onClick = {
                                    applyModelSelection(model.id)
                                    showModelPicker = false
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelPicker = false }) {
                    Text("取消")
                }
            },
        )
    }

    if (showReasoningPicker) {
        AlertDialog(
            onDismissRequest = { showReasoningPicker = false },
            title = { Text("选择思考档位") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    PickerOptionRow(
                        title = "继承父会话（留空）",
                        subtitle = null,
                        selected = reasoningLevel.isNullOrBlank(),
                        onClick = {
                            reasoningLevel = null
                            errorText = null
                            showReasoningPicker = false
                        },
                    )
                    if (reasoningOptions.isEmpty()) {
                        Text(
                            text = "当前模型未配置思考档位",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        reasoningOptions.forEach { option ->
                            PickerOptionRow(
                                title = option,
                                subtitle = null,
                                selected = option == reasoningLevel,
                                onClick = {
                                    reasoningLevel = option
                                    errorText = null
                                    showReasoningPicker = false
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showReasoningPicker = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun PickerOptionRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "已选择",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
