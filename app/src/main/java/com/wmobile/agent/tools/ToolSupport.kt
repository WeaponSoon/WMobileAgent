package com.wmobile.agent.tools

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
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
import java.io.OutputStream
import java.util.Locale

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

internal fun directFileAccessBlockedMessage(
    context: Context?,
    workspace: Workspace,
    toolLabel: String,
): String? {
    if (workspace.treeUri.isNullOrBlank()) return null
    val rootPath = workspace.rootPath.takeIf { it.isNotBlank() }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && rootPath != null) {
        val isPrimaryStorage = runCatching {
            val primary = Environment.getExternalStorageDirectory().canonicalFile
            val root = File(rootPath).canonicalFile
            root.path == primary.path || root.path.startsWith(primary.path + File.separator)
        }.getOrDefault(false)
        if (isPrimaryStorage && !Environment.isExternalStorageManager()) {
            return "当前工作区通过 SAF 目录授权访问，但应用未获得“所有文件访问权限”（MANAGE_EXTERNAL_STORAGE），" +
                "$toolLabel 无法直接访问该目录（直接路径会表现为空目录或无权限）；" +
                "请改用 SAF 文件工具（list_files、read_text、write_text、append_text、replace_text、delete_file、read_image），" +
                "或为应用授予“所有文件访问权限”后再使用 $toolLabel。"
        }
    }
    if (rootPath != null && runCatching { File(rootPath).isDirectory }.getOrDefault(false)) {
        return null
    }
    val hasManagePermission = context != null &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        Environment.isExternalStorageManager()
    if (hasManagePermission && rootPath != null) return null
    return "当前工作区通过 SAF 目录授权访问，但应用未获得“所有文件访问权限”（MANAGE_EXTERNAL_STORAGE），" +
        "$toolLabel 无法直接访问该目录（直接路径会表现为空目录或无权限）；" +
        "请改用 SAF 文件工具（list_files、read_text、write_text、append_text、replace_text、delete_file、read_image），" +
        "或为应用授予“所有文件访问权限”后再使用 $toolLabel。"
}

internal data class SafDocument(
    val documentId: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val uri: Uri,
) {
    val isDirectory: Boolean get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
}

internal data class WorkspaceEntry(
    val relativePath: String,
    val name: String,
    val exists: Boolean,
    val isDirectory: Boolean,
    val isFile: Boolean,
    val size: Long,
    val mimeType: String? = null,
    internal val file: File? = null,
    internal val document: SafDocument? = null,
) {
    internal val key: String get() = document?.documentId ?: file?.path ?: relativePath
}

internal class WorkspaceFs(
    private val context: Context?,
    rootPath: String,
    treeUri: String? = null,
) {
    private val safTreeUri: Uri? = treeUri?.takeIf { it.isNotBlank() }?.let { raw ->
        val parsed = try {
            Uri.parse(raw)
        } catch (e: Exception) {
            throw IllegalStateException("工作区 SAF 目录授权 URI 无效：$raw", e)
        }
        if (parsed.scheme != "content") {
            throw IllegalStateException("工作区 SAF 目录授权 URI 无效：$raw")
        }
        parsed
    }
    private val treeDocumentId: String? = safTreeUri?.let { uri ->
        val id = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            throw IllegalStateException("工作区 SAF 目录授权 URI 无效：${treeUri.orEmpty()}", e)
        }
        if (id.isBlank()) throw IllegalStateException("工作区 SAF 目录授权 URI 无效：${treeUri.orEmpty()}")
        id
    }
    private val normalizedRootPath: String? = rootPath.takeIf { it.isNotBlank() }?.let(::normalizeAbsolutePath)
    val isSaf: Boolean get() = safTreeUri != null
    val root: File? = if (isSaf) {
        null
    } else {
        rootPath.takeIf { it.isNotBlank() }?.let { path ->
            File(path).canonicalFile.also { dir ->
                if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                    throw IOException("无法创建工作区目录：${dir.path}")
                }
            }
        }
    }

    private fun relativeUnavailable(path: String): IllegalArgumentException =
        IllegalArgumentException("工作目录不存在，无法解析相对路径：$path；请使用绝对路径或修复工作区目录")

    fun resolve(path: String, allowRoot: Boolean = false): File {
        if (isSaf) {
            throw IllegalStateException("当前工作区使用 SAF 目录授权，不能直接解析为本地文件路径：$path")
        }
        if (path.isBlank()) throw IllegalArgumentException("路径不能为空")
        val raw = File(path)
        val rootDir = root
        if (rootDir == null) {
            if (!raw.isAbsolute) throw relativeUnavailable(path)
            return try {
                raw.canonicalFile
            } catch (e: IOException) {
                throw IllegalArgumentException("无法解析路径：$path")
            }
        }
        val candidate = if (raw.isAbsolute) raw else File(rootDir, path)
        val canonical = try {
            candidate.canonicalFile
        } catch (e: IOException) {
            throw IllegalArgumentException("无法解析路径：$path")
        }
        if (!isInside(canonical)) {
            throw SecurityException("路径超出工作区范围：$path")
        }
        if (!allowRoot && canonical.path == rootDir.path) {
            throw IllegalArgumentException("路径不能指向工作区根目录：$path")
        }
        return canonical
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
        if (isSaf) resolveSafEntry(path, allowRoot) else resolveFileEntry(path, allowRoot)

    private fun resolveFileEntry(path: String, allowRoot: Boolean): WorkspaceEntry =
        fileEntry(resolve(path, allowRoot))

    private fun fileEntry(file: File): WorkspaceEntry {
        val rel = relative(file)
        return WorkspaceEntry(
            relativePath = rel,
            name = if (rel == ".") (root?.name ?: ".") else file.name,
            exists = file.exists(),
            isDirectory = file.isDirectory,
            isFile = file.isFile,
            size = if (file.isFile) file.length() else 0L,
            file = file,
        )
    }

    private fun resolveSafEntry(path: String, allowRoot: Boolean): WorkspaceEntry {
        val parts = resolveSafParts(path)
        if (parts.isEmpty()) {
            if (!allowRoot) throw IllegalArgumentException("路径不能指向工作区根目录：$path")
            return safRootDocument().toEntry(".")
        }
        val relative = parts.joinToString("/")
        val document = findSafDocument(parts)
            ?: return WorkspaceEntry(
                relativePath = relative,
                name = parts.last(),
                exists = false,
                isDirectory = false,
                isFile = false,
                size = 0L,
            )
        return document.toEntry(relative)
    }

    private fun resolveSafParts(path: String): List<String> {
        if (path.isBlank()) throw IllegalArgumentException("路径不能为空")
        val replaced = path.replace('\\', '/')
        if (replaced.startsWith("/")) {
            val normalized = normalizeAbsolutePath(replaced)
            val rootPathValue = normalizedRootPath
                ?: throw SecurityException("路径超出工作区范围：$path")
            if (normalized == rootPathValue) return emptyList()
            val prefix = if (rootPathValue == "/") "/" else "$rootPathValue/"
            if (!normalized.startsWith(prefix)) {
                throw SecurityException("路径超出工作区范围：$path")
            }
            return parseRelativeParts(normalized.substring(prefix.length), path)
        }
        return parseRelativeParts(replaced, path)
    }

    private fun parseRelativeParts(relative: String, originalPath: String): List<String> {
        val parts = ArrayList<String>()
        for (segment in relative.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> throw SecurityException("路径超出工作区范围：$originalPath")
                else -> parts.add(segment)
            }
        }
        return parts
    }

    private fun normalizeAbsolutePath(path: String): String {
        val replaced = path.replace('\\', '/')
        val absolute = replaced.startsWith("/")
        val segments = ArrayList<String>()
        for (segment in replaced.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments.add(segment)
            }
        }
        val joined = segments.joinToString("/")
        return when {
            absolute && joined.isEmpty() -> "/"
            absolute -> "/$joined"
            else -> joined
        }
    }

    private fun requireSafContext(): Context = context
        ?: throw IllegalStateException("缺少应用上下文，无法访问 SAF 工作区")

    private fun safRootDocument(): SafDocument {
        val treeUri = safTreeUri ?: throw IllegalStateException("当前工作区未配置 SAF 目录授权")
        val documentId = treeDocumentId
            ?: throw IllegalStateException("工作区 SAF 目录授权 URI 无效：$treeUri")
        val documentUri = try {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        } catch (e: Exception) {
            throw IllegalStateException("工作区 SAF 目录授权 URI 无效：$treeUri", e)
        }
        val document = try {
            querySafDocument(documentUri)
        } catch (e: SecurityException) {
            throw IllegalStateException("无法访问工作区 SAF 目录授权（授权可能已失效或未授权）：$treeUri", e)
        } catch (e: IOException) {
            throw IllegalStateException(
                "无法访问工作区 SAF 目录授权（授权可能已失效或未授权）：$treeUri（${e.message ?: "读取失败"}）",
                e,
            )
        } ?: throw IllegalStateException("无法访问工作区 SAF 目录授权（授权可能已失效或未授权）：$treeUri")
        if (!document.isDirectory) {
            throw IllegalStateException("工作区 SAF 目录授权不是目录：$treeUri")
        }
        return document
    }

    private fun querySafDocument(uri: Uri): SafDocument? {
        val cursor = try {
            requireSafContext().contentResolver.query(uri, SAF_PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw IOException("无法读取 SAF 文件信息：$uri（${e.message ?: e.javaClass.simpleName}）", e)
        } ?: throw IOException("无法读取 SAF 文件信息：$uri（未返回结果，授权可能已失效）")
        cursor.use {
            if (!it.moveToFirst()) return null
            return readSafDocument(it, uri)
        }
    }

    private fun querySafChildren(parent: SafDocument, relativeLabel: String = parent.name): List<SafDocument> {
        val treeUri = safTreeUri ?: throw IllegalStateException("当前工作区未配置 SAF 目录授权")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parent.documentId)
        val cursor = try {
            requireSafContext().contentResolver.query(childrenUri, SAF_PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            throw IOException("无法读取 SAF 目录：$relativeLabel（授权可能已失效或未授权）", e)
        } catch (e: Exception) {
            throw IOException("无法读取 SAF 目录：$relativeLabel（${e.message ?: e.javaClass.simpleName}）", e)
        } ?: throw IOException("无法读取 SAF 目录：$relativeLabel（未返回结果，授权可能已失效）")
        cursor.use {
            val children = ArrayList<SafDocument>()
            while (it.moveToNext()) {
                children.add(readSafDocument(it, parent.uri))
            }
            return children
        }
    }

    private fun readSafDocument(cursor: Cursor, fallbackUri: Uri): SafDocument {
        val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        val documentId = if (idIndex >= 0) cursor.getString(idIndex).orEmpty() else ""
        val name = if (nameIndex >= 0) cursor.getString(nameIndex).orEmpty() else ""
        val mimeType = if (mimeIndex >= 0) cursor.getString(mimeIndex).orEmpty() else ""
        val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
        val treeUri = safTreeUri
        val uri = if (documentId.isNotBlank() && treeUri != null) {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        } else {
            fallbackUri
        }
        return SafDocument(
            documentId = documentId.ifBlank { documentIdOf(fallbackUri) },
            name = name,
            mimeType = mimeType,
            size = size.coerceAtLeast(0L),
            uri = uri,
        )
    }

    private fun documentIdOf(uri: Uri): String = try {
        DocumentsContract.getDocumentId(uri)
    } catch (e: Exception) {
        uri.toString()
    }

    private fun SafDocument.toEntry(relativePath: String): WorkspaceEntry {
        val dir = isDirectory
        return WorkspaceEntry(
            relativePath = relativePath,
            name = name.ifBlank { relativePath.substringAfterLast('/') },
            exists = true,
            isDirectory = dir,
            isFile = !dir,
            size = if (dir) 0L else size,
            mimeType = mimeType.takeIf { it.isNotBlank() },
            document = this,
        )
    }

    private fun findSafDocument(parts: List<String>): SafDocument? {
        var current = safRootDocument()
        if (parts.isEmpty()) return current
        val traversed = ArrayList<String>()
        for (part in parts) {
            if (!current.isDirectory) return null
            val label = traversed.joinToString("/").ifBlank { "." }
            val children = querySafChildren(current, label)
            val next = children.firstOrNull { it.name == part } ?: return null
            traversed.add(part)
            current = next
        }
        return current
    }

    fun list(entry: WorkspaceEntry): List<WorkspaceEntry> {
        if (!entry.exists) throw IllegalArgumentException("目录不存在：${entry.relativePath}")
        if (!entry.isDirectory) throw IllegalArgumentException("不是目录：${entry.relativePath}")
        if (isSaf) {
            val document = entry.document
                ?: throw IllegalStateException("SAF 目录信息缺失：${entry.relativePath}")
            val children = querySafChildren(document, entry.relativePath)
            val base = if (entry.relativePath == ".") "" else entry.relativePath
            return children
                .map { child ->
                    val rel = if (base.isEmpty()) child.name else "$base/${child.name}"
                    child.toEntry(rel)
                }
                .sortedBy { it.name }
        }
        val dir = entry.file ?: throw IllegalStateException("目录信息缺失：${entry.relativePath}")
        val children = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            throw IOException("无法读取目录：${entry.relativePath}（无权限访问）", e)
        } ?: throw IOException("无法读取目录：${entry.relativePath}（可能无权限或目录已失效）")
        return children.mapNotNull { child ->
            val canonical = try {
                child.canonicalFile
            } catch (e: IOException) {
                null
            } ?: return@mapNotNull null
            if (!isInside(canonical)) null else fileEntry(canonical)
        }.sortedBy { it.name }
    }

    fun openInputStream(entry: WorkspaceEntry): InputStream {
        if (!entry.exists) throw IllegalArgumentException("文件不存在：${entry.relativePath}")
        if (entry.isDirectory) throw IllegalArgumentException("不是普通文件：${entry.relativePath}")
        if (isSaf) {
            val document = entry.document
                ?: throw IllegalStateException("SAF 文件信息缺失：${entry.relativePath}")
            val stream = try {
                requireSafContext().contentResolver.openInputStream(document.uri)
            } catch (e: SecurityException) {
                throw IOException("无法读取文件：${entry.relativePath}（授权可能已失效或未授权）", e)
            } catch (e: Exception) {
                throw IOException("无法读取文件：${entry.relativePath}（${e.message ?: e.javaClass.simpleName}）", e)
            }
            return stream ?: throw IOException("无法读取文件：${entry.relativePath}（无法打开输入流）")
        }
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
        if (isSaf) {
            writeSafBytes(entry, bytes)
            return
        }
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        val parent = file.parentFile
            ?: throw IllegalArgumentException("无法确定目标文件的父目录：${entry.relativePath}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${relative(parent)}")
        }
        try {
            FileOutputStream(file, false).use { it.write(bytes) }
        } catch (e: IOException) {
            throw IOException("无法写入文件：${entry.relativePath}（${e.message ?: "写入失败"}）", e)
        }
    }

    private fun writeSafBytes(entry: WorkspaceEntry, bytes: ByteArray) {
        val relative = entry.relativePath
        val parts = parseRelativeParts(relative, relative)
        if (parts.isEmpty()) throw IllegalArgumentException("路径不能指向工作区根目录：$relative")
        val name = parts.last()
        val parentParts = parts.dropLast(1)
        val parentLabel = parentParts.joinToString("/").ifBlank { "." }
        val parent = ensureSafDirectory(parentParts)
        val existing = querySafChildren(parent, parentLabel).firstOrNull { it.name == name }
        if (existing?.isDirectory == true) {
            throw IllegalArgumentException("目标路径是目录，无法写入文件：$relative")
        }
        var target = existing ?: createSafFile(parent, name, relative)
        try {
            writeSafStream(target.uri, bytes, relative)
        } catch (e: IOException) {
            if (existing == null) {
                runCatching { DocumentsContract.deleteDocument(requireSafContext().contentResolver, target.uri) }
            }
            throw e
        }
        if (existing != null) {
            val after = runCatching { querySafDocument(target.uri) }.getOrNull()
            if (after != null && after.size > bytes.size.toLong()) {
                if (!deleteSafDocument(target.uri)) {
                    throw IOException("无法覆盖写入 SAF 文件：$relative（无法删除旧文件以确保截断）")
                }
                target = createSafFile(parent, name, relative)
                writeSafStream(target.uri, bytes, relative)
            }
        }
    }

    fun appendBytes(entry: WorkspaceEntry, bytes: ByteArray) {
        if (entry.exists && entry.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法追加：${entry.relativePath}")
        }
        if (isSaf) {
            appendSafBytes(entry, bytes)
            return
        }
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        val parent = file.parentFile
            ?: throw IllegalArgumentException("无法确定目标文件的父目录：${entry.relativePath}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${relative(parent)}")
        }
        try {
            FileOutputStream(file, true).use { it.write(bytes) }
        } catch (e: IOException) {
            throw IOException("无法追加文件：${entry.relativePath}（${e.message ?: "写入失败"}）", e)
        }
    }

    private fun appendSafBytes(entry: WorkspaceEntry, bytes: ByteArray) {
        val relative = entry.relativePath
        val parts = parseRelativeParts(relative, relative)
        if (parts.isEmpty()) throw IllegalArgumentException("路径不能指向工作区根目录：$relative")
        val name = parts.last()
        val parentParts = parts.dropLast(1)
        val parentLabel = parentParts.joinToString("/").ifBlank { "." }
        val parent = ensureSafDirectory(parentParts)
        val existing = querySafChildren(parent, parentLabel).firstOrNull { it.name == name }
        if (existing?.isDirectory == true) {
            throw IllegalArgumentException("目标路径是目录，无法追加：$relative")
        }
        val target = existing ?: createSafFile(parent, name, relative)
        if (existing == null) {
            writeSafStream(target.uri, bytes, relative)
        } else {
            appendSafStream(target.uri, bytes, relative)
        }
    }

    private fun ensureSafDirectory(parts: List<String>): SafDocument {
        var current = safRootDocument()
        val traversed = ArrayList<String>()
        for (part in parts) {
            if (!current.isDirectory) {
                val path = (traversed + part).joinToString("/")
                throw IOException("无法创建目录：$path（父路径不是目录）")
            }
            val parentLabel = traversed.joinToString("/").ifBlank { "." }
            val children = querySafChildren(current, parentLabel)
            val existing = children.firstOrNull { it.name == part }
            traversed.add(part)
            val relative = traversed.joinToString("/")
            current = when {
                existing == null -> createSafDirectory(current, part, relative)
                existing.isDirectory -> existing
                else -> throw IOException("无法创建目录：$relative（已存在同名文件）")
            }
        }
        return current
    }

    private fun createSafFile(parent: SafDocument, name: String, relativePath: String): SafDocument {
        val mimeType = mimeTypeForName(name) ?: "application/octet-stream"
        val uri = try {
            DocumentsContract.createDocument(
                requireSafContext().contentResolver,
                parent.uri,
                mimeType,
                name,
            )
        } catch (e: SecurityException) {
            throw IOException("无法创建 SAF 文件：$relativePath（授权可能已失效或未授权）", e)
        } catch (e: Exception) {
            throw IOException("无法创建 SAF 文件：$relativePath（${e.message ?: e.javaClass.simpleName}）", e)
        } ?: throw IOException("无法创建 SAF 文件：$relativePath")
        return runCatching { querySafDocument(uri) }.getOrNull() ?: SafDocument(
            documentId = documentIdOf(uri),
            name = name,
            mimeType = mimeType,
            size = 0L,
            uri = uri,
        )
    }

    private fun createSafDirectory(parent: SafDocument, name: String, relativePath: String): SafDocument {
        val uri = try {
            DocumentsContract.createDocument(
                requireSafContext().contentResolver,
                parent.uri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name,
            )
        } catch (e: SecurityException) {
            throw IOException("无法创建目录：$relativePath（授权可能已失效或未授权）", e)
        } catch (e: Exception) {
            throw IOException("无法创建目录：$relativePath（${e.message ?: e.javaClass.simpleName}）", e)
        } ?: throw IOException("无法创建目录：$relativePath")
        return runCatching { querySafDocument(uri) }.getOrNull() ?: SafDocument(
            documentId = documentIdOf(uri),
            name = name,
            mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
            size = 0L,
            uri = uri,
        )
    }

    private fun openSafOutputStream(
        uri: Uri,
        modes: List<String>,
        relativePath: String,
        action: String,
    ): OutputStream {
        var lastError: Throwable? = null
        for (mode in modes) {
            try {
                val stream = requireSafContext().contentResolver.openOutputStream(uri, mode)
                if (stream != null) return stream
            } catch (e: SecurityException) {
                throw IOException("无法${action} SAF 文件：$relativePath（授权可能已失效或未授权）", e)
            } catch (e: Exception) {
                lastError = e
            }
        }
        val detail = lastError?.message?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        throw IOException("无法${action} SAF 文件：$relativePath$detail", lastError)
    }

    private fun writeSafStream(uri: Uri, bytes: ByteArray, relativePath: String) {
        try {
            openSafOutputStream(uri, listOf("wt", "w", "rwt"), relativePath, "写入").use {
                it.write(bytes)
                it.flush()
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("无法写入 SAF 文件：$relativePath（${e.message ?: "写入失败"}）", e)
        }
    }

    private fun appendSafStream(uri: Uri, bytes: ByteArray, relativePath: String) {
        try {
            openSafOutputStream(uri, listOf("wa", "a"), relativePath, "追加").use {
                it.write(bytes)
                it.flush()
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("无法追加 SAF 文件：$relativePath（${e.message ?: "写入失败"}）", e)
        }
    }

    private fun deleteSafDocument(uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(requireSafContext().contentResolver, uri)
    } catch (e: Exception) {
        false
    }

    fun deleteFile(entry: WorkspaceEntry) {
        if (!entry.exists) throw IllegalArgumentException("文件不存在：${entry.relativePath}")
        if (entry.isDirectory) {
            throw IllegalArgumentException("仅支持删除文件，不支持删除目录：${entry.relativePath}")
        }
        if (!entry.isFile) throw IllegalArgumentException("不是普通文件：${entry.relativePath}")
        if (isSaf) {
            val document = entry.document
                ?: throw IllegalStateException("SAF 文件信息缺失：${entry.relativePath}")
            if (!deleteSafDocument(document.uri)) {
                throw IOException("删除文件失败：${entry.relativePath}（可能无权限或授权已失效）")
            }
            return
        }
        val file = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
        if (!file.delete()) throw IOException("删除文件失败：${entry.relativePath}")
    }

    private fun mimeTypeForName(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }

    private companion object {
        val SAF_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
    }
}
