package com.wmobile.agent.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wmobile.agent.data.TextReadingProgress
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private enum class EditorMode { READ, EDIT }

private enum class PendingEditAction { CLOSE, SWITCH_TO_READ }

private val EditorTopBarHeight = 64.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FileTextEditorScreen(
    viewModel: AgentViewModel,
    request: TextEditorRequest,
    onClose: () -> Unit,
) {
    val item = request.item
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fileKey = remember(item.id, item.path) { item.id.ifBlank { item.path } }
    val savedProgress = remember(fileKey) { viewModel.loadTextReadingProgress(item) }
    val scrollState = remember(fileKey) { ScrollState(0) }
    val focusRequester = remember(fileKey) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) { context.findActivity() }

    var content by remember(fileKey) { mutableStateOf("") }
    var original by remember(fileKey) { mutableStateOf("") }
    var loading by remember(fileKey) { mutableStateOf(true) }
    var saving by remember(fileKey) { mutableStateOf(false) }
    var error by remember(fileKey) { mutableStateOf<String?>(null) }
    var reloadTick by remember(fileKey) { mutableIntStateOf(0) }
    var loadedTick by remember(fileKey) { mutableIntStateOf(-1) }
    var mode by remember(fileKey) {
        mutableStateOf(if (request.startInEditMode) EditorMode.EDIT else EditorMode.READ)
    }
    var editorState by remember(fileKey) { mutableStateOf<TextFieldState?>(null) }
    var textLayout by remember(fileKey) { mutableStateOf<TextLayoutResult?>(null) }
    var restoreDone by remember(fileKey) { mutableStateOf(false) }
    var chromeVisible by remember(fileKey) { mutableStateOf(false) }
    var pendingAction by remember(fileKey) { mutableStateOf<PendingEditAction?>(null) }

    val currentEditorState = editorState
    val dirty by remember(currentEditorState, original) {
        derivedStateOf {
            mode == EditorMode.EDIT &&
                !loading &&
                error == null &&
                currentEditorState != null &&
                currentEditorState.text.toString() != original
        }
    }
    val readPercent = if (mode == EditorMode.READ) {
        val max = scrollState.maxValue
        if (max > 0) {
            ((scrollState.value.toFloat() / max.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
        } else {
            0
        }
    } else {
        0
    }

    fun collectProgress(): TextReadingProgress? {
        if (loading || error != null) return null
        val layout = textLayout ?: return null
        val activeLength = if (mode == EditorMode.EDIT) {
            editorState?.text?.length ?: return null
        } else {
            content.length
        }
        val charOffset = topCharOffsetFor(layout, scrollState.value, activeLength)
        val max = scrollState.maxValue
        val fraction = if (max > 0) {
            (scrollState.value.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        return TextReadingProgress(
            charOffset = charOffset,
            fraction = fraction,
            textLength = activeLength,
        )
    }

    fun persistProgress() {
        if (loading || error != null || !restoreDone) return
        val progress = collectProgress() ?: return
        viewModel.saveTextReadingProgress(item, progress)
    }

    fun closeEditorNow() {
        persistProgress()
        onClose()
    }

    fun switchToReadNow() {
        persistProgress()
        focusManager.clearFocus()
        keyboardController?.hide()
        textLayout = null
        editorState = null
        mode = EditorMode.READ
    }

    fun performAction(action: PendingEditAction) {
        pendingAction = null
        when (action) {
            PendingEditAction.CLOSE -> closeEditorNow()
            PendingEditAction.SWITCH_TO_READ -> switchToReadNow()
        }
    }

    fun requestAction(action: PendingEditAction) {
        if (saving) return
        if (mode == EditorMode.EDIT && dirty) {
            pendingAction = action
        } else {
            performAction(action)
        }
    }

    fun discardAndRun(action: PendingEditAction) {
        pendingAction = null
        // 保留进入编辑前的阅读进度，不把未保存改动的长度/偏移写成进度。
        editorState = null
        textLayout = null
        when (action) {
            PendingEditAction.CLOSE -> onClose()
            PendingEditAction.SWITCH_TO_READ -> {
                focusManager.clearFocus()
                keyboardController?.hide()
                mode = EditorMode.READ
            }
        }
    }

    fun switchToEditMode() {
        if (loading || error != null || saving) return
        persistProgress()
        val text = content
        val initialOffset = topCharOffsetFor(textLayout, scrollState.value, text.length)
            .coerceIn(0, text.length)
        editorState = TextFieldState(
            initialText = text,
            initialSelection = TextRange(initialOffset),
        )
        textLayout = null
        mode = EditorMode.EDIT
    }

    fun saveEdit(afterSave: (() -> Unit)? = null) {
        if (saving) return
        val state = editorState ?: return
        val text = state.text.toString()
        saving = true
        scope.launch {
            try {
                try {
                    viewModel.saveFileBrowserText(item, text)
                    original = text
                    content = text
                    Toast.makeText(context, "已保存：${item.name}", Toast.LENGTH_SHORT).show()
                    afterSave?.invoke()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (failure: Throwable) {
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
    }

    LaunchedEffect(fileKey, reloadTick) {
        loading = true
        error = null
        editorState = null
        textLayout = null
        try {
            val text = viewModel.readFileBrowserText(item)
            original = text
            content = text
            if (mode == EditorMode.EDIT) {
                val initialOffset = savedProgress
                    ?.takeIf { it.textLength == text.length && it.charOffset in 0..text.length }
                    ?.charOffset
                    ?: 0
                editorState = TextFieldState(
                    initialText = text,
                    initialSelection = TextRange(initialOffset.coerceIn(0, text.length)),
                )
            }
            loading = false
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            error = t.message ?: "读取文件失败"
            loading = false
        }
        loadedTick = reloadTick
    }

    LaunchedEffect(fileKey, reloadTick) {
        restoreDone = false
        snapshotFlow { loadedTick == reloadTick && !loading }.first { it }
        if (error != null) return@LaunchedEffect
        withTimeoutOrNull(2000) {
            snapshotFlow { textLayout != null }.first { it }
            withFrameNanos { }
            withFrameNanos { }
        }
        val saved = savedProgress
        val layout = textLayout
        if (saved != null && content.isNotEmpty() && layout != null) {
            val max = scrollState.maxValue
            val target = if (
                saved.textLength == content.length &&
                saved.charOffset in 0..content.length
            ) {
                val offset = saved.charOffset.coerceIn(0, layout.layoutInput.text.length)
                val line = layout.getLineForOffset(offset)
                layout.getLineTop(line).toInt().coerceIn(0, max)
            } else {
                (saved.fraction * max).roundToInt().coerceIn(0, max)
            }
            if (target > 0) {
                scrollState.scrollTo(target)
            }
        }
        restoreDone = true
    }

    LaunchedEffect(fileKey, reloadTick, restoreDone) {
        if (!restoreDone) return@LaunchedEffect
        snapshotFlow { scrollState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (!scrolling) {
                    persistProgress()
                }
            }
    }

    LaunchedEffect(mode, editorState, loading) {
        if (mode == EditorMode.EDIT && editorState != null && !loading) {
            withFrameNanos { }
            try {
                focusRequester.requestFocus()
            } catch (_: Exception) {
            }
            keyboardController?.show()
        }
    }

    val hideSystemBars = mode == EditorMode.READ &&
        !chromeVisible &&
        !loading &&
        error == null

    LaunchedEffect(mode, chromeVisible, loading, error, activity) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (hideSystemBars) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    DisposableEffect(activity) {
        onDispose {
            val window = activity?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    DisposableEffect(lifecycleOwner, fileKey) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                persistProgress()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            persistProgress()
        }
    }

    BackHandler {
        requestAction(PendingEditAction.CLOSE)
    }

    val textStyle = MaterialTheme.typography.bodyMedium.copy(
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onBackground,
    )

    val subtitle = when {
        loading -> "加载中…"
        error != null -> "无法加载"
        mode == EditorMode.READ -> "阅读模式 · $readPercent% · ${content.length} 字符"
        saving -> "编辑模式 · 保存中…"
        dirty -> "编辑模式 · 已修改 · 未保存"
        else -> "编辑模式 · 已保存"
    }

    val showChrome = mode == EditorMode.EDIT || chromeVisible || loading || error != null
    val editInsets = WindowInsets.systemBars
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
        .union(WindowInsets.ime)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                loading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(WindowInsets.displayCutout),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = "读取文件中…",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                error != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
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
                                OutlinedButton(
                                    onClick = {
                                        viewModel.openFileBrowserItem(
                                            context,
                                            item,
                                            forceChooser = true,
                                        )
                                    },
                                ) {
                                    Text("用其他应用打开")
                                }
                            }
                        }
                    }
                }

                mode == EditorMode.READ -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .pointerInput(fileKey) {
                                detectPassiveTap {
                                    chromeVisible = !chromeVisible
                                }
                            },
                    ) {
                        SelectionContainer(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp, vertical = 16.dp),
                        ) {
                            Text(
                                text = content,
                                style = textStyle,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(scrollState),
                                onTextLayout = { textLayout = it },
                            )
                        }
                    }
                }

                else -> {
                    val editor = editorState
                    if (editor != null) {
                        BasicTextField(
                            state = editor,
                            modifier = Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.displayCutout)
                                .windowInsetsPadding(
                                    WindowInsets.statusBars.only(WindowInsetsSides.Top),
                                )
                                .padding(top = EditorTopBarHeight)
                                .windowInsetsPadding(editInsets)
                                .padding(horizontal = 16.dp, vertical = 16.dp)
                                .focusRequester(focusRequester),
                            textStyle = textStyle,
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            lineLimits = TextFieldLineLimits.MultiLine(),
                            scrollState = scrollState,
                            onTextLayout = { layoutProvider ->
                                textLayout = layoutProvider()
                            },
                        )
                    }
                }
            }

            if (showChrome) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 3.dp,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                ) {
                    Column(modifier = Modifier.statusBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(EditorTopBarHeight)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = { requestAction(PendingEditAction.CLOSE) },
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "返回",
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 4.dp),
                            ) {
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (dirty) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (!loading && error == null) {
                                if (mode == EditorMode.READ) {
                                    TextButton(
                                        onClick = { switchToEditMode() },
                                        enabled = !saving,
                                    ) {
                                        Icon(
                                            Icons.Default.Edit,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("编辑")
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(
                                            onClick = {
                                                requestAction(PendingEditAction.SWITCH_TO_READ)
                                            },
                                            enabled = !saving,
                                        ) {
                                            Text("阅读")
                                        }
                                        TextButton(
                                            onClick = { saveEdit() },
                                            enabled = dirty && !saving,
                                        ) {
                                            if (saving) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(16.dp),
                                                    strokeWidth = 2.dp,
                                                )
                                                Spacer(Modifier.width(4.dp))
                                            }
                                            Text(if (saving) "保存中…" else "保存")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val pending = pendingAction
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = { Text("未保存的修改") },
            text = { Text("当前文件的修改尚未保存。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingAction = null
                        saveEdit(afterSave = { performAction(pending) })
                    },
                    enabled = !saving,
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { discardAndRun(pending) }) {
                        Text("放弃修改")
                    }
                    TextButton(onClick = { pendingAction = null }) {
                        Text("继续编辑")
                    }
                }
            },
        )
    }
}

private suspend fun PointerInputScope.detectPassiveTap(onTap: () -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val longPressTimeout = viewConfiguration.longPressTimeoutMillis
        val touchSlop = viewConfiguration.touchSlop
        var upChange: androidx.compose.ui.input.pointer.PointerInputChange? = null
        var moved = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                upChange = change
                break
            }
            if ((change.position - down.position).getDistance() > touchSlop) {
                moved = true
                break
            }
        }
        val up = upChange
        if (!moved && up != null) {
            val duration = up.uptimeMillis - down.uptimeMillis
            if (duration in 0 until longPressTimeout) {
                onTap()
            }
        }
    }
}

private fun topCharOffsetFor(
    layout: TextLayoutResult?,
    scrollValue: Int,
    textLength: Int,
): Int {
    val layout = layout ?: return 0
    if (layout.lineCount <= 0) return 0
    val line = layout.getLineForVerticalPosition(scrollValue.toFloat())
        .coerceIn(0, layout.lineCount - 1)
    return layout.getLineStart(line).coerceIn(0, textLength.coerceAtLeast(0))
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
