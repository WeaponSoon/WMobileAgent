package com.wmobile.agent.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wmobile.agent.preview.CodeLanguage
import com.wmobile.agent.preview.CodeSyntaxHighlighter
import com.wmobile.agent.preview.PreviewDescriptor
import com.wmobile.agent.preview.PreviewKind
import com.wmobile.agent.preview.SyntaxToken
import com.wmobile.agent.preview.SyntaxTokenType
import com.wmobile.agent.preview.TextPreviewPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TextPreviewPane(
    descriptor: PreviewDescriptor,
    content: String,
    modifier: Modifier = Modifier,
) {
    val excerpt = remember(content) { TextPreviewPolicy.excerpt(content) }
    Column(modifier = modifier) {
        if (excerpt.truncated) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "内容较大，仅预览前 ${excerpt.text.length} 字符（共 ${excerpt.totalChars} 字符）；" +
                        "完整内容可在阅读/编辑模式查看。",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        if (excerpt.text.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "（空文件）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            when (descriptor.kind) {
                PreviewKind.MARKDOWN -> {
                    MarkdownPreview(
                        text = excerpt.text,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }

                PreviewKind.CODE -> {
                    val language = descriptor.language
                    if (language == null) {
                        PlainPreview(
                            text = excerpt.text,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    } else {
                        CodePreview(
                            text = excerpt.text,
                            language = language,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    }
                }

                PreviewKind.PLAIN -> {
                    PlainPreview(
                        text = excerpt.text,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownPreview(text: String, modifier: Modifier = Modifier) {
    val scrollState = rememberScrollState()
    Column(modifier = modifier.verticalScroll(scrollState)) {
        MarkdownText(
            content = text,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        )
    }
}

@Composable
private fun PlainPreview(text: String, modifier: Modifier = Modifier) {
    SelectionContainer(modifier = modifier) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onBackground,
            ),
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        )
    }
}

@Composable
private fun CodePreview(
    text: String,
    language: CodeLanguage,
    modifier: Modifier = Modifier,
) {
    val tokens by produceState<List<SyntaxToken>?>(initialValue = null, text, language) {
        value = withContext(Dispatchers.Default) {
            CodeSyntaxHighlighter.highlight(text, language)
        }
    }
    val loadedTokens = tokens
    if (loadedTokens == null) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = "正在加载代码高亮…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val palette = remember(isDark) { SyntaxPalette.forDark(isDark) }
    val annotated = remember(text, loadedTokens, palette) {
        buildAnnotatedString {
            append(text)
            loadedTokens.forEach { token ->
                val start = token.start.coerceIn(0, text.length)
                val end = token.end.coerceIn(start, text.length)
                if (end > start) {
                    addStyle(
                        style = SpanStyle(
                            color = palette.colorFor(token.type),
                            fontStyle = if (token.type == SyntaxTokenType.COMMENT) {
                                FontStyle.Italic
                            } else {
                                FontStyle.Normal
                            },
                        ),
                        start = start,
                        end = end,
                    )
                }
            }
        }
    }
    val codeStyle = MaterialTheme.typography.bodySmall.copy(
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = MaterialTheme.colorScheme.onBackground,
    )
    val lineNumberStyle = codeStyle.copy(
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.End,
    )
    val lineNumbers = remember(text) {
        val lineCount = text.count { it == '\n' } + 1
        (1..lineCount).joinToString("\n")
    }
    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(verticalScroll)
            .padding(vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                text = lineNumbers,
                style = lineNumberStyle,
                softWrap = false,
                modifier = Modifier.padding(start = 12.dp, end = 10.dp),
            )
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(horizontalScroll),
                ) {
                    Text(
                        text = annotated,
                        style = codeStyle,
                        softWrap = false,
                        modifier = Modifier.padding(end = 16.dp),
                    )
                }
            }
        }
    }
}

private data class SyntaxPalette(
    val keyword: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
    val annotation: Color,
) {
    fun colorFor(type: SyntaxTokenType): Color = when (type) {
        SyntaxTokenType.KEYWORD -> keyword
        SyntaxTokenType.STRING -> string
        SyntaxTokenType.COMMENT -> comment
        SyntaxTokenType.NUMBER -> number
        SyntaxTokenType.ANNOTATION -> annotation
    }

    companion object {
        fun forDark(dark: Boolean): SyntaxPalette = if (dark) {
            SyntaxPalette(
                keyword = Color(0xFF82AAFF),
                string = Color(0xFFC3E88D),
                comment = Color(0xFF8B98A5),
                number = Color(0xFFF78C6C),
                annotation = Color(0xFFC792EA),
            )
        } else {
            SyntaxPalette(
                keyword = Color(0xFF005CC5),
                string = Color(0xFF22863A),
                comment = Color(0xFF6A737D),
                number = Color(0xFFB35900),
                annotation = Color(0xFF6F42C1),
            )
        }
    }
}
