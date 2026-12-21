package com.wmobile.agent.browser

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.JarURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 首次使用时安装 Playwright Chromium（约 150 MB，下载到 ~/Library/Caches/ms-playwright）。
 *
 * 不依赖系统 JDK 或打包后的 Java 启动器：直接从依赖 jar 中提取 Playwright 驱动 JS 与随包 Node 可执行文件，
 * 在独立子进程中运行 `cli.js install chromium`，因此开发运行与打包后的 .app 均可用。
 */
class BrowserInstaller {
    suspend fun install(onOutput: (String) -> Unit = {}): Result<String> = withContext(Dispatchers.IO) {
        var workDir: File? = null
        try {
            val driverJar = locateDriverJar()
                ?: return@withContext Result.failure(IllegalStateException("找不到 Playwright 驱动 jar（无法安装 Chromium）"))
            workDir = Files.createTempDirectory("wmobile-browser-install").toFile()
            val packageDir = File(workDir, "package").apply { mkdirs() }
            ZipFile(driverJar).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (!name.startsWith("driver/package/")) continue
                    val relative = name.removePrefix("driver/package/")
                    val target = File(packageDir, relative)
                    if (!target.canonicalPath.startsWith(packageDir.canonicalPath + File.separator)) continue
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                }
            }
            val cli = File(packageDir, "cli.js")
            if (!cli.isFile) {
                return@withContext Result.failure(IllegalStateException("Playwright 驱动包中缺少 cli.js"))
            }
            val nodeFile = File(workDir, nodeBinaryName())
            copyResourceToFile(nodeResourcePath(), nodeFile)
            nodeFile.setExecutable(true, false)

            val process = ProcessBuilder(nodeFile.absolutePath, cli.absolutePath, "install", "chromium")
                .directory(workDir)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            synchronized(output) { output.appendLine(line) }
                            runCatching { onOutput(line) }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "browser-installer-reader"
                start()
            }
            val finished = process.waitFor(INSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.descendants().forEach { runCatching { it.destroyForcibly() } }
                process.destroyForcibly()
                reader.join(1000)
                return@withContext Result.failure(
                    IllegalStateException("安装 Chromium 超时（${INSTALL_TIMEOUT_SECONDS / 60} 分钟）"),
                )
            }
            reader.join(2000)
            val exit = process.exitValue()
            val tail = synchronized(output) {
                output.toString().trim().lineSequence().toList().takeLast(12).joinToString("\n")
            }
            if (exit == 0) {
                Result.success(tail.ifBlank { "Chromium 安装完成" })
            } else {
                Result.failure(IllegalStateException("安装 Chromium 失败（退出码 $exit）：\n$tail"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(
                IllegalStateException("启动 Chromium 安装进程失败：${t.message ?: t.javaClass.simpleName}", t),
            )
        } finally {
            workDir?.let { dir ->
                runCatching {
                    dir.walkBottomUp().forEach { file -> runCatching { file.delete() } }
                }
            }
        }
    }

    private fun locateDriverJar(): File? {
        val codeSource = runCatching {
            Class.forName("com.microsoft.playwright.impl.driver.Driver")
                .protectionDomain?.codeSource?.location?.toURI()
        }.getOrNull()
        if (codeSource != null) {
            val file = runCatching { File(codeSource) }.getOrNull()
            if (file != null && file.isFile && file.name.endsWith(".jar")) return file
        }
        // 回退：扫描当前 classpath 中包含 driver/package/cli.js 的 jar
        val cp = System.getProperty("java.class.path").orEmpty()
        for (entry in cp.split(File.pathSeparatorChar)) {
            if (entry.isBlank()) continue
            val file = File(entry)
            if (!file.isFile || !file.name.endsWith(".jar")) continue
            val contains = runCatching {
                ZipFile(file).use { zip -> zip.getEntry("driver/package/cli.js") != null }
            }.getOrDefault(false)
            if (contains) return file
        }
        return null
    }

    private fun nodeBinaryName(): String =
        if (nodeResourcePath().endsWith("node.exe")) "node.exe" else "node"

    private fun nodeResourcePath(): String {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val arch = System.getProperty("os.arch").orEmpty().lowercase()
        val isArm = arch.contains("aarch64") || arch.contains("arm64")
        val platform = when {
            os.contains("mac") || os.contains("darwin") -> if (isArm) "mac-arm64" else "mac"
            os.contains("win") -> "win32_x64"
            else -> if (isArm) "linux-arm64" else "linux"
        }
        return if (platform == "win32_x64") "driver/$platform/node.exe" else "driver/$platform/node"
    }

    private fun copyResourceToFile(resourcePath: String, target: File) {
        val loader = Thread.currentThread().contextClassLoader ?: BrowserInstaller::class.java.classLoader
        val url = loader.getResource(resourcePath)
            ?: BrowserInstaller::class.java.classLoader.getResource(resourcePath)
            ?: throw IllegalStateException("Playwright 驱动包中缺少内置 Node 运行时：$resourcePath")
        target.parentFile?.mkdirs()
        openResource(url).use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    private fun openResource(url: URL) = if (url.protocol == "jar") {
        val conn = url.openConnection() as JarURLConnection
        conn.useCaches = false
        conn.inputStream
    } else {
        url.openStream()
    }

    companion object {
        private const val INSTALL_TIMEOUT_SECONDS = 600L

        /** 供诊断/测试使用：仅验证驱动提取资源是否存在。 */
        internal fun debugResourcePaths(): List<String> = listOf(
            "driver/mac-arm64/node",
            "driver/mac/node",
            "driver/package/cli.js",
        ).map { path ->
            val found = Thread.currentThread().contextClassLoader?.getResource(path) != null ||
                BrowserInstaller::class.java.classLoader.getResource(path) != null
            "$path=${if (found) "ok" else "missing"}"
        }

    }
}
