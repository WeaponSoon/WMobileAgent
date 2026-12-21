package com.wmobile.agent.tools

import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class ToolContext(
    val workspace: Workspace,
    val sessionId: String,
    val paths: AppPaths? = null,
)

data class ToolResult(
    val content: String,
    val isError: Boolean = false,
    val attachments: List<com.wmobile.agent.domain.Attachment> = emptyList(),
)

interface AgentTool {
    val definition: ToolDefinition
    suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}

interface ToolExecutor {
    fun definitions(): List<ToolDefinition>
    suspend fun execute(call: com.wmobile.agent.domain.ToolCall, context: ToolContext): ToolResult
}

internal fun objectSchema(
    properties: Map<String, JsonObject>,
    required: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        properties.forEach { (name, schema) -> put(name, schema) }
    }
    if (required.isNotEmpty()) {
        putJsonArray("required") {
            required.forEach { add(JsonPrimitive(it)) }
        }
    }
    put("additionalProperties", false)
}

internal fun stringSchema(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

internal fun stringEnumSchema(description: String, values: List<String>): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    putJsonArray("enum") {
        values.forEach { add(JsonPrimitive(it)) }
    }
}

internal fun booleanSchema(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

internal fun integerSchema(description: String, minimum: Int? = null, maximum: Int? = null): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
    if (minimum != null) put("minimum", minimum)
    if (maximum != null) put("maximum", maximum)
}

internal fun stringArraySchema(description: String): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    putJsonObject("items") {
        put("type", "string")
    }
}

internal fun JsonObject.optionalString(key: String): String? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive || !element.isString) {
        throw IllegalArgumentException("参数 $key 必须是字符串")
    }
    return element.content
}

internal fun JsonObject.requireString(key: String): String {
    val value = optionalString(key) ?: throw IllegalArgumentException("缺少必需参数：$key")
    if (value.isBlank()) throw IllegalArgumentException("参数 $key 不能为空")
    return value
}

internal fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive) throw IllegalArgumentException("参数 $key 必须是布尔值")
    return element.booleanOrNull
        ?: element.content.takeIf { it == "true" || it == "false" }?.toBoolean()
        ?: throw IllegalArgumentException("参数 $key 必须是布尔值")
}

internal fun JsonObject.optionalInt(key: String): Int? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive) throw IllegalArgumentException("参数 $key 必须是整数")
    return element.intOrNull
        ?: element.content.toIntOrNull()
        ?: throw IllegalArgumentException("参数 $key 必须是整数")
}

internal fun JsonObject.optionalDouble(key: String): Double? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive) throw IllegalArgumentException("参数 $key 必须是数字")
    return element.content.toDoubleOrNull()
        ?: throw IllegalArgumentException("参数 $key 必须是数字")
}

internal fun JsonObject.optionalStringList(key: String): List<String>? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    return when (element) {
        is JsonArray -> element.mapIndexed { index, item ->
            val primitive = item as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw IllegalArgumentException("参数 $key[$index] 必须是字符串")
            }
            primitive.content
        }
        is JsonPrimitive -> {
            if (!element.isString) throw IllegalArgumentException("参数 $key 必须是字符串数组")
            listOf(element.content)
        }
        else -> throw IllegalArgumentException("参数 $key 必须是字符串数组")
    }
}

internal suspend fun runIoTool(block: suspend () -> ToolResult): ToolResult = withContext(Dispatchers.IO) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ToolResult(
            content = e.message?.takeIf { it.isNotBlank() } ?: "工具执行失败：${e.javaClass.simpleName}",
            isError = true,
        )
    }
}

internal fun formatByteSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes 字节"
    bytes < 1024L * 1024L -> "${bytes / 1024} KB"
    else -> String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
}

internal data class WorkspaceEntry(
    val relativePath: String,
    val name: String,
    val exists: Boolean,
    val isDirectory: Boolean,
    val isFile: Boolean,
    val size: Long,
    val mimeType: String? = null,
    val file: File? = null,
)

/**
 * 桌面端工作区文件系统：工作区就是任意本地目录，不再区分私有/公共或 SAF 授权。
 * 所有相对路径与工作区内绝对路径都通过规范路径校验，禁止逃逸到工作区之外。
 */
internal class WorkspaceFs(
    rootPath: String,
) {
    val root: File? = rootPath.takeIf { it.isNotBlank() }?.let {
        try {
            File(it).canonicalFile
        } catch (e: IOException) {
            throw IllegalArgumentException("工作区路径无效：$it", e)
        }
    }

    private fun relativeUnavailable(path: String): IllegalArgumentException =
        IllegalArgumentException("工作区目录不存在，无法解析相对路径：$path；请检查工作区路径或使用绝对路径")

    fun resolve(path: String, allowRoot: Boolean = false): File {
        if (path.isBlank()) throw IllegalArgumentException("路径不能为空")
        val raw = File(path)
        val rootDir = root
        if (rootDir == null) {
            if (!raw.isAbsolute) throw relativeUnavailable(path)
            return canonicalize(raw, path)
        }
        if (raw.isAbsolute) {
            val canonical = canonicalize(raw, path)
            if (!isInside(canonical)) throw SecurityException("路径超出工作区范围：$path")
            if (!allowRoot && canonical.path == rootDir.path) {
                throw IllegalArgumentException("路径不能指向工作区根目录：$path")
            }
            return canonical
        }
        if (!rootDir.isDirectory) throw relativeUnavailable(path)
        val canonical = canonicalize(File(rootDir, path), path)
        if (!isInside(canonical)) throw SecurityException("路径超出工作区范围：$path")
        if (!allowRoot && canonical.path == rootDir.path) {
            throw IllegalArgumentException("路径不能指向工作区根目录：$path")
        }
        return canonical
    }

    private fun canonicalize(file: File, original: String): File = try {
        file.canonicalFile
    } catch (e: IOException) {
        throw IllegalArgumentException("无法解析路径：$original", e)
    }

    fun isInside(file: File): Boolean {
        val rootDir = root ?: return true
        val canonicalPath = try {
            file.canonicalPath
        } catch (e: IOException) {
            return false
        }
        return canonicalPath == rootDir.path || canonicalPath.startsWith(rootDir.path + File.separator)
    }

    fun relative(file: File): String {
        val rootDir = root
        val canonical = try {
            file.canonicalFile
        } catch (e: IOException) {
            file.absoluteFile
        }
        if (rootDir == null) return canonical.path
        if (canonical.path == rootDir.path) return "."
        val prefix = rootDir.path + File.separator
        return if (canonical.path.startsWith(prefix)) {
            canonical.path.substring(prefix.length).replace(File.separatorChar, '/')
        } else {
            file.name
        }
    }

    fun resolveEntry(path: String, allowRoot: Boolean = false): WorkspaceEntry =
        fileEntry(resolve(path, allowRoot))

    fun rootEntry(): WorkspaceEntry {
        val rootDir = root ?: throw IllegalStateException("当前工作区未配置本地路径")
        return fileEntry(rootDir)
    }

    private fun fileEntry(file: File): WorkspaceEntry {
        val rel = relative(file)
        return WorkspaceEntry(
            relativePath = rel,
            name = if (rel == ".") (root?.name ?: ".") else file.name,
            exists = file.exists(),
            isDirectory = file.isDirectory,
            isFile = file.isFile,
            size = if (file.isFile) file.length() else 0L,
            mimeType = if (file.isFile) mimeTypeForName(file.name) else null,
            file = file,
        )
    }

    fun list(entry: WorkspaceEntry): List<WorkspaceEntry> {
        if (!entry.exists) throw IllegalArgumentException("目录不存在：${entry.relativePath}")
        if (!entry.isDirectory) throw IllegalArgumentException("不是目录：${entry.relativePath}")
        val dir = entry.file ?: throw IllegalStateException("目录信息缺失：${entry.relativePath}")
        val children = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            throw IOException("无法读取目录：${entry.relativePath}（无权限访问）", e)
        } ?: throw IOException("无法读取目录：${entry.relativePath}（可能无权限或目录已失效）")
        return children.mapNotNull { child ->
            val canonical = runCatching { child.canonicalFile }.getOrNull() ?: return@mapNotNull null
            if (!isInside(canonical)) null else fileEntry(canonical)
        }.sortedBy { it.name }
    }

    fun openInputStream(entry: WorkspaceEntry): InputStream {
        if (!entry.exists) throw IllegalArgumentException("文件不存在：${entry.relativePath}")
        if (entry.isDirectory) throw IllegalArgumentException("不是普通文件：${entry.relativePath}")
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        return try {
            file.inputStream()
        } catch (e: IOException) {
            throw IOException("无法读取文件：${entry.relativePath}（${e.message ?: "打开失败"}）", e)
        }
    }

    fun readBytes(
        entry: WorkspaceEntry,
        maxBytes: Long = Long.MAX_VALUE,
        label: String = "文件",
    ): ByteArray {
        val input = openInputStream(entry)
        return input.use { readStreamLimited(it, maxBytes, label) }
    }

    fun readText(entry: WorkspaceEntry, maxBytes: Long, label: String): String =
        String(readBytes(entry, maxBytes, label), Charsets.UTF_8)

    private fun readStreamLimited(input: InputStream, maxBytes: Long, label: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException(
                    "$label 大小 ${formatByteSize(total)} 超过单文件限制 ${formatByteSize(maxBytes)}"
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    fun writeBytes(entry: WorkspaceEntry, bytes: ByteArray) {
        if (entry.exists && entry.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法写入文件：${entry.relativePath}")
        }
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        val parent = file.parentFile
            ?: throw IllegalArgumentException("无法确定目标文件的父目录：${entry.relativePath}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${parent.absolutePath}")
        }
        try {
            FileOutputStream(file, false).use { it.write(bytes) }
        } catch (e: IOException) {
            throw IOException("无法写入文件：${entry.relativePath}（${e.message ?: "写入失败"}）", e)
        }
    }

    fun appendBytes(entry: WorkspaceEntry, bytes: ByteArray) {
        if (entry.exists && entry.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法追加：${entry.relativePath}")
        }
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        val parent = file.parentFile
            ?: throw IllegalArgumentException("无法确定目标文件的父目录：${entry.relativePath}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${parent.absolutePath}")
        }
        try {
            FileOutputStream(file, true).use { it.write(bytes) }
        } catch (e: IOException) {
            throw IOException("无法追加文件：${entry.relativePath}（${e.message ?: "写入失败"}）", e)
        }
    }

    fun deleteFile(entry: WorkspaceEntry) {
        if (!entry.exists) throw IllegalArgumentException("文件不存在：${entry.relativePath}")
        if (entry.isDirectory) {
            throw IllegalArgumentException("仅支持删除文件，不支持删除目录：${entry.relativePath}")
        }
        if (!entry.isFile) throw IllegalArgumentException("不是普通文件：${entry.relativePath}")
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        if (!file.delete()) throw IOException("删除文件失败：${entry.relativePath}")
    }
}

internal fun mimeTypeForName(name: String): String? {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return null
    return when (name.substring(dot + 1).lowercase(Locale.ROOT)) {
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "js", "mjs" -> "text/javascript"
        "json" -> "application/json"
        "txt", "md", "markdown", "log", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini", "conf", "sh", "zsh", "py", "kt", "kts", "java", "c", "h", "cpp", "hpp", "ts", "tsx", "jsx", "vue", "svelte", "sql", "gradle", "properties", "gitignore" -> "text/plain"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        "ico" -> "image/x-icon"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "gz", "gzip" -> "application/gzip"
        "tar" -> "application/x-tar"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "wasm" -> "application/wasm"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        else -> null
    }
}

internal fun defaultMimeTypeForName(name: String): String = mimeTypeForName(name) ?: "application/octet-stream"
