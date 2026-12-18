package com.wmobile.agent.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import kotlin.math.max
import kotlin.math.min

internal data class ImagePreviewKey(
    val messageKey: String,
    val attachmentIndex: Int,
)

internal data class ImagePreviewItem(
    val key: ImagePreviewKey,
    val attachment: Attachment,
)

internal fun buildImagePreviewItems(messages: List<Message>): List<ImagePreviewItem> {
    return buildList {
        messages.forEach { message ->
            val key = messageKey(message)
            message.attachments.forEachIndexed { index, attachment ->
                if (attachment.kind == AttachmentKind.IMAGE) {
                    add(ImagePreviewItem(ImagePreviewKey(key, index), attachment))
                }
            }
        }
    }
}

@Composable
internal fun ImagePreviewDialog(
    items: List<ImagePreviewItem>,
    initialKey: ImagePreviewKey,
    onDismiss: () -> Unit,
) {
    if (items.isEmpty()) {
        val dismiss by rememberUpdatedState(onDismiss)
        LaunchedEffect(Unit) { dismiss() }
        return
    }

    val initialIndex = remember {
        items.indexOfFirst { it.key == initialKey }.takeIf { it >= 0 } ?: 0
    }
    val pagerState = rememberPagerState(initialPage = initialIndex) { items.size }
    var activeKey by remember { mutableStateOf(items.getOrNull(initialIndex)?.key ?: initialKey) }
    var zoomedItemKey by remember { mutableStateOf<ImagePreviewKey?>(null) }
    val latestItems = rememberUpdatedState(items)

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val item = latestItems.value.getOrNull(page) ?: return@collect
            activeKey = item.key
        }
    }

    LaunchedEffect(items) {
        if (items.isEmpty() || pagerState.isScrollInProgress) return@LaunchedEffect
        val targetIndex = items.indexOfFirst { it.key == activeKey }
        if (targetIndex >= 0) {
            if (pagerState.currentPage != targetIndex) {
                pagerState.scrollToPage(targetIndex)
            }
        } else {
            val fallbackIndex = pagerState.currentPage.coerceIn(0, items.lastIndex)
            activeKey = items[fallbackIndex].key
        }
    }

    val displayedPage = pagerState.currentPage.coerceIn(0, items.lastIndex)
    val displayedItem = items[displayedPage]
    val pagerScrollEnabled = zoomedItemKey != displayedItem.key

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f)),
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = pagerScrollEnabled,
                key = { page -> "${items[page].key.messageKey}:${items[page].key.attachmentIndex}" },
            ) { page ->
                val item = items.getOrNull(page) ?: return@HorizontalPager
                key(item.key) {
                    ZoomableImagePage(
                        item = item,
                        isCurrent = pagerState.currentPage == page,
                        onDismiss = onDismiss,
                        onZoomChanged = { zoomed ->
                            zoomedItemKey = when {
                                zoomed -> item.key
                                zoomedItemKey == item.key -> null
                                else -> zoomedItemKey
                            }
                        },
                    )
                }
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .statusBarsPadding()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "关闭图片预览",
                        tint = Color.White,
                    )
                }
                Text(
                    text = displayedItem.attachment.displayName.ifBlank { "图片" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                )
                Text(
                    text = "${displayedPage + 1} / ${items.size}",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                    modifier = Modifier.padding(end = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun ZoomableImagePage(
    item: ImagePreviewItem,
    isCurrent: Boolean,
    onDismiss: () -> Unit,
    onZoomChanged: (Boolean) -> Unit,
) {
    var scale by remember(item.key) { mutableStateOf(1f) }
    var offset by remember(item.key) { mutableStateOf(Offset.Zero) }
    var pageSize by remember(item.key) { mutableStateOf(IntSize.Zero) }
    val painter = rememberAsyncImagePainter(model = attachmentModel(item.attachment))
    val painterState = painter.state
    val intrinsicSize = (painterState as? AsyncImagePainter.State.Success)
        ?.painter
        ?.intrinsicSize
        ?: Size.Unspecified
    val displaySize = remember(painterState, pageSize, intrinsicSize) {
        if (painterState is AsyncImagePainter.State.Success &&
            pageSize.width > 0 &&
            pageSize.height > 0
        ) {
            if (intrinsicSize.width.isFinite() &&
                intrinsicSize.height.isFinite() &&
                intrinsicSize.width > 0f &&
                intrinsicSize.height > 0f
            ) {
                val fit = min(
                    pageSize.width / intrinsicSize.width,
                    pageSize.height / intrinsicSize.height,
                )
                Size(intrinsicSize.width * fit, intrinsicSize.height * fit)
            } else {
                Size(pageSize.width.toFloat(), pageSize.height.toFloat())
            }
        } else {
            Size.Zero
        }
    }

    val dismissState = rememberUpdatedState(onDismiss)
    val zoomChangedState = rememberUpdatedState(onZoomChanged)

    LaunchedEffect(isCurrent) {
        if (!isCurrent && (scale != 1f || offset != Offset.Zero)) {
            scale = 1f
            offset = Offset.Zero
            zoomChangedState.value(false)
        }
    }

    LaunchedEffect(scale, isCurrent) {
        if (isCurrent) {
            zoomChangedState.value(scale > 1f)
        }
    }

    LaunchedEffect(displaySize, pageSize) {
        offset = if (scale > 1f) {
            clampImageOffset(offset, scale, displaySize, pageSize)
        } else {
            Offset.Zero
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { pageSize = it }
            .pointerInput(item.key, displaySize) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    val downPosition = firstDown.position
                    var dragged = false
                    var multiTouch = false
                    var accumulatedMovement = 0f
                    var lastPointerCount = 1

                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val pointerCount = pressed.size

                        if (pointerCount == 0) {
                            if (!dragged && !multiTouch) {
                                val tapPosition = event.changes
                                    .firstOrNull { !it.pressed }
                                    ?.position
                                    ?: downPosition
                                if (!isInsideImage(
                                        point = tapPosition,
                                        viewportSize = pageSize,
                                        displaySize = displaySize,
                                        scale = scale,
                                        offset = offset,
                                    )
                                ) {
                                    dismissState.value()
                                }
                            }
                            break
                        }

                        if (pointerCount >= 2) {
                            multiTouch = true
                        }

                        event.changes.forEach { change ->
                            if (change.pressed) {
                                accumulatedMovement +=
                                    (change.position - change.previousPosition).getDistance()
                            }
                        }
                        if (accumulatedMovement > viewConfiguration.touchSlop) {
                            dragged = true
                        }

                        val handling = pointerCount >= 2 ||
                            scale > 1f ||
                            multiTouch
                        if (handling) {
                            if (pointerCount != lastPointerCount) {
                                lastPointerCount = pointerCount
                                event.changes.forEach { it.consume() }
                                continue
                            }

                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val oldScale = scale
                            val newScale = if (pointerCount >= 2) {
                                (oldScale * zoomChange).coerceIn(MIN_SCALE, MAX_SCALE)
                            } else {
                                oldScale
                            }
                            val centroid = event.calculateCentroid(true)
                            val pageCenter = Offset(
                                pageSize.width / 2f,
                                pageSize.height / 2f,
                            )
                            val currentCentroid = centroid - pageCenter
                            val previousCentroid = currentCentroid - panChange
                            val newOffset = if (oldScale > 0f) {
                                currentCentroid -
                                    (previousCentroid - offset) * (newScale / oldScale)
                            } else {
                                offset
                            }

                            if (newScale <= 1f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = newScale
                                offset = clampImageOffset(
                                    offset = newOffset,
                                    scale = newScale,
                                    displaySize = displaySize,
                                    viewportSize = pageSize,
                                )
                            }
                            event.changes.forEach { it.consume() }
                        }
                        lastPointerCount = pointerCount
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painter,
            contentDescription = item.attachment.displayName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
        when (painterState) {
            is AsyncImagePainter.State.Error -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.BrokenImage,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = "图片加载失败",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                    )
                    Text(
                        text = item.attachment.displayName,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.7f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                }
            }

            is AsyncImagePainter.State.Loading, is AsyncImagePainter.State.Empty -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(32.dp),
                    strokeWidth = 2.dp,
                    color = Color.White,
                )
            }

            is AsyncImagePainter.State.Success -> Unit
        }
    }
}

private fun clampImageOffset(
    offset: Offset,
    scale: Float,
    displaySize: Size,
    viewportSize: IntSize,
): Offset {
    if (scale <= 1f ||
        displaySize.width <= 0f ||
        displaySize.height <= 0f ||
        viewportSize.width <= 0 ||
        viewportSize.height <= 0
    ) {
        return Offset.Zero
    }
    val maxX = max(0f, (displaySize.width * scale - viewportSize.width) / 2f)
    val maxY = max(0f, (displaySize.height * scale - viewportSize.height) / 2f)
    return Offset(
        offset.x.coerceIn(-maxX, maxX),
        offset.y.coerceIn(-maxY, maxY),
    )
}

private fun isInsideImage(
    point: Offset,
    viewportSize: IntSize,
    displaySize: Size,
    scale: Float,
    offset: Offset,
): Boolean {
    if (displaySize.width <= 0f ||
        displaySize.height <= 0f ||
        viewportSize.width <= 0 ||
        viewportSize.height <= 0
    ) {
        return false
    }
    val centerX = viewportSize.width / 2f + offset.x
    val centerY = viewportSize.height / 2f + offset.y
    val halfWidth = displaySize.width * scale / 2f
    val halfHeight = displaySize.height * scale / 2f
    return point.x in (centerX - halfWidth)..(centerX + halfWidth) &&
        point.y in (centerY - halfHeight)..(centerY + halfHeight)
}

private const val MIN_SCALE = 1f
private const val MAX_SCALE = 4f
