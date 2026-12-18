package com.wmobile.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.halilibo.richtext.markdown.Markdown
import com.halilibo.richtext.ui.BasicRichText
import com.halilibo.richtext.ui.CodeBlockStyle
import com.halilibo.richtext.ui.RichTextStyle
import com.halilibo.richtext.ui.RichTextThemeProvider
import com.halilibo.richtext.ui.string.RichTextStringStyle

@Composable
fun <T> DropdownSelector(
    label: String,
    selectedText: String,
    options: List<T>,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    emptyText: String = "暂无可选项",
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            shape = RoundedCornerShape(4.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = 12.dp,
                vertical = 8.dp,
            ),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = selectedText.ifBlank { "请选择" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(imageVector = Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            if (options.isEmpty()) {
                DropdownMenuItem(
                    text = { Text(emptyText) },
                    onClick = {},
                    enabled = false,
                )
            } else {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = optionLabel(option),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 280.dp),
                            )
                        },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

private val LocalMarkdownTextStyle = staticCompositionLocalOf { TextStyle.Default }

val LocalMarkdownLinkHandler = compositionLocalOf<((String) -> Unit)?> { null }

@Composable
fun MarkdownText(
    content: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val linkHandler = LocalMarkdownLinkHandler.current
    val baseStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.Unspecified)
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant
    val codeTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    RichTextThemeProvider(
        textStyleProvider = { LocalMarkdownTextStyle.current },
        textStyleBackProvider = { newStyle, childContent ->
            CompositionLocalProvider(LocalMarkdownTextStyle provides newStyle) {
                childContent()
            }
        },
        contentColorProvider = { color },
    ) {
        CompositionLocalProvider(LocalMarkdownTextStyle provides baseStyle) {
            SelectionContainer {
                Column(
                    modifier = modifier,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val blocks = remember(content) { parseMarkdownBlocks(content) }
                    blocks.forEach { block ->
                        when (block) {
                            is MarkdownBlock.Text -> {
                                if (block.content.isNotBlank()) {
                                    BasicRichText(
                                        style = RichTextStyle(
                                            codeBlockStyle = CodeBlockStyle(
                                                textStyle = TextStyle(
                                                    fontFamily = FontFamily.Monospace,
                                                    color = codeTextColor,
                                                    fontSize = 13.sp,
                                                ),
                                                modifier = Modifier.background(
                                                    color = codeBackground,
                                                    shape = RoundedCornerShape(6.dp),
                                                ),
                                                padding = 10.sp,
                                            ),
                                            stringStyle = RichTextStringStyle(
                                                codeStyle = androidx.compose.ui.text.SpanStyle(
                                                    fontFamily = FontFamily.Monospace,
                                                    background = codeBackground,
                                                ),
                                            ),
                                        ),
                                    ) {
                                        Markdown(
                                            content = block.content,
                                            onLinkClicked = linkHandler?.let { handler -> { url -> handler(url) } },
                                        )
                                    }
                                }
                            }
                            is MarkdownBlock.Table -> MarkdownTableBlock(block)
                        }
                    }
                }
            }
        }
    }
}
