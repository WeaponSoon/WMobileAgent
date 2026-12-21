package com.wmobile.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text as CommonText
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import androidx.compose.ui.graphics.takeOrElse

private val markdownParser: Parser = Parser.builder()
    .extensions(
        listOf(
            TablesExtension.create(),
            StrikethroughExtension.create(),
            AutolinkExtension.create(),
        ),
    )
    .build()

@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    onLinkClick: (String) -> Unit = {},
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
    selectable: Boolean = true,
) {
    val document = remember(markdown) { markdownParser.parse(markdown) }
    val colors = MarkdownColors(
        text = color.takeOrElse { style.color.takeOrElse { MaterialTheme.colorScheme.onSurface } },
        muted = MaterialTheme.colorScheme.onSurfaceVariant,
        link = MaterialTheme.colorScheme.primary,
        codeBackground = MaterialTheme.colorScheme.surfaceContainerHigh,
        quoteBar = MaterialTheme.colorScheme.outlineVariant,
        tableHeader = MaterialTheme.colorScheme.surfaceContainerHigh,
        tableBorder = MaterialTheme.colorScheme.outlineVariant,
    )
    val content: @Composable () -> Unit = {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RenderChildren(document, style, colors, onLinkClick)
        }
    }
    if (selectable) {
        SelectionContainer { content() }
    } else {
        content()
    }
}

private data class MarkdownColors(
    val text: Color,
    val muted: Color,
    val link: Color,
    val codeBackground: Color,
    val quoteBar: Color,
    val tableHeader: Color,
    val tableBorder: Color,
)

@Composable
private fun RenderChildren(
    parent: Node,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    var child = parent.firstChild
    while (child != null) {
        RenderBlock(child, style, colors, onLinkClick)
        child = child.next
    }
}

@Composable
private fun RenderBlock(
    node: Node,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    when (node) {
        is Heading -> {
            val headingStyle = when (node.level) {
                1 -> style.copy(fontSize = 22.sp, lineHeight = 28.sp)
                2 -> style.copy(fontSize = 19.sp, lineHeight = 25.sp)
                3 -> style.copy(fontSize = 17.sp, lineHeight = 23.sp)
                4 -> style.copy(fontSize = 15.sp, lineHeight = 21.sp)
                else -> style.copy(fontSize = 14.sp, lineHeight = 20.sp)
            }.copy(fontWeight = FontWeight.SemiBold, color = colors.text)
            InlineText(
                parent = node,
                style = headingStyle,
                colors = colors,
                onLinkClick = onLinkClick,
            )
        }
        is Paragraph -> {
            InlineText(parent = node, style = style.copy(color = colors.text), colors = colors, onLinkClick = onLinkClick)
        }
        is FencedCodeBlock -> {
            CodeBlock(node.literal.trimEnd('\n'))
        }
        is IndentedCodeBlock -> {
            CodeBlock(node.literal.trimEnd('\n'))
        }
        is BlockQuote -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(colors.quoteBar),
                )
                Spacer(Modifier.width(8.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    RenderChildren(
                        parent = node,
                        style = style.copy(color = colors.muted),
                        colors = colors.copy(text = colors.muted),
                        onLinkClick = onLinkClick,
                    )
                }
            }
        }
        is BulletList -> {
            RenderList(node, ordered = false, style = style, colors = colors, onLinkClick = onLinkClick)
        }
        is OrderedList -> {
            RenderList(node, ordered = true, style = style, colors = colors, onLinkClick = onLinkClick)
        }
        is ThematicBreak -> {
            HorizontalDivider(color = colors.tableBorder, modifier = Modifier.padding(vertical = 4.dp))
        }
        is HtmlBlock -> {
            Text(
                node.literal.trim(),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    color = colors.muted,
                ),
            )
        }
        is TableBlock -> {
            RenderTable(node, style, colors, onLinkClick)
        }
        else -> {
            // 未知块类型：递归渲染其子节点或作为纯文本显示
            if (node.firstChild != null) {
                RenderChildren(node, style, colors, onLinkClick)
            } else if (node is CommonText) {
                Text(node.literal, style = style.copy(color = colors.text))
            }
        }
    }
}

@Composable
private fun RenderList(
    list: Node,
    ordered: Boolean,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    val startNumber = (list as? OrderedList)?.markerStartNumber ?: (list as? OrderedList)?.startNumber ?: 1
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var index = 0
        var item = list.firstChild
        while (item != null) {
            if (item is ListItem) {
                index++
                val marker = if (ordered) "${startNumber + index - 1}. " else "• "
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        marker,
                        style = style.copy(color = colors.muted, fontWeight = FontWeight.Medium),
                        modifier = Modifier.width(if (ordered) 26.dp else 16.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        RenderChildren(item, style, colors, onLinkClick)
                    }
                }
            }
            item = item.next
        }
    }
}

@Composable
private fun RenderTable(
    table: TableBlock,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    val rows = remember(table) {
        val list = ArrayList<TableRow>()
        fun collect(node: Node) {
            var child = node.firstChild
            while (child != null) {
                if (child is TableRow) {
                    list.add(child)
                } else {
                    collect(child)
                }
                child = child.next
            }
        }
        collect(table)
        list
    }
    val rowCells = remember(rows) {
        rows.map { row ->
            val cells = ArrayList<TableCell>()
            var cellNode = row.firstChild
            while (cellNode != null) {
                if (cellNode is TableCell) cells.add(cellNode)
                cellNode = cellNode.next
            }
            cells
        }
    }
    val columnCount = remember(rowCells) { rowCells.maxOfOrNull { it.size } ?: 0 }
    if (columnCount <= 0) return
    // 依据各列最长文本估算列宽权重，避免 "#" 等短列占据与长文本列相同的宽度
    val columnWeights = remember(rowCells, columnCount) {
        val maxLens = IntArray(columnCount)
        rowCells.forEach { cells ->
            cells.forEachIndexed { index, cell ->
                if (index < columnCount) {
                    val len = plainTextLength(cell)
                    if (len > maxLens[index]) maxLens[index] = len
                }
            }
        }
        maxLens.map { len -> len.coerceIn(4, 32).toFloat() }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        rowCells.forEachIndexed { rowIndex, cells ->
            // 使用 IntrinsicSize.Min + fillMaxHeight 让同一行所有单元格保持相同高度，避免边框错位
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                for (column in 0 until columnCount) {
                    val cell = cells.getOrNull(column)
                    val isHeader = rowIndex == 0 || cell?.isHeader == true
                    val weight = columnWeights.getOrElse(column) { 1f }
                    Surface(
                        color = if (isHeader) colors.tableHeader else Color.Transparent,
                        border = androidx.compose.foundation.BorderStroke(0.5.dp, colors.tableBorder),
                        modifier = Modifier
                            .weight(weight)
                            .fillMaxHeight()
                            .testTag("md-table-cell-$rowIndex-$column"),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            contentAlignment = Alignment.TopStart,
                        ) {
                            if (cell != null) {
                                InlineText(
                                    parent = cell,
                                    style = style.copy(
                                        fontSize = 12.5.sp,
                                        lineHeight = 18.sp,
                                        fontWeight = if (isHeader) FontWeight.SemiBold else FontWeight.Normal,
                                        color = colors.text,
                                    ),
                                    colors = colors,
                                    onLinkClick = onLinkClick,
                                )
                            } else {
                                Spacer(Modifier.height(14.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun plainTextLength(node: Node): Int {
    var length = when (node) {
        is CommonText -> node.literal.length
        is Code -> node.literal.length
        is SoftLineBreak, is HardLineBreak -> 1
        else -> 0
    }
    var child = node.firstChild
    while (child != null) {
        length += plainTextLength(child)
        child = child.next
    }
    return length
}

@Composable
private fun InlineText(
    parent: Node,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    val annotated = remember(parent, colors, style) {
        buildInlineAnnotated(parent, style, colors, onLinkClick)
    }
    var layout by remember { androidx.compose.runtime.mutableStateOf<TextLayoutResult?>(null) }
    val links = remember(annotated) { annotated.getStringAnnotations("link", 0, annotated.length) }
    val handleTap: (androidx.compose.ui.geometry.Offset) -> Unit = { position ->
        val layoutResult = layout
        if (layoutResult != null) {
            val offset = layoutResult.getOffsetForPosition(position)
            val link = links.firstOrNull { offset in it.start until it.end }
            if (link != null) onLinkClick(link.item)
        }
    }
    BasicText(
        text = annotated,
        style = style,
        onTextLayout = { layout = it },
        modifier = Modifier.pointerInput(links) {
            if (links.isNotEmpty()) {
                detectTapGestures(onTap = handleTap)
            }
        },
    )
}

private fun buildInlineAnnotated(
    parent: Node,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
): AnnotatedString {
    return buildAnnotatedString {
        appendInlineChildren(parent, style, colors, onLinkClick)
    }
}

private fun AnnotatedString.Builder.appendInlineChildren(
    parent: Node,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    var child = parent.firstChild
    while (child != null) {
        appendInlineNode(child, style, colors, onLinkClick)
        child = child.next
    }
}

private fun AnnotatedString.Builder.appendInlineNode(
    node: Node,
    style: TextStyle,
    colors: MarkdownColors,
    onLinkClick: (String) -> Unit,
) {
    when (node) {
        is CommonText -> append(node.literal)
        is SoftLineBreak -> append('\n')
        is HardLineBreak -> append('\n')
        is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
            appendInlineChildren(node, style, colors, onLinkClick)
        }
        is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
            appendInlineChildren(node, style, colors, onLinkClick)
        }
        is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
            appendInlineChildren(node, style, colors, onLinkClick)
        }
        is Code -> withStyle(
            SpanStyle(
                fontFamily = FontFamily.Monospace,
                background = colors.codeBackground,
                fontSize = (style.fontSize.value * 0.9f).sp,
            ),
        ) { append(node.literal) }
        is Link -> {
            val destination = node.destination
            val start = length
            withStyle(SpanStyle(color = colors.link, textDecoration = TextDecoration.Underline)) {
                if (node.firstChild != null) {
                    appendInlineChildren(node, style, colors, onLinkClick)
                } else {
                    append(destination)
                }
            }
            addStringAnnotation("link", destination, start, length)
        }
        is Image -> {
            val label = node.title?.takeIf { it.isNotBlank() } ?: node.destination
            val start = length
            withStyle(SpanStyle(color = colors.link, textDecoration = TextDecoration.Underline)) {
                append("[图片: $label]")
            }
            addStringAnnotation("link", node.destination, start, length)
        }
        is HtmlInline -> append(node.literal)
        else -> {
            if (node.firstChild != null) {
                appendInlineChildren(node, style, colors, onLinkClick)
            }
        }
    }
}
