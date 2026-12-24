package com.wmobile.agent.data

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupManager(
    private val paths: AppPaths,
) {
    private val allowedFiles = setOf(
        "state.json",
        "settings.json",
        "web_fetch_config.json",
        "web_search_config.json",
        "remote_config.json",
    )
    private val allowedDirs = setOf("messages", "attachments")

    data class BackupInfo(
        val file: Path,
        val size: Long,
        val modifiedAt: Long,
    )

    fun listBackups(): List<BackupInfo> {
        if (!Files.isDirectory(paths.backupsDir)) return emptyList()
        return runCatching {
            val list = Files.list(paths.backupsDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".zip") }
                    .map { BackupInfo(it, Files.size(it), Files.getLastModifiedTime(it).toMillis()) }
                    .toList()
            }
            list.sortedByDescending { it.modifiedAt }
        }.getOrDefault(emptyList())
    }

    fun exportBackup(destination: Path? = null, includeAttachments: Boolean = true): Path {
        Files.createDirectories(paths.backupsDir)
        val target = destination?.toAbsolutePath()?.normalize() ?: run {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            paths.backupsDir.resolve("WMobileAgent-backup-$stamp.zip")
        }
        target.parent?.let { Files.createDirectories(it) }
        ZipOutputStream(BufferedOutputStream(FileOutputStream(target.toFile()))).use { zip ->
            allowedFiles.forEach { name ->
                val file = paths.dataDir.resolve(name)
                if (Files.isRegularFile(file)) addFile(zip, file, name)
            }
            addDirectory(zip, paths.messagesDir, "messages", setOf(".json"))
            if (includeAttachments) {
                addDirectory(zip, paths.attachmentsDir, "attachments", emptySet())
            }
        }
        return target
    }

    private fun addDirectory(zip: ZipOutputStream, dir: Path, prefix: String, extensions: Set<String>) {
        if (!Files.isDirectory(dir)) return
        Files.walk(dir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                if (extensions.isNotEmpty() && file.fileName.toString().substringAfterLast('.', "") !in
                    extensions.map { it.removePrefix(".") }
                ) return@forEach
                val relative = dir.relativize(file).toString().replace(File.separatorChar, '/')
                addFile(zip, file, "$prefix/$relative")
            }
        }
    }

    private fun addFile(zip: ZipOutputStream, file: Path, entryName: String) {
        zip.putNextEntry(ZipEntry(entryName))
        Files.newInputStream(file).use { input -> input.copyTo(zip) }
        zip.closeEntry()
    }

    /**
     * 从备份 ZIP 恢复数据；会先自动生成一份当前数据的安全备份。
     * 恢复包含加密的 API Key，跨设备/钥匙串变化时需要在设置中重新填写 API Key。
     */
    fun importBackup(zipFile: Path): Path {
        require(Files.isRegularFile(zipFile)) { "备份文件不存在：$zipFile" }
        Files.createDirectories(paths.backupsDir)
        val safety = exportBackup(
            destination = paths.backupsDir.resolve(
                "pre-import-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())}.zip",
            ),
            includeAttachments = true,
        )

        val staging = Files.createTempDirectory("wmobile-import-")
        try {
            ZipInputStream(BufferedInputStream(Files.newInputStream(zipFile))).use { input ->
                var entry: ZipEntry? = input.nextEntry
                var totalBytes = 0L
                while (entry != null) {
                    val rawName = entry.name.replace('\\', '/')
                    if (!entry.isDirectory) {
                        val normalized = rawName.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
                        val allowed = when {
                            normalized.size == 1 && normalized[0] in allowedFiles -> true
                            normalized.size >= 2 && normalized[0] in allowedDirs &&
                                normalized.drop(1).all { it != ".." && it != "." } -> true
                            else -> false
                        }
                        if (allowed) {
                            val target = staging.resolve(normalized.joinToString("/")).normalize()
                            require(target.startsWith(staging)) { "备份包含非法路径：$rawName" }
                            Files.createDirectories(target.parent)
                            val out = Files.newOutputStream(target)
                            out.use {
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    totalBytes += read
                                    if (totalBytes > MAX_IMPORT_BYTES) {
                                        throw IllegalArgumentException("备份内容超过 2 GB 限制")
                                    }
                                    it.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                    entry = input.nextEntry
                }
            }
            // 清理当前数据
            allowedFiles.forEach { Files.deleteIfExists(paths.dataDir.resolve(it)) }
            allowedDirs.forEach { dirName ->
                val dir = paths.dataDir.resolve(dirName)
                if (Files.isDirectory(dir)) {
                    Files.walk(dir).use { stream ->
                        stream.sorted(Comparator.reverseOrder()).forEach { path ->
                            runCatching { Files.deleteIfExists(path) }
                        }
                    }
                }
                Files.createDirectories(dir)
            }
            // 写入导入内容
            allowedFiles.forEach { name ->
                val src = staging.resolve(name)
                if (Files.isRegularFile(src)) Files.copy(src, paths.dataDir.resolve(name))
            }
            allowedDirs.forEach { dirName ->
                val srcDir = staging.resolve(dirName)
                if (Files.isDirectory(srcDir)) {
                    val dstRoot = paths.dataDir.resolve(dirName)
                    Files.walk(srcDir).use { stream ->
                        stream.forEach { src ->
                            val rel = srcDir.relativize(src)
                            val dst = dstRoot.resolve(rel.toString())
                            if (Files.isDirectory(src)) {
                                Files.createDirectories(dst)
                            } else {
                                Files.createDirectories(dst.parent)
                                Files.copy(src, dst)
                            }
                        }
                    }
                }
            }
            return safety
        } finally {
            runCatching {
                Files.walk(staging).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 2L * 1024L * 1024L * 1024L
    }
}
