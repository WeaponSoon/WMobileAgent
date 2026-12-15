package com.wmobile.agent.tools

import android.graphics.BitmapFactory
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID

private const val MAX_IMAGE_FILE_BYTES = 20L * 1024 * 1024

private fun formatImageSize(bytes: Long): String = formatByteSize(bytes)

class ReadImageTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "read_image",
        description = "读取工作区内的图片文件，返回路径、宽高、MIME 类型和大小，并将图片作为附件提供给模型查看。" +
            "支持相对工作区路径及绝对路径，单个图片限制 20 MB。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("图片文件路径；相对于工作区根目录，或工作区内绝对路径"),
            ),
            required = listOf("path"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.appContext, context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.requireString("path")
        val entry = fs.resolveEntry(path)
        if (!entry.exists) throw IllegalArgumentException("图片文件不存在：${entry.relativePath}")
        if (!entry.isFile) throw IllegalArgumentException("不是普通文件：${entry.relativePath}")
        if (entry.file != null && !entry.file.canRead()) {
            throw IllegalArgumentException("图片文件不可读：${entry.relativePath}")
        }

        if (fs.isSaf) {
            readSafImage(fs, entry, context)
        } else {
            readFileImage(entry)
        }
    }

    private fun readFileImage(entry: WorkspaceEntry): ToolResult {
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        val size = file.length()
        if (size <= 0L) throw IllegalArgumentException("图片文件为空：${entry.relativePath}")
        if (size > MAX_IMAGE_FILE_BYTES) {
            throw IllegalArgumentException(
                "图片文件大小 ${formatImageSize(size)} 超过单文件限制 ${formatImageSize(MAX_IMAGE_FILE_BYTES)}"
            )
        }

        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeFile(file.path, options)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "无法解析图片文件（可能不是有效图片）：${entry.relativePath}"
            )
        }
        val width = options.outWidth
        val height = options.outHeight
        val mimeType = options.outMimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (width <= 0 || height <= 0 || !mimeType.startsWith("image/")) {
            throw IllegalArgumentException("不是有效的图片文件：${entry.relativePath}")
        }

        val attachment = Attachment(
            displayName = file.name,
            path = file.path,
            mimeType = mimeType,
            kind = AttachmentKind.IMAGE,
        )
        val metadata = buildString {
            appendLine("图片：${entry.relativePath}")
            appendLine("绝对路径：${file.path}")
            appendLine("MIME：$mimeType")
            appendLine("尺寸：$width x $height")
            append("大小：${formatImageSize(size)}")
        }
        return ToolResult(metadata, attachments = listOf(attachment))
    }

    private fun readSafImage(
        fs: WorkspaceFs,
        entry: WorkspaceEntry,
        context: ToolContext,
    ): ToolResult {
        if (entry.size > MAX_IMAGE_FILE_BYTES) {
            throw IllegalArgumentException(
                "图片文件大小 ${formatImageSize(entry.size)} 超过单文件限制 ${formatImageSize(MAX_IMAGE_FILE_BYTES)}"
            )
        }

        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = fs.openInputStream(entry)
        try {
            boundsStream.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (e: Exception) {
            throw IllegalArgumentException("无法解析图片文件（可能不是有效图片）：${entry.relativePath}")
        }
        val width = options.outWidth
        val height = options.outHeight
        val mimeType = options.outMimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (width <= 0 || height <= 0 || !mimeType.startsWith("image/")) {
            val isEmpty = runCatching {
                fs.openInputStream(entry).use { it.read() == -1 }
            }.getOrDefault(false)
            if (isEmpty) throw IllegalArgumentException("图片文件为空：${entry.relativePath}")
            throw IllegalArgumentException("不是有效的图片文件：${entry.relativePath}")
        }

        val cacheFile = createImageCacheFile(entry.name, mimeType, context)
        val actualSize = try {
            val input = fs.openInputStream(entry)
            input.use { stream ->
                FileOutputStream(cacheFile).use { output ->
                    copyStreamLimited(stream, output)
                }
            }
        } catch (e: Throwable) {
            cacheFile.delete()
            throw e
        }
        if (actualSize <= 0L) {
            cacheFile.delete()
            throw IllegalArgumentException("图片文件为空：${entry.relativePath}")
        }

        val attachment = Attachment(
            displayName = entry.name,
            path = cacheFile.path,
            mimeType = mimeType,
            kind = AttachmentKind.IMAGE,
        )
        val metadata = buildString {
            appendLine("图片：${entry.relativePath}")
            appendLine("MIME：$mimeType")
            appendLine("尺寸：$width x $height")
            append("大小：${formatImageSize(actualSize)}")
        }
        return ToolResult(metadata, attachments = listOf(attachment))
    }

    private fun copyStreamLimited(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_IMAGE_FILE_BYTES) {
                throw IllegalArgumentException(
                    "图片文件大小 ${formatImageSize(total)} 超过单文件限制 ${formatImageSize(MAX_IMAGE_FILE_BYTES)}"
                )
            }
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }

    private fun createImageCacheFile(displayName: String, mimeType: String, context: ToolContext): File {
        val appContext = context.appContext
            ?: throw IllegalStateException("缺少应用上下文，无法缓存 SAF 图片")
        val sessionDirName = context.sessionId
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80)
            .ifBlank { "session" }
        val dir = File(File(appContext.cacheDir, "read_image"), sessionDirName)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IOException("无法创建图片缓存目录：${dir.absolutePath}")
        }
        val fileName = UUID.randomUUID().toString() + imageExtension(displayName, mimeType)
        return File(dir, fileName)
    }

    private fun imageExtension(displayName: String, mimeType: String): String {
        val dot = displayName.lastIndexOf('.')
        if (dot > 0 && dot < displayName.length - 1) {
            val ext = displayName.substring(dot + 1).lowercase(Locale.ROOT)
            if (ext.length <= 8 && ext.all { it.isLetterOrDigit() }) return ".$ext"
        }
        return when (mimeType.lowercase(Locale.ROOT)) {
            "image/jpeg" -> ".jpg"
            "image/png" -> ".png"
            "image/gif" -> ".gif"
            "image/webp" -> ".webp"
            "image/bmp" -> ".bmp"
            else -> ""
        }
    }
}
