package com.wmobile.agent.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wmobile.agent.remote.RemoteE2E
import com.wmobile.agent.remote.RemoteMessageItem
import com.wmobile.agent.remote.RemotePairing
import com.wmobile.agent.remote.RemoteSessionItem
import com.wmobile.agent.remote.RemoteToolCallItem
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteControlScreen(
    onClose: () -> Unit,
    viewModel: RemoteControlViewModel = viewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val uriHandler = LocalUriHandler.current
    val markdownLinkHandler = remember(uriHandler) {
        { url: String ->
            if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                runCatching { uriHandler.openUri(url) }
            }
        }
    }

    LaunchedEffect(state.errorMessage) {
        val message = state.errorMessage
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            viewModel.dismissError()
        }
    }

    val inChat = state.selectedSessionId != null
    val settingsRoot = state.showConnectionSettings &&
        state.linkPhase != RemoteLinkPhase.CONNECTED &&
        state.linkPhase != RemoteLinkPhase.CONNECTING &&
        state.linkPhase != RemoteLinkPhase.RECONNECTING

    BackHandler {
        when {
            inChat -> viewModel.closeSession()
            state.showConnectionSettings && !settingsRoot -> viewModel.closeConnectionSettings()
            else -> onClose()
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        CompositionLocalProvider(LocalMarkdownLinkHandler provides markdownLinkHandler) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = when {
                                    state.showConnectionSettings -> "远程电脑"
                                    inChat -> state.selectedSessionTitle ?: "远程会话"
                                    else -> "远程电脑"
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    state.showConnectionSettings -> "连接电脑端 WMobileAgent"
                                    inChat -> buildString {
                                        append(if (state.sessionActive) "电脑端运行中" else "电脑端空闲")
                                        if (!state.hostOnline) append(" · 电脑离线")
                                    }
                                    else -> buildString {
                                        append("设备 ${state.config.deviceId} · ")
                                        append(
                                            when {
                                                state.linkPhase == RemoteLinkPhase.CONNECTED && state.hostOnline -> "电脑在线"
                                                state.linkPhase == RemoteLinkPhase.CONNECTED -> "电脑离线"
                                                state.linkPhase == RemoteLinkPhase.CONNECTING -> "连接中…"
                                                state.linkPhase == RemoteLinkPhase.RECONNECTING -> "重连中…"
                                                state.linkPhase == RemoteLinkPhase.ERROR -> "连接错误"
                                                else -> "未连接"
                                            },
                                        )
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                when {
                                    state.showConnectionSettings && !settingsRoot -> viewModel.closeConnectionSettings()
                                    inChat -> viewModel.closeSession()
                                    else -> onClose()
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = when {
                                    inChat -> "返回远程会话列表"
                                    state.showConnectionSettings && !settingsRoot -> "返回远程会话列表"
                                    else -> "返回本地应用"
                                },
                            )
                        }
                    },
                    actions = {
                        if (!state.showConnectionSettings) {
                            if (inChat && state.sessionActive) {
                                IconButton(onClick = { viewModel.stopSession() }) {
                                    Icon(Icons.Default.StopCircle, contentDescription = "停止电脑端运行")
                                }
                            }
                            if (!inChat) {
                                IconButton(onClick = { viewModel.refreshSessions() }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "刷新远程会话")
                                }
                            }
                            IconButton(onClick = { viewModel.openConnectionSettings() }) {
                                Icon(Icons.Default.Settings, contentDescription = "远程连接设置")
                            }
                        }
                    },
                )

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        state.showConnectionSettings -> RemoteConnectionSettings(
                            state = state,
                            onConnect = { url, device, token, e2eKey -> viewModel.connect(url, device, token, e2eKey) },
                            onDisconnect = { viewModel.disconnect() },
                        )

                        inChat -> RemoteChatContent(
                            state = state,
                            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                        )

                        else -> RemoteSessionsContent(
                            state = state,
                            viewModel = viewModel,
                            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                        )
                    }
                }

                if (!state.showConnectionSettings && inChat) {
                    RemoteComposer(
                        enabled = state.hostOnline && !state.sending,
                        sending = state.sending,
                        onSend = { text, onDone -> viewModel.sendMessage(text, onDone) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteConnectionSettings(
    state: RemoteControlUiState,
    onConnect: (String, String, String, String) -> Boolean,
    onDisconnect: () -> Unit,
) {
    var relayUrl by remember(state.config.relayUrl) { mutableStateOf(state.config.relayUrl) }
    var deviceId by remember(state.config.deviceId) { mutableStateOf(state.config.deviceId) }
    var token by remember(state.config.token) { mutableStateOf(state.config.token) }
    var e2eKey by remember(state.config.e2eKey) { mutableStateOf(state.config.e2eKey) }
    var showToken by remember { mutableStateOf(false) }
    var showE2eKey by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    val fingerprint = remember(e2eKey) { RemoteE2E.keyFingerprint(e2eKey) }
    if (showScanner) {
        QrScannerScreen(
            onClose = { showScanner = false },
            onResult = { raw ->
                val parsed = RemotePairing.parse(raw)
                if (parsed == null) {
                    false
                } else {
                    parsed.relayUrl?.let { relayUrl = it }
                    parsed.deviceId?.let { deviceId = it }
                    parsed.token?.let { token = it }
                    parsed.e2eKey?.let { e2eKey = it }
                    showScanner = false
                    true
                }
            },
        )
        return
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("手机端保持全部本地功能不变", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "此页面只用于远程操作电脑端的 WMobileAgent：模型、工具、文件和会话逻辑都在电脑上运行。退回上一级仍可使用手机本地会话、工作区与设置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        OutlinedTextField(
            value = relayUrl,
            onValueChange = { relayUrl = it },
            label = { Text("中继服务器地址") },
            placeholder = { Text("例如 https://relay.example.com 或 http://10.0.2.2:8787") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = deviceId,
            onValueChange = { deviceId = it },
            label = { Text("设备 ID（与电脑端一致，默认 pc）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("访问令牌") },
            singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("显示访问令牌", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            androidx.compose.material3.Switch(checked = showToken, onCheckedChange = { showToken = it })
        }
        OutlinedTextField(
            value = e2eKey,
            onValueChange = { e2eKey = it },
            label = { Text("端到端密钥（必填，电脑端生成/扫码）") },
            placeholder = { Text("扫描电脑端配对二维码自动填写") },
            singleLine = true,
            visualTransformation = if (showE2eKey) VisualTransformation.None else PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("显示端到端密钥", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            androidx.compose.material3.Switch(checked = showE2eKey, onCheckedChange = { showE2eKey = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = if (fingerprint != null) "加密指纹：$fingerprint" else "端到端密钥未设置或格式不正确",
                style = MaterialTheme.typography.labelSmall,
                color = if (fingerprint != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { showScanner = true }) {
                Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(5.dp))
                Text("扫描二维码")
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { onConnect(relayUrl, deviceId, token, e2eKey) },
                enabled = !state.connecting,
            ) {
                if (state.connecting) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("连接中…")
                } else {
                    Text("连接并保存")
                }
            }
            if (state.linkPhase != RemoteLinkPhase.DISCONNECTED) {
                OutlinedButton(onClick = onDisconnect, enabled = !state.connecting) {
                    Text("断开连接")
                }
            }
        }

        state.linkMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.linkPhase == RemoteLinkPhase.ERROR) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("使用说明", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "1. 电脑端 WMobileAgent 打开“设置 → 工具与通用 → 远程控制”，填写同一中继地址、访问令牌与设备 ID，生成端到端密钥并启用。\n" +
                        "2. 点击电脑端“显示配对二维码”，用上方“扫描二维码”一键填入中继地址、令牌与端到端密钥；密钥也可手动输入。\n" +
                        "3. 电脑端会主动外连中继，无需给家里电脑做公网端口映射。\n" +
                        "4. 上下行业务消息均使用 AES-256-GCM 端到端加密，中继只转发密文；两端加密指纹必须一致。\n" +
                        "5. 访问令牌与端到端密钥使用 Android Keystore 加密保存在本机，不会写入本地会话。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RemoteSessionsContent(
    state: RemoteControlUiState,
    viewModel: RemoteControlViewModel,
    snackbarHost: @Composable () -> Unit,
) {
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (state.linkPhase != RemoteLinkPhase.CONNECTED) {
                Surface(
                    color = if (state.linkPhase == RemoteLinkPhase.ERROR) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.connecting) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text = when (state.linkPhase) {
                                RemoteLinkPhase.CONNECTING -> "正在连接中继服务器…"
                                RemoteLinkPhase.RECONNECTING -> state.linkMessage ?: "连接中断，正在重连…"
                                RemoteLinkPhase.ERROR -> state.linkMessage ?: "连接出错"
                                else -> "未连接"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f),
                        )
                        if (state.linkPhase == RemoteLinkPhase.ERROR) {
                            TextButton(onClick = { viewModel.openConnectionSettings() }) { Text("连接设置") }
                        }
                    }
                }
            } else if (!state.hostOnline) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "电脑端离线：请确认电脑端 WMobileAgent 已开启远程控制并保持联网。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
            }

            when {
                state.sessions.isEmpty() && (state.connecting || state.loadingSessions) -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(10.dp))
                        Text("加载电脑端会话…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                state.sessions.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text("暂无远程会话", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (state.hostOnline) "可在电脑端或此页面新建会话" else "连接电脑端后即可查看和操作会话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { viewModel.refreshSessions() }) { Text("刷新") }
                            Button(
                                onClick = { showCreateDialog = true },
                                enabled = state.hostOnline && state.linkPhase == RemoteLinkPhase.CONNECTED,
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("新建远程会话")
                            }
                        }
                    }
                }

                else -> {
                    val workspaceNames = remember(state.workspaces) { state.workspaces.associate { it.id to it.name } }
                    val modelNames = remember(state.models) { state.models.associate { it.id to it.displayName } }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "共 ${state.sessions.size} 个会话" +
                                        if (state.activeSessionIds.isNotEmpty()) " · 运行中 ${state.activeSessionIds.size} 个" else "",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = { showCreateDialog = true },
                                    enabled = state.hostOnline && state.linkPhase == RemoteLinkPhase.CONNECTED,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("新建", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        items(state.sessions, key = { it.id }) { session ->
                            RemoteSessionCard(
                                session = session,
                                workspaceName = workspaceNames[session.workspaceId] ?: "未知工作区",
                                modelName = modelNames[session.modelId] ?: "未配置模型",
                                active = session.id in state.activeSessionIds,
                                onClick = { viewModel.openSession(session) },
                            )
                        }
                    }
                }
            }
        }
        Box(modifier = Modifier.align(Alignment.BottomCenter)) { snackbarHost() }
    }

    if (showCreateDialog) {
        RemoteCreateSessionDialog(
            state = state,
            onDismiss = { showCreateDialog = false },
            onCreate = { workspaceId, modelId, title, onDone ->
                viewModel.createSession(workspaceId, modelId, title) { ok ->
                    if (ok) showCreateDialog = false
                    onDone(ok)
                }
            },
        )
    }
}

@Composable
private fun RemoteSessionCard(
    session: RemoteSessionItem,
    workspaceName: String,
    modelName: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = session.title.ifBlank { "未命名会话" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (active) {
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ) {
                            Text(
                                "运行中",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (session.archived) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "已归档",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "$workspaceName · $modelName",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = formatRemoteTimestamp(session.updatedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RemoteCreateSessionDialog(
    state: RemoteControlUiState,
    onDismiss: () -> Unit,
    onCreate: (String, String, String, (Boolean) -> Unit) -> Unit,
) {
    val workspaces = state.workspaces
    val models = state.models
    var workspaceId by remember(workspaces) {
        mutableStateOf(workspaces.firstOrNull()?.id.orEmpty())
    }
    var modelId by remember(models, state.defaultModelId) {
        mutableStateOf(
            models.firstOrNull { it.id == state.defaultModelId }?.id
                ?: models.firstOrNull()?.id.orEmpty(),
        )
    }
    var title by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text("新建远程会话") },
        text = {
            if (workspaces.isEmpty() || models.isEmpty()) {
                Text("电脑端尚未配置工作区或模型，请先在电脑端 WMobileAgent 中创建后再试。")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val selectedWorkspace = workspaces.firstOrNull { it.id == workspaceId } ?: workspaces.first()
                    val selectedModel = models.firstOrNull { it.id == modelId } ?: models.first()
                    DropdownSelector(
                        label = "工作区",
                        selectedText = selectedWorkspace.name,
                        options = workspaces.map { it.id },
                        optionLabel = { id -> workspaces.firstOrNull { it.id == id }?.name ?: id },
                        onSelect = { workspaceId = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DropdownSelector(
                        label = "模型",
                        selectedText = selectedModel.displayName,
                        options = models.map { it.id },
                        optionLabel = { id -> models.firstOrNull { it.id == id }?.displayName ?: id },
                        onSelect = { modelId = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it.take(120) },
                        label = { Text("会话标题（可选，留空自动生成）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val ws = workspaceId.ifBlank { workspaces.firstOrNull()?.id.orEmpty() }
                    val model = modelId.ifBlank { models.firstOrNull()?.id.orEmpty() }
                    if (ws.isBlank() || model.isBlank()) return@Button
                    creating = true
                    onCreate(ws, model, title) { creating = false }
                },
                enabled = !creating && workspaces.isNotEmpty() && models.isNotEmpty() && workspaceId.isNotBlank() && modelId.isNotBlank(),
            ) { Text(if (creating) "创建中…" else "创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !creating) { Text("取消") }
        },
    )
}

@Composable
private fun RemoteChatContent(
    state: RemoteControlUiState,
    snackbarHost: @Composable () -> Unit,
) {
    val listState = rememberLazyListState()
    val messages = state.messages
    LaunchedEffect(
        state.selectedSessionId,
        messages.size,
        messages.lastOrNull()?.content?.length,
        messages.lastOrNull()?.reasoning?.length,
        messages.lastOrNull()?.status,
    ) {
        if (messages.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
            val nearBottom = lastVisible == null || lastVisible >= messages.size - 2
            if (nearBottom || messages.lastOrNull()?.status == "STREAMING") {
                runCatching { listState.animateScrollToItem(messages.lastIndex) }
            }
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (!state.hostOnline) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "电脑端离线，暂时无法发送消息。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            if (state.loadingMessages && messages.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(10.dp))
                    Text("加载消息中…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (messages.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("暂无消息", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "发送消息后将在电脑端执行模型与工具逻辑。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(messages.size, key = { index ->
                        val msg = messages[index]
                        if (msg.id != 0L) msg.id else -msg.createdAt - index
                    }) { index ->
                        RemoteMessageCard(message = messages[index])
                    }
                }
            }
        }
        Box(modifier = Modifier.align(Alignment.BottomCenter)) { snackbarHost() }
    }
}

@Composable
private fun RemoteMessageCard(message: RemoteMessageItem) {
    val role = message.role.uppercase(Locale.ROOT)
    val isUser = role == "USER"
    val isTool = role == "TOOL"
    val isError = message.status == "ERROR" || !message.errorText.isNullOrBlank()
    val roleLabel = when (role) {
        "USER" -> "你"
        "ASSISTANT" -> "电脑端助手"
        "TOOL" -> "工具结果"
        "SYSTEM" -> "系统"
        "SUMMARY" -> "上下文摘要"
        "REMINDER" -> "提醒"
        else -> role
    }
    val containerColor = when {
        isError -> MaterialTheme.colorScheme.errorContainer
        isUser -> MaterialTheme.colorScheme.primaryContainer
        isTool -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> MaterialTheme.colorScheme.surface
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = if (!isUser && !isError) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)) else null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = buildString {
                        append(roleLabel)
                        if (isTool && !message.toolName.isNullOrBlank()) append(" · ${message.toolName}")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (message.status == "STREAMING") {
                    CircularProgressIndicator(modifier = Modifier.size(11.dp), strokeWidth = 1.5.dp)
                    Spacer(Modifier.width(5.dp))
                    Text("生成中…", style = MaterialTheme.typography.labelSmall)
                } else if (message.status == "STOPPED") {
                    Text("已停止", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (message.createdAt > 0) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatRemoteClock(message.createdAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (message.reasoning.isNotBlank()) {
                RemoteReasoning(message)
            }
            if (message.toolCalls.isNotEmpty()) {
                message.toolCalls.forEach { call -> RemoteToolCallRow(call) }
            }
            if (message.content.isNotBlank()) {
                if (role == "ASSISTANT") {
                    MarkdownText(
                        content = message.content,
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                } else if (isUser) {
                    SelectionContainer {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                } else {
                    SelectionContainer {
                        Text(
                            text = message.content,
                            style = if (isTool) {
                                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                            } else {
                                MaterialTheme.typography.bodySmall
                            },
                            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            if (!message.errorText.isNullOrBlank()) {
                Text(
                    text = "错误：${message.errorText}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (message.content.isBlank() && message.reasoning.isBlank() && message.toolCalls.isEmpty() && message.errorText.isNullOrBlank() && message.status != "STREAMING") {
                Text(
                    text = "（空消息）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RemoteReasoning(message: RemoteMessageItem) {
    var expanded by rememberSaveable(message.id, message.createdAt, "remote-reasoning") { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth(),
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
                Text("思考过程", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                if (message.status == "STREAMING" && message.content.isBlank()) {
                    Text("思考中", style = MaterialTheme.typography.labelSmall)
                }
            }
            if (expanded) {
                HorizontalDivider()
                SelectionContainer {
                    Text(
                        text = message.reasoning,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteToolCallRow(call: RemoteToolCallItem) {
    var expanded by rememberSaveable(call.name, call.argumentsJson, "remote-tool-call") { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(15.dp))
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

@Composable
private fun RemoteComposer(
    enabled: Boolean,
    sending: Boolean,
    onSend: (String, (Boolean) -> Unit) -> Unit,
) {
    var draft by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("给电脑端的 Agent 发消息…", style = MaterialTheme.typography.bodySmall) },
                enabled = enabled,
                maxLines = 5,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    val text = draft.trim()
                    if (text.isEmpty() || !enabled) return@IconButton
                    onSend(text) { ok -> if (ok) draft = "" }
                },
                enabled = enabled && draft.isNotBlank(),
                modifier = Modifier.padding(bottom = 2.dp),
            ) {
                if (sending) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Send, contentDescription = "发送到电脑")
                }
            }
        }
    }
}

private fun formatRemoteTimestamp(millis: Long): String {
    if (millis <= 0) return "未知时间"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

private fun formatRemoteClock(millis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
