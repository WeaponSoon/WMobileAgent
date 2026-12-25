package com.wmobile.agent.remote

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 标准 SSE 文本流解析器：按空行分派事件，支持 `data:` 多行拼接、`:` 注释、
 * LF / CRLF / CR 行结束以及跨分片的多字节 UTF-8 字符。
 */
class ModelRelaySseParser(
    private val onData: (String) -> Unit,
) {
    private val lineBytes = ByteArrayOutputStream()
    private val dataLines = mutableListOf<String>()
    private var skipNextLf = false

    fun feed(bytes: ByteArray) {
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            if (skipNextLf) {
                skipNextLf = false
                if (b == '\n'.code) continue
            }
            when (b) {
                '\r'.code -> {
                    processLine()
                    skipNextLf = true
                }
                '\n'.code -> processLine()
                else -> lineBytes.write(b)
            }
        }
    }

    fun finish() {
        if (lineBytes.size() > 0) {
            processLine()
        }
        dispatchEvent()
    }

    private fun processLine() {
        val line = String(lineBytes.toByteArray(), StandardCharsets.UTF_8)
        lineBytes.reset()
        if (line.isEmpty()) {
            dispatchEvent()
            return
        }
        if (line.startsWith(":")) return
        val colon = line.indexOf(':')
        val field: String
        var value: String
        if (colon < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colon)
            value = line.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
        }
        if (field == "data") {
            dataLines.add(value)
        }
    }

    private fun dispatchEvent() {
        if (dataLines.isEmpty()) return
        val data = dataLines.joinToString("\n")
        dataLines.clear()
        onData(data)
    }
}
