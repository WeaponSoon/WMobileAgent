package com.wmobile.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal sealed interface MarkdownBlock {
    data class Text(val content: String) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
}

internal fun parseMarkdownBlocks(content: String): List<MarkdownBlock> {
    val lines = content.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<MarkdownBlock>()
    val textLines = mutableListOf<String>()
    var inFence = false
    var index = 0

    fun flushText() {
        if (textLines.isNotEmpty()) {
            blocks += MarkdownBlock.Text(textLines.joinToString("\n"))
            textLines.clear()
        }
    }

    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            textLines += line
            inFence = !inFence
            index++
            continue
        }
        if (!inFence && index + 1 < lines.size) {
            val headers = splitTableRow(line)
            val delimiters = splitTableRow(lines[index + 1])
            if (headers.size >= 2 && delimiters.size == headers.size && isTableDelimiter(delimiters)) {
                flushText()
                val rows = mutableListOf<List<String>>()
                index += 2
                while (index < lines.size && lines[index].isNotBlank()) {
                    val cells = splitTableRow(lines[index])
                    if (cells.size != headers.size) break
                    rows += cells
                    index++
                }
                blocks += MarkdownBlock.Table(headers, rows)
                continue
            }
        }
        textLines += line
        index++
    }
    flushText()
    return blocks
}

private fun isTableDelimiter(cells: List<String>): Boolean = cells.all { cell ->
    cell.trim().matches(Regex("^:?-{3,}:?$"))
}

private fun splitTableRow(line: String): List<String> {
    val trimmed = line.trim()
    if (trimmed.isEmpty() || '|' !in trimmed) return emptyList()
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var inCode = false
    var index = 0
    while (index < trimmed.length) {
        when (val char = trimmed[index]) {
            '\\' -> {
                if (index + 1 < trimmed.length && trimmed[index + 1] == '|') {
                    current.append('|')
                    index++
                } else {
                    current.append(char)
                }
            }
            '`' -> {
                inCode = !inCode
                current.append(char)
            }
            '|' -> {
                if (inCode) {
                    current.append(char)
                } else {
                    cells += current.toString().trim()
                    current.clear()
                }
            }
            else -> current.append(char)
        }
        index++
    }
    cells += current.toString().trim()
    if (cells.firstOrNull()?.isEmpty() == true) cells.removeAt(0)
    if (cells.lastOrNull()?.isEmpty() == true) cells.removeAt(cells.lastIndex)
    return cells
}

private fun markdownWeight(text: String): Int = text.fold(0) { total, char ->
    total + if (char.code in 0x2E80..0x9FFF || char.code in 0xFF00..0xFFEF) 2 else 1
}

@Composable
internal fun MarkdownTableBlock(table: MarkdownBlock.Table) {
    val density = LocalDensity.current
    var tableWidth by remember(table.headers) { mutableStateOf(0.dp) }
    val preferredWidths = table.headers.indices.map { column ->
        val maxLength = (listOf(table.headers[column]) + table.rows.map { it[column] })
            .maxOf { markdownWeight(it) }
        when {
            maxLength <= 8 -> 96.dp
            maxLength <= 16 -> 128.dp
            maxLength <= 32 -> 176.dp
            maxLength <= 64 -> 240.dp
            else -> 280.dp
        }
    }
    val preferredWidth = preferredWidths.fold(0.dp) { total, width -> total + width }
    val horizontal = table.headers.size > 3 || (tableWidth > 0.dp && preferredWidth > tableWidth)
    val rowWidth = if (horizontal) preferredWidth else tableWidth
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coordinates ->
                tableWidth = with(density) { coordinates.size.width.toDp() }
            },
    ) {
        Column(modifier = if (horizontal) Modifier.horizontalScroll(rememberScrollState()) else Modifier) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)) {
                MarkdownTableRow(
                    cells = table.headers,
                    horizontal = horizontal,
                    tableWidth = rowWidth,
                    preferredWidths = preferredWidths,
                    header = true,
                )
            }
            table.rows.forEachIndexed { index, row ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Surface(
                    color = if (index % 2 == 0) {
                        MaterialTheme.colorScheme.surface
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                ) {
                    MarkdownTableRow(
                        cells = row,
                        horizontal = horizontal,
                        tableWidth = rowWidth,
                        preferredWidths = preferredWidths,
                        header = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownTableRow(
    cells: List<String>,
    horizontal: Boolean,
    tableWidth: Dp,
    preferredWidths: List<Dp>,
    header: Boolean,
) {
    val widths = cells.indices.map { index ->
        when {
            horizontal -> preferredWidths[index]
            cells.size == 2 && index == 0 -> tableWidth * 0.34f
            cells.size == 2 -> tableWidth * 0.66f
            else -> tableWidth / cells.size
        }
    }
    val dividerColor = MaterialTheme.colorScheme.outlineVariant
    val contentWidth = widths.fold(0.dp) { total, width -> total + width }
    Box(
        modifier = if (horizontal) {
            Modifier.width(contentWidth)
        } else {
            Modifier.fillMaxWidth()
        },
    ) {
        Row {
            cells.forEachIndexed { index, cell ->
                MarkdownText(
                    content = if (header && cell.isNotBlank()) "**$cell**" else cell,
                    modifier = Modifier
                        .width(widths[index])
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Canvas(modifier = Modifier.matchParentSize()) {
            var x = 0f
            widths.dropLast(1).forEach { width ->
                x += width.toPx()
                drawLine(
                    color = dividerColor,
                    start = Offset(x, 0f),
                    end = Offset(x, size.height),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        }
    }
}
