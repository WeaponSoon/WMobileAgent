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
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.data.TextReadingProgress
import com.wmobile.agent.preview.TextPreviewPolicy
import com.wmobile.agent.tts.TtsOwnerKeys
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private enum class EditorMode { READ, EDIT, PREVIEW }

private enum class PendingEditAction { CLOSE, SWITCH_TO_READ }

private enum class TextTtsGestureMode { NONE, SELECT_RANGE, PICK_POSITION }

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
    val ttsOwnerKey = remember(fileKey) { TtsOwnerKeys.file(fileKey) }
    val fileTtsSpeaking by remember(ttsOwnerKey) {
        viewModel.ttsPlaybackState
            .map { state -> state.active && state.ownerKey == ttsOwnerKey }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val fileTtsSentence by remember(ttsOwnerKey) {
        viewModel.ttsPlaybackState
            .map { state ->
                if (state.active &&
                    state.ownerKey == ttsOwnerKey &&
                    state.highlightStart >= 0 &&
                    state.highlightEnd > state.highlightStart
                ) {
                    TextRange(state.highlightStart, state.highlightEnd)
                } else {
                    null
                }
            }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val density = LocalDensity.current
    val savedProgress = remember(fileKey) { viewModel.loadTextReadingProgress(item) }
    val scrollState = remember(fileKey) { ScrollState(0) }
    val focusRequester = remember(fileKey) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) { context.findActivity() }
    val browserSession by viewModel.fileBrowserSession.collectAsStateWithLifecycle()
    val previewDescriptor = remember(item.name, item.mimeType) {
        TextPreviewPolicy.detect(item.name, item.mimeType)
    }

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
    var ttsGestureMode by remember(fileKey) { mutableStateOf(TextTtsGestureMode.NONE) }
    var ttsSelection by remember(fileKey) { mutableStateOf<TextRange?>(null) }
    var ttsMenuExpanded by remember(fileKey) { mutableStateOf(false) }
    var readContentHeight by remember(fileKey) { mutableIntStateOf(0) }

    fun exitTtsGestureMode() {
        ttsGestureMode = TextTtsGestureMode.NONE
        ttsSelection = null
    }

    fun stopFileTts() {
        viewModel.stopTtsForOwnerPrefix(ttsOwnerKey)
    }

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
        stopFileTts()
        exitTtsGestureMode()
        ttsMenuExpanded = false
        persistProgress()
        onClose()
    }

    fun switchToReadNow() {
        stopFileTts()
        exitTtsGestureMode()
        ttsMenuExpanded = false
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
        stopFileTts()
        exitTtsGestureMode()
        ttsMenuExpanded = false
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
        stopFileTts()
        exitTtsGestureMode()
        ttsMenuExpanded = false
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

    fun switchToPreviewNow() {
        if (loading || error != null || saving) return
        stopFileTts()
        exitTtsGestureMode()
        ttsMenuExpanded = false
        persistProgress()
        focusManager.clearFocus()
        keyboardController?.hide()
        textLayout = null
        mode = EditorMode.PREVIEW
    }

    fun exitPreviewToRead() {
        if (mode != EditorMode.PREVIEW) return
        textLayout = null
        mode = EditorMode.READ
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
        error == null &&
        ttsGestureMode == TextTtsGestureMode.NONE

    LaunchedEffect(mode, chromeVisible, loading, error, ttsGestureMode, activity) {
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

    DisposableEffect(fileKey) {
        onDispose {
            viewModel.stopTtsForOwnerPrefix(ttsOwnerKey)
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
        if (ttsGestureMode != TextTtsGestureMode.NONE) {
            exitTtsGestureMode()
        } else if (mode == EditorMode.PREVIEW) {
            exitPreviewToRead()
        } else {
            requestAction(PendingEditAction.CLOSE)
        }
    }

    val textStyle = MaterialTheme.typography.bodyMedium.copy(
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onBackground,
    )

    val subtitle = when {
        loading -> "加载中…"
        error != null -> "无法加载"
        mode == EditorMode.PREVIEW -> "预览模式 · ${previewDescriptor.label}"
        mode == EditorMode.READ -> "阅读模式 · $readPercent% · ${content.length} 字符"
        saving -> "编辑模式 · 保存中…"
        dirty -> "编辑模式 · 已修改 · 未保存"
        else -> "编辑模式 · 已保存"
    }

    val showChrome = mode == EditorMode.EDIT ||
        mode == EditorMode.PREVIEW ||
        chromeVisible ||
        loading ||
        error != null
    val sentenceHighlightColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)
    val selectionHighlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    val activeSentenceRange = fileTtsSentence?.takeIf {
        mode == EditorMode.READ &&
            !it.collapsed &&
            it.min >= 0 &&
            it.max <= content.length
    }
    val activeSelectionRange = ttsSelection?.takeIf {
        mode == EditorMode.READ &&
            ttsGestureMode == TextTtsGestureMode.SELECT_RANGE &&
            !it.collapsed &&
            it.min >= 0 &&
            it.max <= content.length
    }
    val currentLayout = textLayout
    val highlightTextModifier = Modifier.drawBehind {
        val layout = currentLayout ?: return@drawBehind
        val maxLength = layout.layoutInput.text.length
        val sentence = activeSentenceRange
        if (sentence != null) {
            val start = sentence.min.coerceIn(0, maxLength)
            val end = sentence.max.coerceIn(start, maxLength)
            if (end > start) {
                drawPath(layout.getPathForRange(start, end), sentenceHighlightColor)
            }
        }
        val selection = activeSelectionRange
        if (selection != null) {
            val start = selection.min.coerceIn(0, maxLength)
            val end = selection.max.coerceIn(start, maxLength)
            if (end > start) {
                drawPath(layout.getPathForRange(start, end), selectionHighlightColor)
            }
        }
    }
    LaunchedEffect(mode, ttsGestureMode, activeSentenceRange, currentLayout, readContentHeight, fileKey) {
        if (mode != EditorMode.READ || ttsGestureMode != TextTtsGestureMode.NONE) {
            return@LaunchedEffect
        }
        val range = activeSentenceRange ?: return@LaunchedEffect
        val layout = currentLayout ?: return@LaunchedEffect
        if (readContentHeight <= 0) return@LaunchedEffect
        val textLength = layout.layoutInput.text.length
        val start = range.min.coerceIn(0, textLength)
        val endOffset = (range.max - 1).coerceAtLeast(start).coerceIn(0, textLength)
        val startLine = layout.getLineForOffset(start)
        val endLine = layout.getLineForOffset(endOffset)
        val top = layout.getLineTop(startLine).toInt()
        val bottom = layout.getLineBottom(endLine).toInt()
        val verticalPaddingPx = with(density) { 32.dp.roundToPx() }
        val viewportHeight = (readContentHeight - verticalPaddingPx).coerceAtLeast(1)
        val viewTop = scrollState.value
        val viewBottom = viewTop + viewportHeight
        if (top < viewTop || bottom > viewBottom) {
            val target = (top - viewportHeight / 3).coerceIn(0, scrollState.maxValue)
            scrollState.animateScrollTo(target)
        }
    }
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
                    val inTtsGestureMode = ttsGestureMode != TextTtsGestureMode.NONE
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .onSizeChanged { readContentHeight = it.height }
                            .then(
                                if (!inTtsGestureMode) {
                                    Modifier.pointerInput(fileKey) {
                                        detectPassiveTap {
                                            chromeVisible = !chromeVisible
                                        }
                                    }
                                } else {
                                    Modifier
                                },
                            ),
                    ) {
                        if (!inTtsGestureMode) {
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
                                        .verticalScroll(scrollState)
                                        .then(highlightTextModifier),
                                    onTextLayout = { textLayout = it },
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp, vertical = 16.dp)
                                    .pointerInput(fileKey, ttsGestureMode, content) {
                                        when (ttsGestureMode) {
                                            TextTtsGestureMode.SELECT_RANGE -> {
                                                var anchor = 0
                                                fun offsetAt(position: Offset): Int? {
                                                    val layout = textLayout ?: return null
                                                    val x = position.x.coerceIn(0f, layout.size.width.toFloat())
                                                    val y = (position.y + scrollState.value)
                                                        .coerceIn(0f, layout.size.height.toFloat())
                                                    return layout.getOffsetForPosition(Offset(x, y))
                                                        .coerceIn(0, content.length)
                                                }
                                                detectDragGestures(
                                                    onDragStart = { position ->
                                                        val offset = offsetAt(position)
                                                        if (offset != null) {
                                                            anchor = offset
                                                            ttsSelection = TextRange(offset, offset)
                                                        }
                                                    },
                                                    onDrag = { change, _ ->
                                                        change.consume()
                                                        val offset = offsetAt(change.position)
                                                        if (offset != null) {
                                                            val start = minOf(anchor, offset)
                                                            val end = maxOf(anchor, offset)
                                                            val current = ttsSelection
                                                            if (current?.start != start || current.end != end) {
                                                                ttsSelection = TextRange(start, end)
                                                            }
                                                        }
                                                    },
                                                )
                                            }

                                            TextTtsGestureMode.PICK_POSITION -> {
                                                detectTapGestures { position ->
                                                    val layout = textLayout
                                                    if (layout != null) {
                                                        val x = position.x.coerceIn(0f, layout.size.width.toFloat())
                                                        val y = (position.y + scrollState.value)
                                                            .coerceIn(0f, layout.size.height.toFloat())
                                                        val rawOffset = layout
                                                            .getOffsetForPosition(Offset(x, y))
                                                            .coerceIn(0, content.length)
                                                        var startOffset = rawOffset
                                                        while (startOffset < content.length && content[startOffset].isWhitespace()) {
                                                            startOffset++
                                                        }
                                                        if (startOffset >= content.length) {
                                                            var index = content.length - 1
                                                            while (index >= 0 && content[index].isWhitespace()) {
                                                                index--
                                                            }
                                                            startOffset = index
                                                        }
                                                        if (startOffset in 0 until content.length) {
                                                            ttsMenuExpanded = false
                                                            chromeVisible = false
                                                            viewModel.speakTts(
                                                                ownerKey = ttsOwnerKey,
                                                                title = "从指定位置朗读",
                                                                text = content,
                                                                startOffset = startOffset,
                                                                endOffset = content.length,
                                                                markdown = false,
                                                            )
                                                            exitTtsGestureMode()
                                                        }
                                                    }
                                                }
                                            }

                                            TextTtsGestureMode.NONE -> Unit
                                        }
                                    },
                            ) {
                                Text(
                                    text = content,
                                    style = textStyle,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(scrollState, enabled = false)
                                        .then(highlightTextModifier),
                                    onTextLayout = { textLayout = it },
                                )
                            }
                        }
                    }
                }

                mode == EditorMode.PREVIEW -> {
                    val workspace = browserSession?.workspace
                    val markdownLinkHandler = remember(viewModel, context, workspace) {
                        { url: String -> viewModel.openMarkdownLink(context, url, workspace) }
                    }
                    CompositionLocalProvider(LocalMarkdownLinkHandler provides markdownLinkHandler) {
                        TextPreviewPane(
                            descriptor = previewDescriptor,
                            content = content,
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .windowInsetsPadding(WindowInsets.displayCutout)
                                .windowInsetsPadding(
                                    WindowInsets.statusBars.only(WindowInsetsSides.Top),
                                )
                                .padding(top = EditorTopBarHeight)
                                .windowInsetsPadding(
                                    WindowInsets.systemBars.only(
                                        WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,
                                    ),
                                ),
                        )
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
                                onClick = {
                                    if (ttsGestureMode != TextTtsGestureMode.NONE) {
                                        exitTtsGestureMode()
                                    } else if (mode == EditorMode.PREVIEW) {
                                        exitPreviewToRead()
                                    } else {
                                        requestAction(PendingEditAction.CLOSE)
                                    }
                                },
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
                                when (mode) {
                                    EditorMode.READ -> {
                                    Box {
                                        IconButton(
                                            onClick = { ttsMenuExpanded = true },
                                            enabled = !saving && content.isNotBlank(),
                                        ) {
                                            Icon(
                                                Icons.Default.VolumeUp,
                                                contentDescription = "朗读",
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = ttsMenuExpanded,
                                            onDismissRequest = { ttsMenuExpanded = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text("全文朗读") },
                                                enabled = content.isNotBlank(),
                                                onClick = {
                                                    ttsMenuExpanded = false
                                                    exitTtsGestureMode()
                                                    chromeVisible = false
                                                    viewModel.speakTts(
                                                        ownerKey = ttsOwnerKey,
                                                        title = "全文朗读",
                                                        text = content,
                                                        startOffset = 0,
                                                        endOffset = content.length,
                                                        markdown = false,
                                                    )
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("选择区域朗读") },
                                                enabled = content.isNotBlank(),
                                                onClick = {
                                                    ttsMenuExpanded = false
                                                    ttsSelection = null
                                                    ttsGestureMode = TextTtsGestureMode.SELECT_RANGE
                                                    chromeVisible = true
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("从指定位置朗读") },
                                                enabled = content.isNotBlank(),
                                                onClick = {
                                                    ttsMenuExpanded = false
                                                    ttsSelection = null
                                                    ttsGestureMode = TextTtsGestureMode.PICK_POSITION
                                                    chromeVisible = true
                                                },
                                            )
                                            if (fileTtsSpeaking) {
                                                DropdownMenuItem(
                                                    text = { Text("停止朗读") },
                                                    onClick = {
                                                        ttsMenuExpanded = false
                                                        stopFileTts()
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    IconButton(
                                        onClick = { switchToPreviewNow() },
                                        enabled = !saving,
                                    ) {
                                        Icon(
                                            Icons.Default.Visibility,
                                            contentDescription = "预览",
                                        )
                                    }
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
                                    }

                                    EditorMode.PREVIEW -> {
                                        TextButton(
                                            onClick = { exitPreviewToRead() },
                                            enabled = !saving,
                                        ) {
                                            Text("阅读")
                                        }
                                    }

                                    EditorMode.EDIT -> {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        val editorForTts = editorState
                                        val hasEditTtsText = editorForTts?.text?.isNotBlank() == true
                                        Box {
                                            IconButton(
                                                onClick = { ttsMenuExpanded = true },
                                                enabled = !saving && hasEditTtsText,
                                            ) {
                                                Icon(
                                                    Icons.Default.VolumeUp,
                                                    contentDescription = "朗读",
                                                )
                                            }
                                            DropdownMenu(
                                                expanded = ttsMenuExpanded,
                                                onDismissRequest = { ttsMenuExpanded = false },
                                            ) {
                                                DropdownMenuItem(
                                                    text = { Text("全文朗读") },
                                                    enabled = hasEditTtsText,
                                                    onClick = {
                                                        ttsMenuExpanded = false
                                                        val state = editorState
                                                        val text = state?.text?.toString().orEmpty()
                                                        if (text.isNotBlank()) {
                                                            focusManager.clearFocus()
                                                            keyboardController?.hide()
                                                            viewModel.speakTts(
                                                                ownerKey = ttsOwnerKey,
                                                                title = "全文朗读",
                                                                text = text,
                                                                startOffset = 0,
                                                                endOffset = text.length,
                                                                markdown = false,
                                                            )
                                                        }
                                                    },
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("从光标处朗读") },
                                                    enabled = hasEditTtsText,
                                                    onClick = {
                                                        ttsMenuExpanded = false
                                                        val state = editorState
                                                        if (state != null) {
                                                            val text = state.text.toString()
                                                            if (text.isNotBlank()) {
                                                                val cursor = minOf(
                                                                    state.selection.start,
                                                                    state.selection.end,
                                                                ).coerceIn(0, text.length)
                                                                focusManager.clearFocus()
                                                                keyboardController?.hide()
                                                                viewModel.speakTts(
                                                                    ownerKey = ttsOwnerKey,
                                                                    title = "从光标处朗读",
                                                                    text = text,
                                                                    startOffset = cursor,
                                                                    endOffset = text.length,
                                                                    markdown = false,
                                                                )
                                                            }
                                                        }
                                                    },
                                                )
                                                if (fileTtsSpeaking) {
                                                    DropdownMenuItem(
                                                        text = { Text("停止朗读") },
                                                        onClick = {
                                                            ttsMenuExpanded = false
                                                            stopFileTts()
                                                        },
                                                    )
                                                }
                                            }
                                        }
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

            if (
                mode == EditorMode.READ &&
                !loading &&
                error == null &&
                ttsGestureMode != TextTtsGestureMode.NONE
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 3.dp,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when (ttsGestureMode) {
                            TextTtsGestureMode.SELECT_RANGE -> {
                                val range = ttsSelection
                                val count = if (range != null && !range.collapsed) {
                                    (range.max - range.min).coerceAtLeast(0)
                                } else {
                                    0
                                }
                                val hasSelection = range != null &&
                                    !range.collapsed &&
                                    range.min >= 0 &&
                                    range.max <= content.length &&
                                    content.substring(range.min, range.max).isNotBlank()
                                Text(
                                    text = if (count > 0) "已选 $count 字符" else "拖动选择要朗读的文字",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        val selected = ttsSelection
                                        if (selected != null && !selected.collapsed) {
                                            val start = selected.min.coerceIn(0, content.length)
                                            val end = selected.max.coerceIn(start, content.length)
                                            if (start < end && content.substring(start, end).isNotBlank()) {
                                                ttsMenuExpanded = false
                                                chromeVisible = false
                                                viewModel.speakTts(
                                                    ownerKey = ttsOwnerKey,
                                                    title = "朗读选中",
                                                    text = content,
                                                    startOffset = start,
                                                    endOffset = end,
                                                    markdown = false,
                                                )
                                                exitTtsGestureMode()
                                            }
                                        }
                                    },
                                    enabled = hasSelection,
                                ) {
                                    Text("朗读选中")
                                }
                                Spacer(Modifier.width(4.dp))
                                TextButton(onClick = { exitTtsGestureMode() }) {
                                    Text("取消")
                                }
                            }

                            TextTtsGestureMode.PICK_POSITION -> {
                                Text(
                                    text = "点击文本中的任意位置开始朗读",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { exitTtsGestureMode() }) {
                                    Text("取消")
                                }
                            }

                            TextTtsGestureMode.NONE -> Unit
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
