package com.wmobile.agent.tts

data class TtsChunk(
    val text: String,
    val start: Int,
    val end: Int,
)

/**
 * 纯 Kotlin 文本分块器：按标点/换行优先切分，保留原文字符绝对偏移。
 * 所有偏移均使用原字符串的 UTF-16 下标。
 */
object TtsTextChunker {
    private const val PRIMARY_BREAKS = "。！？!?；;.\n"
    private const val SECONDARY_BREAKS = "，,、：: \t\r"

    fun split(
        text: String,
        startOffset: Int = 0,
        endOffset: Int = text.length,
        maxChars: Int = 120,
    ): List<TtsChunk> {
        if (text.isEmpty()) return emptyList()
        val limit = maxChars.coerceAtLeast(2)
        val rangeStart = startOffset.coerceIn(0, text.length)
        val rangeEnd = endOffset.coerceIn(0, text.length)
        if (rangeStart >= rangeEnd) return emptyList()
        if (rangeStart > 0 && text[rangeStart].isLowSurrogate() && text[rangeStart - 1].isHighSurrogate()) {
            return split(text, rangeStart + 1, rangeEnd, maxChars)
        }
        if (rangeEnd < text.length &&
            text[rangeEnd - 1].isHighSurrogate() && text[rangeEnd].isLowSurrogate()
        ) {
            return split(text, rangeStart, rangeEnd - 1, maxChars)
        }

        val chunks = ArrayList<TtsChunk>()
        var cursor = rangeStart
        while (cursor < rangeEnd) {
            // 跳过块首空白
            var chunkStart = cursor
            while (chunkStart < rangeEnd && text[chunkStart].isWhitespace()) {
                chunkStart++
            }
            if (chunkStart >= rangeEnd) break

            var splitAt: Int
            if (rangeEnd - chunkStart <= limit) {
                splitAt = rangeEnd
            } else {
                val maxEnd = safeEnd(text, chunkStart, minOf(chunkStart + limit, rangeEnd), rangeEnd)
                if (maxEnd >= rangeEnd) {
                    splitAt = rangeEnd
                } else {
                    splitAt = findBreakPoint(text, chunkStart, maxEnd)
                }
            }
            var chunkEnd = splitAt
            while (chunkEnd > chunkStart && text[chunkEnd - 1].isWhitespace()) {
                chunkEnd--
            }
            if (chunkEnd > chunkStart) {
                chunks.add(
                    TtsChunk(
                        text = text.substring(chunkStart, chunkEnd),
                        start = chunkStart,
                        end = chunkEnd,
                    ),
                )
            }
            if (splitAt <= cursor) {
                // 兜底，保证游标严格前进
                splitAt = safeEnd(text, cursor, cursor + 1, rangeEnd).coerceAtLeast(cursor + 1)
            }
            cursor = splitAt.coerceAtMost(rangeEnd)
        }
        return chunks
    }

    private fun safeEnd(text: String, chunkStart: Int, candidate: Int, rangeEnd: Int): Int {
        var end = candidate.coerceIn(chunkStart + 1, rangeEnd)
        if (end < rangeEnd && end > chunkStart + 1 &&
            text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()
        ) {
            end -= 1
        }
        return end
    }

    private fun findBreakPoint(text: String, start: Int, maxEnd: Int): Int {
        // 优先在句末标点/换行后切分
        for (i in maxEnd - 1 downTo start) {
            if (text[i] in PRIMARY_BREAKS) {
                return i + 1
            }
        }
        // 其次在逗号/空白处切分
        for (i in maxEnd - 1 downTo start) {
            if (text[i] in SECONDARY_BREAKS || text[i].isWhitespace()) {
                return i + 1
            }
        }
        // 超长且无标点：安全硬切（不截断 UTF-16 代理对）
        return maxEnd
    }
}

/**
 * 轻量 Markdown -> 可朗读纯文本转换，纯函数便于单测。
 */
object TtsTextFormatter {
    private val codeBlockRegex = Regex("```[\\s\\S]*?```")
    private val imageRegex = Regex("!\\[([^\\]]*)\\]\\([^)]*\\)")
    private val linkRegex = Regex("\\[([^\\]]*)\\]\\([^)]*\\)")
    private val htmlTagRegex = Regex("<[^>]+>")
    private val headingRegex = Regex("^\\s{0,3}#{1,6}\\s*", RegexOption.MULTILINE)
    private val quoteRegex = Regex("^\\s{0,3}>\\s?", RegexOption.MULTILINE)
    private val listRegex = Regex("^\\s*(?:[-*+]|\\d+[.)])\\s+", RegexOption.MULTILINE)
    private val horizontalRuleRegex = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$", RegexOption.MULTILINE)
    private val tableSeparatorRegex = Regex("^\\s*\\|?(?:\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?\\s*$", RegexOption.MULTILINE)
    private val strongRegex = Regex("(\\*\\*|__)(.+?)\\1")
    private val strikeRegex = Regex("~~(.+?)~~")
    private val inlineCodeRegex = Regex("`([^`]*)`")

    fun markdownToSpeech(text: String): String {
        if (text.isBlank()) return ""
        var s = text.replace("\r\n", "\n").replace('\r', '\n')
        s = codeBlockRegex.replace(s, "\n代码块\n")
        s = imageRegex.replace(s) { it.groupValues[1] }
        s = linkRegex.replace(s) { it.groupValues[1] }
        s = htmlTagRegex.replace(s, " ")
        s = tableSeparatorRegex.replace(s, "\n")
        s = headingRegex.replace(s, "")
        s = quoteRegex.replace(s, "")
        s = listRegex.replace(s, "")
        s = horizontalRuleRegex.replace(s, "\n")
        s = inlineCodeRegex.replace(s) { it.groupValues[1] }
        s = strongRegex.replace(s) { it.groupValues[2] }
        s = strikeRegex.replace(s) { it.groupValues[1] }
        // 去掉剩余的强调符号和表格竖线
        s = s.replace("**", "").replace("__", "").replace("~~", "")
        s = s.replace(Regex("(?<!\\w)[*_](?=\\S)|(?<=\\S)[*_](?!\\w)"), "")
        s = s.replace('|', ' ')
        // 压缩空白：行内多余空格压缩，保留换行作为分句
        s = s.lines().joinToString("\n") { line ->
            line.replace(Regex("[ \\t\\u00A0]+"), " ").trim()
        }
        s = s.replace(Regex("\\n{2,}"), "\n")
        return s.trim()
    }
}
