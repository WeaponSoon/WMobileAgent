package com.wmobile.agent.data

import com.wmobile.agent.domain.Workspace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

data class FileItemUi(
    val name: String,
    val relativePath: String,
    val absolutePath: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val mimeType: String?,
)

/**
 * 桌面端工作区文件操作：工作区可以是任意本地目录，不再有私有/公共或 SAF 区分。
 * 所有操作都限制在工作区根目录内（规范路径校验，阻止路径穿越与符号链接逃逸）。
 */
class WorkspaceFileService {
    fun list(workspace: Workspace, relativePath: String): List<FileItemUi> {
        val root = rootOf(workspace)
        val dir = resolveDir(root, relativePath)
        val children = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            throw IOException("无法读取目录：${dir.absolutePath}（无权限）", e)
        } ?: throw IOException("无法读取目录：${dir.absolutePath}")
        return children.mapNotNull { child ->
            val canonical = runCatching { child.canonicalFile }.getOrNull() ?: return@mapNotNull null
            if (!isWithin(canonical, root)) return@mapNotNull null
            val rel = relativeOf(root, canonical)
            FileItemUi(
                name = canonical.name,
                relativePath = rel,
                absolutePath = canonical.path,
                isDirectory = canonical.isDirectory,
                size = if (canonical.isFile) canonical.length() else 0L,
                modifiedAt = canonical.lastModified(),
                mimeType = if (canonical.isFile) mimeTypeFor(canonical.name) else null,
            )
        }.sortedWith(compareBy<FileItemUi>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
    }

    fun readText(workspace: Workspace, relativePath: String, maxBytes: Long = MAX_TEXT_BYTES): String {
        val file = resolveWorkspaceFile(workspace, relativePath)
        if (!file.isFile) throw IllegalArgumentException("不是普通文件：$relativePath")
        val size = file.length()
        if (size > maxBytes) {
            throw IllegalArgumentException("文件大小 ${formatSize(size)} 超过文本编辑限制 ${formatSize(maxBytes)}")
        }
        return try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw IOException("读取文件失败：$relativePath（${e.message ?: "IO 错误"}）", e)
        }
    }

    fun writeText(workspace: Workspace, relativePath: String, content: String) {
        val file = resolveWorkspaceFile(workspace, relativePath)
        if (file.isDirectory) throw IllegalArgumentException("目标路径是目录：$relativePath")
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) {
            throw IllegalArgumentException("写入内容超过 ${MAX_TEXT_BYTES / 1024 / 1024} MB 限制")
        }
        writeBytesAtomically(file, bytes)
    }

    fun createFile(workspace: Workspace, parentRelative: String, name: String, content: String = ""): FileItemUi {
        val root = rootOf(workspace)
        val parent = resolveDir(root, parentRelative)
        val safeName = sanitizeSingleName(name)
        val target = uniqueTarget(parent, safeName)
        if (!isWithin(target.canonicalFile, root)) throw SecurityException("路径超出工作区范围")
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) throw IllegalArgumentException("内容超过 5 MB 限制")
        writeBytesAtomically(target, bytes)
        return toItem(root, target)
    }

    fun createDirectory(workspace: Workspace, parentRelative: String, name: String): FileItemUi {
        val root = rootOf(workspace)
        val parent = resolveDir(root, parentRelative)
        val safeName = sanitizeSingleName(name)
        val target = uniqueTarget(parent, safeName)
        if (!isWithin(target.canonicalFile, root)) throw SecurityException("路径超出工作区范围")
        if (!target.mkdirs() && !target.isDirectory) throw IOException("无法创建目录：${target.absolutePath}")
        return toItem(root, target)
    }

    fun rename(workspace: Workspace, relativePath: String, newName: String): FileItemUi {
        val root = rootOf(workspace)
        val source = resolveWorkspaceFile(workspace, relativePath)
        if (source == root) throw IllegalArgumentException("不能重命名工作区根目录")
        val safeName = sanitizeSingleName(newName)
        val parent = source.parentFile ?: throw IOException("无法确定父目录")
        val target = File(parent, safeName)
        if (target.exists() && target.canonicalFile != source.canonicalFile) {
            throw IllegalArgumentException("已存在同名文件或目录：$safeName")
        }
        if (!isWithin(target.canonicalFile, root)) throw SecurityException("路径超出工作区范围")
        if (!source.renameTo(target)) {
            throw IOException("重命名失败：${source.name} → $safeName")
        }
        return toItem(root, target)
    }

    fun delete(workspace: Workspace, relativePath: String) {
        val root = rootOf(workspace)
        val target = resolveWorkspaceFile(workspace, relativePath)
        if (target == root) throw IllegalArgumentException("不能删除工作区根目录")
        if (!target.exists()) throw IOException("文件不存在：$relativePath")
        if (!target.deleteRecursively()) throw IOException("删除失败：$relativePath")
    }

    fun copyWithinWorkspace(
        workspace: Workspace,
        sourceRelative: String,
        destinationDirRelative: String,
    ): FileItemUi {
        val root = rootOf(workspace)
        val source = resolveWorkspaceFile(workspace, sourceRelative)
        if (!source.exists()) throw IOException("源文件不存在：$sourceRelative")
        if (source == root) throw IllegalArgumentException("不能复制工作区根目录")
        val destDir = resolveDir(root, destinationDirRelative)
        if (isWithin(destDir, source) && source.isDirectory) {
            throw IllegalArgumentException("不能把目录复制到它自身内部")
        }
        val target = uniqueTarget(destDir, source.name)
        if (!isWithin(target.canonicalFile, root)) throw SecurityException("路径超出工作区范围")
        copyRecursively(source, target, root, source)
        return toItem(root, target)
    }

    fun importExternalFiles(workspace: Workspace, destinationDirRelative: String, files: List<File>): List<FileItemUi> {
        val root = rootOf(workspace)
        val destDir = resolveDir(root, destinationDirRelative)
        val result = ArrayList<FileItemUi>()
        for (sourceRaw in files) {
            val source = runCatching { sourceRaw.canonicalFile }.getOrNull()
                ?: throw IllegalArgumentException("无效文件：${sourceRaw.path}")
            if (!source.exists()) throw IllegalArgumentException("文件不存在：${sourceRaw.path}")
            val target = uniqueTarget(destDir, sanitizeSingleName(source.name))
            if (!isWithin(target.canonicalFile, root)) throw SecurityException("路径超出工作区范围")
            if (source.isDirectory) copyRecursively(source, target, root, source) else {
                Files.copy(source.toPath(), target.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
            }
            result.add(toItem(root, target))
        }
        return result
    }

    fun readBytes(file: File, maxBytes: Long = Long.MAX_VALUE): ByteArray {
        if (!file.isFile) throw IllegalArgumentException("不是普通文件：${file.path}")
        val size = file.length()
        if (size > maxBytes) throw IllegalArgumentException("文件大小 ${formatSize(size)} 超过限制")
        return file.readBytes()
    }

    private fun copyRecursively(source: File, target: File, workspaceRoot: File, allowedSourceRoot: File) {
        if (source.isDirectory) {
            if (target.exists() && !target.isDirectory) throw IOException("目标已存在同名文件：${target.name}")
            if (!target.exists() && !target.mkdirs() && !target.isDirectory) {
                throw IOException("无法创建目录：${target.absolutePath}")
            }
            val children = source.listFiles().orEmpty()
            for (child in children) {
                val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                // 不跟随指向源目录之外的符号链接，避免复制越界内容
                if (!isWithin(childCanonical, allowedSourceRoot)) continue
                val destChild = File(target, child.name)
                if (!isWithin(destChild.canonicalFile, workspaceRoot)) continue
                copyRecursively(childCanonical, destChild, workspaceRoot, allowedSourceRoot)
            }
        } else {
            if (!isWithin(target.canonicalFile, workspaceRoot)) throw SecurityException("路径超出工作区范围")
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun toItem(root: File, file: File): FileItemUi {
        val canonical = file.canonicalFile
        return FileItemUi(
            name = canonical.name,
            relativePath = relativeOf(root, canonical),
            absolutePath = canonical.path,
            isDirectory = canonical.isDirectory,
            size = if (canonical.isFile) canonical.length() else 0L,
            modifiedAt = canonical.lastModified(),
            mimeType = if (canonical.isFile) mimeTypeFor(canonical.name) else null,
        )
    }

    private fun writeBytesAtomically(file: File, bytes: ByteArray) {
        val parent = file.parentFile ?: throw IOException("无法确定父目录：${file.path}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${parent.absolutePath}")
        }
        val tmp = File(parent, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            tmp.writeBytes(bytes)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun rootOf(workspace: Workspace): File {
        val raw = workspace.rootPath.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("工作区未配置目录路径")
        val root = runCatching { File(raw).canonicalFile }.getOrElse {
            throw IllegalArgumentException("工作区路径无效：$raw")
        }
        if (!root.exists()) throw IllegalStateException("工作区目录不存在：$raw")
        if (!root.isDirectory) throw IllegalStateException("工作区路径不是目录：$raw")
        return root
    }

    private fun resolveDir(root: File, relativePath: String): File {
        val cleaned = relativePath.replace('\\', '/').trim('/')
        if (cleaned.isEmpty() || cleaned == ".") return root
        val parts = cleaned.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("目录路径无效：$relativePath")
        }
        val dir = File(root, cleaned).canonicalFile
        if (!isWithin(dir, root)) throw SecurityException("路径超出工作区范围：$relativePath")
        if (!dir.exists()) throw IOException("目录不存在：$relativePath")
        if (!dir.isDirectory) throw IllegalArgumentException("不是目录：$relativePath")
        return dir
    }

    private fun resolveWorkspaceFile(workspace: Workspace, relativePath: String): File {
        val root = rootOf(workspace)
        val cleaned = relativePath.replace('\\', '/').trim('/')
        if (cleaned.isEmpty() || cleaned == ".") return root
        val parts = cleaned.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("路径无效：$relativePath")
        }
        val target = File(root, cleaned).canonicalFile
        if (!isWithin(target, root)) throw SecurityException("路径超出工作区范围：$relativePath")
        return target
    }

    private fun sanitizeSingleName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw IllegalArgumentException("名称不能为空")
        if (name == "." || name == "..") throw IllegalArgumentException("名称无效：$name")
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) {
            throw IllegalArgumentException("名称不能包含路径分隔符或控制字符")
        }
        if (name.length > 255) throw IllegalArgumentException("名称过长（最多 255 字符）")
        return name
    }

    private fun uniqueTarget(parent: File, desiredName: String): File {
        var candidate = File(parent, desiredName)
        if (!candidate.exists()) return candidate
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var index = 2
        while (true) {
            candidate = File(parent, "$base ($index)$ext")
            if (!candidate.exists()) return candidate
            index++
            if (index > 10_000) throw IOException("无法生成唯一文件名：$desiredName")
        }
    }

    private fun relativeOf(root: File, file: File): String {
        val rootPath = root.path
        val filePath = file.path
        if (filePath == rootPath) return ""
        val prefix = rootPath + File.separator
        return if (filePath.startsWith(prefix)) {
            filePath.substring(prefix.length).replace(File.separatorChar, '/')
        } else {
            file.name
        }
    }

    private fun isWithin(file: File, root: File): Boolean {
        val path = file.path
        val rootPath = root.path
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    private fun mimeTypeFor(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return null
        return when (name.substring(dot + 1).lowercase(Locale.ROOT)) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "json" -> "application/json"
            "md", "markdown", "txt", "log", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini", "conf",
            "sh", "zsh", "py", "kt", "kts", "java", "c", "h", "cpp", "hpp", "ts", "tsx", "jsx", "vue",
            "svelte", "sql", "gradle", "properties", "gitignore" -> "text/plain"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    companion object {
        const val MAX_TEXT_BYTES = 5L * 1024 * 1024
    }
}
