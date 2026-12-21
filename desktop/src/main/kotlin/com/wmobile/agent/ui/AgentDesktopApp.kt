package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wmobile.agent.data.ThemePreference
import kotlinx.coroutines.launch

@Composable
fun AgentDesktopApp(state: AppState) {
    val settings by state.settings.collectAsState()
    val systemDark = isSystemInDarkTheme()
    val darkTheme = when (settings.theme) {
        ThemePreference.SYSTEM -> systemDark
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }
    WMAgentTheme(darkTheme = darkTheme, fontScale = settings.fontScale.scale) {
        val snackbarHostState = remember { SnackbarHostState() }
        LaunchedEffect(Unit) {
            state.snackbarEvents.collect { message ->
                runCatching {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short)
                }
            }
        }
        val createSessionRequested by state.createSessionDialogRequested.collectAsState()
        val createWorkspaceRequested by state.createWorkspaceDialogRequested.collectAsState()
        val aboutRequested by state.aboutDialogRequested.collectAsState()
        val selectedSessionId by state.selectedSessionId.collectAsState()
        val screen by state.screen.collectAsState()

        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                containerColor = MaterialTheme.colorScheme.background,
            ) { padding ->
                Row(modifier = Modifier.fillMaxSize().padding(padding)) {
                    Sidebar(state = state)
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        val sessionId = selectedSessionId
                        if (sessionId != null) {
                            ChatScreen(state = state, sessionId = sessionId)
                        } else {
                            when (screen) {
                                MainScreen.SESSIONS -> SessionsHomeScreen(state)
                                MainScreen.WORKSPACES -> WorkspaceScreen(state)
                                MainScreen.WEB_DEBUG -> WebDebugScreen(state)
                                MainScreen.TASKS -> BackgroundTasksScreen(state)
                                MainScreen.SETTINGS -> SettingsScreen(state)
                            }
                        }
                    }
                }
            }
        }

        if (createSessionRequested) {
            CreateSessionDialog(state = state, onDismiss = { state.dismissCreateSessionDialog() })
        }
        if (createWorkspaceRequested) {
            CreateWorkspaceDialog(state = state, onDismiss = { state.dismissCreateWorkspaceDialog() })
        }
        if (aboutRequested) {
            AboutDialog(state = state, onDismiss = { state.dismissAboutDialog() })
        }
    }
}

@Composable
private fun Sidebar(state: AppState) {
    val sessions by state.sessions.collectAsState()
    val workspaces by state.workspaces.collectAsState()
    val models by state.models.collectAsState()
    val activeIds by state.activeSessionIds.collectAsState()
    val generatingIds by state.titleGenerationSessionIds.collectAsState()
    val runningTasks by state.runningTaskCount.collectAsState()
    val selectedSessionId by state.selectedSessionId.collectAsState()
    val screen by state.screen.collectAsState()
    val settings by state.settings.collectAsState()

    var query by remember { mutableStateOf("") }
    val workspaceNames = remember(workspaces) { workspaces.associate { it.id to it.name } }
    val modelNames = remember(models) { models.associate { it.id to it.displayName } }
    val filteredSessions = remember(sessions, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) sessions
        else sessions.filter { session ->
            session.title.lowercase().contains(q) ||
                workspaceNames[session.workspaceId]?.lowercase()?.contains(q) == true ||
                modelNames[session.modelId]?.lowercase()?.contains(q) == true
        }
    }
    val defaultModelName = models.firstOrNull { it.id == settings.defaultModelId }?.displayName ?: "未设置"

    Surface(
        modifier = Modifier.width(298.dp).fillMaxHeight(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 16.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Chat,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("WMobileAgent", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("macOS 桌面版 · 本地编程助手", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Button(
                onClick = { state.requestCreateSessionDialog() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("新建会话")
            }
            Spacer(Modifier.height(10.dp))
            Column(modifier = Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val navItems = listOf(
                    Triple(MainScreen.SESSIONS, "会话", Icons.Default.Chat as ImageVector),
                    Triple(MainScreen.WORKSPACES, "工作区", Icons.Default.Folder as ImageVector),
                    Triple(MainScreen.WEB_DEBUG, "H5 调试", Icons.Default.BugReport as ImageVector),
                    Triple(MainScreen.TASKS, "后台任务", Icons.Default.TaskAlt as ImageVector),
                    Triple(MainScreen.SETTINGS, "设置", Icons.Default.Settings as ImageVector),
                )
                navItems.forEach { (itemScreen, label, icon) ->
                    val selected = selectedSessionId == null && screen == itemScreen
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().clickable {
                            when (itemScreen) {
                                MainScreen.SESSIONS -> state.openSessionsHome()
                                else -> state.openScreen(itemScreen)
                            }
                        },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(9.dp))
                            Text(
                                label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            if (itemScreen == MainScreen.TASKS && runningTasks > 0) {
                                StatusPill(
                                    runningTasks.toString(),
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(horizontal = 12.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "会话列表",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${sessions.size} 个" + if (activeIds.isNotEmpty()) " · ${activeIds.size} 运行中" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("筛选会话…", style = MaterialTheme.typography.bodySmall) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(46.dp),
            )
            Spacer(Modifier.height(6.dp))
            if (filteredSessions.isEmpty()) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (sessions.isEmpty()) "暂无会话" else "没有匹配的会话",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(filteredSessions, key = { it.id }) { session ->
                        val selected = selectedSessionId == session.id
                        val active = session.id in activeIds
                        val generating = session.id in generatingIds
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)) else null,
                            modifier = Modifier.fillMaxWidth().clickable { state.selectSession(session.id) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            session.title,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (session.archived) {
                                            Spacer(Modifier.width(4.dp))
                                            StatusPill("归档", containerColor = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Text(
                                        "${workspaceNames[session.workspaceId] ?: "工作区缺失"} · ${modelNames[session.modelId] ?: "模型缺失"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (active || generating) {
                                    Spacer(Modifier.width(5.dp))
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 2.dp,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp)) {
                Text(
                    "默认模型：$defaultModelName",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "后台任务运行中：$runningTasks · 数据目录：${state.container.paths.dataDir.fileName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AboutDialog(state: AppState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("关于 WMobileAgent") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.width(520.dp)) {
                Text("WMobileAgent for macOS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("版本 1.0.0 · 从 Android WMobileAgent 移植的桌面版", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "本地编程与网页自动化助手：流式多会话、execute_command 直接运行 python3/git/shell、无私有/公共限制的本地目录工作区、" +
                        "增强 Playwright 无头浏览器（web_fetch + 状态化 browser 工具）、本地 H5 静态服务与真实 Chromium 调试窗口、" +
                        "文件浏览/编辑/图片预览、模型供应商与额度查询、加密 API Key 存储、备份导出/导入、后台任务与系统通知。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("数据目录：${state.container.paths.dataDir}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "第三方组件：Playwright for Java（Apache-2.0）与下载的 Chromium、Kotlin / Coroutines / kotlinx.serialization（Apache-2.0）、" +
                        "Compose Multiplatform（Apache-2.0）、OkHttp（Apache-2.0）、jsoup（MIT）、CommonMark（BSD-2-Clause）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}
