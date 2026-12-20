package com.wmobile.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.command.GitCommandParser
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileBrowserGitScreen(
    viewModel: AgentViewModel,
    session: FileBrowserSession,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var commitMessage by rememberSaveable { mutableStateOf("") }
    var lastAction by remember { mutableStateOf<String?>(null) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var customCommand by rememberSaveable { mutableStateOf("") }
    var customError by remember { mutableStateOf<String?>(null) }
    var showCredentialsDialog by remember { mutableStateOf(false) }
    val gitCredentials by viewModel.gitCredentials.collectAsStateWithLifecycle()

    fun runGit(label: String, args: List<String>, clearCommitOnSuccess: Boolean = false) {
        if (busy) return
        busy = true
        lastAction = label
        scope.launch {
            try {
                val result = viewModel.executeFileBrowserGit(args)
                output = buildString {
                    appendLine("$ $label")
                    append(result.output.ifBlank { if (result.isError) "失败" else "完成" })
                }.trimEnd()
                if (!result.isError && clearCommitOnSuccess) {
                    commitMessage = ""
                }
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) {
        runGit("状态", listOf("status", "--short", "--branch"))
    }

    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("Git")
                    Text(
                        text = session.currentPath.ifBlank {
                            session.workspace?.rootPath ?: session.privateRootPath
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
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
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "手动本地 Git 操作（作者默认：WMobile Agent <agent@wmobile.local>）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { runGit("初始化仓库", listOf("init")) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("初始化仓库", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { runGit("状态", listOf("status", "--short", "--branch")) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("状态", maxLines = 1)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { runGit("添加全部", listOf("add", "-A", "--", ".")) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("添加全部", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { runGit("日志", listOf("log", "--oneline", "--decorate", "-n", "30")) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("日志", maxLines = 1)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { runGit("差异", listOf("diff", "--no-ext-diff", "--no-color")) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("差异", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { runGit("分支", listOf("branch", "-a")) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("分支", maxLines = 1)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = commitMessage,
                    onValueChange = { commitMessage = it },
                    label = { Text("提交说明") },
                    placeholder = { Text("例如：update notes") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val message = commitMessage.trim()
                        if (message.isEmpty()) return@Button
                        runGit(
                            "提交",
                            listOf(
                                "-c", "user.name=WMobile Agent",
                                "-c", "user.email=agent@wmobile.local",
                                "commit", "-m", message,
                            ),
                            clearCommitOnSuccess = true,
                        )
                    },
                    enabled = !busy && commitMessage.isNotBlank(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text("提交")
                }
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { advancedExpanded = !advancedExpanded },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "高级选项：手动输入 Git 命令",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (advancedExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (advancedExpanded) "收起高级选项" else "展开高级选项",
                    )
                }
            }
            if (advancedExpanded) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "无需输入开头的 git；支持单双引号，不经过 shell（管道/重定向/通配符不会展开）。" +
                            "例如：log --oneline -n 10 或 commit -m \"update\"",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = customCommand,
                        onValueChange = {
                            customCommand = it
                            customError = null
                        },
                        label = { Text("Git 命令") },
                        placeholder = { Text("status --short") },
                        singleLine = false,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val error = customError
                    if (error != null) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                try {
                                    val args = GitCommandParser.parse(customCommand)
                                    customError = null
                                    runGit("git ${args.joinToString(" ")}", args)
                                } catch (t: IllegalArgumentException) {
                                    customError = t.message ?: "Git 命令无效"
                                }
                            },
                            enabled = !busy && customCommand.isNotBlank(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text("运行命令")
                        }
                        OutlinedButton(
                            onClick = {
                                customCommand = ""
                                customError = null
                            },
                            enabled = !busy && customCommand.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text("清空")
                        }
                    }
                    TextButton(
                        onClick = { showCredentialsDialog = true },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (gitCredentials.isEmpty()) {
                                "管理 Git 凭据"
                            } else {
                                "管理 Git 凭据（已保存 ${gitCredentials.size} 个）"
                            }
                        )
                    }
                }
            }

            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (lastAction != null) {
                Text(
                    text = "最近操作：$lastAction",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                SelectionContainer {
                    Text(
                        text = output.ifBlank { if (busy) "正在执行…" else "（暂无输出）" },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }

    if (showCredentialsDialog) {
        GitCredentialsQuickDialog(
            viewModel = viewModel,
            onDismiss = { showCredentialsDialog = false },
        )
    }
}
