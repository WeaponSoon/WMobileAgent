package com.wmobile.agent.remote

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.StandardCharsets

class ModelRelaySseParserTest {
    @Test
    fun parsesMultiLineDataAndCrLfAcrossChunks() {
        val stream =
            ": keep-alive\n" +
            "data: {\"a\":1}\n" +
            "\n" +
            "data: line1\ndata: line2\r\n" +
            "\r\n" +
            "data: [DONE]\n\n"
        val collected = mutableListOf<String>()
        val parser = ModelRelaySseParser { collected.add(it) }
        val bytes = stream.toByteArray(StandardCharsets.UTF_8)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + 3)
            parser.feed(bytes.copyOfRange(offset, end))
            offset = end
        }
        parser.finish()
        assertEquals(listOf("{\"a\":1}", "line1\nline2", "[DONE]"), collected)
    }

    @Test
    fun handlesMultibyteUtf8SplitAcrossChunks() {
        val data = "data: 你好，世界\n\n"
        val bytes = data.toByteArray(StandardCharsets.UTF_8)
        val collected = mutableListOf<String>()
        val parser = ModelRelaySseParser { collected.add(it) }
        bytes.forEach { byte ->
            parser.feed(byteArrayOf(byte))
        }
        parser.finish()
        assertEquals(listOf("你好，世界"), collected)
    }

    @Test
    fun flushesLastDataWithoutTrailingBlankLineOnFinish() {
        val collected = mutableListOf<String>()
        val parser = ModelRelaySseParser { collected.add(it) }
        parser.feed("data: tail".toByteArray(StandardCharsets.UTF_8))
        parser.finish()
        assertEquals(listOf("tail"), collected)
    }
}
