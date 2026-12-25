package com.wmobile.agent.ui

import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

@Composable
internal fun H5BrowserScreen(
    activity: H5BrowserActivity,
    state: H5BrowserUiState,
) {
    val initialError = state.initialError
    if (initialError != null) {
        InitialBrowserErrorScreen(activity = activity, message = initialError)
        return
    }

    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var addressInput by remember { mutableStateOf(state.address) }
    var addressFocused by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var showDebugInfo by remember { mutableStateOf(false) }

    val openHtmlLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching { activity.openPickedDocument(uri) }
                .onFailure { Toast.makeText(context, "无法打开所选文件：${it.message ?: "未知错误"}", Toast.LENGTH_SHORT).show() }
        }
    }
    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            runCatching { activity.openPickedTree(uri) }
                .onFailure { Toast.makeText(context, "无法打开所选目录：${it.message ?: "未知错误"}", Toast.LENGTH_SHORT).show() }
        }
    }

    LaunchedEffect(state.address) {
        if (!addressFocused) {
            addressInput = state.address
        }
    }

    BackHandler {
        activity.goBackInBrowser()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (state.fullscreen) Modifier.height(0.dp) else Modifier),
        ) {
            if (!state.fullscreen) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = { activity.goBackInBrowser() },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "后退")
                            }
                            IconButton(
                                onClick = { activity.goForward() },
                                enabled = state.canGoForward,
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "前进")
                            }
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(36.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    BasicTextField(
                                        value = addressInput,
                                        onValueChange = { addressInput = it },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .onFocusChanged { addressFocused = it.isFocused },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodySmall.copy(
                                            color = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        keyboardOptions = KeyboardOptions(
                                            keyboardType = KeyboardType.Uri,
                                            imeAction = ImeAction.Go,
                                        ),
                                        keyboardActions = KeyboardActions(
                                            onGo = {
                                                focusManager.clearFocus()
                                                activity.navigateToAddress(addressInput)
                                            },
                                        ),
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    focusManager.clearFocus()
                                    activity.navigateToAddress(addressInput)
                                },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "转到")
                            }
                            IconButton(
                                onClick = { activity.reload() },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "刷新")
                            }
                            Box {
                                IconButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.size(40.dp),
                                ) {
                                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("打开本地 HTML 文件（单文件）") },
                                        leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
                                        onClick = {
                                            menuExpanded = false
                                            runCatching {
                                                openHtmlLauncher.launch(arrayOf("text/html", "application/xhtml+xml"))
                                            }.onFailure {
                                                Toast.makeText(
                                                    context,
                                                    "无法启动文件选择器：${it.message ?: "未知错误"}",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("打开本地目录作为 Web 根目录") },
                                        leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
                                        onClick = {
                                            menuExpanded = false
                                            runCatching { openTreeLauncher.launch(null) }
                                                .onFailure {
                                                    Toast.makeText(
                                                        context,
                                                        "无法启动目录选择器：${it.message ?: "未知错误"}",
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                }
                                        },
                                    )
                                    val serverBaseUrl = state.serverBaseUrl
                                    if (serverBaseUrl != null) {
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = "本地服务：${serverBaseUrl.removePrefix("http://")}",
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                            enabled = false,
                                            onClick = {},
                                        )
                                        if (state.serverLanEnabled) {
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = if (state.serverLanUrls.isEmpty()) {
                                                            "局域网监听：已开启（未获取到地址）"
                                                        } else {
                                                            "局域网：${state.serverLanUrls.joinToString(", ") { it.removePrefix("http://") }}"
                                                        },
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                },
                                                enabled = false,
                                                onClick = {},
                                            )
                                        }
                                    }
                                    if (state.canToggleRemoteDebugging) {
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    if (state.remoteDebuggingEnabled) {
                                                        "远程调试：已开启"
                                                    } else {
                                                        "远程调试：已关闭"
                                                    },
                                                )
                                            },
                                            trailingIcon = {
                                                if (state.remoteDebuggingEnabled) {
                                                    Icon(Icons.Default.Check, contentDescription = null)
                                                }
                                            },
                                            onClick = {
                                                menuExpanded = false
                                                activity.toggleRemoteDebugging()
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("远程调试说明") },
                                            onClick = {
                                                menuExpanded = false
                                                showDebugInfo = true
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        if (state.isLoading) {
                            LinearProgressIndicator(
                                progress = { state.progress.coerceIn(0, 100) / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.dp),
                            )
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.White),
        ) {
            val container = activity.surfaceContainer()
            if (container != null) {
                AndroidView(
                    factory = {
                        (container.parent as? ViewGroup)?.removeView(container)
                        container
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (state.fullscreen) Modifier else Modifier.navigationBarsPadding()),
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "调试浏览器未就绪",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            val pageError = state.pageError
            if (pageError != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(10.dp),
                    tonalElevation = 3.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(8.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = pageError,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { activity.dismissPageError() },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "关闭错误提示")
                        }
                    }
                }
            }
        }
    }

    if (showDebugInfo) {
        AlertDialog(
            onDismissRequest = { showDebugInfo = false },
            title = { Text("远程 DevTools 调试") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("仅 Debug 构建启用远程调试，Release 构建不会监听 DevTools socket。")
                    Text("1. 连接设备后在电脑上执行：")
                    SelectionContainer {
                        Text(
                            text = "adb forward tcp:9222 localabstract:${context.packageName}_devtools_remote",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text("2. 浏览器访问 http://127.0.0.1:9222/json，或在桌面 Chrome 打开 chrome://inspect 查看页面。")
                }
            },
            confirmButton = {
                TextButton(onClick = { showDebugInfo = false }) {
                    Text("知道了")
                }
            },
        )
    }
}

@Composable
private fun InitialBrowserErrorScreen(
    activity: H5BrowserActivity,
    message: String,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "无法打开 H5 调试浏览器",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.height(20.dp))
            Button(onClick = { activity.finish() }) {
                Text("关闭")
            }
        }
    }
}
