package com.wmobile.agent.tools

import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO

private const val MAX_IMAGE_FILE_BYTES = 20L * 1024 * 1024

class ReadImageTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "read_image",
        description = "读取工作区内的图片文件，返回路径、宽高、MIME 类型和大小，并将图片作为附件提供给模型查看。" +
            "支持 PNG/JPEG/GIF/BMP/WebP；支持相对工作区路径及工作区内绝对路径，单个图片限制 20 MB。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("图片文件路径；相对于工作区根目录，或工作区内绝对路径"),
            ),
            required = listOf("path"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath)
        val path = arguments.requireString("path")
        val entry = fs.resolveEntry(path)
        if (!entry.exists) throw IllegalArgumentException("图片文件不存在：${entry.relativePath}")
        if (!entry.isFile) throw IllegalArgumentException("不是普通文件：${entry.relativePath}")
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        if (!file.canRead()) throw IllegalArgumentException("图片文件不可读：${entry.relativePath}")
        val size = file.length()
        if (size <= 0L) throw IllegalArgumentException("图片文件为空：${entry.relativePath}")
        if (size > MAX_IMAGE_FILE_BYTES) {
            throw IllegalArgumentException(
                "图片文件大小 ${formatByteSize(size)} 超过单文件限制 ${formatByteSize(MAX_IMAGE_FILE_BYTES)}"
            )
        }

        val info = inspectImage(file)
            ?: throw IllegalArgumentException("不是有效的图片文件（支持 PNG/JPEG/GIF/BMP/WebP）：${entry.relativePath}")

        val attachment = Attachment(
            displayName = file.name,
            path = file.path,
            mimeType = info.mimeType,
            kind = AttachmentKind.IMAGE,
        )
        val metadata = buildString {
            appendLine("图片：${entry.relativePath}")
            appendLine("绝对路径：${file.path}")
            appendLine("MIME：${info.mimeType}")
            if (info.width > 0 && info.height > 0) {
                appendLine("尺寸：${info.width} x ${info.height}")
            }
            append("大小：${formatByteSize(size)}")
        }
        ToolResult(metadata, attachments = listOf(attachment))
    }

    private data class ImageInfo(val mimeType: String, val width: Int, val height: Int)

    private fun inspectImage(file: File): ImageInfo? {
        val bytesHead = runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrNull() ?: return null
        val byImageIo = inspectWithImageIo(bytesHead)
        if (byImageIo != null) return byImageIo
        return inspectWebp(bytesHead)
    }

    private fun inspectWithImageIo(bytes: ByteArray): ImageInfo? {
        return try {
            val stream = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return null
            try {
                val readers = ImageIO.getImageReaders(stream)
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.input = stream
                    val format = reader.formatName?.lowercase(Locale.ROOT).orEmpty()
                    val mime = when (format) {
                        "png" -> "image/png"
                        "jpeg", "jpg" -> "image/jpeg"
                        "gif" -> "image/gif"
                        "bmp" -> "image/bmp"
                        else -> "image/$format"
                    }
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    if (width <= 0 || height <= 0) null else ImageInfo(mime, width, height)
                } finally {
                    runCatching { reader.dispose() }
                }
            } finally {
                runCatching { stream.close() }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun inspectWebp(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 30) return null
        if (String(bytes, 0, 4, Charsets.ISO_8859_1) != "RIFF") return null
        if (String(bytes, 8, 4, Charsets.ISO_8859_1) != "WEBP") return null
        val chunk = String(bytes, 12, 4, Charsets.ISO_8859_1)
        return when (chunk) {
            "VP8X" -> {
                val w = 1 + (u24(bytes, 24))
                val h = 1 + (u24(bytes, 27))
                ImageInfo("image/webp", w, h)
            }
            "VP8 " -> {
                val w = (u16le(bytes, 26) and 0x3FFF)
                val h = (u16le(bytes, 28) and 0x3FFF)
                ImageInfo("image/webp", w, h)
            }
            "VP8L" -> {
                val bits = u32le(bytes, 21)
                val w = (bits and 0x3FFF) + 1
                val h = ((bits shr 14) and 0x3FFF) + 1
                ImageInfo("image/webp", w, h)
            }
            else -> ImageInfo("image/webp", 0, 0)
        }
    }

    private fun u16le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    private fun u32le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
