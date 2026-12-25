package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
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
import com.wmobile.agent.data.AppSettings
import com.wmobile.agent.data.BackupManager
import com.wmobile.agent.data.ThemePreference
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.DEFAULT_DEEPSEEK_FETCH_BASE_URL
import com.wmobile.agent.domain.DEFAULT_DEEPSEEK_SEARCH_BASE_URL
import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderQuotaData
import com.wmobile.agent.domain.ProviderQuotaKind
import com.wmobile.agent.domain.ProviderQuotaResult
import com.wmobile.agent.domain.RemoteConfigStatus
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStatus
import com.wmobile.agent.domain.normalizeRemoteRelayUrl
import com.wmobile.agent.domain.validateRemoteDeviceId
import com.wmobile.agent.domain.validateRemoteRelayUrl
import com.wmobile.agent.remote.RemoteE2E
import com.wmobile.agent.remote.RemoteHostPhase
import com.wmobile.agent.remote.RemoteHostStatus
import com.wmobile.agent.remote.RemotePairing
import com.wmobile.agent.remote.RemoteQr
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class SettingsTab(val label: String) {
    PROVIDERS("模型与供应商"),
    WEB("网页与浏览器"),
    GENERAL("工具与通用"),
    DATA("数据与备份"),
    ABOUT("关于"),
}

@Composable
fun SettingsScreen(state: AppState) {
    var tab by remember { mutableStateOf(SettingsTab.PROVIDERS) }
    val providers by state.providers.collectAsState()
    val models by state.models.collectAsState()
    val settings by state.settings.collectAsState()

    val decryptionErrors by state.providerDecryptionErrors.collectAsState()
    val quotas by state.quotas.collectAsState()
    val loadingModelsProviderId by state.loadingModelsProviderId.collectAsState()
    val discoveredModels by state.discoveredModels.collectAsState()
    val webSearchStatus by state.webSearchConfig.collectAsState()
    val webFetchStatus by state.webFetchConfig.collectAsState()
    val webSearchTest by state.webSearchTestState.collectAsState()
    val webFetchTest by state.webFetchTestState.collectAsState()
    val backups by state.backups.collectAsState()
    val browserStatus by state.browserStatus.collectAsState()
    val browserStatusLoading by state.browserStatusLoading.collectAsState()
    val browserInstalling by state.browserInstalling.collectAsState()
    val remoteConfigStatus by state.remoteConfig.collectAsState()
    val remoteHostStatus by state.remoteHostStatus.collectAsState()

    var editingProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var creatingProvider by remember { mutableStateOf(false) }
    var providerDeleteTarget by remember { mutableStateOf<ProviderConfig?>(null) }
    var modelDialogProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var modelEditTarget by remember { mutableStateOf<ModelConfig?>(null) }
    var modelDeleteTarget by remember { mutableStateOf<ModelConfig?>(null) }
    var restoreBackup by remember { mutableStateOf<Path?>(null) }

    LaunchedEffect(Unit) {
        state.refreshBrowserStatus()
        state.refreshBackups()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "设置",
            subtitle = "模型供应商、网页工具、无头浏览器、通用偏好与备份；所有配置保存在本机",
        )
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                modifier = Modifier.width(190.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsTab.entries.forEach { item ->
                        val selected = tab == item
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth().clickable { tab = item },
                        ) {
                            Text(
                                item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }
            Column(
                modifier = Modifier.weight(1f).fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (tab) {
                    SettingsTab.PROVIDERS -> ProvidersTab(
                        state = state,
                        providers = providers,
                        models = models,
                        settings = settings,
                        decryptionErrors = decryptionErrors,
                        quotas = quotas,
                        loadingModelsProviderId = loadingModelsProviderId,
                        onNewProvider = { creatingProvider = true },
                        onEditProvider = { editingProvider = it },
                        onDeleteProvider = { providerDeleteTarget = it },
                        onAddModel = { modelDialogProvider = it; modelEditTarget = null },
                        onEditModel = { modelDialogProvider = it.first; modelEditTarget = it.second },
                        onDeleteModel = { modelDeleteTarget = it },
                    )
                    SettingsTab.WEB -> WebTab(
                        state = state,
                        searchStatus = webSearchStatus,
                        fetchStatus = webFetchStatus,
                        searchTest = webSearchTest,
                        fetchTest = webFetchTest,
                        settings = settings,
                        browserStatus = browserStatus,
                        browserStatusLoading = browserStatusLoading,
                        browserInstalling = browserInstalling,
                    )
                    SettingsTab.GENERAL -> GeneralTab(
                        state = state,
                        settings = settings,
                        remoteConfigStatus = remoteConfigStatus,
                        remoteHostStatus = remoteHostStatus,
                    )
                    SettingsTab.DATA -> DataTab(
                        state = state,
                        settings = settings,
                        backups = backups,
                        onRestore = { restoreBackup = it },
                    )
                    SettingsTab.ABOUT -> AboutTab()
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (creatingProvider) {
        ProviderEditDialog(state = state, provider = null, onDismiss = { creatingProvider = false })
    }
    editingProvider?.let { provider ->
        ProviderEditDialog(state = state, provider = provider, onDismiss = { editingProvider = null })
    }
    providerDeleteTarget?.let { provider ->
        ConfirmDialog(
            title = "删除供应商",
            text = "确定删除供应商“${provider.name}”及其下的所有模型配置吗？",
            confirmLabel = "删除",
            destructive = true,
            onConfirm = { state.deleteProvider(provider.id) },
            onDismiss = { providerDeleteTarget = null },
        )
    }
    modelDialogProvider?.let { provider ->
        ModelEditDialog(
            state = state,
            provider = provider,
            model = modelEditTarget,
            onDismiss = { modelDialogProvider = null; modelEditTarget = null },
        )
    }
    modelDeleteTarget?.let { model ->
        ConfirmDialog(
            title = "删除模型",
            text = "确定删除模型“${model.displayName.ifBlank { model.remoteId }}”吗？",
            confirmLabel = "删除",
            destructive = true,
            onConfirm = { state.deleteModel(model.id) },
            onDismiss = { modelDeleteTarget = null },
        )
    }
    if (discoveredModels != null) {
        DiscoveredModelsDialog(state)
    }
    restoreBackup?.let { path ->
        ConfirmDialog(
            title = "从备份恢复",
            text = "将用备份“${path.fileName}”覆盖当前全部会话、消息、工作区与设置（包含加密的 API Key）。\n\n" +
                "恢复前会自动保存一份当前数据的备份到 backups 目录。确定继续吗？",
            confirmLabel = "覆盖并恢复",
            destructive = true,
            onConfirm = { state.importBackup(path) },
            onDismiss = { restoreBackup = null },
        )
    }
}

@Composable
private fun ProvidersTab(
    state: AppState,
    providers: List<ProviderConfig>,
    models: List<ModelConfig>,
    settings: AppSettings,
    decryptionErrors: Map<String, String>,
    quotas: Map<String, QuotaUiState>,
    loadingModelsProviderId: String?,
    onNewProvider: () -> Unit,
    onEditProvider: (ProviderConfig) -> Unit,
    onDeleteProvider: (ProviderConfig) -> Unit,
    onAddModel: (ProviderConfig) -> Unit,
    onEditModel: (Pair<ProviderConfig, ModelConfig>) -> Unit,
    onDeleteModel: (ModelConfig) -> Unit,
) {
    val defaultModel = models.firstOrNull { it.id == settings.defaultModelId }
    SectionCard(
        title = "默认模型",
        subtitle = "新建会话时默认选中的模型",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DropdownSelector(
                label = "",
                selected = defaultModel,
                options = models,
                optionLabel = { "${it.displayName}（${it.remoteId}）" },
                onSelect = { state.setDefaultModel(it.id) },
                modifier = Modifier.weight(1f),
                placeholder = if (models.isEmpty()) "暂无模型，请先在下方配置供应商并添加模型" else "未设置（使用第一个模型）",
            )
            if (settings.defaultModelId != null) {
                TextButton(onClick = { state.setDefaultModel("") }) { Text("清除") }
            }
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text("供应商与模型", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "共 ${providers.size} 个供应商、${models.size} 个模型 · API Key 加密存储",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(onClick = onNewProvider) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
            Text("新建供应商")
        }
    }

    if (providers.isEmpty()) {
        SectionCard {
            Text("暂无供应商，点击右上角“新建供应商”添加。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    providers.forEach { provider ->
        val providerModels = models.filter { it.providerId == provider.id }
        val quotaSupported = ProviderQuotaKind.fromProviderId(provider.id) != null
        val quotaState = quotas[provider.id]
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(provider.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(8.dp))
                        StatusPill(if (provider.protocol == ApiProtocol.OPENAI) "OpenAI 兼容" else "Anthropic")
                        if (provider.allowCleartext) {
                            Spacer(Modifier.width(6.dp))
                            StatusPill(
                                "允许明文 HTTP",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "ID: ${provider.id} · Base: ${provider.baseUrl}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Models: ${provider.modelsUrl} · API Key: ${if (provider.apiKey.isNotBlank()) "已配置（加密存储）" else "未配置"}" +
                            if (provider.headers.isNotEmpty()) " · Headers: ${provider.headers.keys.joinToString(", ")}" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (quotaSupported) {
                        OutlinedButton(
                            onClick = { state.refreshProviderQuota(provider) },
                            enabled = quotaState?.loading != true,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                        ) { Text(if (quotaState?.loading == true) "查询中…" else "额度", style = MaterialTheme.typography.labelMedium) }
                    }
                    OutlinedButton(
                        onClick = { state.fetchProviderModels(provider) },
                        enabled = loadingModelsProviderId == null,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        if (loadingModelsProviderId == provider.id) {
                            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(5.dp))
                        }
                        Text("获取模型", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { onAddModel(provider) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    ) { Text("添加模型", style = MaterialTheme.typography.labelMedium) }
                    TextButton(onClick = { onEditProvider(provider) }) { Text("编辑") }
                    TextButton(onClick = { onDeleteProvider(provider) }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            decryptionErrors[provider.id]?.let { error ->
                Spacer(Modifier.height(6.dp))
                Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            quotaState?.let { qs ->
                Spacer(Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when {
                            qs.loading -> "正在查询额度…"
                            qs.result != null -> formatQuota(qs.result)
                            else -> "暂无额度信息"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (qs.result is ProviderQuotaResult.Failure) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (providerModels.isEmpty()) {
                Text(
                    "暂无模型：点击“获取模型”从 API 拉取，或“添加模型”手动配置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    providerModels.forEach { model ->
                        val isDefault = settings.defaultModelId == model.id
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                if (isDefault) 1.5.dp else 1.dp,
                                if (isDefault) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            model.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (isDefault) {
                                            Spacer(Modifier.width(6.dp))
                                            StatusPill("默认模型")
                                        }
                                        if (model.supportsImages) {
                                            Spacer(Modifier.width(5.dp))
                                            StatusPill("图片")
                                        }
                                        if (model.supportsAudio) {
                                            Spacer(Modifier.width(5.dp))
                                            StatusPill("音频")
                                        }
                                        if (model.supportsVideo) {
                                            Spacer(Modifier.width(5.dp))
                                            StatusPill("视频")
                                        }
                                    }
                                    Text(
                                        "${model.remoteId} · 上下文 ${model.contextWindow} · 输出 ${model.maxOutputTokens} · 思考档位：${
                                            model.reasoningLevels.joinToString(", ").ifBlank { "无" }
                                        }",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (!isDefault) {
                                    TextButton(onClick = { state.setDefaultModel(model.id) }) { Text("设为默认") }
                                }
                                TextButton(onClick = { onEditModel(provider to model) }) { Text("编辑") }
                                IconButton(onClick = { onDeleteModel(model) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "删除模型", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WebTab(
    state: AppState,
    searchStatus: WebSearchConfigStatus,
    fetchStatus: WebFetchConfigStatus,
    searchTest: WebTestState,
    fetchTest: WebTestState,
    settings: AppSettings,
    browserStatus: com.wmobile.agent.browser.BrowserEngineStatus?,
    browserStatusLoading: Boolean,
    browserInstalling: Boolean,
) {
    val searchInitial = when (searchStatus) {
        WebSearchConfigStatus.NotConfigured -> WebConfigInitial(DEFAULT_DEEPSEEK_SEARCH_BASE_URL, "", false, null)
        is WebSearchConfigStatus.DecryptionFailed -> WebConfigInitial(searchStatus.baseUrl, "", searchStatus.enabled, searchStatus.message)
        is WebSearchConfigStatus.Ready -> WebConfigInitial(searchStatus.config.baseUrl, searchStatus.config.apiKey, searchStatus.config.enabled, null)
    }
    val fetchInitial = when (fetchStatus) {
        WebFetchConfigStatus.NotConfigured -> WebConfigInitial(DEFAULT_DEEPSEEK_FETCH_BASE_URL, "", false, null)
        is WebFetchConfigStatus.DecryptionFailed -> WebConfigInitial(fetchStatus.baseUrl, "", fetchStatus.enabled, fetchStatus.message)
        is WebFetchConfigStatus.Ready -> WebConfigInitial(fetchStatus.config.baseUrl, fetchStatus.config.apiKey, fetchStatus.config.enabled, null)
    }

    WebConfigCard(
        title = "网页搜索（web_search）",
        subtitle = "DeepSeek 网页搜索 API。配置并启用后，AI 可通过 web_search 工具搜索互联网；成功请求可能计费。",
        defaultUrl = DEFAULT_DEEPSEEK_SEARCH_BASE_URL,
        initial = searchInitial,
        testState = searchTest,
        onSave = { baseUrl, apiKey, enabled -> state.saveWebSearchConfig(baseUrl, apiKey, enabled) },
        onTest = { state.testWebSearchConfig() },
    )

    WebConfigCard(
        title = "网页获取（web_fetch provider=deepseek）",
        subtitle = "DeepSeek Fetch API：静态获取网页并返回 Markdown。不配置时仍可使用本地 provider=local（静态请求 + 无头 Chromium 渲染/截图）。",
        defaultUrl = DEFAULT_DEEPSEEK_FETCH_BASE_URL,
        initial = fetchInitial,
        testState = fetchTest,
        onSave = { baseUrl, apiKey, enabled -> state.saveWebFetchConfig(baseUrl, apiKey, enabled) },
        onTest = { state.testWebFetchConfig() },
    )

    SectionCard(
        title = "无头浏览器（Playwright Chromium）",
        subtitle = "web_fetch 的 render/screenshot 与 browser 工具共享的 Chromium；浏览器进程懒启动，空闲会话 15 分钟自动关闭。",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            when {
                browserStatusLoading && browserStatus == null -> {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("检测引擎状态…", style = MaterialTheme.typography.bodySmall)
                }
                browserStatus?.available == true -> {
                    StatusPill(
                        "可用",
                        containerColor = androidx.compose.ui.graphics.Color(0xFFD8F0E2),
                        contentColor = androidx.compose.ui.graphics.Color(0xFF145A32),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(browserStatus.version ?: "Chromium", style = MaterialTheme.typography.bodySmall)
                }
                else -> {
                    StatusPill(
                        "未安装 / 不可用",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        browserStatus?.message ?: "尚未检测",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        browserStatus?.executablePath?.takeIf { it.isNotBlank() && browserStatus?.available == true }?.let { path ->
            Spacer(Modifier.height(4.dp))
            SelectionContainer {
                Text(
                    "可执行文件：$path",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { state.refreshBrowserStatus() }, enabled = !browserStatusLoading) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("重新检测")
            }
            Button(onClick = { state.installChromium() }, enabled = !browserInstalling) {
                Text(if (browserInstalling) "安装中…" else "安装 Chromium（约 150 MB）")
            }
            TextButton(onClick = { state.testHeadlessBrowser() }) { Text("测试渲染") }
            TextButton(onClick = { state.openScreen(MainScreen.WEB_DEBUG) }) { Text("前往 H5 调试") }
        }
        if (browserInstalling) {
            Spacer(Modifier.height(6.dp))
            Text("首次安装会下载 Playwright Chromium 到 ~/Library/Caches/ms-playwright，请保持网络连接。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    SectionCard(
        title = "无头浏览器默认视口",
        subtitle = "web_fetch 与 browser 工具未显式指定 viewport 时的默认值（也是 H5 调试预览的初始值）。",
    ) {
        var widthInput by remember { mutableStateOf(settings.headlessViewportWidth.toString()) }
        var heightInput by remember { mutableStateOf(settings.headlessViewportHeight.toString()) }
        var dsfInput by remember { mutableStateOf(settings.headlessDeviceScaleFactor.toString()) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(
                value = widthInput,
                onValueChange = { widthInput = it.filter(Char::isDigit).take(4) },
                label = { Text("宽度（320～7680）") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = heightInput,
                onValueChange = { heightInput = it.filter(Char::isDigit).take(4) },
                label = { Text("高度（240～7680）") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = dsfInput,
                onValueChange = { dsfInput = it.filter { ch -> ch.isDigit() || ch == '.' }.take(5) },
                label = { Text("像素比（0.5～4）") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                val w = widthInput.toIntOrNull()?.coerceIn(320, 7680) ?: settings.headlessViewportWidth
                val h = heightInput.toIntOrNull()?.coerceIn(240, 7680) ?: settings.headlessViewportHeight
                val d = dsfInput.toDoubleOrNull()?.coerceIn(0.5, 4.0) ?: settings.headlessDeviceScaleFactor
                widthInput = w.toString()
                heightInput = h.toString()
                dsfInput = d.toString()
                state.setHeadlessViewport(w, h, d)
                state.toast("已保存无头浏览器默认视口：${w}x$h @${d}x")
            }) { Text("保存") }
        }
    }
}

private data class WebConfigInitial(
    val baseUrl: String,
    val apiKey: String,
    val enabled: Boolean,
    val keyError: String?,
)

@Composable
private fun WebConfigCard(
    title: String,
    subtitle: String,
    defaultUrl: String,
    initial: WebConfigInitial,
    testState: WebTestState,
    onSave: (String, String, Boolean) -> Unit,
    onTest: () -> Unit,
) {
    var baseUrl by remember(initial.baseUrl, initial.apiKey, initial.enabled, initial.keyError) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(initial.baseUrl, initial.apiKey, initial.enabled, initial.keyError) { mutableStateOf(initial.apiKey) }
    var enabled by remember(initial.baseUrl, initial.apiKey, initial.enabled, initial.keyError) { mutableStateOf(initial.enabled) }
    var showKey by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    SectionCard(title = title, subtitle = subtitle) {
        initial.keyError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
        }
        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("API 地址（默认 $defaultUrl）") },
            placeholder = { Text(defaultUrl) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("启用", style = MaterialTheme.typography.bodyMedium)
                Text("关闭时工具会拒绝调用该供应商，不会发起网络请求", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = enabled, onCheckedChange = { enabled = it })
        }
        localError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val url = baseUrl.trim()
                val key = apiKey.trim()
                val error = when {
                    key.isEmpty() -> "请输入 API Key"
                    url.isEmpty() -> "请输入 API 地址"
                    else -> com.wmobile.agent.domain.EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(url)
                }
                if (error != null) localError = error else {
                    localError = null
                    onSave(url, key, enabled)
                }
            }) { Text("保存") }
            OutlinedButton(
                onClick = onTest,
                enabled = testState !is WebTestState.Running,
            ) { Text(if (testState is WebTestState.Running) "测试中…" else "测试连接（使用已保存配置）") }
        }
        when (testState) {
            WebTestState.Idle -> Unit
            WebTestState.Running -> {
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("测试连接中…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            is WebTestState.Success -> {
                Spacer(Modifier.height(4.dp))
                Text(testState.message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            }
            is WebTestState.Failure -> {
                Spacer(Modifier.height(4.dp))
                Text(testState.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun RemoteControlSection(
    state: AppState,
    status: RemoteConfigStatus,
    hostStatus: RemoteHostStatus,
) {
    val initialUrl = when (status) {
        RemoteConfigStatus.NotConfigured -> ""
        is RemoteConfigStatus.Ready -> status.config.relayUrl
        is RemoteConfigStatus.DecryptionFailed -> status.relayUrl
    }
    val initialDevice = when (status) {
        RemoteConfigStatus.NotConfigured -> "pc"
        is RemoteConfigStatus.Ready -> status.config.deviceId
        is RemoteConfigStatus.DecryptionFailed -> status.deviceId
    }
    val initialToken = when (status) {
        RemoteConfigStatus.NotConfigured -> ""
        is RemoteConfigStatus.Ready -> status.config.token
        is RemoteConfigStatus.DecryptionFailed -> ""
    }
    val initialE2eKey = when (status) {
        RemoteConfigStatus.NotConfigured -> ""
        is RemoteConfigStatus.Ready -> status.config.e2eKey
        is RemoteConfigStatus.DecryptionFailed -> ""
    }
    val initialEnabled = when (status) {
        RemoteConfigStatus.NotConfigured -> false
        is RemoteConfigStatus.Ready -> status.config.enabled
        is RemoteConfigStatus.DecryptionFailed -> status.enabled
    }
    val keyError = (status as? RemoteConfigStatus.DecryptionFailed)?.message
    val resetKey = listOf(initialUrl, initialDevice, initialToken, initialE2eKey, initialEnabled, keyError)
    var relayUrl by remember(resetKey) { mutableStateOf(initialUrl) }
    var deviceId by remember(resetKey) { mutableStateOf(initialDevice) }
    var token by remember(resetKey) { mutableStateOf(initialToken) }
    var e2eKey by remember(resetKey) { mutableStateOf(initialE2eKey) }
    var enabled by remember(resetKey) { mutableStateOf(initialEnabled) }
    var showToken by remember { mutableStateOf(false) }
    var showE2eKey by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var qrPayload by remember { mutableStateOf<String?>(null) }
    val fingerprint = remember(e2eKey) { RemoteE2E.keyFingerprint(e2eKey) }

    SectionCard(
        title = "远程控制（手机操作本机 Agent · 端到端加密）",
        subtitle = "启用后本机主动外连中继服务器，所有上行/下行业务消息使用 AES-256-GCM 端到端加密，中继只转发密文。手机端 WMobileAgent 会话页右上角“远程电脑”或浏览器 Web 端均可操作。",
    ) {
        keyError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
        }
        OutlinedTextField(
            value = relayUrl,
            onValueChange = { relayUrl = it },
            label = { Text("中继服务器地址") },
            placeholder = { Text("例如 http://127.0.0.1:8787 或 https://relay.example.com") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = deviceId,
                onValueChange = { deviceId = it },
                label = { Text("设备 ID（手机连接时填写）") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Column(horizontalAlignment = Alignment.End) {
                Text("启用远程控制", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(2.dp))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("访问令牌（与中继服务器 --token 相同）") },
            singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("显示访问令牌", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            Switch(checked = showToken, onCheckedChange = { showToken = it })
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = e2eKey,
            onValueChange = { e2eKey = it },
            label = { Text("端到端密钥（电脑端生成，手机端扫码或输入）") },
            placeholder = { Text("点击下方“生成密钥”生成随机 256 位密钥") },
            singleLine = true,
            visualTransformation = if (showE2eKey) VisualTransformation.None else PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (fingerprint != null) "端到端密钥指纹：$fingerprint" else "端到端密钥指纹：未设置或格式不正确",
                style = MaterialTheme.typography.labelSmall,
                color = if (fingerprint != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = showE2eKey, onCheckedChange = { showE2eKey = it })
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                e2eKey = RemoteE2E.generateKey()
                localError = null
            }) { Text("生成密钥") }
            OutlinedButton(onClick = {
                val url = relayUrl.trim()
                val device = deviceId.trim().ifEmpty { "pc" }
                val secret = token.trim()
                val key = RemoteE2E.normalizeKey(e2eKey)
                val error = validateRemoteRelayUrl(url)
                    ?: validateRemoteDeviceId(device)
                    ?: (if (secret.isEmpty()) "请先填写访问令牌" else null)
                    ?: RemoteE2E.validateKey(key)
                if (error != null) {
                    localError = error
                } else {
                    localError = null
                    qrPayload = RemotePairing.encode(url, device, secret, key)
                }
            }) { Text("显示配对二维码") }
        }
        localError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val url = relayUrl.trim()
                val device = deviceId.trim().ifEmpty { "pc" }
                val secret = token.trim()
                val key = RemoteE2E.normalizeKey(e2eKey)
                val error = when {
                    enabled && url.isBlank() -> "请输入中继服务器地址"
                    url.isNotBlank() -> validateRemoteRelayUrl(url)
                    else -> null
                } ?: validateRemoteDeviceId(device)
                    ?: (if (enabled && secret.isEmpty()) "请输入访问令牌" else null)
                    ?: (if (enabled || key.isNotEmpty()) RemoteE2E.validateKey(key) else null)
                if (error != null) {
                    localError = error
                } else {
                    localError = null
                    state.saveRemoteConfig(url, device, secret, key, enabled)
                }
            }) { Text("保存并应用") }
            val phaseLabel = when (hostStatus.phase) {
                RemoteHostPhase.DISCONNECTED -> "未连接"
                RemoteHostPhase.CONNECTING -> "连接中"
                RemoteHostPhase.CONNECTED -> "已连接"
                RemoteHostPhase.RECONNECTING -> "重连中"
                RemoteHostPhase.ERROR -> "连接错误"
            }
            val pillColors = when (hostStatus.phase) {
                RemoteHostPhase.CONNECTED -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
                RemoteHostPhase.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
            }
            StatusPill(phaseLabel, containerColor = pillColors.first, contentColor = pillColors.second)
            hostStatus.message?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        val savedConfig = (status as? RemoteConfigStatus.Ready)?.config
        if (savedConfig != null && savedConfig.enabled && hostStatus.phase == RemoteHostPhase.CONNECTED) {
            Spacer(Modifier.height(8.dp))
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Text(
                        "手机访问地址：${normalizeRemoteRelayUrl(savedConfig.relayUrl)}/",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "手机端：WMobileAgent Android 应用打开“远程电脑”扫描配对二维码；或手机浏览器打开上述地址并填写访问令牌、设备 ID 与端到端密钥。公网浏览器入口需通过 HTTPS 反向代理暴露中继。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "访问令牌与端到端密钥均使用 AES-256-GCM 加密保存；中继服务器只转发加密信封，无法读取会话内容、API Key 或本机文件。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    val pairingPayload = qrPayload
    if (pairingPayload != null) {
        val bitmap = remember(pairingPayload) { RemoteQr.generateImageBitmap(pairingPayload, 640) }
        AlertDialog(
            onDismissRequest = { qrPayload = null },
            title = { Text("手机扫码配对") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "配对二维码",
                            modifier = Modifier.size(280.dp),
                        )
                    } else {
                        Text("二维码生成失败", color = MaterialTheme.colorScheme.error)
                    }
                    Text(
                        "二维码包含中继地址、设备 ID、访问令牌与端到端密钥，仅用于本次家庭设备配对，请勿截图外传。手机端进入“远程电脑”→ 扫描二维码即可自动填写。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "密钥指纹：${fingerprint ?: "未知"}",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f),
                        )
                        CopyButton(pairingPayload)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { qrPayload = null }) { Text("关闭") }
            },
        )
    }
}

@Composable
private fun GeneralTab(
    state: AppState,
    settings: AppSettings,
    remoteConfigStatus: RemoteConfigStatus,
    remoteHostStatus: RemoteHostStatus,
) {
    SectionCard(title = "外观", subtitle = "主题与字体缩放立即生效，并自动保存。") {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DropdownSelector(
                label = "主题",
                selected = settings.theme,
                options = ThemePreference.entries.toList(),
                optionLabel = { it.label },
                onSelect = { state.setTheme(it) },
                modifier = Modifier.weight(1f),
            )
            DropdownSelector(
                label = "字体大小",
                selected = settings.fontScale,
                options = FontScalePreference.entries.toList(),
                optionLabel = { it.label },
                onSelect = { state.setFontScale(it) },
                modifier = Modifier.weight(1f),
            )
        }
    }

    SectionCard(
        title = "每轮工具步骤上限",
        subtitle = "单次用户消息触发的一轮对话中最多执行多少次工具调用（${ToolStepLimit.MIN}～${ToolStepLimit.MAX}，默认 ${ToolStepLimit.DEFAULT}，超出后停止继续调用工具）。",
    ) {
        var stepsInput by remember { mutableStateOf(settings.maxToolSteps.toString()) }
        LaunchedEffect(settings.maxToolSteps) { stepsInput = settings.maxToolSteps.toString() }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = stepsInput,
                onValueChange = { stepsInput = it.filter(Char::isDigit).take(5) },
                label = { Text("工具步骤上限") },
                singleLine = true,
                modifier = Modifier.width(220.dp),
            )
            Button(onClick = { state.setMaxToolSteps(stepsInput.toIntOrNull() ?: -1) }) { Text("保存") }
            Text(
                "当前生效：${settings.maxToolSteps} 步",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    SectionCard(
        title = "全局自定义指令",
        subtitle = "追加到每个会话的系统提示中（工作区内的 AGENTS.md 仍会单独读取并注入，两者可同时使用）。",
    ) {
        var instructions by remember { mutableStateOf(settings.customInstructions) }
        OutlinedTextField(
            value = instructions,
            onValueChange = { instructions = it.take(20_000) },
            placeholder = { Text("例如：默认使用中文回复；优先使用 Swift 和 AppKit；执行命令前先检查当前目录结构…") },
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 240.dp),
            maxLines = 10,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${instructions.length} 字符", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Button(onClick = {
                state.setCustomInstructions(instructions)
                state.toast("已保存全局自定义指令（新消息生效）")
            }) { Text("保存指令") }
        }
    }

    RemoteControlSection(
        state = state,
        status = remoteConfigStatus,
        hostStatus = remoteHostStatus,
    )

    SectionCard(title = "后台运行与通知", subtitle = "桌面端特性：关闭窗口后可继续运行 AI 会话与后台任务。") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("关闭窗口时保留在菜单栏运行", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "开启后点击窗口关闭按钮只隐藏窗口，可从菜单栏托盘重新打开；后台任务和 AI 自动调试继续运行。⌘Q 仍会真正退出。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = settings.closeToTray, onCheckedChange = { state.setCloseToTray(it) })
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("后台任务完成时发送系统通知", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "使用 macOS 通知中心提醒；会话中也会自动插入后台任务结果通知。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = settings.notifyBackgroundTasks, onCheckedChange = { state.setNotifyBackgroundTasks(it) })
        }
    }

    SectionCard(title = "快捷键", subtitle = "常用桌面端快捷键") {
        val shortcuts = listOf(
            "⌘N" to "新建会话",
            "⌘," to "打开设置",
            "⌘↵" to "发送消息（输入框内）",
            "⌘S" to "保存文本编辑器中的文件",
            "⌘Q" to "退出 WMobileAgent",
        )
        shortcuts.forEach { (key, desc) ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(key, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text(desc, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DataTab(
    state: AppState,
    settings: AppSettings,
    backups: List<BackupManager.BackupInfo>,
    onRestore: (Path) -> Unit,
) {
    val dataDir = state.container.paths.dataDir
    SectionCard(title = "数据目录", subtitle = "所有会话、消息、工作区配置与设置均保存在本机此目录。") {
        SelectionContainer {
            Text(
                dataDir.toAbsolutePath().toString(),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { FileDialogs.revealInFinder(dataDir.toFile()) }) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("在 Finder 打开")
            }
            CopyButton(dataDir.toAbsolutePath().toString())
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "存储结构：state.json（工作区/会话/供应商/模型）、messages/<sessionId>.json（消息）、settings.json（偏好）、" +
                "web_fetch_config.json / web_search_config.json / remote_config.json（加密 Key 与访问令牌）、attachments/（附件副本）、cache/（渲染缓存）。" +
                "API Key 与远程控制访问令牌使用 AES-256-GCM 加密，主密钥优先保存于 macOS 钥匙串。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SectionCard(
        title = "备份与恢复",
        subtitle = "备份为 ZIP，包含状态、消息、设置、加密配置与附件；不包含缓存、浏览器 Profile 与主密钥。跨设备恢复后需重新填写 API Key。",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { state.exportBackup(null) }) { Text("导出备份") }
            OutlinedButton(onClick = {
                val file = FileDialogs.chooseSaveFile(
                    title = "导出备份到…",
                    defaultName = "WMobileAgent-backup.zip",
                )
                if (file != null) state.exportBackup(file.toPath())
            }) { Text("导出到…") }
            OutlinedButton(onClick = {
                val files = FileDialogs.chooseFiles("选择备份 ZIP 文件", allowMultiple = false)
                val file = files.firstOrNull()
                if (file != null) onRestore(file.toPath())
            }) { Text("从 ZIP 恢复…") }
            TextButton(onClick = { state.refreshBackups() }) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("刷新列表")
            }
        }
        if (backups.isEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text("暂无备份。点击“导出备份”会在数据目录 backups/ 下生成带时间戳的 ZIP。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                backups.forEach { backup ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(backup.file.fileName.toString(), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${formatBytes(backup.size)} · ${formatBackupTime(backup.modifiedAt)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { onRestore(backup.file) }) { Text("恢复") }
                            TextButton(onClick = { FileDialogs.revealInFinder(backup.file.toFile()) }) { Text("Finder") }
                        }
                    }
                }
            }
        }
    }

    SectionCard(title = "安全说明", subtitle = "桌面端在安全与便利之间的取舍") {
        val notes = listOf(
            "API Key：AES-256-GCM 加密写入磁盘；主密钥优先保存在 macOS 钥匙串，钥匙串不可用时回退为权限 600 的本地密钥文件。",
            "网页访问：web_fetch / browser 仅允许 HTTPS 与 localhost/127.0.0.1 的 HTTP；工作区 file:// 仅允许当前工作区内的文件；子资源、重定向与 WebSocket 同样受策略约束。",
            "命令执行：execute_command 直接以当前用户权限运行 /bin/zsh，可访问工作区外文件与网络，等价于本机终端；请只让 AI 处理可信任务。",
            "文件工具：read_text/write_text/append_text/replace_text/delete_file/list_files/read_image 与浏览器上传均限制在当前工作区内（规范路径校验）。",
            "工作区：不再有私有/公共或 SAF 权限限制，任意本机目录都可直接作为工作区；工作区内 AGENTS.md 会自动作为指令注入。",
        )
        notes.forEach { note ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(7.dp))
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AboutTab() {
    SectionCard(title = "WMobileAgent for macOS", subtitle = "版本 1.0.0 · 从 Android WMobileAgent 移植的桌面版") {
        Text(
            "面向 macOS 的本地编程与自动化助手：多会话流式对话、工具调用、后台任务、增强无头浏览器、本地 H5 调试、文件浏览与编辑、模型供应商管理。",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(10.dp))
        Text("主要桌面端特性", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        listOf(
            "统一命令执行工具 execute_command：直接执行 /bin/zsh，python3 / git / brew / node / xcodebuild 全部直接可用，不再单独包装 Python/Git 工具。",
            "工作区不再区分私有/公共或 SAF 授权：任意本地目录即工作区，支持在 Finder 显示、导入文件、复制粘贴、文本编辑、图片预览、单文件/目录 H5 调试。",
            "增强无头浏览器（Playwright Chromium）：一次性渲染/截图（视口/整页/元素/选择器等待）、状态化 browser 工具（快照、点击、填写、按键、上传、PDF、Cookie、localStorage、控制台/网络日志）、空闲自动回收。",
            "H5 手动调试：内置 127.0.0.1 本地静态服务（支持 ES Module、WASM、音频/视频、Range）+ 真实 Chromium 调试窗口（自动 DevTools、GPU/WebGL/WebGPU、持久 Profile）+ 应用内无头预览与日志。",
            "桌面交互：原生文件/目录选择器、⌘↵ 发送、⌘S 保存、关闭窗口驻留菜单栏后台运行、macOS 通知、系统剪贴板图片粘贴、备份导出/导入、数据目录一键打开。",
            "macOS 安全存储：API Key 使用 AES-256-GCM 加密，主密钥优先存于 macOS 钥匙串；JSON 状态原子写入，损坏文件自动保留备份。",
        ).forEach { line ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text("• ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text(line, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "可用工具：read_text、read_image、write_text、append_text、replace_text、delete_file、list_files、execute_command、" +
                "background_task_wait、background_task_output、background_task_kill、web_provider_status、web_search、web_fetch、browser。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    SectionCard(title = "第三方组件与许可", subtitle = "桌面版使用的主要开源组件") {
        listOf(
            "Playwright for Java（Apache-2.0）及 Playwright 下载的 Chromium（BSD 风格及其他开源许可，随浏览器分发文件为准）",
            "Kotlin / Kotlin Coroutines / kotlinx.serialization（Apache-2.0）",
            "JetBrains Compose Multiplatform（Apache-2.0）",
            "OkHttp / OkHttp SSE（Apache-2.0）",
            "jsoup（MIT）",
            "CommonMark / GFM 扩展（BSD-2-Clause）",
        ).forEach { line ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text("• ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text(line, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "本应用仅用于个人本地使用；调用模型或 DeepSeek 网页工具的 API Key 与费用由用户自行管理。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatQuota(result: ProviderQuotaResult): String = when (result) {
    is ProviderQuotaResult.Failure -> result.message
    is ProviderQuotaResult.Success -> when (val data = result.data) {
        is ProviderQuotaData.DeepSeek -> buildString {
            append("DeepSeek 余额可用：${if (data.isAvailable) "是" else "否"}")
            if (data.balances.isEmpty()) {
                append("（无余额明细）")
            } else {
                data.balances.forEach { b ->
                    append("；").append(b.currency).append(" 总余额 ").append(b.totalBalance)
                    b.grantedBalance?.let { append("，赠金 ").append(it) }
                    b.toppedUpBalance?.let { append("，充值 ").append(it) }
                }
            }
        }
        is ProviderQuotaData.OpenCodeGo -> if (data.windows.isEmpty()) "OpenCode Go：暂无额度窗口信息"
        else buildString {
            append("OpenCode Go 额度：")
            data.windows.forEachIndexed { index, w ->
                if (index > 0) append(" | ")
                append(w.label).append(" 已用 ").append(String.format(Locale.ROOT, "%.1f", w.usedPercent)).append("%")
                append("，剩余 ").append(String.format(Locale.ROOT, "%.1f", w.remainingPercent)).append("%")
                w.status?.let { append("（").append(it).append("）") }
                w.resetsAt?.let { append("，重置 ").append(it) }
            }
        }
        ProviderQuotaData.OpenCodeZenUnsupported -> "OpenCode Zen 暂不支持额度查询"
        ProviderQuotaData.Unsupported -> "该供应商暂不支持额度查询"
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
}

private fun formatBackupTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
