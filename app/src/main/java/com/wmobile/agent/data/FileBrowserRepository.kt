package com.wmobile.agent.data

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

data class FileItem(
    val id: String,
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0L,
    val mimeType: String? = null,
    val uri: String? = null,
)

class FileBrowserRepository(
    context: Context,
    private val storageManager: StorageManager,
) {
    private val appContext = context.applicationContext

    private val privateRoot: File
        get() = (appContext.getExternalFilesDir(null)
            ?: throw IllegalStateException("无法访问应用外部私有存储目录")).canonicalFile

    private val globalDir: File
        get() = storageManager.globalDir.canonicalFile

    fun privateRootPath(): String = privateRoot.absolutePath

    suspend fun listPrivate(path: String): List<FileItem> = withContext(Dispatchers.IO) {
        val dir = resolvePrivate(path)
        if (!dir.exists()) throw FileNotFoundException("目录不存在: ${dir.absolutePath}")
        if (!dir.isDirectory) throw IllegalArgumentException("路径不是目录: ${dir.absolutePath}")
        val children = dir.listFiles().orEmpty()
        children.mapNotNull { child ->
            val canonical = runCatching { validatePrivate(child) }.getOrNull() ?: return@mapNotNull null
            toPrivateItem(canonical)
        }.sortedWith(fileItemComparator)
    }

    suspend fun listWorkspace(workspace: Workspace, relativePath: String): List<FileItem> =
        withContext(Dispatchers.IO) {
            if (workspace.hasSafTree()) {
                val parts = normalizeSafeRelative(relativePath)
                val dir = resolveSafDirectory(workspace, parts)
                if (!dir.isDirectory) throw IllegalArgumentException("路径不是目录: $relativePath")
                val base = parts.joinToString("/")
                dir.listFiles().mapNotNull { child ->
                    val name = child.name ?: return@mapNotNull null
                    toSafItem(child, joinRelative(base, name))
                }.sortedWith(fileItemComparator)
            } else {
                val root = workspaceRootFile(workspace)
                val dir = resolveWorkspaceFile(root, relativePath)
                if (!dir.exists()) throw FileNotFoundException("工作区目录不存在: ${dir.absolutePath}")
                if (!dir.isDirectory) throw IllegalArgumentException("路径不是目录: ${dir.absolutePath}")
                dir.listFiles().orEmpty().mapNotNull { child ->
                    val canonical = runCatching { validateWorkspace(root, child) }.getOrNull()
                        ?: return@mapNotNull null
                    toWorkspaceFileItem(canonical)
                }.sortedWith(fileItemComparator)
            }
        }

    suspend fun createPrivateFile(
        parent: String,
        name: String,
        content: String,
    ): FileItem = withContext(Dispatchers.IO) {
        val parentDir = resolvePrivate(parent)
        requireExistingDirectory(parentDir)
        val safeName = sanitizeFileName(name)
        val target = validatePrivate(uniqueFileTarget(parentDir, safeName))
        try {
            target.writeText(content, Charsets.UTF_8)
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        toPrivateItem(target)
    }

    suspend fun createWorkspaceFile(
        workspace: Workspace,
        parent: String,
        name: String,
        content: String,
    ): FileItem = withContext(Dispatchers.IO) {
        if (workspace.hasSafTree()) {
            val parts = normalizeSafeRelative(parent)
            val parentDir = resolveSafDirectory(workspace, parts)
            if (!parentDir.isDirectory) throw IllegalArgumentException("父路径不是目录: $parent")
            val safeName = sanitizeFileName(name)
            val candidateName = uniqueSafName(parentDir, safeName)
            val mime = mimeTypeForName(candidateName) ?: "application/octet-stream"
            val doc = parentDir.createFile(mime, candidateName)
                ?: throw IOException("无法创建文件: $safeName")
            try {
                val output = appContext.contentResolver.openOutputStream(doc.uri, "w")
                    ?: throw IOException("无法写入文件: $safeName")
                output.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            } catch (e: Throwable) {
                runCatching { doc.delete() }
                throw e
            }
            val actualName = doc.name ?: candidateName
            toSafItem(doc, joinRelative(parts.joinToString("/"), actualName))
        } else {
            val root = workspaceRootFile(workspace)
            val parentDir = resolveWorkspaceFile(root, parent)
            requireExistingDirectory(parentDir)
            val safeName = sanitizeFileName(name)
            val target = validateWorkspace(root, uniqueFileTarget(parentDir, safeName))
            try {
                target.writeText(content, Charsets.UTF_8)
            } catch (e: Throwable) {
                target.delete()
                throw e
            }
            toWorkspaceFileItem(target)
        }
    }

    suspend fun createPrivateDirectory(parent: String, name: String): FileItem =
        withContext(Dispatchers.IO) {
            val parentDir = resolvePrivate(parent)
            requireExistingDirectory(parentDir)
            val safeName = sanitizeFileName(name)
            val target = validatePrivate(uniqueFileTarget(parentDir, safeName))
            if (!target.mkdirs() && !target.isDirectory) {
                throw IOException("无法创建目录: ${target.absolutePath}")
            }
            toPrivateItem(target)
        }

    suspend fun createWorkspaceDirectory(
        workspace: Workspace,
        parent: String,
        name: String,
    ): FileItem = withContext(Dispatchers.IO) {
        if (workspace.hasSafTree()) {
            val parts = normalizeSafeRelative(parent)
            val parentDir = resolveSafDirectory(workspace, parts)
            if (!parentDir.isDirectory) throw IllegalArgumentException("父路径不是目录: $parent")
            val safeName = sanitizeFileName(name)
            val candidateName = uniqueSafName(parentDir, safeName)
            val doc = parentDir.createDirectory(candidateName)
                ?: throw IOException("无法创建目录: $safeName")
            val actualName = doc.name ?: candidateName
            toSafItem(doc, joinRelative(parts.joinToString("/"), actualName))
        } else {
            val root = workspaceRootFile(workspace)
            val parentDir = resolveWorkspaceFile(root, parent)
            requireExistingDirectory(parentDir)
            val safeName = sanitizeFileName(name)
            val target = validateWorkspace(root, uniqueFileTarget(parentDir, safeName))
            if (!target.mkdirs() && !target.isDirectory) {
                throw IOException("无法创建目录: ${target.absolutePath}")
            }
            toWorkspaceFileItem(target)
        }
    }

    suspend fun deletePrivate(item: FileItem): Unit = withContext(Dispatchers.IO) {
        val file = validatePrivate(File(item.path))
        if (file == privateRoot) throw SecurityException("禁止删除私有根目录")
        if (!file.exists()) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
        if (!file.deleteRecursively()) throw IOException("无法删除: ${file.absolutePath}")
    }

    suspend fun deleteWorkspaceFile(workspace: Workspace, item: FileItem): Unit =
        withContext(Dispatchers.IO) {
            if (workspace.hasSafTree()) {
                val parts = normalizeSafeRelative(item.path)
                if (parts.isEmpty()) throw SecurityException("禁止删除工作区根目录")
                val doc = resolveSafDocument(workspace, parts)
                    ?: throw FileNotFoundException("工作区中不存在文件: ${item.path}")
                if (!deleteSafRecursively(doc)) throw IOException("无法删除: ${item.name}")
            } else {
                val root = workspaceRootFile(workspace)
                val file = resolveWorkspaceItemFile(root, item)
                if (file == root) throw SecurityException("禁止删除工作区根目录")
                if (!file.exists()) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
                if (!file.deleteRecursively()) throw IOException("无法删除: ${file.absolutePath}")
            }
        }

    suspend fun renamePrivate(item: FileItem, newName: String): FileItem =
        withContext(Dispatchers.IO) {
            val source = validatePrivate(File(item.path))
            if (source == privateRoot) throw SecurityException("禁止重命名私有根目录")
            if (!source.exists()) throw FileNotFoundException("文件不存在: ${source.absolutePath}")
            val safeName = sanitizeFileName(newName)
            val parent = source.parentFile
                ?: throw SecurityException("禁止重命名私有根目录")
            val target = validatePrivate(File(parent, safeName))
            if (target == source) return@withContext toPrivateItem(source)
            if (target.exists()) throw IOException("目标已存在: $safeName")
            if (!source.renameTo(target)) throw IOException("无法重命名: ${source.name}")
            toPrivateItem(validatePrivate(target))
        }

    suspend fun renameWorkspaceFile(
        workspace: Workspace,
        item: FileItem,
        newName: String,
    ): FileItem = withContext(Dispatchers.IO) {
        if (workspace.hasSafTree()) {
            val parts = normalizeSafeRelative(item.path)
            if (parts.isEmpty()) throw SecurityException("禁止重命名工作区根目录")
            val sourceDoc = resolveSafDocument(workspace, parts)
                ?: throw FileNotFoundException("工作区中不存在文件: ${item.path}")
            val safeName = sanitizeFileName(newName)
            val parentParts = parts.dropLast(1)
            val parentDir = resolveSafDirectory(workspace, parentParts)
            val existing = parentDir.findFile(safeName)
            if (existing != null && existing.uri != sourceDoc.uri) {
                throw IOException("目标已存在: $safeName")
            }
            if (existing != null) {
                return@withContext toSafItem(sourceDoc, parts.joinToString("/"))
            }
            if (!sourceDoc.renameTo(safeName)) {
                throw IOException("无法重命名: ${sourceDoc.name ?: item.name}")
            }
            val newParts = parentParts + safeName
            val newPath = newParts.joinToString("/")
            val renamed = resolveSafDocument(workspace, newParts) ?: sourceDoc
            toSafItem(renamed, newPath)
        } else {
            val root = workspaceRootFile(workspace)
            val source = resolveWorkspaceItemFile(root, item)
            if (source == root) throw SecurityException("禁止重命名工作区根目录")
            if (!source.exists()) throw FileNotFoundException("文件不存在: ${source.absolutePath}")
            val safeName = sanitizeFileName(newName)
            val parent = source.parentFile
                ?: throw SecurityException("禁止重命名工作区根目录")
            val target = validateWorkspace(root, File(parent, safeName))
            if (target == source) return@withContext toWorkspaceFileItem(source)
            if (target.exists()) throw IOException("目标已存在: $safeName")
            if (!source.renameTo(target)) throw IOException("无法重命名: ${source.name}")
            toWorkspaceFileItem(validateWorkspace(root, target))
        }
    }

    suspend fun copyPrivate(source: FileItem, destinationDir: String): FileItem =
        withContext(Dispatchers.IO) {
            val sourceFile = validatePrivate(File(source.path))
            if (!sourceFile.exists()) throw FileNotFoundException("源文件不存在: ${sourceFile.absolutePath}")
            val destDir = resolvePrivate(destinationDir)
            requireExistingDirectory(destDir)
            if (sourceFile.isDirectory && isWithin(destDir, sourceFile)) {
                throw IllegalArgumentException("不能将目录复制到自身或其子目录")
            }
            val target = copyFileToPrivate(sourceFile, destDir)
            toPrivateItem(target)
        }

    suspend fun copyPrivate(source: FileItem, destinationDir: FileItem): FileItem =
        copyPrivate(source, destinationDir.path)

    suspend fun copyWorkspaceFile(
        workspace: Workspace,
        source: FileItem,
        destinationDir: String,
    ): FileItem = withContext(Dispatchers.IO) {
        if (workspace.hasSafTree()) {
            val sourceParts = normalizeSafeRelative(source.path)
            if (sourceParts.isEmpty()) throw IllegalArgumentException("不能复制工作区根目录")
            val sourceDoc = resolveSafDocument(workspace, sourceParts)
                ?: throw FileNotFoundException("工作区中不存在文件: ${source.path}")
            val destParts = normalizeSafeRelative(destinationDir)
            val destDir = resolveSafDirectory(workspace, destParts)
            if (!destDir.isDirectory) throw IllegalArgumentException("目标路径不是目录: $destinationDir")
            if (sourceDoc.isDirectory) {
                val sourceRel = sourceParts.joinToString("/")
                val destRel = destParts.joinToString("/")
                if (destRel == sourceRel || destRel.startsWith("$sourceRel/")) {
                    throw IllegalArgumentException("不能将目录复制到自身或其子目录")
                }
            }
            copySafInto(sourceDoc, destDir, destParts.joinToString("/"))
        } else {
            val root = workspaceRootFile(workspace)
            val sourceFile = resolveWorkspaceItemFile(root, source)
            if (!sourceFile.exists()) throw FileNotFoundException("源文件不存在: ${sourceFile.absolutePath}")
            val destDir = resolveWorkspaceFile(root, destinationDir)
            requireExistingDirectory(destDir)
            if (sourceFile.isDirectory && isWithin(destDir, sourceFile)) {
                throw IllegalArgumentException("不能将目录复制到自身或其子目录")
            }
            val target = copyFileToWorkspace(root, sourceFile, destDir)
            toWorkspaceFileItem(target)
        }
    }

    suspend fun copyWorkspaceFile(
        workspace: Workspace,
        source: FileItem,
        destinationDir: FileItem,
    ): FileItem = copyWorkspaceFile(workspace, source, destinationDir.path)

    suspend fun readPrivateText(
        item: FileItem,
        maxBytes: Long = MAX_TEXT_EDITOR_BYTES,
    ): String = withContext(Dispatchers.IO) {
        val file = validatePrivate(File(item.path))
        readLocalText(file, maxBytes)
    }

    suspend fun writePrivateText(
        item: FileItem,
        content: String,
        maxBytes: Long = MAX_TEXT_EDITOR_BYTES,
    ): Unit = withContext(Dispatchers.IO) {
        val file = validatePrivate(File(item.path))
        writeLocalText(file, content, maxBytes)
    }

    suspend fun readWorkspaceText(
        workspace: Workspace,
        item: FileItem,
        maxBytes: Long = MAX_TEXT_EDITOR_BYTES,
    ): String = withContext(Dispatchers.IO) {
        if (workspace.hasSafTree()) {
            val parts = normalizeSafeRelative(item.path)
            if (parts.isEmpty()) throw IllegalArgumentException("文件路径为空")
            val doc = resolveSafDocument(workspace, parts)
                ?: throw FileNotFoundException("工作区中不存在文件: ${item.path}")
            if (doc.isDirectory) throw IllegalArgumentException("不是普通文件: ${item.name}")
            val size = doc.length()
            if (size > maxBytes) {
                throw IllegalArgumentException(
                    "文件大小超过编辑器限制 ${maxBytes / 1024 / 1024} MB: ${item.name}"
                )
            }
            val input = appContext.contentResolver.openInputStream(doc.uri)
                ?: throw IOException("无法读取文件: ${item.name}")
            input.bufferedReader(Charsets.UTF_8).use { reader ->
                val text = reader.readText()
                if (text.toByteArray(Charsets.UTF_8).size > maxBytes) {
                    throw IllegalArgumentException(
                        "文件大小超过编辑器限制 ${maxBytes / 1024 / 1024} MB: ${item.name}"
                    )
                }
                return@withContext text
            }
        }
        val root = workspaceRootFile(workspace)
        val file = resolveWorkspaceItemFile(root, item)
        readLocalText(file, maxBytes)
    }

    suspend fun writeWorkspaceText(
        workspace: Workspace,
        item: FileItem,
        content: String,
        maxBytes: Long = MAX_TEXT_EDITOR_BYTES,
    ): Unit = withContext(Dispatchers.IO) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > maxBytes) {
            throw IllegalArgumentException(
                "文件内容超过编辑器限制 ${maxBytes / 1024 / 1024} MB: ${item.name}"
            )
        }
        if (workspace.hasSafTree()) {
            val parts = normalizeSafeRelative(item.path)
            if (parts.isEmpty()) throw IllegalArgumentException("文件路径为空")
            val doc = resolveSafDocument(workspace, parts)
                ?: throw FileNotFoundException("工作区中不存在文件: ${item.path}")
            if (doc.isDirectory) throw IllegalArgumentException("不是普通文件: ${item.name}")
            val output = appContext.contentResolver.openOutputStream(doc.uri, "wt")
                ?: appContext.contentResolver.openOutputStream(doc.uri, "w")
                ?: throw IOException("无法写入文件: ${item.name}")
            output.use { it.write(bytes) }
            return@withContext
        }
        val root = workspaceRootFile(workspace)
        val file = resolveWorkspaceItemFile(root, item)
        writeLocalText(file, content, maxBytes)
    }

    private fun readLocalText(file: File, maxBytes: Long): String {
        if (!file.exists()) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
        if (!file.isFile) throw IllegalArgumentException("不是普通文件: ${file.name}")
        if (file.length() > maxBytes) {
            throw IllegalArgumentException(
                "文件大小超过编辑器限制 ${maxBytes / 1024 / 1024} MB: ${file.name}"
            )
        }
        return file.readText(Charsets.UTF_8)
    }

    private fun writeLocalText(file: File, content: String, maxBytes: Long) {
        if (!file.exists()) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
        if (!file.isFile) throw IllegalArgumentException("不是普通文件: ${file.name}")
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > maxBytes) {
            throw IllegalArgumentException(
                "文件内容超过编辑器限制 ${maxBytes / 1024 / 1024} MB: ${file.name}"
            )
        }
        file.writeBytes(bytes)
    }

    fun uriForFile(file: File): Uri {
        val canonical = file.canonicalFile
        if (isWithin(canonical, globalDir)) {
            throw SecurityException("禁止访问全局数据目录及其子目录: ${file.path}")
        }
        if (!canonical.exists()) throw FileNotFoundException("文件不存在: ${canonical.absolutePath}")
        if (canonical.isDirectory) throw IllegalArgumentException("只能为文件生成分享 URI")
        return fileProviderUri(canonical)
    }

    fun uriForPrivateFile(item: FileItem): Uri {
        val file = validatePrivate(File(item.path))
        if (!file.exists()) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
        if (file.isDirectory) throw IllegalArgumentException("只能为文件生成分享 URI")
        return fileProviderUri(file)
    }

    fun uriForWorkspaceFile(workspace: Workspace, item: FileItem): Uri {
        if (workspace.hasSafTree()) {
            val parts = normalizeSafeRelative(item.path)
            if (parts.isEmpty()) throw IllegalArgumentException("不能为工作区根目录生成分享 URI")
            val doc = resolveSafDocument(workspace, parts)
                ?: throw FileNotFoundException("工作区中不存在文件: ${item.path}")
            if (doc.isDirectory) throw IllegalArgumentException("只能为文件生成分享 URI")
            return doc.uri
        }
        val root = workspaceRootFile(workspace)
        val file = resolveWorkspaceItemFile(root, item)
        if (!file.exists()) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
        if (file.isDirectory) throw IllegalArgumentException("只能为文件生成分享 URI")
        return fileProviderUri(file)
    }

    private fun Workspace.hasSafTree(): Boolean = !treeUri.isNullOrBlank()

    private fun isWithin(file: File, root: File): Boolean {
        val path = file.path
        val rootPath = root.path
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    private fun validatePrivate(file: File): File {
        val canonical = file.canonicalFile
        val root = privateRoot
        if (!isWithin(canonical, root)) {
            throw SecurityException("禁止访问私有根目录之外的路径: ${file.path}")
        }
        if (isWithin(canonical, globalDir)) {
            throw SecurityException("禁止访问全局数据目录及其子目录: ${file.path}")
        }
        return canonical
    }

    private fun resolvePrivate(path: String): File {
        if (path.isBlank()) return validatePrivate(privateRoot)
        val raw = File(path)
        val candidate = if (raw.isAbsolute) raw else File(privateRoot, path)
        return validatePrivate(candidate)
    }

    private fun workspaceRootFile(workspace: Workspace): File {
        if (workspace.rootPath.isBlank()) {
            throw IllegalStateException("工作区未配置本地路径或目录授权，无法访问")
        }
        val root = File(workspace.rootPath).canonicalFile
        if (isWithin(root, globalDir)) {
            throw SecurityException("禁止访问全局数据目录及其子目录: ${workspace.rootPath}")
        }
        return root
    }

    private fun validateWorkspace(root: File, file: File): File {
        val canonical = file.canonicalFile
        if (!isWithin(canonical, root)) {
            throw SecurityException("禁止访问工作区目录之外的路径: ${file.path}")
        }
        if (isWithin(canonical, globalDir)) {
            throw SecurityException("禁止访问全局数据目录及其子目录: ${file.path}")
        }
        return canonical
    }

    private fun resolveWorkspaceFile(root: File, relativePath: String): File {
        if (relativePath.isBlank()) return validateWorkspace(root, root)
        val raw = File(relativePath)
        val candidate = if (raw.isAbsolute) raw else File(root, relativePath)
        return validateWorkspace(root, candidate)
    }

    private fun resolveWorkspaceItemFile(root: File, item: FileItem): File {
        if (item.path.isBlank()) throw IllegalArgumentException("文件路径为空")
        val raw = File(item.path)
        val candidate = if (raw.isAbsolute) raw else File(root, item.path)
        return validateWorkspace(root, candidate)
    }

    private fun requireExistingDirectory(dir: File) {
        if (!dir.exists()) throw FileNotFoundException("目录不存在: ${dir.absolutePath}")
        if (!dir.isDirectory) throw IllegalArgumentException("路径不是目录: ${dir.absolutePath}")
    }

    private fun normalizeSafeRelative(relativePath: String): List<String> {
        val normalized = relativePath.replace('\\', '/')
        val parts = mutableListOf<String>()
        for (segment in normalized.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> throw IllegalArgumentException("路径不允许使用 .. 逃逸工作区目录: $relativePath")
                else -> parts.add(segment)
            }
        }
        return parts
    }

    private fun joinRelative(parent: String, name: String): String =
        if (parent.isBlank()) name else "$parent/$name"

    private fun treeDocument(workspace: Workspace): DocumentFile {
        val uriString = workspace.treeUri?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("工作区未配置目录授权 (treeUri)")
        val uri = try {
            Uri.parse(uriString)
        } catch (e: Exception) {
            throw IllegalStateException("工作区目录授权无效: $uriString", e)
        }
        return DocumentFile.fromTreeUri(appContext, uri)
            ?: throw IllegalStateException("无法访问工作区目录授权: $uriString")
    }

    private fun resolveSafDirectory(workspace: Workspace, parts: List<String>): DocumentFile {
        var current = treeDocument(workspace)
        for (part in parts) {
            val next = current.findFile(part)
                ?: throw FileNotFoundException("工作区目录不存在: ${parts.joinToString("/")}")
            current = next
        }
        if (!current.isDirectory) {
            throw IllegalArgumentException("路径不是目录: ${parts.joinToString("/")}")
        }
        return current
    }

    private fun resolveSafDocument(workspace: Workspace, parts: List<String>): DocumentFile? {
        if (parts.isEmpty()) return treeDocument(workspace)
        var current = treeDocument(workspace)
        for (part in parts) {
            current = current.findFile(part) ?: return null
        }
        return current
    }

    private fun copySafInto(source: DocumentFile, destinationDir: DocumentFile, destRelative: String): FileItem {
        val sourceName = source.name ?: throw IOException("无法读取源文件名称")
        val targetName = uniqueSafName(destinationDir, sourceName)
        if (source.isDirectory) {
            val newDir = destinationDir.createDirectory(targetName)
                ?: throw IOException("无法创建目录: $targetName")
            val actualDirName = newDir.name ?: targetName
            val newDirRelative = joinRelative(destRelative, actualDirName)
            for (child in source.listFiles()) {
                copySafInto(child, newDir, newDirRelative)
            }
            return toSafItem(newDir, newDirRelative)
        }
        val mime = source.type ?: mimeTypeForName(targetName) ?: "application/octet-stream"
        val newFile = destinationDir.createFile(mime, targetName)
            ?: throw IOException("无法创建文件: $targetName")
        try {
            val input = appContext.contentResolver.openInputStream(source.uri)
                ?: throw IOException("无法读取源文件: $sourceName")
            input.use { inStream ->
                val output = appContext.contentResolver.openOutputStream(newFile.uri, "w")
                    ?: throw IOException("无法写入文件: $targetName")
                output.use { outStream -> inStream.copyTo(outStream) }
            }
        } catch (e: Throwable) {
            runCatching { newFile.delete() }
            throw e
        }
        val actualName = newFile.name ?: targetName
        return toSafItem(newFile, joinRelative(destRelative, actualName))
    }

    private fun deleteSafRecursively(doc: DocumentFile): Boolean {
        if (doc.isDirectory) {
            for (child in doc.listFiles()) {
                deleteSafRecursively(child)
            }
        }
        return doc.delete()
    }

    private fun copyFileToPrivate(source: File, destDir: File): File {
        val target = validatePrivate(File(destDir, uniqueFileTargetName(destDir, source.name)))
        if (source.isDirectory) {
            if (!target.mkdirs() && !target.isDirectory) {
                throw IOException("无法创建目录: ${target.absolutePath}")
            }
            for (child in source.listFiles().orEmpty()) {
                val canonical = runCatching { validatePrivate(child) }.getOrNull() ?: continue
                copyFileToPrivate(canonical, target)
            }
        } else {
            try {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Throwable) {
                target.delete()
                throw e
            }
        }
        return target
    }

    private fun copyFileToWorkspace(root: File, source: File, destDir: File): File {
        val target = validateWorkspace(root, File(destDir, uniqueFileTargetName(destDir, source.name)))
        if (source.isDirectory) {
            if (!target.mkdirs() && !target.isDirectory) {
                throw IOException("无法创建目录: ${target.absolutePath}")
            }
            for (child in source.listFiles().orEmpty()) {
                val canonical = runCatching { validateWorkspace(root, child) }.getOrNull() ?: continue
                copyFileToWorkspace(root, canonical, target)
            }
        } else {
            try {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Throwable) {
                target.delete()
                throw e
            }
        }
        return target
    }

    private fun uniqueFileTarget(dir: File, desiredName: String): File {
        return File(dir, uniqueFileTargetName(dir, desiredName))
    }

    private fun uniqueFileTargetName(dir: File, desiredName: String): String {
        if (!File(dir, desiredName).exists()) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var candidate = "$base-copy$ext"
        var index = 2
        while (File(dir, candidate).exists()) {
            candidate = "$base-copy$index$ext"
            index += 1
        }
        return candidate
    }

    private fun uniqueSafName(dir: DocumentFile, desiredName: String): String {
        if (dir.findFile(desiredName) == null) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var candidate = "$base-copy$ext"
        var index = 2
        while (dir.findFile(candidate) != null) {
            candidate = "$base-copy$index$ext"
            index += 1
        }
        return candidate
    }

    private fun sanitizeFileName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("文件名不能为空")
        if (trimmed == "." || trimmed == "..") throw IllegalArgumentException("文件名无效: $name")
        if (trimmed.contains('/') || trimmed.contains('\\')) {
            throw IllegalArgumentException("文件名不能包含路径分隔符: $name")
        }
        val cleaned = trimmed
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .trim()
            .trim('.')
        if (cleaned.isEmpty()) throw IllegalArgumentException("文件名无效: $name")
        return cleaned.take(120).ifEmpty { throw IllegalArgumentException("文件名无效: $name") }
    }

    private fun fileProviderUri(file: File): Uri {
        val authority = "${appContext.packageName}.files"
        return FileProvider.getUriForFile(appContext, authority, file)
    }

    private fun mimeTypeOf(file: File): String? {
        if (file.isDirectory) return null
        return mimeTypeForName(file.name)
    }

    private fun mimeTypeForName(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }

    private fun privateFileItemUri(file: File): String? {
        if (file.isDirectory) return null
        return runCatching { fileProviderUri(file).toString() }.getOrNull()
    }

    private fun toPrivateItem(file: File): FileItem = FileItem(
        id = file.absolutePath,
        name = file.name,
        path = file.absolutePath,
        isDirectory = file.isDirectory,
        size = if (file.isDirectory) 0L else file.length(),
        mimeType = mimeTypeOf(file),
        uri = privateFileItemUri(file),
    )

    private fun toWorkspaceFileItem(file: File): FileItem = FileItem(
        id = file.absolutePath,
        name = file.name,
        path = file.absolutePath,
        isDirectory = file.isDirectory,
        size = if (file.isDirectory) 0L else file.length(),
        mimeType = mimeTypeOf(file),
        uri = privateFileItemUri(file),
    )

    private fun toSafItem(doc: DocumentFile, relativePath: String): FileItem {
        val name = doc.name ?: relativePath.substringAfterLast('/')
        return FileItem(
            id = doc.uri.toString(),
            name = name,
            path = relativePath,
            isDirectory = doc.isDirectory,
            size = if (doc.isDirectory) 0L else doc.length(),
            mimeType = if (doc.isDirectory) null else (doc.type ?: mimeTypeForName(name)),
            uri = doc.uri.toString(),
        )
    }

    companion object {
        const val MAX_TEXT_EDITOR_BYTES = 5L * 1024 * 1024
        private val fileItemComparator = compareBy<FileItem>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) })
    }
}
