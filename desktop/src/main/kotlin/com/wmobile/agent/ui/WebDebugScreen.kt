package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun WebDebugScreen(state: AppState) {
    val debug by state.webDebug.collectAsState()
    val workspaces by state.workspaces.collectAsState()
    val selectedWorkspaceId by state.selectedWorkspaceId.collectAsState()
    val settings by state.settings.collectAsState()
    val browserStatus by state.browserStatus.collectAsState()
    val browserStatusLoading by state.browserStatusLoading.collectAsState()
    val browserInstalling by state.browserInstalling.collectAsState()
    val browserInstallLog by state.browserInstallLog.collectAsState()
    val scope = rememberCoroutineScope()

    val selectedWorkspace = workspaces.firstOrNull { it.id == selectedWorkspaceId } ?: workspaces.firstOrNull()
    var rootInput by remember { mutableStateOf(debug.serverRootPath ?: selectedWorkspace?.rootPath ?: "") }
    var urlInput by remember { mutableStateOf(debug.serverUrl ?: "") }
    var lastServerUrl by remember { mutableStateOf<String?>(null) }
    var viewportWidthInput by remember { mutableStateOf(settings.headlessViewportWidth.toString()) }
    var viewportHeightInput by remember { mutableStateOf(settings.headlessViewportHeight.toString()) }
    var waitMillisInput by remember { mutableStateOf("500") }
    var fullPage by remember { mutableStateOf(false) }
    var detailTab by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) { state.refreshBrowserStatus() }
    LaunchedEffect(debug.serverRootPath) {
        debug.serverRootPath?.takeIf { it.isNotBlank() }?.let { rootInput = it }
    }
    LaunchedEffect(debug.serverUrl) {
        val serverUrl = debug.serverUrl
        if (serverUrl != null && (urlInput.isBlank() || urlInput == lastServerUrl)) {
            urlInput = serverUrl
        }
        lastServerUrl = serverUrl
    }
    LaunchedEffect(debug.previewUrl) {
        debug.previewUrl?.takeIf { it.isNotBlank() }?.let { if (urlInput.isBlank()) urlInput = it }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "H5 调试",
            subtitle = "本地静态服务（127.0.0.1）+ 真实 Chromium 调试窗口（DevTools / GPU）+ 应用内无头预览与日志",
        ) {
            OutlinedButton(onClick = { state.refreshBrowserStatus() }, enabled = !browserStatusLoading) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("刷新引擎状态")
            }
        }
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 左列：控制
            Column(
                modifier = Modifier.width(410.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SectionCard(
                    title = "本地静态服务",
                    subtitle = "仅监听 127.0.0.1 随机端口，支持目录或单个 HTML（同时开放同目录相对资源），阻止路径穿越。",
                ) {
                    OutlinedTextField(
                        value = rootInput,
                        onValueChange = { rootInput = it },
                        label = { Text("目录或 HTML 文件路径") },
                        placeholder = { Text("例如 /Users/you/game 或 .../index.html") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                val dir = FileDialogs.chooseDirectory("选择目录作为 Web 根目录")
                                if (dir != null) {
                                    rootInput = dir.absolutePath
                                    state.startWebServerForPath(dir.absolutePath)
                                }
                            },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("选择目录", style = MaterialTheme.typography.labelMedium) }
                        OutlinedButton(
                            onClick = {
                                val files = FileDialogs.chooseFiles("选择 HTML 文件", allowMultiple = false)
                                val file = files.firstOrNull()
                                if (file != null) {
                                    rootInput = file.absolutePath
                                    state.startWebServerForPath(file.absolutePath)
                                }
                            },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("选择 HTML", style = MaterialTheme.typography.labelMedium) }
                        OutlinedButton(
                            onClick = {
                                val ws = selectedWorkspace
                                if (ws != null) {
                                    rootInput = ws.rootPath
                                    state.startWebServerForPath(ws.rootPath)
                                } else {
                                    state.toast("请先在工作区页面选择或新建工作区")
                                }
                            },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("当前工作区", style = MaterialTheme.typography.labelMedium) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (debug.serverRunning) {
                            OutlinedButton(onClick = { state.stopWebServer() }) {
                                Text("停止服务", color = MaterialTheme.colorScheme.error)
                            }
                        } else {
                            Button(
                                onClick = { state.startWebServerForPath(rootInput) },
                                enabled = rootInput.isNotBlank(),
                            ) { Text("启动服务") }
                        }
                    }
                    debug.serverUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        if (debug.serverRootIsFile) "单 HTML 文件服务运行中" else "目录服务运行中",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                    SelectionContainer {
                                        Text(
                                            url,
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                }
                                CopyButton(url)
                            }
                        }
                    }
                    debug.serverError?.let { error ->
                        Spacer(Modifier.height(6.dp))
                        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }

                SectionCard(
                    title = "手动调试浏览器",
                    subtitle = "带持久 Profile 与自动 DevTools 的真实 Chromium 窗口，支持 WebGL/WebGPU、音频、全屏与触摸板缩放。",
                ) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("要打开的 URL") },
                        placeholder = { Text("http://127.0.0.1:xxxx/ 或 https://…") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { state.openWebDebugUrl(urlInput, useHeadedChromium = true) },
                            enabled = urlInput.isNotBlank() && !debug.headedBusy,
                        ) {
                            Text(if (debug.headedBusy) "启动中…" else if (debug.headedOpen) "在调试窗口打开" else "打开调试 Chromium")
                        }
                        OutlinedButton(
                            onClick = { state.openWebDebugUrl(urlInput, useHeadedChromium = false) },
                            enabled = urlInput.isNotBlank(),
                        ) { Text("系统浏览器") }
                        if (debug.headedOpen) {
                            TextButton(onClick = { state.closeHeadedBrowser() }) {
                                Text("关闭调试窗口", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (debug.headedOpen) "调试窗口运行中：${debug.headedUrl ?: "（已打开）"} · ⌘⌥I 开关 DevTools，⌘R 刷新，⌘⌥J 查看控制台。"
                        else "调试窗口未打开。首次启动会使用 Playwright 自带 Chromium（需先安装）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (debug.headedOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SectionCard(
                    title = "无头预览（应用内）",
                    subtitle = "使用无头 Chromium 渲染当前 URL 并显示截图、页面文本、控制台与网络日志。",
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = viewportWidthInput,
                            onValueChange = { viewportWidthInput = it.filter { ch -> ch.isDigit() }.take(4) },
                            label = { Text("宽度") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = viewportHeightInput,
                            onValueChange = { viewportHeightInput = it.filter { ch -> ch.isDigit() }.take(4) },
                            label = { Text("高度") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = waitMillisInput,
                            onValueChange = { waitMillisInput = it.filter { ch -> ch.isDigit() }.take(5) },
                            label = { Text("等待 ms") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("完整页面截图（fullPage）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Switch(checked = fullPage, onCheckedChange = { fullPage = it })
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val w = viewportWidthInput.toIntOrNull()?.coerceIn(320, 7680) ?: 1280
                                val h = viewportHeightInput.toIntOrNull()?.coerceIn(240, 7680) ?: 800
                                val wait = waitMillisInput.toIntOrNull()?.coerceIn(0, 60000) ?: 500
                                viewportWidthInput = w.toString()
                                viewportHeightInput = h.toString()
                                waitMillisInput = wait.toString()
                                state.previewWebDebug(urlInput, w, h, wait, fullPage)
                            },
                            enabled = urlInput.isNotBlank() && !debug.previewLoading,
                        ) { Text(if (debug.previewLoading) "渲染中…" else "截图预览") }
                        OutlinedButton(
                            onClick = {
                                if (debug.serverUrl != null) urlInput = debug.serverUrl!!
                            },
                            enabled = debug.serverUrl != null,
                        ) { Text("使用本地服务 URL") }
                        if (debug.previewLoading) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                    }
                    debug.previewError?.let { error ->
                        Spacer(Modifier.height(6.dp))
                        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }

                SectionCard(
                    title = "无头浏览器引擎",
                    subtitle = "Playwright Chromium：一次性渲染/截图与 browser 工具共享同一引擎，懒启动。",
                ) {
                    val status = browserStatus
                    when {
                        browserStatusLoading && status == null -> LoadingRow("检测中…")
                        status == null -> Text("尚未检测", style = MaterialTheme.typography.bodySmall)
                        status.available -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusPill("可用", containerColor = Color(0xFFD8F0E2), contentColor = Color(0xFF145A32))
                                Spacer(Modifier.width(8.dp))
                                Text(status.version ?: "Chromium", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            }
                            status.executablePath?.let { path ->
                                Spacer(Modifier.height(4.dp))
                                SelectionContainer {
                                    Text(
                                        path,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        else -> Row(verticalAlignment = Alignment.Top) {
                            Icon(Icons.Default.ErrorOutline, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                status.message ?: "无头浏览器不可用",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { state.refreshBrowserStatus() }, enabled = !browserStatusLoading) { Text("重新检测") }
                        Button(onClick = { state.installChromium() }, enabled = !browserInstalling) {
                            Text(if (browserInstalling) "安装中…" else "安装 Chromium")
                        }
                        TextButton(onClick = { state.testHeadlessBrowser() }) { Text("测试渲染") }
                    }
                    if (browserInstalling) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "首次下载约 150 MB，请保持网络连接…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (browserInstallLog.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth().height(120.dp),
                        ) {
                            SelectionContainer {
                                Text(
                                    browserInstallLog.takeLast(12).joinToString("\n"),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 右列：预览与日志
            Surface(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("预览结果", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                debug.previewUrl ?: "尚未预览（在左侧输入 URL 后点击“截图预览”）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (debug.previewImage != null) {
                            Text(
                                "${debug.previewWidth} x ${debug.previewHeight}" +
                                    if (debug.previewFullPageTruncated) " · 已截断" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = {
                                    val bytes = debug.previewImage
                                    if (bytes != null) {
                                        val file = FileDialogs.chooseSaveFile(
                                            title = "保存预览截图",
                                            defaultName = "web-preview.png",
                                        )
                                        if (file != null) {
                                            scope.launch(Dispatchers.IO) {
                                                runCatching { file.writeBytes(bytes) }
                                                    .onSuccess { state.toast("已保存截图：${file.absolutePath}") }
                                                    .onFailure { state.toast("保存截图失败：${it.message ?: "未知错误"}") }
                                            }
                                        }
                                    }
                                },
                            ) { Text("保存截图…") }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val imageBytes = debug.previewImage
                        val bitmap = imageBytes?.let { state.screenshotToBitmap(it) }
                        when {
                            debug.previewLoading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(10.dp))
                                Text("无头 Chromium 渲染中…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            bitmap != null -> Image(
                                bitmap = bitmap,
                                contentDescription = "网页预览截图",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit,
                            )
                            debug.previewError != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.height(6.dp))
                                Text(debug.previewError ?: "预览失败", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            else -> Text(
                                "截图会显示在这里",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        Column(modifier = Modifier.fillMaxWidth().height(210.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val tabs = listOf("页面文本" to debug.previewText, "控制台" to debug.previewConsole, "网络" to debug.previewNetwork)
                                tabs.forEachIndexed { index, (label, _) ->
                                    TextButton(
                                        onClick = { detailTab = index },
                                        modifier = Modifier.padding(end = 4.dp),
                                    ) {
                                        Text(
                                            label,
                                            fontWeight = if (detailTab == index) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (detailTab == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                tabs.getOrNull(detailTab)?.second?.takeIf { it.isNotBlank() }?.let { CopyButton(it) }
                            }
                            val detailText = when (detailTab) {
                                0 -> debug.previewText
                                1 -> debug.previewConsole
                                else -> debug.previewNetwork
                            }?.takeIf { it.isNotBlank() }
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                SelectionContainer {
                                    Text(
                                        detailText ?: "（暂无内容）",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = if (detailText == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
