package com.wmobile.agent.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsTextChunkerTest {

    @Test
    fun emptyOrInvalidRangeReturnsEmpty() {
        assertTrue(TtsTextChunker.split("你好世界", 0, 0).isEmpty())
        assertTrue(TtsTextChunker.split("你好世界", 3, 1).isEmpty())
        assertTrue(TtsTextChunker.split("", 0, 0).isEmpty())
        assertTrue(TtsTextChunker.split("你好世界", 2, 2).isEmpty())
    }

    @Test
    fun chunksKeepAbsoluteOffsetsAndTrimWhitespace() {
        val text = "  第一句。  第二句！ \n 第三句  "
        val chunks = TtsTextChunker.split(text, 0, text.length, maxChars = 8)
        assertTrue(chunks.size >= 3)
        for (chunk in chunks) {
            assertTrue(chunk.start < chunk.end)
            assertEquals(chunk.text, text.substring(chunk.start, chunk.end))
            assertEquals(chunk.text, chunk.text.trim())
            assertTrue(chunk.text.isNotBlank())
        }
        assertEquals("第一句。", chunks.first().text)
        assertEquals(text.indexOf("第一句"), chunks.first().start)
        assertEquals(text.indexOf("第一句") + "第一句。".length, chunks.first().end)
        assertEquals(text.trimEnd().length, chunks.last().end)
    }

    @Test
    fun prefersSentencePunctuationOverHardCut() {
        val text = "第一句很短。第二句也很短。第三句"
        val chunks = TtsTextChunker.split(text, 0, text.length, maxChars = 8)
        assertEquals(3, chunks.size)
        assertEquals("第一句很短。", chunks[0].text)
        assertEquals(0, chunks[0].start)
        assertEquals("第一句很短。".length, chunks[0].end)
        assertEquals("第二句也很短。", chunks[1].text)
        assertEquals(text.indexOf("第二句"), chunks[1].start)
        assertEquals(text.indexOf("第三句"), chunks[1].end)
        assertEquals("第三句", chunks[2].text)
        assertEquals(text.indexOf("第三句"), chunks[2].start)
        assertEquals(text.length, chunks[2].end)
    }

    @Test
    fun prefersSecondaryCommaOrWhitespace() {
        val commaText = "甲乙丙丁，戊己庚辛壬癸"
        val commaChunks = TtsTextChunker.split(commaText, 0, commaText.length, maxChars = 5)
        assertEquals("甲乙丙丁，", commaChunks[0].text)
        assertEquals(0, commaChunks[0].start)
        assertEquals(5, commaChunks[0].end)
        assertEquals("戊己庚辛壬", commaChunks[1].text)
        assertEquals(5, commaChunks[1].start)
        assertEquals(10, commaChunks[1].end)
        assertEquals("癸", commaChunks[2].text)

        val spaceText = "abc def ghi"
        val spaceChunks = TtsTextChunker.split(spaceText, 0, spaceText.length, maxChars = 5)
        assertEquals(listOf("abc", "def", "ghi"), spaceChunks.map { it.text })
        assertEquals(0, spaceChunks[0].start)
        assertEquals(3, spaceChunks[0].end)
        assertEquals(4, spaceChunks[1].start)
        assertEquals(7, spaceChunks[1].end)
        assertEquals(8, spaceChunks[2].start)
        assertEquals(11, spaceChunks[2].end)
    }

    @Test
    fun hardCutsLongTextWithoutPunctuation() {
        val text = "a".repeat(25) + "b".repeat(45)
        val chunks = TtsTextChunker.split(text, 0, text.length, maxChars = 20)
        assertEquals(4, chunks.size)
        assertTrue(chunks.all { it.text.length <= 20 })
        assertEquals(text, chunks.joinToString("") { it.text })
        var expectedStart = 0
        for (chunk in chunks) {
            assertEquals(expectedStart, chunk.start)
            assertEquals(chunk.text, text.substring(chunk.start, chunk.end))
            expectedStart = chunk.end
        }
        assertEquals(text.length, expectedStart)
    }

    @Test
    fun neverSplitsSurrogatePairs() {
        val text = "a" + "😀".repeat(61)
        val chunks = TtsTextChunker.split(text, 0, text.length, maxChars = 10)
        assertTrue(chunks.isNotEmpty())
        for (chunk in chunks) {
            assertTrue(chunk.end - chunk.start <= 10)
            assertFalse(chunk.text.first().isLowSurrogate())
            assertFalse(chunk.text.last().isHighSurrogate())
            assertEquals(chunk.text, text.substring(chunk.start, chunk.end))
        }
        assertEquals(text, chunks.joinToString("") { it.text })
    }

    @Test
    fun rangeBoundariesDoNotSplitSurrogatePairs() {
        val text = "😀ab"
        val chunks = TtsTextChunker.split(text, 1, 4, maxChars = 10)
        assertEquals(1, chunks.size)
        assertEquals("ab", chunks[0].text)
        assertEquals(2, chunks[0].start)
        assertEquals(4, chunks[0].end)
    }

    @Test
    fun skipsWhitespaceOnlyContent() {
        assertTrue(TtsTextChunker.split("  \n\t\r\n  ", 0, 8, maxChars = 4).isEmpty())
        val text = "  \n  你好。 \n "
        val chunks = TtsTextChunker.split(text, 0, text.length, maxChars = 20)
        assertEquals(1, chunks.size)
        assertEquals("你好。", chunks[0].text)
        assertEquals(text.indexOf("你"), chunks[0].start)
        assertEquals(text.indexOf("。") + 1, chunks[0].end)
    }

    @Test
    fun splitsSubRangeWithOffsetInsideText() {
        val text = "前言。第一部分内容。第二部分内容。后记"
        val start = text.indexOf("第一部分")
        val end = text.indexOf("后记")
        val chunks = TtsTextChunker.split(text, start, end, maxChars = 120)
        assertEquals(1, chunks.size)
        assertEquals("第一部分内容。第二部分内容。", chunks[0].text)
        assertEquals(start, chunks[0].start)
        assertEquals(end, chunks[0].end)
    }

    @Test
    fun veryLongTextIsCoveredCompletelyWithinChunkLimit() {
        val paragraph = "这是第一句话，用于测试长文本分块。第二句包含English words and numbers 12345!\n"
        val text = paragraph.repeat(1500)
        val chunks = TtsTextChunker.split(text, 0, text.length, maxChars = 120)
        assertTrue(chunks.size > 100)
        var lastEnd = 0
        for (chunk in chunks) {
            assertTrue(chunk.start >= lastEnd)
            assertTrue(chunk.end > chunk.start)
            assertTrue(chunk.end - chunk.start <= 120)
            assertTrue(chunk.text.isNotBlank())
            assertEquals(chunk.text, chunk.text.trim())
            assertEquals(chunk.text, text.substring(chunk.start, chunk.end))
            lastEnd = chunk.end
        }
        val originalNoWhitespace = text.filterNot { it.isWhitespace() }
        val chunksNoWhitespace = chunks.joinToString("") { it.text }.filterNot { it.isWhitespace() }
        assertEquals(originalNoWhitespace, chunksNoWhitespace)
    }

    @Test
    fun markdownToSpeechCleansCommonMarkup() {
        val source = """
            # 标题

            这是 **加粗** 和 *斜体* 文字，还有 [链接文字](https://example.com) 和 ![图片说明](img.png)。

            - 列表项一
            > 引用内容

            ```kotlin
            val hidden = "secret"
            ```

            行内 `code` 和 <b>HTML</b>。
        """.trimIndent()
        val speech = TtsTextFormatter.markdownToSpeech(source)
        assertFalse(speech.contains("```"))
        assertFalse(speech.contains("secret"))
        assertTrue(speech.contains("代码块"))
        assertTrue(speech.contains("标题"))
        assertFalse(speech.contains("#"))
        assertTrue(speech.contains("加粗"))
        assertFalse(speech.contains("**"))
        assertTrue(speech.contains("斜体"))
        assertFalse(speech.contains("*斜体*"))
        assertTrue(speech.contains("链接文字"))
        assertFalse(speech.contains("https://example.com"))
        assertTrue(speech.contains("图片说明"))
        assertFalse(speech.contains("img.png"))
        assertTrue(speech.contains("列表项一"))
        assertFalse(speech.contains("- 列表项一"))
        assertTrue(speech.contains("引用内容"))
        assertFalse(speech.contains("> "))
        assertTrue(speech.contains("行内"))
        assertTrue(speech.contains("code"))
        assertFalse(speech.contains("`"))
        assertTrue(speech.contains("HTML"))
        assertFalse(speech.contains("<b>"))
        assertFalse(speech.contains("</b>"))
    }

    @Test
    fun markdownToSpeechHandlesBlankInput() {
        assertEquals("", TtsTextFormatter.markdownToSpeech("   \n  "))
    }
}
