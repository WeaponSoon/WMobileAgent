package com.wmobile.agent.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.DEFAULT_DEEPSEEK_FETCH_BASE_URL
import com.wmobile.agent.domain.DEFAULT_DEEPSEEK_SEARCH_BASE_URL
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderQuotaData
import com.wmobile.agent.domain.ProviderQuotaKind
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.remote.ModelRelayConfig
import com.wmobile.agent.remote.ModelRelayE2E
import com.wmobile.agent.remote.ModelRelayPairing
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.round

private data class HeaderEntry(
    val key: String,
    val value: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderScreen(viewModel: AgentViewModel) {
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val models by viewModel.models.collectAsStateWithLifecycle()
    val initializing by viewModel.initializing.collectAsStateWithLifecycle()
    val loadingModelsProviderId by viewModel.loadingModelsProviderId.collectAsStateWithLifecycle()
    val discoveredModels by viewModel.discoveredModels.collectAsStateWithLifecycle()
    val savingModels by viewModel.savingModels.collectAsStateWithLifecycle()
    val webSearchConfig by viewModel.webSearchConfig.collectAsStateWithLifecycle()
    val webSearchTestState by viewModel.webSearchTestState.collectAsStateWithLifecycle()
    val webFetchConfig by viewModel.webFetchConfig.collectAsStateWithLifecycle()
    val webFetchTestState by viewModel.webFetchTestState.collectAsStateWithLifecycle()
    val defaultModelId by viewModel.defaultModelId.collectAsStateWithLifecycle()
    val fontScalePreference by viewModel.fontScalePreference.collectAsStateWithLifecycle()
    val maxToolSteps by viewModel.maxToolSteps.collectAsStateWithLifecycle()
    val h5WebServerLanEnabled by viewModel.h5WebServerLanEnabled.collectAsStateWithLifecycle()
    val subagentPresets by viewModel.subagentPresets.collectAsStateWithLifecycle()
    val providerQuotas by viewModel.providerQuotas.collectAsStateWithLifecycle()
    val backgroundTasks by viewModel.backgroundTasks.collectAsStateWithLifecycle()
    val gitCredentials by viewModel.gitCredentials.collectAsStateWithLifecycle()
    val ttsAutoReadAnswers by viewModel.ttsAutoReadAnswers.collectAsStateWithLifecycle()
    val ttsModelState by viewModel.ttsModelState.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        viewModel.setProviderQuotaVisible(true)
        onDispose { viewModel.setProviderQuotaVisible(false) }
    }

    var editingProviderId by rememberSaveable { mutableStateOf<String?>(null) }
    var draftProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var showNewProviderDialog by rememberSaveable { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ProviderConfig?>(null) }
    var showWebSearchSettings by rememberSaveable { mutableStateOf(false) }
    var showWebFetchSettings by rememberSaveable { mutableStateOf(false) }
    var showBackgroundTasks by rememberSaveable { mutableStateOf(false) }
    var showGitCredentials by rememberSaveable { mutableStateOf(false) }
    var showTtsSettings by rememberSaveable { mutableStateOf(false) }
    var showSubagentPresets by rememberSaveable { mutableStateOf(false) }
    var showDefaultModelDialog by rememberSaveable { mutableStateOf(false) }
    var showFontScaleDialog by rememberSaveable { mutableStateOf(false) }
    var showMaxToolStepsDialog by rememberSaveable { mutableStateOf(false) }

    val defaultIds = remember { ProviderTemplates.defaults.map { it.id }.toSet() }
    val editingProvider = editingProviderId?.let { id ->
        providers.firstOrNull { it.id == id } ?: draftProvider?.takeIf { it.id == id }
    }

    BackHandler(
        enabled = editingProvider != null || showWebSearchSettings || showWebFetchSettings ||
            showBackgroundTasks || showGitCredentials || showTtsSettings || showSubagentPresets,
    ) {
        when {
            editingProvider != null -> {
                editingProviderId = null
                draftProvider = null
            }
            showWebSearchSettings -> showWebSearchSettings = false
            showWebFetchSettings -> showWebFetchSettings = false
            showBackgroundTasks -> showBackgroundTasks = false
            showGitCredentials -> showGitCredentials = false
            showTtsSettings -> showTtsSettings = false
            showSubagentPresets -> showSubagentPresets = false
        }
    }

    if (editingProvider != null && editingProviderId != null) {
        val providerId = editingProviderId!!
        ProviderEditor(
            viewModel = viewModel,
            providerId = providerId,
            initialProvider = editingProvider,
            persisted = providers.any { it.id == providerId },
            models = models.filter { it.providerId == providerId },
            discoveredModels = discoveredModels?.takeIf { it.providerId == providerId },
            loadingModels = loadingModelsProviderId == providerId,
            savingModels = savingModels,
            onBack = {
                editingProviderId = null
                draftProvider = null
            },
        )
    } else if (showWebSearchSettings) {
        WebSearchSettingsScreen(
            viewModel = viewModel,
            state = webSearchConfig,
            testState = webSearchTestState,
            onBack = { showWebSearchSettings = false },
        )
    } else if (showWebFetchSettings) {
        WebFetchSettingsScreen(
            viewModel = viewModel,
            state = webFetchConfig,
            testState = webFetchTestState,
            onBack = { showWebFetchSettings = false },
        )
    } else if (showBackgroundTasks) {
        BackgroundTasksScreen(
            viewModel = viewModel,
            onBack = { showBackgroundTasks = false },
        )
    } else if (showGitCredentials) {
        GitCredentialsScreen(
            viewModel = viewModel,
            onBack = { showGitCredentials = false },
        )
    } else if (showTtsSettings) {
        TtsSettingsScreen(
            viewModel = viewModel,
            onBack = { showTtsSettings = false },
        )
    } else if (showSubagentPresets) {
        SubagentPresetsScreen(
            viewModel = viewModel,
            onBack = { showSubagentPresets = false },
        )
    } else {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("设置")
                        Text(
                            text = "模型、外观与网络服务",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showNewProviderDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = "新建供应商")
                    }
                },
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { SettingsSectionTitle("通用") }
                item {
                    DefaultModelCard(
                        defaultModelId = defaultModelId,
                        models = models,
                        providers = providers,
                        onClick = { showDefaultModelDialog = true },
                    )
                }
                item {
                    FontScaleCard(
                        preference = fontScalePreference,
                        onClick = { showFontScaleDialog = true },
                    )
                }
                item {
                    MaxToolStepsCard(
                        maxToolSteps = maxToolSteps,
                        onClick = { showMaxToolStepsDialog = true },
                    )
                }
                item {
                    SubagentPresetsCard(
                        presets = subagentPresets,
                        onClick = { showSubagentPresets = true },
                    )
                }
                item {
                    BackgroundTasksCard(
                        tasks = backgroundTasks,
                        onClick = { showBackgroundTasks = true },
                    )
                }
                item {
                    GitCredentialsCard(
                        credentials = gitCredentials,
                        onClick = { showGitCredentials = true },
                    )
                }
                item {
                    TtsSettingsCard(
                        autoRead = ttsAutoReadAnswers,
                        modelInstalled = ttsModelState.installed,
                        downloading = ttsModelState.downloading,
                        onClick = { showTtsSettings = true },
                    )
                }
                item { SettingsSectionTitle("网络服务") }
                item {
                    WebSearchCard(
                        state = webSearchConfig,
                        onClick = { showWebSearchSettings = true },
                    )
                }
                item {
                    WebFetchCard(
                        state = webFetchConfig,
                        onClick = { showWebFetchSettings = true },
                    )
                }
                item {
                    H5WebServerLanCard(
                        enabled = h5WebServerLanEnabled,
                        onChange = { viewModel.setH5WebServerLanEnabled(it) },
                    )
                }
                item {
                    SettingsSectionTitle(
                        title = "模型供应商",
                        subtitle = "${providers.size} 个 · 额度每 90 秒刷新",
                    )
                }
                when {
                    initializing && providers.isEmpty() -> {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 48.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(12.dp))
                                Text("加载中…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }

                    providers.isEmpty() -> {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = null,
                                    modifier = Modifier.size(56.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(12.dp))
                                Text("暂无供应商", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "新建供应商并配置 API 地址与模型",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(16.dp))
                                Button(onClick = { showNewProviderDialog = true }) {
                                    Icon(Icons.Default.Add, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("新建供应商")
                                }
                            }
                        }
                    }

                    else -> {
                        items(providers, key = { it.id }) { provider ->
                            val isDefault = provider.id in defaultIds
                            val modelCount = models.count { it.providerId == provider.id }
                            ProviderCard(
                                provider = provider,
                                modelCount = modelCount,
                                isDefaultTemplate = isDefault,
                                quotaState = providerQuotas[provider.id],
                                onRefreshQuota = { viewModel.refreshProviderQuota(provider.id) },
                                onOpen = {
                                    draftProvider = null
                                    editingProviderId = provider.id
                                },
                                onDelete = if (isDefault) null else {
                                    { deleteTarget = provider }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFontScaleDialog) {
        FontScaleDialog(
            current = fontScalePreference,
            onDismiss = { showFontScaleDialog = false },
            onSave = { preference ->
                viewModel.setFontScalePreference(preference)
                showFontScaleDialog = false
            },
        )
    }

    if (showMaxToolStepsDialog) {
        MaxToolStepsDialog(
            current = maxToolSteps,
            onDismiss = { showMaxToolStepsDialog = false },
            onSave = { steps ->
                viewModel.setMaxToolSteps(steps)
                showMaxToolStepsDialog = false
            },
        )
    }

    if (showDefaultModelDialog) {
        DefaultModelDialog(
            models = models,
            providers = providers,
            currentDefaultModelId = defaultModelId,
            onDismiss = { showDefaultModelDialog = false },
            onSave = { modelId ->
                viewModel.setDefaultModel(modelId)
                showDefaultModelDialog = false
            },
        )
    }

    if (showNewProviderDialog) {
        NewProviderDialog(
            onDismiss = { showNewProviderDialog = false },
            onCreate = { name, protocol ->
                val draft = ProviderConfig(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    protocol = protocol,
                    baseUrl = "",
                    modelsUrl = "",
                    e2eRelayEnabled = false,
                    e2eRelayKey = "",
                    e2eRelayDeviceId = ModelRelayConfig.DEFAULT_DEVICE_ID,
                )
                draftProvider = draft
                editingProviderId = draft.id
                showNewProviderDialog = false
            },
        )
    }

    val target = deleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除供应商") },
            text = {
                Text("确定删除供应商“${target.name}”及其下的所有模型配置吗？")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteProvider(target.id)
                        if (editingProviderId == target.id) {
                            editingProviderId = null
                            draftProvider = null
                        }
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
private fun SettingsSectionTitle(
    title: String,
    subtitle: String? = null,
) {
    Column(modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
        )
        subtitle?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TtsSettingsCard(
    autoRead: Boolean,
    modelInstalled: Boolean,
    downloading: Boolean,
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
                imageVector = Icons.Default.VolumeUp,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "语音朗读",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "自动朗读：${if (autoRead) "开" else "关"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = when {
                        downloading -> "模型下载中"
                        modelInstalled -> "本地模型已下载"
                        else -> "未下载本地模型 · 系统 TTS 回退"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FontScaleCard(
    preference: FontScalePreference,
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
                imageVector = Icons.Default.TextFields,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "字体大小",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = preference.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "应用于整个应用界面",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FontScaleDialog(
    current: FontScalePreference,
    onDismiss: () -> Unit,
    onSave: (FontScalePreference) -> Unit,
) {
    var selectedId by rememberSaveable(current.id) { mutableStateOf(current.id) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("字体大小") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                FontScalePreference.entries.forEach { preference ->
                    val selected = preference.id == selectedId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedId = preference.id }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = preference.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "已选择",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(FontScalePreference.fromId(selectedId)) }) {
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
private fun MaxToolStepsCard(
    maxToolSteps: Int,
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
                imageVector = Icons.Default.Settings,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "工具步骤上限",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "当前：$maxToolSteps 步",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "一步 = 一次模型请求及其返回的全部工具调用",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "单轮对话达到上限后自动停止 · 范围 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MaxToolStepsDialog(
    current: Int,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
) {
    var input by rememberSaveable(current) { mutableStateOf(current.toString()) }
    var errorText by rememberSaveable(current) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("工具步骤上限") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "一步 = 一次模型请求及其返回的全部工具调用。达到上限后本轮对话将自动停止。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        errorText = null
                    },
                    label = { Text("每轮工具步骤上限") },
                    supportingText = {
                        Text("可设置范围 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX}（含边界），默认 ${ToolStepLimit.DEFAULT}")
                    },
                    isError = errorText != null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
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
                    val trimmed = input.trim()
                    val parsed = trimmed.toIntOrNull()
                    val error = when {
                        trimmed.isEmpty() -> "请输入工具步骤上限"
                        parsed == null -> "请输入 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX} 之间的整数"
                        !ToolStepLimit.isValid(parsed) ->
                            "工具步骤上限必须在 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX} 之间（含边界）"
                        else -> null
                    }
                    if (error != null) {
                        errorText = error
                    } else {
                        onSave(parsed!!)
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
}

@Composable
private fun DefaultModelCard(
    defaultModelId: String?,
    models: List<ModelConfig>,
    providers: List<ProviderConfig>,
    onClick: () -> Unit,
) {
    val selectedModel = defaultModelId?.let { id -> models.firstOrNull { it.id == id } }
    val selectedProviderName = selectedModel?.let { model ->
        providers.firstOrNull { it.id == model.providerId }?.name ?: "未知供应商"
    }
    val statusText = when {
        models.isEmpty() -> "暂无可用模型"
        selectedModel != null -> "${selectedModel.displayName} · ${selectedProviderName ?: "未知供应商"}"
        defaultModelId.isNullOrBlank() ->
            "未设置 · 新建会话默认使用第一项（${models.first().displayName}）"
        else -> "默认模型已失效 · 将回退到列表第一项"
    }
    val statusColor = if (selectedModel != null) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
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
                    text = "默认模型",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "用于新建会话默认选择",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DefaultModelDialog(
    models: List<ModelConfig>,
    providers: List<ProviderConfig>,
    currentDefaultModelId: String?,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val providerNames = remember(providers) { providers.associate { it.id to it.name } }
    var selectedModelId by rememberSaveable {
        mutableStateOf(
            currentDefaultModelId?.takeIf { id -> models.any { it.id == id } }
                ?: models.firstOrNull()?.id
                ?: ""
        )
    }

    LaunchedEffect(models, currentDefaultModelId) {
        if (selectedModelId.isBlank() || models.none { it.id == selectedModelId }) {
            selectedModelId = currentDefaultModelId?.takeIf { id -> models.any { it.id == id } }
                ?: models.firstOrNull()?.id
                ?: ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择默认模型") },
        text = {
            if (models.isEmpty()) {
                Text(
                    text = "暂无可用模型，请先配置供应商并添加模型。",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    models.forEach { model ->
                        val selected = model.id == selectedModelId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedModelId = model.id }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = model.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = providerNames[model.providerId] ?: "未知供应商",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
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
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(selectedModelId) },
                enabled = selectedModelId.isNotBlank() && models.any { it.id == selectedModelId },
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
private fun WebSearchCard(
    state: WebSearchConfigUiState,
    onClick: () -> Unit,
) {
    val statusText = when {
        state.loading -> "加载中…"
        state.keyError != null -> "API Key 读取失败，请重新填写"
        !state.enabled -> "未启用"
        state.apiKey.isBlank() -> "未配置 API Key"
        EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(state.baseUrl) != null -> "API 地址无效"
        else -> "已启用 · DeepSeek"
    }
    val statusColor = when {
        state.loading || !state.enabled || state.apiKey.isBlank() || state.keyError != null || EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(state.baseUrl) != null ->
            MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }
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
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "网页搜索",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = state.baseUrl.ifBlank { DEFAULT_DEEPSEEK_SEARCH_BASE_URL },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
            }
        }
    }
}

@Composable
private fun WebFetchCard(
    state: WebFetchConfigUiState,
    onClick: () -> Unit,
) {
    val statusText = when {
        state.loading -> "加载中…"
        state.keyError != null -> "API Key 读取失败，请重新填写"
        !state.enabled -> "未启用"
        state.apiKey.isBlank() -> "未配置 API Key"
        EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(state.baseUrl) != null -> "API 地址无效"
        else -> "已启用 · DeepSeek"
    }
    val statusColor = when {
        state.loading || !state.enabled || state.apiKey.isBlank() || state.keyError != null || EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(state.baseUrl) != null ->
            MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }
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
                imageVector = Icons.Default.Download,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "网页获取",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = state.baseUrl.ifBlank { DEFAULT_DEEPSEEK_FETCH_BASE_URL },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
            }
        }
    }
}

@Composable
private fun H5WebServerLanCard(
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Language,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "H5 目录网站服务",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = if (enabled) "监听局域网地址（0.0.0.0）" else "仅本机访问（127.0.0.1）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "目录作为网站打开时启动常驻后台服务，可按 Home 后台后用其他浏览器访问；" +
                        "退出 H5 调试页面自动停止。开启后同局域网设备可通过 http://<本机IP>:<端口>/ 访问，" +
                        "仅建议在可信网络使用。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = enabled,
                onCheckedChange = onChange,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WebFetchSettingsScreen(
    viewModel: AgentViewModel,
    state: WebFetchConfigUiState,
    testState: WebFetchTestState,
    onBack: () -> Unit,
) {
    var baseUrl by rememberSaveable { mutableStateOf(state.baseUrl) }
    var apiKey by rememberSaveable { mutableStateOf(state.apiKey) }
    var enabled by rememberSaveable { mutableStateOf(state.enabled) }
    var showApiKey by rememberSaveable { mutableStateOf(false) }
    var validationError by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(state.loading) {
        if (!state.loading) {
            baseUrl = state.baseUrl
            apiKey = state.apiKey
            enabled = state.enabled
            validationError = state.keyError
        }
    }

    fun saveConfig() {
        val url = baseUrl.trim()
        val key = apiKey.trim()
        val error = EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)
            ?: if (key.isEmpty()) "请输入 API Key" else null
        if (error != null) {
            validationError = error
        } else {
            validationError = null
            viewModel.saveWebFetchConfig(url, key, enabled)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("网页获取") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "配置 DeepSeek 网页获取 API，供 web_fetch（provider=deepseek）静态获取网页 Markdown 内容。" +
                    "保存后工具无需重启即可读取最新配置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = "DeepSeek",
                onValueChange = {},
                label = { Text("供应商") },
                readOnly = true,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = baseUrl,
                onValueChange = {
                    baseUrl = it
                    validationError = null
                },
                label = { Text("API 地址") },
                placeholder = { Text(DEFAULT_DEEPSEEK_FETCH_BASE_URL) },
                supportingText = { Text("默认 $DEFAULT_DEEPSEEK_FETCH_BASE_URL，可修改为代理地址") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = {
                    apiKey = it
                    validationError = null
                },
                label = { Text("API Key") },
                singleLine = true,
                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showApiKey = !showApiKey }) {
                        Text(if (showApiKey) "隐藏" else "显示")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { enabled = !enabled },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("启用网页获取", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "关闭后 web_fetch（provider=deepseek）会返回未启用提示",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                )
            }

            val error = validationError
            if (error != null) {
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { saveConfig() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("保存")
                }
                OutlinedButton(
                    onClick = { viewModel.testWebFetchConfig() },
                    enabled = testState !is WebFetchTestState.Running,
                    modifier = Modifier.weight(1f),
                ) {
                    if (testState is WebFetchTestState.Running) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (testState is WebFetchTestState.Running) "测试中…" else "测试连接")
                }
            }

            Text(
                text = "测试连接使用当前已保存的配置，会向 https://example.com 发送一次真实网页获取请求（可能产生一次计费请求）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (testState) {
                WebFetchTestState.Idle -> Unit
                WebFetchTestState.Running -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text("正在测试连接…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                is WebFetchTestState.Success -> {
                    Text(
                        text = "成功：${testState.message}",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                is WebFetchTestState.Failure -> {
                    Text(
                        text = "失败：${testState.message}",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WebSearchSettingsScreen(
    viewModel: AgentViewModel,
    state: WebSearchConfigUiState,
    testState: WebSearchTestState,
    onBack: () -> Unit,
) {
    var baseUrl by rememberSaveable { mutableStateOf(state.baseUrl) }
    var apiKey by rememberSaveable { mutableStateOf(state.apiKey) }
    var enabled by rememberSaveable { mutableStateOf(state.enabled) }
    var showApiKey by rememberSaveable { mutableStateOf(false) }
    var validationError by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(state.loading) {
        if (!state.loading) {
            baseUrl = state.baseUrl
            apiKey = state.apiKey
            enabled = state.enabled
            validationError = state.keyError
        }
    }

    fun saveConfig() {
        val url = baseUrl.trim()
        val key = apiKey.trim()
        val error = EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)
            ?: if (key.isEmpty()) "请输入 API Key" else null
        if (error != null) {
            validationError = error
        } else {
            validationError = null
            viewModel.saveWebSearchConfig(url, key, enabled)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("网页搜索") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "配置 DeepSeek 网页搜索 API，供 web_search 工具使用。保存后工具无需重启即可读取最新配置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = "DeepSeek",
                onValueChange = {},
                label = { Text("供应商") },
                readOnly = true,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = baseUrl,
                onValueChange = {
                    baseUrl = it
                    validationError = null
                },
                label = { Text("API 地址") },
                placeholder = { Text(DEFAULT_DEEPSEEK_SEARCH_BASE_URL) },
                supportingText = { Text("默认 $DEFAULT_DEEPSEEK_SEARCH_BASE_URL，可修改为代理地址") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = {
                    apiKey = it
                    validationError = null
                },
                label = { Text("API Key") },
                singleLine = true,
                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showApiKey = !showApiKey }) {
                        Text(if (showApiKey) "隐藏" else "显示")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { enabled = !enabled },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("启用网页搜索", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "关闭后 web_search 会返回未启用提示",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                )
            }

            val error = validationError
            if (error != null) {
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { saveConfig() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("保存")
                }
                OutlinedButton(
                    onClick = { viewModel.testWebSearchConfig() },
                    enabled = testState !is WebSearchTestState.Running,
                    modifier = Modifier.weight(1f),
                ) {
                    if (testState is WebSearchTestState.Running) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (testState is WebSearchTestState.Running) "测试中…" else "测试连接")
                }
            }

            Text(
                text = "测试连接使用当前已保存的配置，会发送一次真实搜索请求（可能计费）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (testState) {
                WebSearchTestState.Idle -> Unit
                WebSearchTestState.Running -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text("正在测试连接…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                is WebSearchTestState.Success -> {
                    Text(
                        text = "成功：${testState.message}",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                is WebSearchTestState.Failure -> {
                    Text(
                        text = "失败：${testState.message}",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProviderCard(
    provider: ProviderConfig,
    modelCount: Int,
    isDefaultTemplate: Boolean,
    quotaState: ProviderQuotaUiState?,
    onRefreshQuota: () -> Unit,
    onOpen: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    var goExpanded by rememberSaveable(provider.id) { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = provider.name.ifBlank { "未命名供应商" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = provider.protocol.name,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                if (provider.e2eRelayEnabled) {
                    Spacer(Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Text(
                            text = "端到端加密",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
                if (isDefaultTemplate) {
                    Spacer(Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Text(
                            text = "默认模板",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
                if (onDelete != null) {
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "删除供应商",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                text = provider.baseUrl.ifBlank { "未配置 Base URL" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val usesCleartext = provider.baseUrl.trim().startsWith("http://", ignoreCase = true) ||
                provider.modelsUrl.trim().startsWith("http://", ignoreCase = true)
            if (usesCleartext) {
                Text(
                    text = if (provider.allowCleartext) "HTTP 明文 · 已允许局域网" else "HTTP 明文 · 未允许",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "模型：$modelCount",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (provider.apiKey.isBlank()) "未配置 API Key" else "已配置 API Key",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (provider.apiKey.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
            val quotaKind = if (provider.e2eRelayEnabled) null else ProviderQuotaKind.fromProviderId(provider.id)
            if (quotaKind != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                ProviderQuotaSection(
                    kind = quotaKind,
                    state = quotaState,
                    expanded = goExpanded,
                    onToggleExpanded = { goExpanded = !goExpanded },
                    onRefresh = onRefreshQuota,
                )
            }
        }
    }
}

@Composable
private fun ProviderQuotaSection(
    kind: ProviderQuotaKind,
    state: ProviderQuotaUiState?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "供应商额度",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (kind != ProviderQuotaKind.OPENCODE_ZEN) {
                val loading = state?.loading == true
                if (loading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                }
                TextButton(
                    onClick = onRefresh,
                    enabled = !loading,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("刷新", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        when (kind) {
            ProviderQuotaKind.OPENCODE_ZEN -> Text(
                text = "API Key 暂不支持查询 Zen 余额，请在 OpenCode 控制台查看",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            ProviderQuotaKind.DEEPSEEK -> DeepSeekQuotaContent(state)
            ProviderQuotaKind.OPENCODE_GO -> OpenCodeGoQuotaContent(
                state = state,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded,
            )
        }
        val updatedAt = state?.updatedAt
        if (kind != ProviderQuotaKind.OPENCODE_ZEN && updatedAt != null) {
            Text(
                text = "最后更新：${formatQuotaTimestamp(updatedAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DeepSeekQuotaContent(state: ProviderQuotaUiState?) {
    if (state == null) {
        Text(
            text = "尚未查询",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val data = state.data as? ProviderQuotaData.DeepSeek
    if (state.loading && data == null && state.error == null) {
        Text(
            text = "正在查询余额…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (data != null) {
        if (!data.isAvailable) {
            Text(
                text = "账户当前不可用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (data.balances.isEmpty()) {
            Text(
                text = "暂无余额信息",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            data.balances.forEach { info ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "可用余额",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "${info.totalBalance} ${info.currency}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    val detail = buildList {
                        info.toppedUpBalance?.let { add("充值 $it") }
                        info.grantedBalance?.let { add("赠送 $it") }
                    }.joinToString(" · ")
                    if (detail.isNotEmpty()) {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    val error = state.error
    if (error != null) {
        Text(
            text = "查询失败：$error",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    } else if (state.loading && data != null) {
        Text(
            text = "正在刷新…",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun OpenCodeGoQuotaContent(
    state: ProviderQuotaUiState?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    if (state == null) {
        Text(
            text = "尚未查询",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val data = state.data as? ProviderQuotaData.OpenCodeGo
    if (state.loading && data == null && state.error == null) {
        Text(
            text = "正在查询用量…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (data != null) {
        val windows = data.windows
        if (windows.isEmpty()) {
            Text(
                text = "暂无用量窗口数据",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val tightest = windows.maxByOrNull { it.usedPercent } ?: windows.first()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "最紧张：${tightest.label} · 已用 ${formatQuotaPercent(tightest.usedPercent)}% · 剩余 ${formatQuotaPercent(tightest.remainingPercent)}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = quotaUsageColor(tightest.usedPercent),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (expanded) "收起" else "展开",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (expanded) {
                windows.forEach { window ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = window.label,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "已用 ${formatQuotaPercent(window.usedPercent)}% · 剩余 ${formatQuotaPercent(window.remainingPercent)}%",
                                style = MaterialTheme.typography.bodySmall,
                                color = quotaUsageColor(window.usedPercent),
                            )
                        }
                        val resetText = buildString {
                            append("重置时间：")
                            append(formatQuotaResetTime(window.resetsAt))
                            val status = window.status
                            if (!status.isNullOrBlank()) {
                                append(" · 状态：")
                                append(status)
                            }
                        }
                        Text(
                            text = resetText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    val error = state.error
    if (error != null) {
        Text(
            text = "查询失败：$error",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    } else if (state.loading && data != null) {
        Text(
            text = "正在刷新…",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun quotaUsageColor(usedPercent: Double) =
    if (usedPercent >= 90.0) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }

private fun formatQuotaPercent(value: Double): String {
    val rounded = round(value * 10.0) / 10.0
    return if (rounded % 1.0 == 0.0) {
        rounded.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}

private fun formatQuotaTimestamp(timestamp: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

private fun formatQuotaResetTime(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return "未知"
    val instant = runCatching { Instant.parse(trimmed) }
        .recoverCatching { OffsetDateTime.parse(trimmed).toInstant() }
        .getOrNull()
        ?: return trimmed
    return DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
        .format(instant)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderEditor(
    viewModel: AgentViewModel,
    providerId: String,
    initialProvider: ProviderConfig,
    persisted: Boolean,
    models: List<ModelConfig>,
    discoveredModels: DiscoveredModelsState?,
    loadingModels: Boolean,
    savingModels: Boolean,
    onBack: () -> Unit,
) {
    var name by rememberSaveable(providerId) { mutableStateOf(initialProvider.name) }
    var protocolName by rememberSaveable(providerId) { mutableStateOf(initialProvider.protocol.name) }
    val protocol = ApiProtocol.entries.firstOrNull { it.name == protocolName } ?: ApiProtocol.OPENAI
    var baseUrl by rememberSaveable(providerId) { mutableStateOf(initialProvider.baseUrl) }
    var modelsUrl by rememberSaveable(providerId) { mutableStateOf(initialProvider.modelsUrl) }
    var apiKey by rememberSaveable(providerId) { mutableStateOf(initialProvider.apiKey) }
    var showApiKey by rememberSaveable(providerId) { mutableStateOf(false) }
    var userAgent by rememberSaveable(providerId) { mutableStateOf(initialProvider.userAgent) }
    var allowCleartext by rememberSaveable(providerId) { mutableStateOf(initialProvider.allowCleartext) }
    var e2eRelayEnabled by rememberSaveable(providerId) { mutableStateOf(initialProvider.e2eRelayEnabled) }
    var e2eRelayKey by rememberSaveable(providerId) { mutableStateOf(initialProvider.e2eRelayKey) }
    var showE2eRelayKey by rememberSaveable(providerId) { mutableStateOf(false) }
    var e2eRelayDeviceId by rememberSaveable(providerId) {
        mutableStateOf(initialProvider.e2eRelayDeviceId.ifBlank { ModelRelayConfig.DEFAULT_DEVICE_ID })
    }
    var showCleartextConfirm by remember(providerId) { mutableStateOf(false) }
    var showModelRelayScanner by remember { mutableStateOf(false) }
    var headers by remember(providerId) {
        mutableStateOf(initialProvider.headers.map { HeaderEntry(it.key, it.value) })
    }
    var validationError by rememberSaveable(providerId) { mutableStateOf<String?>(null) }

    val hasCleartextEndpoint = baseUrl.trim().startsWith("http://", ignoreCase = true) ||
        (!e2eRelayEnabled && modelsUrl.trim().startsWith("http://", ignoreCase = true))
    val e2eKeyError = if (e2eRelayEnabled) ModelRelayE2E.validateKey(e2eRelayKey) else null
    val e2eDeviceError = if (
        e2eRelayEnabled &&
        (e2eRelayDeviceId.trim().isEmpty() || !ModelRelayE2E.DEVICE_PATTERN.matches(e2eRelayDeviceId.trim()))
    ) {
        ModelRelayConfig.DEVICE_ERROR_MESSAGE
    } else {
        null
    }
    val e2eTokenError = if (e2eRelayEnabled && apiKey.isBlank()) ModelRelayConfig.TOKEN_REQUIRED_MESSAGE else null
    val e2eProtocolError = if (e2eRelayEnabled && protocol != ApiProtocol.OPENAI) {
        ModelRelayConfig.PROTOCOL_ERROR_MESSAGE
    } else {
        null
    }
    val e2eFingerprint = remember(e2eRelayKey) {
        if (e2eRelayEnabled) ModelRelayE2E.keyFingerprint(e2eRelayKey) else null
    }

    var showModelEditor by remember { mutableStateOf(false) }
    var editingModel by remember { mutableStateOf<ModelConfig?>(null) }
    var deleteModelTarget by remember { mutableStateOf<ModelConfig?>(null) }

    fun buildProvider(): ProviderConfig {
        val effectiveBaseUrl = baseUrl.trim()
        val effectiveModelsUrl = if (e2eRelayEnabled) {
            if (effectiveBaseUrl.isEmpty()) "" else effectiveBaseUrl.trimEnd('/') + "/models"
        } else {
            modelsUrl.trim()
        }
        return ProviderConfig(
            id = providerId,
            name = name.trim(),
            protocol = protocol,
            baseUrl = effectiveBaseUrl,
            modelsUrl = effectiveModelsUrl,
            apiKey = apiKey.trim(),
            headers = headers.mapNotNull { entry ->
                val key = entry.key.trim()
                if (key.isEmpty()) null else key to entry.value.trim()
            }.toMap(),
            userAgent = userAgent.trim().ifBlank { "WMobileAgent/1.0" },
            allowCleartext = allowCleartext && hasCleartextEndpoint,
            e2eRelayEnabled = e2eRelayEnabled,
            e2eRelayKey = e2eRelayKey.trim(),
            e2eRelayDeviceId = e2eRelayDeviceId.trim(),
        )
    }

    fun saveProvider() {
        val candidate = buildProvider()
        val error = ModelRelayConfig.validateForSave(candidate)
        if (error != null) {
            validationError = error
        } else {
            validationError = null
            viewModel.saveProvider(candidate)
        }
    }

    if (showModelRelayScanner) {
        QrScannerScreen(
            onClose = { showModelRelayScanner = false },
            subtitle = "扫描 Mac 端模型宿主导出的配对二维码",
            invalidMessage = "二维码内容无效，请扫描 Mac 端模型宿主配对二维码",
            hint = "将 Mac 端模型宿主配对二维码放入取景框，二维码包含中转地址、客户端令牌与端到端密钥",
            backContentDescription = "返回模型中转设置",
            onResult = { raw ->
                val parsed = ModelRelayPairing.parse(raw)
                if (parsed == null) {
                    false
                } else {
                    parsed.relayUrl?.let { baseUrl = it }
                    parsed.deviceId?.let { e2eRelayDeviceId = it }
                    parsed.token?.let { apiKey = it }
                    parsed.e2eKey?.let { e2eRelayKey = it }
                    e2eRelayEnabled = true
                    validationError = null
                    showModelRelayScanner = false
                    true
                }
            },
        )
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(if (persisted) "编辑供应商" else "新建供应商")
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                TextButton(onClick = { saveProvider() }) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("保存")
                }
            },
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!persisted) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "请先保存供应商，保存后即可获取模型列表或手动添加模型。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            val error = validationError
            if (error != null) {
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    validationError = null
                },
                label = { Text("供应商名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("API 协议", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ApiProtocol.entries.forEach { option ->
                        ChoiceChip(
                            text = option.name,
                            selected = protocol == option,
                            onClick = {
                                protocolName = option.name
                                if (option != ApiProtocol.OPENAI && e2eRelayEnabled) {
                                    e2eRelayEnabled = false
                                    validationError = "端到端加密中转仅支持 OpenAI 协议，已关闭该选项"
                                } else {
                                    validationError = null
                                }
                            },
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "端到端加密中转",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "通过中继服务器连接 Mac 端模型宿主，提示词与回复端到端加密",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = e2eRelayEnabled,
                            enabled = protocol == ApiProtocol.OPENAI || e2eRelayEnabled,
                            onCheckedChange = { checked ->
                                if (checked && protocol != ApiProtocol.OPENAI) {
                                    validationError = ModelRelayConfig.PROTOCOL_ERROR_MESSAGE
                                } else {
                                    e2eRelayEnabled = checked
                                    validationError = null
                                }
                            },
                        )
                    }
                    if (e2eProtocolError != null) {
                        Text(
                            text = e2eProtocolError,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    if (e2eRelayEnabled) {
                        OutlinedButton(
                            onClick = { showModelRelayScanner = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("扫描配对二维码")
                        }
                    }
                }
            }

            OutlinedTextField(
                value = baseUrl,
                onValueChange = {
                    baseUrl = it
                    validationError = null
                },
                label = { Text(if (e2eRelayEnabled) "中转服务器地址" else "Base URL") },
                placeholder = {
                    Text(if (e2eRelayEnabled) "https://relay.example.com:18789" else "https://api.example.com/v1")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (!e2eRelayEnabled) {
                OutlinedTextField(
                    value = modelsUrl,
                    onValueChange = {
                        modelsUrl = it
                        validationError = null
                    },
                    label = { Text("Models URL") },
                    placeholder = { Text("https://api.example.com/v1/models") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (hasCleartextEndpoint) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "检测到 HTTP 明文地址",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "HTTP 会明文传输 API Key、提示词和模型回复，仅建议在可信局域网中使用。" +
                                "开启后也只能连接局域网或本机地址，公网地址必须使用 HTTPS。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "允许局域网明文连接",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = if (allowCleartext) "已允许 · 仅限局域网/本机" else "默认禁止",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            Switch(
                                checked = allowCleartext,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        showCleartextConfirm = true
                                    } else {
                                        allowCleartext = false
                                    }
                                },
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = apiKey,
                onValueChange = {
                    apiKey = it
                    validationError = null
                },
                label = { Text(if (e2eRelayEnabled) "中继客户端令牌（API Key）" else "API Key") },
                singleLine = true,
                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showApiKey = !showApiKey }) {
                        Text(if (showApiKey) "隐藏" else "显示")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (e2eTokenError != null) {
                Text(
                    text = e2eTokenError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall,
                )
            }

            if (e2eRelayEnabled) {
                OutlinedTextField(
                    value = e2eRelayKey,
                    onValueChange = {
                        e2eRelayKey = it
                        validationError = null
                    },
                    label = { Text("端到端密钥") },
                    placeholder = { Text("32 字节随机密钥的 Base64URL 文本，可粘贴或扫码") },
                    singleLine = true,
                    isError = e2eKeyError != null,
                    visualTransformation = if (showE2eRelayKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showE2eRelayKey = !showE2eRelayKey }) {
                            Text(if (showE2eRelayKey) "隐藏" else "显示")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (e2eKeyError != null) {
                    Text(
                        text = e2eKeyError,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                    )
                } else if (e2eFingerprint != null) {
                    Text(
                        text = "端到端密钥指纹：$e2eFingerprint",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedTextField(
                    value = e2eRelayDeviceId,
                    onValueChange = {
                        e2eRelayDeviceId = it
                        validationError = null
                    },
                    label = { Text("设备 ID（默认 pc，需与 Mac 端一致）") },
                    placeholder = { Text("pc") },
                    singleLine = true,
                    isError = e2eDeviceError != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (e2eDeviceError != null) {
                    Text(
                        text = e2eDeviceError,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "中继服务器只转发密文；本地模型的真实 API Key 只保存在 Mac 宿主。请确保中继地址、中继客户端令牌、端到端密钥与设备 ID 与 Mac 端模型宿主配置一致。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            OutlinedTextField(
                value = userAgent,
                onValueChange = { userAgent = it },
                label = { Text("User-Agent") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自定义 Headers", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Header 值支持 ${ProviderTemplates.SESSION_ID_PLACEHOLDER} 占位符，运行时会被替换为当前会话 ID。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                headers.forEachIndexed { index, entry ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Header ${index + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = {
                                        headers = headers.toMutableList().also { it.removeAt(index) }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "删除 Header",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = entry.key,
                                onValueChange = { newKey ->
                                    headers = headers.toMutableList().also {
                                        it[index] = entry.copy(key = newKey)
                                    }
                                },
                                label = { Text("Header 名称") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = entry.value,
                                onValueChange = { newValue ->
                                    headers = headers.toMutableList().also {
                                        it[index] = entry.copy(value = newValue)
                                    }
                                },
                                label = { Text("Header 值") },
                                placeholder = { Text(ProviderTemplates.SESSION_ID_PLACEHOLDER) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                OutlinedButton(
                    onClick = { headers = headers + HeaderEntry("", "") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("添加 Header")
                }
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("模型", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "已配置 ${models.size} 个模型",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { viewModel.fetchProviderModels(buildProvider()) },
                        enabled = persisted && !loadingModels,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (loadingModels) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(if (loadingModels) "获取中…" else "获取模型列表")
                    }
                    Button(
                        onClick = { showModelEditor = true },
                        enabled = persisted,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("添加模型")
                    }
                }
                if (models.isEmpty()) {
                    Text(
                        text = "暂无模型，可请求模型列表或手动添加",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    models.forEach { model ->
                        ModelCard(
                            model = model,
                            onEdit = { editingModel = model },
                            onDelete = { deleteModelTarget = model },
                        )
                    }
                }
            }
        }
    }

    val targetModel = editingModel
    if (showModelEditor || targetModel != null) {
        key(targetModel?.id ?: "new-model") {
            ModelEditorDialog(
                providerId = providerId,
                model = targetModel,
                onDismiss = {
                    showModelEditor = false
                    editingModel = null
                },
                onSave = { model ->
                    viewModel.saveModel(model)
                    showModelEditor = false
                    editingModel = null
                },
            )
        }
    }

    if (showCleartextConfirm) {
        AlertDialog(
            onDismissRequest = { showCleartextConfirm = false },
            title = { Text("允许 HTTP 明文连接？") },
            text = {
                Text(
                    "开启后，该供应商可通过 HTTP 连接局域网或本机模型服务；" +
                        "API Key、提示词和回复内容会在局域网内明文传输。仅限可信网络使用。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        allowCleartext = true
                        showCleartextConfirm = false
                    },
                ) {
                    Text("允许")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCleartextConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }

    val modelToDelete = deleteModelTarget
    if (modelToDelete != null) {
        AlertDialog(
            onDismissRequest = { deleteModelTarget = null },
            title = { Text("删除模型") },
            text = { Text("确定删除模型“${modelToDelete.displayName.ifBlank { modelToDelete.remoteId }}”吗？") },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteModel(modelToDelete.id)
                        deleteModelTarget = null
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteModelTarget = null }) {
                    Text("取消")
                }
            },
        )
    }

    if (discoveredModels != null) {
        DiscoveredModelsDialog(
            state = discoveredModels,
            existingRemoteIds = models.map { it.remoteId }.toSet(),
            saving = savingModels,
            onDismiss = { viewModel.dismissDiscoveredModels() },
            onSave = { selected ->
                viewModel.saveDiscoveredModels(discoveredModels.providerId, selected)
            },
        )
    }
}

@Composable
private fun ModelCard(
    model: ModelConfig,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = model.displayName.ifBlank { model.remoteId },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(Icons.Default.Edit, contentDescription = "编辑模型", modifier = Modifier.size(18.dp))
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(Icons.Default.Delete, contentDescription = "删除模型", modifier = Modifier.size(18.dp))
                }
            }
            Text(
                text = "remoteId：${model.remoteId}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "上下文 ${model.contextWindow} · 最大输出 ${model.maxOutputTokens}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val capabilities = buildList {
                add("文本")
                if (model.supportsImages) add("图片")
                if (model.supportsAudio) add("音频")
                if (model.supportsVideo) add("视频")
            }.joinToString(" / ")
            Text(
                text = "能力：$capabilities",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (model.reasoningLevels.isNotEmpty()) {
                Text(
                    text = "思考档位：${model.reasoningLevels.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ModelEditorDialog(
    providerId: String,
    model: ModelConfig?,
    onDismiss: () -> Unit,
    onSave: (ModelConfig) -> Unit,
) {
    val modelKey = model?.id ?: "new-model"
    var remoteId by rememberSaveable(modelKey) { mutableStateOf(model?.remoteId ?: "") }
    var displayName by rememberSaveable(modelKey) { mutableStateOf(model?.displayName ?: "") }
    var reasoningText by rememberSaveable(modelKey) {
        mutableStateOf(model?.reasoningLevels?.joinToString(", ") ?: "")
    }
    var maxOutputText by rememberSaveable(modelKey) {
        mutableStateOf((model?.maxOutputTokens ?: 8192).toString())
    }
    var contextWindowText by rememberSaveable(modelKey) {
        mutableStateOf((model?.contextWindow ?: 128000).toString())
    }
    var supportsImages by rememberSaveable(modelKey) { mutableStateOf(model?.supportsImages ?: false) }
    var supportsAudio by rememberSaveable(modelKey) { mutableStateOf(model?.supportsAudio ?: false) }
    var supportsVideo by rememberSaveable(modelKey) { mutableStateOf(model?.supportsVideo ?: false) }
    var errorText by rememberSaveable(modelKey) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (model == null) "添加模型" else "编辑模型") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = remoteId,
                    onValueChange = {
                        remoteId = it
                        errorText = null
                    },
                    label = { Text("remoteId") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = displayName,
                    onValueChange = {
                        displayName = it
                        errorText = null
                    },
                    label = { Text("显示名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = reasoningText,
                    onValueChange = { reasoningText = it },
                    label = { Text("思考档位（逗号分隔）") },
                    placeholder = { Text("low, medium, high") },
                    supportingText = { Text("多个档位用逗号分隔，留空表示无思考档位") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = maxOutputText,
                        onValueChange = {
                            maxOutputText = it
                            errorText = null
                        },
                        label = { Text("maxOutput") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = contextWindowText,
                        onValueChange = {
                            contextWindowText = it
                            errorText = null
                        },
                        label = { Text("contextWindow") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                CapabilitySwitch(
                    label = "支持图片",
                    checked = supportsImages,
                    onCheckedChange = { supportsImages = it },
                )
                CapabilitySwitch(
                    label = "支持音频",
                    checked = supportsAudio,
                    onCheckedChange = { supportsAudio = it },
                )
                CapabilitySwitch(
                    label = "支持视频",
                    checked = supportsVideo,
                    onCheckedChange = { supportsVideo = it },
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
                    val maxOutput = maxOutputText.trim().toIntOrNull()
                    val contextWindow = contextWindowText.trim().toIntOrNull()
                    val validation = when {
                        remoteId.isBlank() -> "请输入 remoteId"
                        displayName.isBlank() -> "请输入显示名称"
                        maxOutput == null || maxOutput <= 0 -> "maxOutput 必须是大于 0 的整数"
                        contextWindow == null || contextWindow <= 0 -> "contextWindow 必须是大于 0 的整数"
                        else -> null
                    }
                    if (validation != null) {
                        errorText = validation
                    } else {
                        onSave(
                            ModelConfig(
                                id = model?.id ?: UUID.randomUUID().toString(),
                                providerId = providerId,
                                remoteId = remoteId.trim(),
                                displayName = displayName.trim(),
                                reasoningLevels = reasoningText
                                    .split(',', '，')
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() },
                                maxOutputTokens = maxOutput!!,
                                contextWindow = contextWindow!!,
                                supportsImages = supportsImages,
                                supportsAudio = supportsAudio,
                                supportsVideo = supportsVideo,
                            )
                        )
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
}

@Composable
private fun CapabilitySwitch(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun DiscoveredModelsDialog(
    state: DiscoveredModelsState,
    existingRemoteIds: Set<String>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (List<DiscoveredModel>) -> Unit,
) {
    var selectedIds by remember(state.providerId, state.models) {
        mutableStateOf(
            state.models
                .filter { it.remoteId !in existingRemoteIds }
                .map { it.remoteId }
                .toSet()
        )
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text("获取到的模型")
                Text(
                    text = state.providerName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            if (state.models.isEmpty()) {
                Text("未获取到模型")
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(state.models, key = { it.remoteId }) { item ->
                        val checked = item.remoteId in selectedIds
                        val exists = item.remoteId in existingRemoteIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !saving) {
                                    selectedIds = if (checked) {
                                        selectedIds - item.remoteId
                                    } else {
                                        selectedIds + item.remoteId
                                    }
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = null,
                                enabled = !saving,
                            )
                            Spacer(Modifier.width(4.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = item.displayName.ifBlank { item.remoteId },
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (exists) {
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                        ) {
                                            Text(
                                                text = "已存在",
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = "remoteId：${item.remoteId}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val detail = buildString {
                                    append("上下文 ${item.contextWindow}")
                                    append(" · 输出 ${item.maxOutputTokens}")
                                    if (item.supportsImages) append(" · 图片")
                                    if (item.reasoningLevels.isNotEmpty()) {
                                        append(" · 思考: ${item.reasoningLevels.joinToString("/")}")
                                    }
                                }
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(state.models.filter { it.remoteId in selectedIds })
                },
                enabled = selectedIds.isNotEmpty() && !saving,
            ) {
                if (saving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text("保存所选 (${selectedIds.size})")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !saving,
            ) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun NewProviderDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, protocol: ApiProtocol) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var protocolName by rememberSaveable { mutableStateOf(ApiProtocol.OPENAI.name) }
    val protocol = ApiProtocol.entries.firstOrNull { it.name == protocolName } ?: ApiProtocol.OPENAI
    var errorText by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建自定义供应商") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorText = null
                    },
                    label = { Text("供应商名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("API 协议", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ApiProtocol.entries.forEach { option ->
                            ChoiceChip(
                                text = option.name,
                                selected = protocol == option,
                                onClick = { protocolName = option.name },
                            )
                        }
                    }
                }
                Text(
                    text = "创建后可在编辑页配置 Base URL、Models URL、API Key、User-Agent、Headers 与端到端加密中转。",
                    style = MaterialTheme.typography.bodySmall,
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
                    val trimmed = name.trim()
                    if (trimmed.isEmpty()) {
                        errorText = "请输入供应商名称"
                    } else {
                        onCreate(trimmed, protocol)
                    }
                },
            ) {
                Text("下一步")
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
private fun ChoiceChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}
