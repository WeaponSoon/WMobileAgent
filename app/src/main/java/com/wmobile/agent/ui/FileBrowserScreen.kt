package com.wmobile.agent.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.widget.Toast
import com.wmobile.agent.data.FileItem
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileBrowserScreen(
    viewModel: AgentViewModel,
    session: FileBrowserSession,
) {
    val context = LocalContext.current
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showNewDirDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FileItem?>(null) }
    var deleteTarget by remember { mutableStateOf<FileItem?>(null) }
    var textEditorItem by remember { mutableStateOf<FileItem?>(null) }
    var imagePreviewItem by remember { mutableStateOf<FileItem?>(null) }
    var showGitScreen by rememberSaveable { mutableStateOf(false) }

    val editorItem = textEditorItem
    if (editorItem != null) {
        FileTextEditorScreen(
            viewModel = viewModel,
            item = editorItem,
            context = context,
            onBack = { textEditorItem = null },
            onOpenWithOtherApp = {
                viewModel.openFileBrowserItem(context, editorItem, forceChooser = true)
            },
        )
        return
    }
    if (showGitScreen) {
        FileBrowserGitScreen(
            viewModel = viewModel,
            session = session,
            onBack = {
                showGitScreen = false
                viewModel.refreshFileBrowser()
            },
        )
        return
    }

    val title = when {
        session.mode == FileBrowserMode.PRIVATE && session.selectingPrivateDirectory -> "选择私有目录"
        session.mode == FileBrowserMode.PRIVATE -> "私有外部存储"
        else -> session.workspace?.name ?: "工作区文件"
    }
    val location = fileBrowserLocationLabel(session)
    val fullPathLabel = fileBrowserFullPathLabel(session)
    val canGoUp = viewModel.canFileBrowserGoUp(session)
    val canPaste = session.copySource != null &&
        session.copySource.mode == session.mode &&
        session.copySource.workspaceId == session.workspace?.id
    val canUseThisDir = viewModel.canUseCurrentPrivateDirectory(session)

    BackHandler {
        if (canGoUp) {
            viewModel.goUpFileBrowser()
        } else {
            viewModel.closeFileBrowser()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text(
                        text = title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = fullPathLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = { viewModel.closeFileBrowser() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                IconButton(
                    onClick = { viewModel.openH5BrowserForCurrentDirectory(context) },
                    enabled = !session.loading && !session.busy,
                ) {
                    Icon(Icons.Default.Language, contentDescription = "在调试浏览器打开当前目录")
                }
                IconButton(
                    onClick = { viewModel.refreshFileBrowser() },
                    enabled = !session.loading && !session.busy,
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新")
                }
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { viewModel.goUpFileBrowser() },
                enabled = canGoUp && !session.loading && !session.busy,
            ) {
                Icon(Icons.Default.KeyboardArrowUp, contentDescription = "返回上级")
            }
            Text(
                text = location,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "共 ${session.items.size} 项",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = { showNewFileDialog = true },
                enabled = !session.loading && !session.busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text("新建文件")
            }
            OutlinedButton(
                onClick = { showNewDirDialog = true },
                enabled = !session.loading && !session.busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text("新建目录")
            }
            OutlinedButton(
                onClick = {
                    val reason = viewModel.fileBrowserGitUnavailableMessage(session)
                    if (reason != null) {
                        Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
                    } else {
                        showGitScreen = true
                    }
                },
                enabled = !session.loading && !session.busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text("Git")
            }
            if (session.copySource != null) {
                OutlinedButton(
                    onClick = { viewModel.pasteIntoCurrentDirectory() },
                    enabled = canPaste && !session.busy && !session.loading,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("粘贴")
                }
            }
        }

        val copySource = session.copySource
        if (copySource != null) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                shape = RoundedCornerShape(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "复制源：${copySource.item.name}",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = { viewModel.cancelFileBrowserCopy() }) {
                        Text("取消复制")
                    }
                }
            }
        }

        HorizontalDivider()

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                session.loading && session.items.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text("加载目录中…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                session.error != null && session.items.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = session.error ?: "读取目录失败",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { viewModel.refreshFileBrowser() }) {
                            Text("重试")
                        }
                    }
                }

                session.items.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "空目录",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(
                            items = session.items,
                            key = { item -> item.id.ifBlank { item.path } },
                        ) { item ->
                            val isHtml = viewModel.isFileBrowserHtmlItem(item)
                            FileItemRow(
                                item = item,
                                isHtml = isHtml,
                                enabled = !session.busy,
                                onOpen = {
                                    if (item.isDirectory) {
                                        viewModel.navigateFileBrowser(item.path)
                                    } else {
                                        when {
                                            isHtml -> viewModel.openH5BrowserForFileBrowserItem(context, item)
                                            viewModel.isFileBrowserTextItem(item) -> textEditorItem = item
                                            viewModel.isFileBrowserImageItem(item) -> imagePreviewItem = item
                                            else -> viewModel.openFileBrowserItem(context, item)
                                        }
                                    }
                                },
                                onOpenHtml = { viewModel.openH5BrowserForFileBrowserItem(context, item) },
                                onEditText = { textEditorItem = item },
                                onOpenWith = { viewModel.openFileBrowserItem(context, item, forceChooser = true) },
                                onShare = { viewModel.shareFileBrowserItem(context, item) },
                                onCopy = { viewModel.copyFileBrowserItem(item) },
                                onRename = { renameTarget = item },
                                onDelete = { deleteTarget = item },
                            )
                        }
                    }
                }
            }
            if (session.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        if (session.selectingPrivateDirectory) {
            Surface(
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!canUseThisDir && !session.loading) {
                        Text(
                            text = "请进入要使用的目录（不能选择私有根目录或 global）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(
                        onClick = { viewModel.useCurrentPrivateDirectory() },
                        enabled = canUseThisDir && !session.busy && !session.loading,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("使用此目录")
                    }
                }
            }
        }
    }

    if (showNewFileDialog) {
        NewTextFileDialog(
            onDismiss = { showNewFileDialog = false },
            onCreate = { name, content ->
                viewModel.createFileInBrowser(name, content)
                showNewFileDialog = false
            },
        )
    }

    if (showNewDirDialog) {
        NewDirectoryDialog(
            onDismiss = { showNewDirDialog = false },
            onCreate = { name ->
                viewModel.createDirectoryInBrowser(name)
                showNewDirDialog = false
            },
        )
    }

    val targetRename = renameTarget
    if (targetRename != null) {
        RenameFileDialog(
            item = targetRename,
            onDismiss = { renameTarget = null },
            onRename = { newName ->
                viewModel.renameFileBrowserItem(targetRename, newName)
                renameTarget = null
            },
        )
    }

    val target = deleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(if (target.isDirectory) "删除目录" else "删除文件") },
            text = {
                Text(
                    if (target.isDirectory) {
                        "确定删除目录“${target.name}”及其中的全部内容吗？此操作不可恢复。"
                    } else {
                        "确定删除文件“${target.name}”吗？此操作不可恢复。"
                    },
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteFileBrowserItem(target)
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
    val previewItem = imagePreviewItem
    if (previewItem != null) {
        val previewItems = remember(session.items, previewItem) {
            session.items
                .filter { !it.isDirectory && viewModel.isFileBrowserImageItem(it) }
                .map { imageItem ->
                    ImagePreviewItem(
                        key = ImagePreviewKey("browser:${imageItem.path}", 0),
                        attachment = Attachment(
                            displayName = imageItem.name,
                            path = imageItem.uri?.takeIf { it.isNotBlank() } ?: imageItem.path,
                            mimeType = imageItem.mimeType?.takeIf { it.isNotBlank() } ?: "image/*",
                            kind = AttachmentKind.IMAGE,
                        ),
                    )
                }
        }
        ImagePreviewDialog(
            items = previewItems,
            initialKey = ImagePreviewKey("browser:${previewItem.path}", 0),
            onDismiss = { imagePreviewItem = null },
        )
    }
}

@Composable
private fun FileItemRow(
    item: FileItem,
    isHtml: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onOpenHtml: () -> Unit,
    onEditText: () -> Unit,
    onOpenWith: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clickable(enabled = enabled, onClick = onOpen),
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (item.isDirectory) {
                    Icons.Default.Folder
                } else {
                    Icons.AutoMirrored.Filled.InsertDriveFile
                },
                contentDescription = if (item.isDirectory) "目录" else "文件",
                tint = if (item.isDirectory) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (item.isDirectory) {
                        "目录"
                    } else {
                        buildString {
                            append("文件 · ")
                            append(formatFileSize(item.size))
                            item.mimeType?.takeIf { it.isNotBlank() }?.let {
                                append(" · ")
                                append(it)
                            }
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    enabled = enabled,
                ) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    if (!item.isDirectory) {
                        if (isHtml) {
                            DropdownMenuItem(
                                text = { Text("用调试浏览器打开") },
                                onClick = {
                                    menuExpanded = false
                                    onOpenHtml()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("文本编辑") },
                                onClick = {
                                    menuExpanded = false
                                    onEditText()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("用其他应用打开") },
                            onClick = {
                                menuExpanded = false
                                onOpenWith()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("分享") },
                            onClick = {
                                menuExpanded = false
                                onShare()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("复制") },
                        onClick = {
                            menuExpanded = false
                            onCopy()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("重命名") },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun NewTextFileDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, content: String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    var errorText by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建文本文件") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorText = null
                    },
                    label = { Text("文件名") },
                    placeholder = { Text("例如 notes.md") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("文件内容") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 240.dp),
                    maxLines = 10,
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
                        errorText = "请输入文件名"
                    } else {
                        onCreate(trimmed, content)
                    }
                },
            ) {
                Text("创建")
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
private fun NewDirectoryDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var errorText by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建目录") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorText = null
                    },
                    label = { Text("目录名称") },
                    singleLine = true,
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
                    val trimmed = name.trim()
                    if (trimmed.isEmpty()) {
                        errorText = "请输入目录名称"
                    } else {
                        onCreate(trimmed)
                    }
                },
            ) {
                Text("创建")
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
private fun RenameFileDialog(
    item: FileItem,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var name by rememberSaveable(item.path) { mutableStateOf(item.name) }
    var errorText by rememberSaveable(item.path) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (item.isDirectory) "重命名目录" else "重命名文件") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorText = null
                    },
                    label = { Text("新名称") },
                    singleLine = true,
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
                    val trimmed = name.trim()
                    if (trimmed.isEmpty()) {
                        errorText = "请输入名称"
                    } else {
                        onRename(trimmed)
                    }
                },
            ) {
                Text("重命名")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

private fun fileBrowserLocationLabel(session: FileBrowserSession): String {
    return when (session.mode) {
        FileBrowserMode.PRIVATE -> {
            val root = canonicalOrSelf(session.privateRootPath)
            val current = canonicalOrSelf(session.currentPath)
            val relative = if (current.startsWith(root)) {
                current.removePrefix(root).trimStart('/')
            } else {
                session.currentPath
            }
            if (relative.isEmpty()) "/（私有根目录）" else "/$relative"
        }

        FileBrowserMode.WORKSPACE -> {
            val workspace = session.workspace
            val current = session.currentPath
            when {
                workspace == null -> current.ifBlank { "/" }
                !workspace.treeUri.isNullOrBlank() -> {
                    val relative = current.trimStart('/')
                    if (relative.isEmpty()) "/（工作区根目录）" else "/$relative"
                }

                else -> {
                    val root = runCatching { File(workspace.rootPath).canonicalPath }
                        .getOrDefault(workspace.rootPath)
                    val absolute = when {
                        current.isBlank() -> root
                        File(current).isAbsolute -> runCatching { File(current).canonicalPath }.getOrDefault(current)
                        else -> runCatching { File(root, current).canonicalPath }.getOrDefault(current)
                    }
                    val relative = if (absolute.startsWith(root)) {
                        absolute.removePrefix(root).trimStart('/')
                    } else {
                        absolute
                    }
                    if (relative.isEmpty()) "/（工作区根目录）" else "/$relative"
                }
            }
        }
    }
}

private fun fileBrowserFullPathLabel(session: FileBrowserSession): String {
    return when (session.mode) {
        FileBrowserMode.PRIVATE -> session.currentPath.ifBlank { session.privateRootPath }
        FileBrowserMode.WORKSPACE -> {
            val workspace = session.workspace
            when {
                workspace == null -> session.currentPath.ifBlank { "/" }
                !workspace.treeUri.isNullOrBlank() -> {
                    if (session.currentPath.isBlank()) {
                        "工作区根目录（SAF）"
                    } else {
                        "工作区相对路径：${session.currentPath}"
                    }
                }

                else -> session.currentPath.ifBlank { workspace.rootPath.ifBlank { "/" } }
            }
        }
    }
}

private fun canonicalOrSelf(path: String): String {
    if (path.isBlank()) return path
    return runCatching { File(path).canonicalPath }.getOrDefault(path)
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    }
}
