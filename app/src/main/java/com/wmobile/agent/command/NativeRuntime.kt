package com.wmobile.agent.command

import android.content.Context
import android.system.Os
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipInputStream

data class PythonRuntime(
    val executable: File,
    val runnerScript: File,
    val environment: Map<String, String>,
)

data class GitRuntime(
    val executable: File,
    val environment: Map<String, String>,
)

/**
 * 安装并管理仓库内置的原生 Python / Git 运行时。
 *
 * 可执行文件和原生依赖以 lib*.so 形式放在 APK 的 jniLibs 中，由 Android
 * 释放到只读 nativeLibraryDir（绕过 Android 10+ 的应用目录 W^X 限制）。
 * 不可执行的 stdlib 及 Python 扩展符号链接在 filesDir 下按需准备。
 */
class NativeRuntime private constructor(context: Context) {
    private val appContext = context.applicationContext
    val rootDir = File(appContext.filesDir, ROOT_DIR_NAME)
    val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
    val launcher: File = File(nativeDir, "libnative_launcher.so")
    val askpassHelper: File = File(nativeDir, "libnative_git_askpass.so")

    private val homeDir = File(rootDir, "home")
    private val tmpDir = File(rootDir, "tmp")
    private val cacertFile = File(rootDir, "cacert.pem")
    private val pythonRootDir = File(rootDir, "python")
    private val pythonAppDir = File(pythonRootDir, "app")
    private val pythonLibDir = File(pythonRootDir, "lib")
    private val gitTemplatesDir = File(rootDir, "git-templates")
    private val gitExecDir = File(rootDir, "git-exec")
    private val gitBinDir = File(rootDir, "bin")
    private val pythonBinDir = File(rootDir, "python-bin")

    private val pythonMutex = Mutex()
    private val gitMutex = Mutex()

    @Volatile
    private var cachedPython: PythonRuntime? = null

    @Volatile
    private var cachedGit: GitRuntime? = null

    init {
        // 进程启动时清理上次异常退出可能遗留的一次性 askpass 凭据文件。
        runCatching {
            tmpDir.mkdirs()
            tmpDir.listFiles()
                ?.filter { it.name.startsWith(GIT_ASKPASS_PREFIX) && it.name.endsWith(".cred") }
                ?.forEach { it.delete() }
        }
    }

    suspend fun pythonRuntime(): PythonRuntime {
        cachedPython?.let { return it }
        return pythonMutex.withLock {
            cachedPython ?: withContext(Dispatchers.IO) {
                ensureCommonDirs()
                val marker = File(rootDir, "python.ready")
                val needsInstall = !marker.isFile || marker.readText().trim() != RUNTIME_VERSION ||
                    !File(nativeDir, "libnative_python.so").exists() ||
                    !File(pythonRootDir, "lib/python3.14").isDirectory
                if (needsInstall) {
                    installPython()
                    marker.writeText(RUNTIME_VERSION)
                } else {
                    repairPythonSymlinks()
                }
                val env = buildPythonEnvironment()
                PythonRuntime(
                    executable = File(nativeDir, "libnative_python.so"),
                    runnerScript = File(pythonAppDir, "python_runner.py"),
                    environment = env,
                ).also { cachedPython = it }
            }
        }
    }

    suspend fun gitRuntime(): GitRuntime {
        cachedGit?.let { return it }
        return gitMutex.withLock {
            cachedGit ?: withContext(Dispatchers.IO) {
                ensureCommonDirs()
                val marker = File(rootDir, "git.ready")
                val needsInstall = !marker.isFile || marker.readText().trim() != RUNTIME_VERSION ||
                    !File(nativeDir, "libnative_git.so").exists() ||
                    !File(gitExecDir, "git-upload-pack").exists()
                if (needsInstall) {
                    installGit()
                    marker.writeText(RUNTIME_VERSION)
                } else {
                    repairGitSymlinks()
                }
                val env = buildGitEnvironment()
                GitRuntime(
                    executable = File(gitBinDir, "git"),
                    environment = env,
                ).also { cachedGit = it }
            }
        }
    }

    private fun ensureCommonDirs() {
        rootDir.mkdirs()
        homeDir.mkdirs()
        tmpDir.mkdirs()
        if (!cacertFile.isFile) {
            copyAsset(ASSET_DIR + "/cacert.pem", cacertFile)
        }
        if (!launcher.isFile) {
            throw IllegalStateException("原生进程启动器缺失：${launcher.absolutePath}")
        }
        if (!File(nativeDir, "libnative_ffmpeg.so").isFile || !File(nativeDir, "libnative_ffprobe.so").isFile) {
            throw IllegalStateException("Python 视频处理运行时缺失（ffmpeg / ffprobe）")
        }
    }

    private fun installPython() {
        pythonRootDir.deleteRecursively()
        pythonRootDir.mkdirs()
        pythonAppDir.mkdirs()
        pythonLibDir.mkdirs()

        extractAssetZip("$ASSET_DIR/python_runtime.zip", pythonRootDir)
        copyAsset("$ASSET_DIR/python/agent_bridge.py", File(pythonAppDir, "agent_bridge.py"))
        copyAsset("$ASSET_DIR/python/python_runner.py", File(pythonAppDir, "python_runner.py"))
        copyAsset("$ASSET_DIR/python/video_tools.py", File(pythonAppDir, "video_tools.py"))

        val pyextManifest = readJsonAsset("$ASSET_DIR/pyext_manifest.json")
        val keys = pyextManifest.keys()
        var symlinkCount = 0
        while (keys.hasNext()) {
            val rel = keys.next()
            val targetName = pyextManifest.getString(rel)
            val target = File(nativeDir, targetName)
            if (!target.exists()) {
                throw IllegalStateException("Python 原生扩展缺失：$targetName")
            }
            createSymlink(File(pythonRootDir, rel), target)
            symlinkCount++
        }

        val depsManifest = readJsonAsset("$ASSET_DIR/deps_manifest.json")
        val libPythonName = depsManifest.optString("libpython3.14.so", "")
            .ifBlank { throw IllegalStateException("缺少 libpython3.14.so 映射") }
        createSymlink(File(pythonLibDir, "libpython3.14.so"), File(nativeDir, libPythonName))

        pythonBinDir.mkdirs()
        createSymlink(File(pythonBinDir, "ffmpeg"), File(nativeDir, "libnative_ffmpeg.so"))
        createSymlink(File(pythonBinDir, "ffprobe"), File(nativeDir, "libnative_ffprobe.so"))

        Log.i(TAG, "Python runtime installed: $symlinkCount extension links")
    }

    private fun installGit() {
        gitExecDir.deleteRecursively()
        gitExecDir.mkdirs()
        gitBinDir.mkdirs()
        gitTemplatesDir.deleteRecursively()
        gitTemplatesDir.mkdirs()

        extractAssetZip("$ASSET_DIR/git_templates.zip", gitTemplatesDir)

        val gitExecManifest = readJsonAsset("$ASSET_DIR/git_exec_manifest.json")
        val keys = gitExecManifest.keys()
        var symlinkCount = 0
        while (keys.hasNext()) {
            val name = keys.next()
            val targetName = gitExecManifest.getString(name)
            val target = File(nativeDir, targetName)
            if (!target.exists()) {
                throw IllegalStateException("Git 辅助程序缺失：$targetName（$name）")
            }
            createSymlink(File(gitExecDir, name), target)
            symlinkCount++
        }

        createSymlink(
            File(gitBinDir, "git"),
            File(nativeDir, "libnative_git.so"),
        )
        Log.i(TAG, "Git runtime installed: $symlinkCount helper links")
    }

    /**
     * 应用升级后 nativeLibraryDir 的安装哈希路径会变化，旧版本创建的绝对符号链接会全部悬空。
     * 这里按当前 nativeLibraryDir 校验并重建链接，避免误走完整解压或出现 `No module named '_socket'`。
     */
    private fun repairPythonSymlinks() {
        var repaired = 0
        val pyextManifest = readJsonAsset("$ASSET_DIR/pyext_manifest.json")
        val pyextKeys = pyextManifest.keys()
        while (pyextKeys.hasNext()) {
            val rel = pyextKeys.next()
            val target = File(nativeDir, pyextManifest.getString(rel))
            if (ensureSymlink(File(pythonRootDir, rel), target)) repaired++
        }

        val depsManifest = readJsonAsset("$ASSET_DIR/deps_manifest.json")
        val libPythonName = depsManifest.optString("libpython3.14.so", "")
            .ifBlank { throw IllegalStateException("缺少 libpython3.14.so 映射") }
        if (ensureSymlink(File(pythonLibDir, "libpython3.14.so"), File(nativeDir, libPythonName))) repaired++
        if (ensureSymlink(File(pythonBinDir, "ffmpeg"), File(nativeDir, "libnative_ffmpeg.so"))) repaired++
        if (ensureSymlink(File(pythonBinDir, "ffprobe"), File(nativeDir, "libnative_ffprobe.so"))) repaired++

        if (repaired > 0) {
            Log.i(TAG, "Python runtime symlinks repaired: $repaired")
        }
    }

    private fun repairGitSymlinks() {
        var repaired = 0
        val gitExecManifest = readJsonAsset("$ASSET_DIR/git_exec_manifest.json")
        val keys = gitExecManifest.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val target = File(nativeDir, gitExecManifest.getString(name))
            if (ensureSymlink(File(gitExecDir, name), target)) repaired++
        }
        if (ensureSymlink(File(gitBinDir, "git"), File(nativeDir, "libnative_git.so"))) repaired++

        if (repaired > 0) {
            Log.i(TAG, "Git runtime symlinks repaired: $repaired")
        }
    }

    private fun ensureSymlink(link: File, target: File): Boolean {
        val path = link.toPath()
        val existingTarget = if (Files.isSymbolicLink(path)) {
            runCatching { Os.readlink(link.absolutePath) }.getOrNull()
        } else {
            null
        }
        if (!NativeRuntimeLinks.needsRelink(existingTarget, target.absolutePath, target.exists())) {
            return false
        }
        if (!target.exists()) {
            throw IllegalStateException("运行时原生库缺失：${target.absolutePath}")
        }
        createSymlink(link, target)
        if (!link.exists()) {
            throw IllegalStateException("创建符号链接失败：${link.absolutePath} -> ${target.absolutePath}")
        }
        return true
    }

    private fun buildPythonEnvironment(): Map<String, String> {
        val sitePackages = File(pythonRootDir, "lib/python3.14/site-packages")
        return linkedMapOf(
            "PATH" to "${pythonBinDir.absolutePath}:/system/bin:/system/xbin",
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "HOME" to homeDir.absolutePath,
            "TMPDIR" to tmpDir.absolutePath,
            "TMP" to tmpDir.absolutePath,
            "TEMP" to tmpDir.absolutePath,
            "PYTHONHOME" to pythonRootDir.absolutePath,
            "PYTHONPATH" to "${sitePackages.absolutePath}:${pythonAppDir.absolutePath}",
            "PYTHONDONTWRITEBYTECODE" to "1",
            "PYTHONUTF8" to "1",
            "PYTHONIOENCODING" to "utf-8",
            "IMAGEIO_FFMPEG_EXE" to File(nativeDir, "libnative_ffmpeg.so").absolutePath,
            "WMOBILE_FFMPEG_EXE" to File(nativeDir, "libnative_ffmpeg.so").absolutePath,
            "WMOBILE_FFPROBE_EXE" to File(nativeDir, "libnative_ffprobe.so").absolutePath,
            "LD_LIBRARY_PATH" to pythonLibDir.absolutePath,
            "SSL_CERT_FILE" to cacertFile.absolutePath,
            "REQUESTS_CA_BUNDLE" to cacertFile.absolutePath,
            "CURL_CA_BUNDLE" to cacertFile.absolutePath,
            "OPENSSL_MODULES" to File(pythonRootDir, "lib/ossl-modules").absolutePath,
        )
    }

    private fun buildGitEnvironment(): Map<String, String> {
        val path = listOf(
            gitExecDir.absolutePath,
            gitBinDir.absolutePath,
            "/system/bin",
            "/system/xbin",
        ).joinToString(":")
        return linkedMapOf(
            "PATH" to path,
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "HOME" to homeDir.absolutePath,
            "TMPDIR" to tmpDir.absolutePath,
            "TMP" to tmpDir.absolutePath,
            "TEMP" to tmpDir.absolutePath,
            "GIT_CONFIG_NOSYSTEM" to "1",
            "GIT_CONFIG_GLOBAL" to "/dev/null",
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_PAGER" to "cat",
            "PAGER" to "cat",
            "GIT_TEMPLATE_DIR" to gitTemplatesDir.absolutePath,
            "GIT_EXEC_PATH" to gitExecDir.absolutePath,
            "GIT_SSL_CAINFO" to cacertFile.absolutePath,
        )
    }

    private fun readJsonAsset(assetPath: String): JSONObject {
        val text = appContext.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return JSONObject(text)
    }

    private fun copyAsset(assetPath: String, target: File) {
        target.parentFile?.mkdirs()
        appContext.assets.open(assetPath).use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output)
            }
        }
        target.setReadable(true, false)
    }

    private fun extractAssetZip(assetPath: String, destRoot: File) {
        destRoot.mkdirs()
        val canonicalRoot = destRoot.canonicalPath + File.separator
        appContext.assets.open(assetPath).use { raw ->
            ZipInputStream(raw).use { zin ->
                val buffer = ByteArray(16384)
                var entry = zin.nextEntry
                while (entry != null) {
                    val outFile = File(destRoot, entry.name)
                    val canonical = outFile.canonicalPath
                    if (!canonical.startsWith(canonicalRoot) && canonical != destRoot.canonicalPath) {
                        throw IOException("运行时压缩包包含非法路径：${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            var n: Int
                            while (true) {
                                n = zin.read(buffer)
                                if (n <= 0) break
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }

    private fun createSymlink(link: File, target: File) {
        link.parentFile?.mkdirs()
        if (link.exists() || Files.isSymbolicLink(link.toPath())) {
            link.delete()
        }
        try {
            Os.symlink(target.absolutePath, link.absolutePath)
        } catch (t: Throwable) {
            throw IllegalStateException("创建符号链接失败：${link.absolutePath} -> ${target.absolutePath}", t)
        }
    }

    companion object {
        private const val TAG = "NativeRuntime"
        private const val ROOT_DIR_NAME = "native-runtime"
        private const val ASSET_DIR = "native"
        const val GIT_ASKPASS_PREFIX = "git-askpass-"
        private const val RUNTIME_VERSION = "native-runtime-2026-12-23.3"

        @Volatile
        private var instance: NativeRuntime? = null

        fun get(context: Context): NativeRuntime {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: NativeRuntime(context).also { instance = it }
            }
        }
    }
}

internal object NativeRuntimeLinks {
    fun needsRelink(actualTarget: String?, expectedTarget: String, targetExists: Boolean): Boolean {
        if (!targetExists) return true
        return actualTarget != expectedTarget
    }
}
