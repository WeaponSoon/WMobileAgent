package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import com.wmobile.agent.data.FileItemUi
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun WorkspaceScreen(state: AppState) {
    val workspaces by state.workspaces.collectAsState()
    val sessions by state.sessions.collectAsState()
    val selectedId by state.selectedWorkspaceId.collectAsState()
    val browser by state.workspaceBrowser.collectAsState()
    val clipboard by state.fileClipboard.collectAsState()
    val selected = workspaces.firstOrNull { it.id == selectedId }

    var renameWorkspace by remember { mutableStateOf<Workspace?>(null) }
    var deleteWorkspace by remember { mutableStateOf<Workspace?>(null) }
    var newFileDialog by remember { mutableStateOf(false) }
    var newFolderDialog by remember { mutableStateOf(false) }
    var renameItem by remember { mutableStateOf<FileItemUi?>(null) }
    var deleteItem by remember { mutableStateOf<FileItemUi?>(null) }
    var editItem by remember { mutableStateOf<FileItemUi?>(null) }
    var previewImage by remember { mutableStateOf<FileItemUi?>(null) }

    LaunchedEffect(workspaces, selectedId) {
        if (selectedId == null && workspaces.isNotEmpty()) state.selectWorkspace(workspaces.first().id)
        if (selectedId != null && workspaces.none { it.id == selectedId }) {
            state.selectWorkspace(workspaces.firstOrNull()?.id)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "工作区",
            subtitle = "本地目录工作区，无私有/公共或授权类型限制 · 共 ${workspaces.size} 个",
            actions = {
                OutlinedButton(onClick = { state.refreshWorkspaceBrowser() }, enabled = selected != null) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("刷新")
                }
                Button(onClick = { state.requestCreateWorkspaceDialog() }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("新建工作区")
                }
            },
        )
        Row(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp, vertical = 0.dp)) {
            // 工作区列表
            Surface(
                modifier = Modifier.width(310.dp).fillMaxHeight(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                if (workspaces.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(34.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(10.dp))
                        Text("暂无工作区", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "工作区可以是本机任意目录",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = { state.requestCreateWorkspaceDialog() }) { Text("新建工作区") }
                    }
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(workspaces, key = { it.id }) { workspace ->
                            val missing = !runCatching { File(workspace.rootPath).isDirectory }.getOrDefault(false)
                            val sessionCount = sessions.count { it.workspaceId == workspace.id }
                            val active = workspace.id == selectedId
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    if (active) 1.5.dp else 1.dp,
                                    if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                ),
                                modifier = Modifier.fillMaxWidth().clickable { state.selectWorkspace(workspace.id) },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        Icons.Default.Folder,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                        tint = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                workspace.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (missing) {
                                                Spacer(Modifier.width(6.dp))
                                                StatusPill(
                                                    "目录不存在",
                                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            workspace.rootPath,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (active) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            "$sessionCount 个会话",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (active) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.width(16.dp))

            // 文件浏览器
            if (selected == null) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    EmptyState(
                        icon = { Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(34.dp), tint = MaterialTheme.colorScheme.primary) },
                        title = "选择一个工作区",
                        description = "在左侧选择本地目录工作区，或新建任意文件夹作为工作区",
                        action = {
                            Button(onClick = { state.requestCreateWorkspaceDialog() }) { Text("新建工作区") }
                        },
                    )
                }
            } else {
                val working = selected
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    // 工作区信息与操作
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(working.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        working.rootPath,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TextButton(onClick = { FileDialogs.revealInFinder(File(working.rootPath)) }) { Text("在 Finder 打开") }
                                TextButton(
                                    onClick = {
                                        state.startWebServerForPath(working.rootPath)
                                        state.openScreen(MainScreen.WEB_DEBUG)
                                    },
                                ) { Text("H5 调试") }
                                TextButton(onClick = { renameWorkspace = working }) { Text("重命名") }
                                TextButton(onClick = { deleteWorkspace = working }) {
                                    Text("删除", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            // 工具行 1：路径导航
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { state.goUpWorkspaceDirectory() },
                                    enabled = browser.relativePath.isNotEmpty(),
                                ) {
                                    Icon(Icons.Default.ArrowBack, contentDescription = "上一级")
                                }
                                SelectionContainer {
                                    Text(
                                        if (browser.relativePath.isEmpty()) "根目录" else "根目录 / ${browser.relativePath.replace("/", " / ")}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(onClick = { state.refreshWorkspaceBrowser() }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "刷新目录")
                                }
                            }
                            // 工具行 2：文件操作
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(onClick = { newFileDialog = true }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("新建文件", style = MaterialTheme.typography.labelMedium)
                                }
                                OutlinedButton(onClick = { newFolderDialog = true }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("新建目录", style = MaterialTheme.typography.labelMedium)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val files = FileDialogs.chooseFiles(
                                            title = "导入文件到当前目录",
                                            initialDir = File(working.rootPath),
                                        )
                                        if (files.isNotEmpty()) state.importExternalFilesIntoCurrentDirectory(files)
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Icon(Icons.Default.Upload, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("导入文件", style = MaterialTheme.typography.labelMedium)
                                }
                                val clip = clipboard
                                if (clip != null) {
                                    Button(
                                        onClick = { state.pasteIntoCurrentDirectory() },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) { Text("粘贴 ${clip.name}", style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                                    TextButton(onClick = { state.cancelBrowserCopy() }) { Text("取消复制") }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) {
                        when {
                            browser.loading -> LoadingRow("加载目录中…")
                            browser.error != null -> Column(
                                modifier = Modifier.fillMaxSize().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(32.dp), tint = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.height(8.dp))
                                Text("无法读取目录", style = MaterialTheme.typography.titleSmall)
                                Spacer(Modifier.height(4.dp))
                                Text(browser.error ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.height(10.dp))
                                OutlinedButton(onClick = { state.refreshWorkspaceBrowser() }) { Text("重试") }
                            }
                            browser.items.isEmpty() -> EmptyState(
                                icon = { Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                title = "目录为空",
                                description = "可新建文件/目录、导入文件，或让 AI 通过工具创建内容",
                            )
                            else -> LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(vertical = 6.dp),
                            ) {
                                items(browser.items, key = { it.relativePath }) { item ->
                                    FileRow(
                                        item = item,
                                        onOpen = {
                                            when {
                                                item.isDirectory -> state.openWorkspaceDirectory(item.relativePath)
                                                FileDialogs.isImageFile(File(item.absolutePath)) -> previewImage = item
                                                item.name.lowercase().let { it.endsWith(".html") || it.endsWith(".htm") } -> {
                                                    state.startWebServerForPath(item.absolutePath)
                                                    state.openScreen(MainScreen.WEB_DEBUG)
                                                }
                                                FileDialogs.isTextFile(File(item.absolutePath)) -> editItem = item
                                                else -> {
                                                    val f = File(item.absolutePath)
                                                    if (f.exists()) FileDialogs.openWithDefaultApp(f)
                                                }
                                            }
                                        },
                                        onRename = { renameItem = item },
                                        onCopy = { state.copyBrowserItem(item) },
                                        onDelete = { deleteItem = item },
                                        onReveal = { FileDialogs.revealInFinder(File(item.absolutePath)) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    // 对话框
    renameWorkspace?.let { workspace ->
        TextInputDialog(
            title = "重命名工作区",
            label = "工作区名称",
            initial = workspace.name,
            confirmLabel = "保存",
            onDismiss = { renameWorkspace = null },
            onConfirm = { name ->
                state.renameWorkspace(workspace.id, name)
                renameWorkspace = null
            },
        )
    }
    deleteWorkspace?.let { workspace ->
        ConfirmDialog(
            title = "删除工作区",
            text = "确定从应用中删除工作区“${workspace.name}”吗？\n\n" +
                "关联会话会被归档；本地目录及文件不会被删除。",
            confirmLabel = "删除工作区",
            destructive = true,
            onConfirm = { state.deleteWorkspace(workspace.id) },
            onDismiss = { deleteWorkspace = null },
        )
    }
    if (newFileDialog) {
        TextInputDialog(
            title = "新建文件",
            label = "文件名",
            initial = "",
            placeholder = "例如 notes.md",
            confirmLabel = "创建",
            onDismiss = { newFileDialog = false },
            onConfirm = { name ->
                state.createFileInBrowser(name, "")
                newFileDialog = false
            },
        )
    }
    if (newFolderDialog) {
        TextInputDialog(
            title = "新建目录",
            label = "目录名称",
            initial = "",
            placeholder = "例如 assets",
            confirmLabel = "创建",
            onDismiss = { newFolderDialog = false },
            onConfirm = { name ->
                state.createDirectoryInBrowser(name)
                newFolderDialog = false
            },
        )
    }
    renameItem?.let { item ->
        TextInputDialog(
            title = "重命名",
            label = "新名称",
            initial = item.name,
            confirmLabel = "保存",
            onDismiss = { renameItem = null },
            onConfirm = { name ->
                state.renameBrowserItem(item, name)
                renameItem = null
            },
        )
    }
    deleteItem?.let { item ->
        ConfirmDialog(
            title = "删除${if (item.isDirectory) "目录" else "文件"}",
            text = if (item.isDirectory) "确定递归删除目录“${item.name}”及其全部内容吗？此操作不可撤销。"
            else "确定删除文件“${item.name}”吗？此操作不可撤销。",
            confirmLabel = "删除",
            destructive = true,
            onConfirm = { state.deleteBrowserItem(item) },
            onDismiss = { deleteItem = null },
        )
    }
    editItem?.let { item ->
        FileEditorDialog(state = state, item = item, onClose = { editItem = null })
    }
    previewImage?.let { item ->
        ImageViewerDialog(title = item.name, path = item.absolutePath, onClose = { previewImage = null })
    }
}

@Composable
private fun FileRow(
    item: FileItemUi,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onReveal: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (item.isDirectory) Icons.Default.Folder else Icons.Default.Description,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = if (item.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                item.name + if (item.isDirectory) "/" else "",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (item.isDirectory) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    if (!item.isDirectory) {
                        append(formatFileSize(item.size))
                        append(" · ")
                    }
                    append(formatDate(item.modifiedAt))
                    item.mimeType?.let { append(" · ").append(it) }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpen, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                Text(
                    when {
                        item.isDirectory -> "打开"
                        item.name.lowercase().let { it.endsWith(".html") || it.endsWith(".htm") } -> "调试"
                        FileDialogs.isImageFile(File(item.absolutePath)) -> "预览"
                        FileDialogs.isTextFile(File(item.absolutePath)) -> "编辑"
                        else -> "打开"
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            IconButton(onClick = onReveal, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.FolderOpen, contentDescription = "在 Finder 中显示", modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = onRename, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.Edit, contentDescription = "重命名", modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = onCopy, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.Description, contentDescription = "复制", modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.Delete, contentDescription = "删除", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initial: String = "",
    placeholder: String = "",
    confirmLabel: String = "确定",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(label) },
                placeholder = if (placeholder.isNotEmpty()) ({ Text(placeholder) }) else null,
                singleLine = true,
                modifier = Modifier.width(420.dp),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(value) },
                enabled = value.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
fun CreateWorkspaceDialog(state: AppState, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建工作区") },
        text = {
            Column(
                modifier = Modifier.width(520.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("工作区名称（可空）") },
                    placeholder = { Text("留空时使用目录名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("本地目录路径") },
                    placeholder = { Text("例如 /Users/you/projects/demo 或 ~/Documents/demo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = {
                            val dir = FileDialogs.chooseDirectory("选择工作区目录")
                            if (dir != null) {
                                path = dir.absolutePath
                                if (name.isBlank()) name = dir.name
                            }
                        },
                    ) { Text("选择文件夹…") }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "支持任意本地目录；路径不存在时会自动创建。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    state.createWorkspace(name, path)
                    onDismiss()
                },
                enabled = path.isNotBlank(),
            ) { Text("创建") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
fun FileEditorDialog(state: AppState, item: FileItemUi, onClose: () -> Unit) {
    var content by remember(item.relativePath) { mutableStateOf("") }
    var originalContent by remember(item.relativePath) { mutableStateOf("") }
    var loaded by remember(item.relativePath) { mutableStateOf(false) }
    var error by remember(item.relativePath) { mutableStateOf<String?>(null) }
    var dirty by remember(item.relativePath) { mutableStateOf(false) }
    var saving by remember(item.relativePath) { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(item.relativePath) {
        runCatching { state.readWorkspaceTextFile(item) }
            .onSuccess { text ->
                content = text
                originalContent = text
                loaded = true
                dirty = false
            }
            .onFailure { error = it.message ?: "读取失败" }
    }

    fun save() {
        if (!loaded || saving) return
        saving = true
        scope.launch {
            state.writeWorkspaceTextFile(item, content)
                .onSuccess {
                    dirty = false
                    state.toast("已保存：${item.relativePath}")
                }
                .onFailure { state.toast("保存失败：${it.message ?: "未知错误"}") }
            saving = false
        }
    }

    DialogWindow(
        onCloseRequest = {
            if (dirty) confirmDiscard = true else onClose()
        },
        title = "编辑 · ${item.relativePath}",
        state = rememberDialogState(size = DpSize(1000.dp, 740.dp)),
    ) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.S &&
                            (event.isMetaPressed)
                        ) {
                            save()
                            true
                        } else false
                    },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.relativePath, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            item.absolutePath + if (dirty) " · 未保存" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (dirty) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { if (dirty) confirmDiscard = true else onClose() }) { Text("关闭") }
                    Button(onClick = { save() }, enabled = loaded && dirty && !saving) {
                        Text(if (saving) "保存中…" else "保存（⌘S）")
                    }
                }
                Spacer(Modifier.height(10.dp))
                when {
                    error != null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(error ?: "读取失败", color = MaterialTheme.colorScheme.error)
                    }
                    !loaded -> LoadingRow("读取文件…")
                    else -> OutlinedTextField(
                        value = content,
                        onValueChange = {
                            content = it
                            dirty = it != originalContent
                        },
                        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    if (confirmDiscard) {
        ConfirmDialog(
            title = "放弃未保存的修改？",
            text = "文件“${item.relativePath}”有未保存的修改，关闭将丢失这些修改。",
            confirmLabel = "放弃并关闭",
            destructive = true,
            onConfirm = onClose,
            onDismiss = { confirmDiscard = false },
        )
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
}

private fun formatDate(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
