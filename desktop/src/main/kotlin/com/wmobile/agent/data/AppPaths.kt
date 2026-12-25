package com.wmobile.agent.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * 桌面端数据目录布局。
 *
 * 默认位于 ~/Library/Application Support/WMobileAgent；
 * 可通过 JVM 参数 `-Dwmobile.data.dir=...` 或环境变量 `WMOBILE_AGENT_DATA_DIR` 覆盖（便于测试与便携使用）。
 */
class AppPaths(val dataDir: Path) {
    val stateFile: Path = dataDir.resolve("state.json")
    val settingsFile: Path = dataDir.resolve("settings.json")
    val webFetchConfigFile: Path = dataDir.resolve("web_fetch_config.json")
    val webSearchConfigFile: Path = dataDir.resolve("web_search_config.json")
    val remoteConfigFile: Path = dataDir.resolve("remote_config.json")
    val remoteE2EStateFile: Path = dataDir.resolve("remote_e2e_state.json")
    val messagesDir: Path = dataDir.resolve("messages")
    val cacheDir: Path = dataDir.resolve("cache")
    val attachmentsDir: Path = dataDir.resolve("attachments")
    val backupsDir: Path = dataDir.resolve("backups")
    val tasksDir: Path = dataDir.resolve("tasks")
    val browserDebugProfileDir: Path = dataDir.resolve("browser-debug-profile")
    val masterKeyFile: Path = dataDir.resolve("master.key")

    init {
        Files.createDirectories(dataDir)
        Files.createDirectories(messagesDir)
        Files.createDirectories(cacheDir)
        Files.createDirectories(attachmentsDir)
        Files.createDirectories(backupsDir)
        Files.createDirectories(tasksDir)
    }

    fun messageFile(sessionId: String): Path = messagesDir.resolve("${sanitizeFileComponent(sessionId)}.json")

    fun cacheSubdir(name: String): Path {
        val dir = cacheDir.resolve(sanitizeFileComponent(name))
        Files.createDirectories(dir)
        return dir
    }

    fun attachmentDir(sessionId: String): Path {
        val dir = attachmentsDir.resolve(sanitizeFileComponent(sessionId))
        Files.createDirectories(dir)
        return dir
    }

    companion object {
        const val APP_NAME = "WMobileAgent"

        fun defaultDataDir(): Path {
            val override = System.getProperty("wmobile.data.dir")?.takeIf { it.isNotBlank() }
                ?: System.getenv("WMOBILE_AGENT_DATA_DIR")?.takeIf { it.isNotBlank() }
            if (override != null) return Paths.get(override).toAbsolutePath().normalize()
            val home = System.getProperty("user.home") ?: "."
            return if (isMac()) {
                Paths.get(home, "Library", "Application Support", APP_NAME)
            } else {
                Paths.get(home, ".local", "share", APP_NAME)
            }
        }

        fun isMac(): Boolean {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return os.contains("mac") || os.contains("darwin")
        }

        fun sanitizeFileComponent(raw: String): String =
            raw.map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_' }
                .joinToString("")
                .trim('.')
                .take(100)
                .ifBlank { "default" }
    }
}

internal object AtomicFiles {
    fun writeText(path: Path, text: String) = writeBytes(path, text.toByteArray(Charsets.UTF_8))

    fun writeBytes(path: Path, bytes: ByteArray) {
        val parent = path.parent
        if (parent != null) Files.createDirectories(parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp-" + System.nanoTime())
        Files.write(tmp, bytes)
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun readTextOrNull(path: Path): String? = try {
        if (Files.isRegularFile(path)) Files.readString(path) else null
    } catch (_: Exception) {
        null
    }
}
