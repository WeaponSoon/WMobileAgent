package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import java.util.UUID

@Composable
fun ProviderEditDialog(
    state: AppState,
    provider: ProviderConfig?,
    onDismiss: () -> Unit,
) {
    val isNew = provider == null
    var name by remember { mutableStateOf(provider?.name ?: "") }
    var protocol by remember { mutableStateOf(provider?.protocol ?: ApiProtocol.OPENAI) }
    var baseUrl by remember { mutableStateOf(provider?.baseUrl ?: "") }
    var modelsUrl by remember { mutableStateOf(provider?.modelsUrl ?: "") }
    var apiKey by remember { mutableStateOf(provider?.apiKey ?: "") }
    var userAgent by remember { mutableStateOf(provider?.userAgent ?: "WMobileAgent/1.0") }
    var allowCleartext by remember { mutableStateOf(provider?.allowCleartext ?: false) }
    var headers by remember {
        mutableStateOf(provider?.headers?.entries?.map { it.key to it.value } ?: emptyList())
    }
    var showKey by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新建供应商" else "编辑供应商") },
        text = {
            Column(
                modifier = Modifier.width(600.dp).heightIn(max = 640.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("供应商名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DropdownSelector(
                    label = "API 协议",
                    selected = protocol,
                    options = ApiProtocol.entries.toList(),
                    optionLabel = { if (it == ApiProtocol.OPENAI) "OpenAI 兼容（/chat/completions）" else "Anthropic（/messages）" },
                    onSelect = { protocol = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    placeholder = { Text("https://api.example.com/v1") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = modelsUrl,
                    onValueChange = { modelsUrl = it },
                    label = { Text("Models URL") },
                    placeholder = { Text("https://api.example.com/v1/models") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("显示 API Key", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                    Switch(checked = showKey, onCheckedChange = { showKey = it })
                }
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("自定义 Headers", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { headers = headers + ("" to "") }) { Text("添加 Header") }
                    }
                    if (headers.isEmpty()) {
                        Text(
                            "可选，例如 x-opencode-session: {{session_id}}（支持 {{session_id}} 占位符）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    headers.forEachIndexed { index, (key, value) ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = key,
                                onValueChange = { newKey ->
                                    headers = headers.toMutableList().also { it[index] = newKey to it[index].second }
                                },
                                placeholder = { Text("Header 名称") },
                                singleLine = true,
                                modifier = Modifier.weight(0.42f),
                            )
                            OutlinedTextField(
                                value = value,
                                onValueChange = { newValue ->
                                    headers = headers.toMutableList().also { it[index] = it[index].first to newValue }
                                },
                                placeholder = { Text("Header 值") },
                                singleLine = true,
                                modifier = Modifier.weight(0.58f),
                            )
                            IconButton(onClick = {
                                headers = headers.toMutableList().also { it.removeAt(index) }
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "删除 Header", modifier = Modifier.padding(2.dp))
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = userAgent,
                    onValueChange = { userAgent = it },
                    label = { Text("User-Agent") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("允许 HTTP 明文连接", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "仅用于本机/局域网 HTTP 服务（例如 llama.cpp、Ollama 局域网地址）；公网仍建议 HTTPS。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = allowCleartext, onCheckedChange = { allowCleartext = it })
                }
                if (!isNew) {
                    Text(
                        "供应商 ID：${provider?.id}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "提示：DeepSeek、OpenCode Go、OpenCode Zen 模板已内置；默认模型与供应商配置保存在本机，API Key 经 AES-GCM 加密（密钥优先存 macOS 钥匙串）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                val trimmedName = name.trim()
                val trimmedBase = baseUrl.trim()
                val trimmedModels = modelsUrl.trim()
                val validation = when {
                    trimmedName.isEmpty() -> "请输入供应商名称"
                    trimmedBase.isEmpty() -> "请输入 Base URL"
                    trimmedModels.isEmpty() -> "请输入 Models URL"
                    else -> EndpointSecurityPolicy.validateProviderEndpoint(trimmedBase, allowCleartext)?.let { "Base URL：$it" }
                        ?: EndpointSecurityPolicy.validateProviderEndpoint(trimmedModels, allowCleartext)?.let { "Models URL：$it" }
                }
                if (validation != null) {
                    error = validation
                } else {
                    val cleanedHeaders = headers
                        .map { it.first.trim() to it.second.trim() }
                        .filter { it.first.isNotEmpty() }
                        .toMap()
                    state.saveProvider(
                        ProviderConfig(
                            id = provider?.id ?: UUID.randomUUID().toString(),
                            name = trimmedName,
                            protocol = protocol,
                            baseUrl = trimmedBase,
                            modelsUrl = trimmedModels,
                            apiKey = apiKey.trim(),
                            headers = cleanedHeaders,
                            userAgent = userAgent.trim().ifBlank { "WMobileAgent/1.0" },
                            allowCleartext = allowCleartext,
                        ),
                    )
                    onDismiss()
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
fun ModelEditDialog(
    state: AppState,
    provider: ProviderConfig,
    model: ModelConfig?,
    onDismiss: () -> Unit,
) {
    var displayName by remember { mutableStateOf(model?.displayName ?: "") }
    var remoteId by remember { mutableStateOf(model?.remoteId ?: "") }
    var reasoning by remember { mutableStateOf(model?.reasoningLevels?.joinToString(", ") ?: "") }
    var contextWindow by remember { mutableStateOf((model?.contextWindow ?: 128000).toString()) }
    var maxOutput by remember { mutableStateOf((model?.maxOutputTokens ?: 8192).toString()) }
    var supportsImages by remember { mutableStateOf(model?.supportsImages ?: false) }
    var supportsAudio by remember { mutableStateOf(model?.supportsAudio ?: false) }
    var supportsVideo by remember { mutableStateOf(model?.supportsVideo ?: false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (model == null) "添加模型" else "编辑模型") },
        text = {
            Column(
                modifier = Modifier.width(560.dp).heightIn(max = 620.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("供应商：${provider.name}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = remoteId,
                    onValueChange = { remoteId = it },
                    label = { Text("remoteId（API 模型 ID）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("显示名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = reasoning,
                    onValueChange = { reasoning = it },
                    label = { Text("思考档位（逗号分隔，可留空）") },
                    placeholder = { Text("low, medium, high") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = contextWindow,
                        onValueChange = { contextWindow = it.filter(Char::isDigit).take(9) },
                        label = { Text("contextWindow") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = maxOutput,
                        onValueChange = { maxOutput = it.filter(Char::isDigit).take(8) },
                        label = { Text("maxOutputTokens") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("支持图片输入（vision）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = supportsImages, onCheckedChange = { supportsImages = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("支持音频（标记能力）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = supportsAudio, onCheckedChange = { supportsAudio = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("支持视频（标记能力）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = supportsVideo, onCheckedChange = { supportsVideo = it })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(onClick = {
                val trimmedRemote = remoteId.trim()
                val trimmedDisplay = displayName.trim().ifBlank { trimmedRemote }
                val ctx = contextWindow.toIntOrNull()
                val max = maxOutput.toIntOrNull()
                val validation = when {
                    trimmedRemote.isEmpty() -> "请输入 remoteId"
                    trimmedDisplay.isEmpty() -> "请输入显示名称"
                    ctx == null || ctx <= 0 -> "contextWindow 必须为正整数"
                    max == null || max <= 0 -> "maxOutputTokens 必须为正整数"
                    else -> null
                }
                if (validation != null) {
                    error = validation
                } else {
                    val modelConfig = ModelConfig(
                        id = model?.id ?: UUID.randomUUID().toString(),
                        providerId = provider.id,
                        remoteId = trimmedRemote,
                        displayName = trimmedDisplay,
                        reasoningLevels = reasoning.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                        maxOutputTokens = max!!,
                        contextWindow = ctx!!,
                        supportsImages = supportsImages,
                        supportsAudio = supportsAudio,
                        supportsVideo = supportsVideo,
                    )
                    state.saveModel(modelConfig)
                    onDismiss()
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
fun DiscoveredModelsDialog(state: AppState) {
    val discovered by state.discoveredModels.collectAsState()
    val saving by state.savingModels.collectAsState()
    val data = discovered ?: return
    var selectedRemoteIds by remember(data.providerId, data.models) {
        mutableStateOf(data.models.map { it.remoteId }.toSet())
    }
    val selectedModels = data.models.filter { it.remoteId in selectedRemoteIds }

    AlertDialog(
        onDismissRequest = { state.dismissDiscoveredModels() },
        title = { Text("获取到的模型 · ${data.providerName}") },
        text = {
            Column(modifier = Modifier.width(620.dp).heightIn(max = 520.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val allSelected = data.models.isNotEmpty() && selectedRemoteIds.size == data.models.size
                    Checkbox(
                        checked = allSelected,
                        onCheckedChange = { checked ->
                            selectedRemoteIds = if (checked) data.models.map { it.remoteId }.toSet() else emptySet()
                        },
                    )
                    Text("全选（共 ${data.models.size} 个，已选 ${selectedRemoteIds.size} 个）", style = MaterialTheme.typography.labelMedium)
                }
                Spacer(Modifier.height(4.dp))
                if (data.models.isEmpty()) {
                    Text("未获取到模型，请检查 API 地址、API Key 或网络。", color = MaterialTheme.colorScheme.error)
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        data.models.forEach { model ->
                            val checked = model.remoteId in selectedRemoteIds
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    selectedRemoteIds = if (checked) selectedRemoteIds - model.remoteId
                                    else selectedRemoteIds + model.remoteId
                                },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { value ->
                                            selectedRemoteIds = if (value) selectedRemoteIds + model.remoteId
                                            else selectedRemoteIds - model.remoteId
                                        },
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            model.displayName.ifBlank { model.remoteId },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            "${model.remoteId} · 上下文 ${model.contextWindow} · 输出 ${model.maxOutputTokens}" +
                                                if (model.supportsImages) " · 支持图片" else "",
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
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    state.saveDiscoveredModels(data.providerId, selectedModels)
                },
                enabled = selectedModels.isNotEmpty() && !saving,
            ) { Text(if (saving) "保存中…" else "保存所选 (${selectedModels.size})") }
        },
        dismissButton = {
            TextButton(onClick = { state.dismissDiscoveredModels() }, enabled = !saving) { Text("取消") }
        },
    )
}
