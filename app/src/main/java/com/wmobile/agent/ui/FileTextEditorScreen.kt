package com.wmobile.agent.ui

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wmobile.agent.data.FileItem
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileTextEditorScreen(
    viewModel: AgentViewModel,
    item: FileItem,
    context: Context,
    onBack: () -> Unit,
    onOpenWithOtherApp: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var content by remember(item.path) { mutableStateOf("") }
    var original by remember(item.path) { mutableStateOf("") }
    var loading by remember(item.path) { mutableStateOf(true) }
    var saving by remember(item.path) { mutableStateOf(false) }
    var error by remember(item.path) { mutableStateOf<String?>(null) }
    var reloadTick by remember(item.path) { mutableIntStateOf(0) }
    var showDiscardConfirm by remember(item.path) { mutableStateOf(false) }
    val dirty = !loading && error == null && content != original

    fun handleBack() {
        if (dirty) showDiscardConfirm = true else onBack()
    }

    LaunchedEffect(item.path, reloadTick) {
        loading = true
        error = null
        runCatching { viewModel.readFileBrowserText(item) }
            .onSuccess {
                original = it
                content = it
                loading = false
            }
            .onFailure {
                error = it.message ?: "读取文件失败"
                loading = false
            }
    }

    BackHandler { handleBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text(
                        text = item.name,
                        maxLines = 1,
                    )
                    Text(
                        text = when {
                            loading -> "加载中…"
                            error != null -> "无法加载"
                            dirty -> "已修改 · 未保存"
                            else -> "文本查看/编辑"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (dirty) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = { handleBack() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                if (!loading && error == null) {
                    TextButton(
                        onClick = {
                            if (saving || !dirty) return@TextButton
                            saving = true
                            scope.launch {
                                try {
                                    runCatching { viewModel.saveFileBrowserText(item, content) }
                                        .onSuccess {
                                            original = content
                                            Toast.makeText(context, "已保存：${item.name}", Toast.LENGTH_SHORT).show()
                                        }
                                        .onFailure { failure ->
                                            Toast.makeText(
                                                context,
                                                "保存失败：${failure.message ?: "未知错误"}",
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                } finally {
                                    saving = false
                                }
                            }
                        },
                        enabled = dirty && !saving,
                    ) {
                        if (saving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.size(4.dp))
                        }
                        Text(if (saving) "保存中…" else "保存")
                    }
                }
            },
        )

        when {
            loading -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("读取文件中…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            error != null -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = error ?: "读取文件失败",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { reloadTick++ }) {
                            Text("重试")
                        }
                        OutlinedButton(onClick = onOpenWithOtherApp) {
                            Text("用其他应用打开")
                        }
                    }
                }
            }

            else -> {
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(12.dp),
                    placeholder = { Text("（空文件）") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    ),
                )
                Text(
                    text = "UTF-8 · ${content.length} 字符",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
    }

    if (showDiscardConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            title = { Text("放弃未保存的修改？") },
            text = { Text("当前文件的修改尚未保存，返回后将丢失。") },
            confirmButton = {
                Button(
                    onClick = {
                        showDiscardConfirm = false
                        onBack()
                    },
                ) {
                    Text("放弃修改")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirm = false }) {
                    Text("继续编辑")
                }
            },
        )
    }
}
