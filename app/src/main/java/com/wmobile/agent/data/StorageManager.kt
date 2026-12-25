package com.wmobile.agent.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID

class StorageManager(context: Context) {
    private val appContext = context.applicationContext
    private val settingsPrefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _defaultModelId = MutableStateFlow(
        settingsPrefs.getString(KEY_DEFAULT_MODEL_ID, null)?.takeIf { it.isNotBlank() },
    )
    val defaultModelId: StateFlow<String?> = _defaultModelId.asStateFlow()
    private val _fontScalePreference = MutableStateFlow(
        FontScalePreference.fromId(settingsPrefs.getInt(KEY_FONT_SCALE, FontScalePreference.SYSTEM.id)),
    )
    val fontScalePreference: StateFlow<FontScalePreference> = _fontScalePreference.asStateFlow()
    private val _maxToolSteps = MutableStateFlow(readMaxToolSteps())
    val maxToolSteps: StateFlow<Int> = _maxToolSteps.asStateFlow()
    private val _h5WebServerLanEnabled = MutableStateFlow(
        settingsPrefs.getBoolean(KEY_H5_WEB_SERVER_LAN_ENABLED, false),
    )
    val h5WebServerLanEnabled: StateFlow<Boolean> = _h5WebServerLanEnabled.asStateFlow()

    private fun readMaxToolSteps(): Int = try {
        ToolStepLimit.clamp(settingsPrefs.getInt(KEY_MAX_TOOL_STEPS, ToolStepLimit.DEFAULT))
    } catch (_: Exception) {
        ToolStepLimit.DEFAULT
    }

    val globalDir: File

    init {
        val externalRoot = appContext.getExternalFilesDir(null)
            ?: throw IllegalStateException("无法访问应用外部私有存储目录")
        globalDir = File(externalRoot, "global")
        if (!globalDir.exists() && !globalDir.mkdirs()) {
            throw IllegalStateException("无法创建全局数据目录: ${globalDir.absolutePath}")
        }
        if (!globalDir.isDirectory) {
            throw IllegalStateException("全局数据路径不是目录: ${globalDir.absolutePath}")
        }
        val settingsFile = File(globalDir, "settings.json")
        if (!settingsFile.exists()) {
            settingsFile.writeText("{}", Charsets.UTF_8)
        }
    }

    private val workspacesDir: File
        get() = File(
            appContext.getExternalFilesDir(null)
                ?: throw IllegalStateException("无法访问应用外部私有存储目录"),
            "workspaces",
        )

    suspend fun createPrivateWorkspace(name: String): Workspace {
        val safeName = sanitizeFileName(name.trim()).ifEmpty { "workspace" }
        return registerPrivateWorkspace(File(workspacesDir, safeName).absolutePath, name)
    }

    suspend fun registerPrivateWorkspace(rootPath: String, displayName: String?): Workspace =
        withContext(Dispatchers.IO) {
            val externalRoot = appContext.getExternalFilesDir(null)?.canonicalFile
                ?: throw IllegalStateException("无法访问应用外部私有存储目录")
            val root = File(rootPath).canonicalFile
            val inside = root.path == externalRoot.path || root.path.startsWith(externalRoot.path + File.separator)
            if (!inside) throw IllegalArgumentException("私有工作区必须位于应用私有外部目录中")
            if (root.path == externalRoot.path || root == globalDir.canonicalFile ||
                root.path.startsWith(globalDir.canonicalPath + File.separator)
            ) {
                throw IllegalArgumentException("不能将私有根目录或 global 目录登记为工作区")
            }
            ensureDirectory(root)
            Workspace(
                id = UUID.randomUUID().toString(),
                name = displayName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: root.name.ifBlank { "工作区" },
                rootPath = root.absolutePath,
                treeUri = null,
                isPublic = false,
                createdAt = System.currentTimeMillis(),
            )
        }

    suspend fun createPublicWorkspace(name: String, requestedPath: String? = null): Workspace =
        withContext(Dispatchers.IO) {
            if (!hasPublicStoragePermission()) {
                throw IllegalStateException("缺少公共存储权限，请先授予“所有文件访问权限”后再创建公共工作区")
            }
            val displayName = name.trim().ifEmpty { "工作区" }
            val safeName = sanitizeFileName(displayName).ifEmpty { "workspace" }
            val root = if (!requestedPath.isNullOrBlank()) {
                val trimmed = requestedPath.trim()
                if (!File(trimmed).isAbsolute) {
                    throw IllegalArgumentException("公共工作区路径必须是绝对路径: $requestedPath")
                }
                File(trimmed)
            } else {
                @Suppress("DEPRECATION")
                val base = Environment.getExternalStorageDirectory()
                File(File(base, "WMobileAgent"), safeName)
            }
            ensureDirectory(root)
            Workspace(
                id = UUID.randomUUID().toString(),
                name = displayName,
                rootPath = root.absolutePath,
                treeUri = null,
                isPublic = true,
                createdAt = System.currentTimeMillis(),
            )
        }

    fun registerPublicWorkspace(displayName: String?, treeUri: Uri): Workspace {
        val treeUriString = treeUri.toString()
        val documentId = resolveTreeDocumentId(treeUri)
        val resolvedPath = resolvePrimaryStoragePath(documentId)
        val derivedName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: deriveNameFromDocumentId(documentId)
            ?: "工作区"
        return Workspace(
            id = UUID.randomUUID().toString(),
            name = derivedName,
            rootPath = resolvedPath,
            treeUri = treeUriString,
            isPublic = true,
            createdAt = System.currentTimeMillis(),
        )
    }

    private fun resolveTreeDocumentId(uri: Uri): String? {
        return try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (_: Exception) {
            uri.pathSegments
                ?.takeIf { it.size >= 2 && it[it.size - 2] == "tree" }
                ?.lastOrNull()
                ?.let { Uri.decode(it) }
        }
    }

    private fun resolvePrimaryStoragePath(documentId: String?): String {
        if (documentId.isNullOrBlank()) return ""
        val separator = documentId.indexOf(':')
        val volume = if (separator >= 0) documentId.substring(0, separator) else documentId
        val relative = if (separator >= 0) documentId.substring(separator + 1) else ""
        return when (volume) {
            "primary" -> {
                @Suppress("DEPRECATION")
                val base = Environment.getExternalStorageDirectory()
                if (relative.isBlank()) base.absolutePath else File(base, relative).absolutePath
            }
            "raw" -> if (relative.isNotBlank()) relative else ""
            else -> {
                if (separator > 0 && volume.isNotBlank() && relative.isNotBlank()) {
                    File(File("/storage", volume), relative).absolutePath
                } else if (separator > 0 && volume.isNotBlank()) {
                    File("/storage", volume).absolutePath
                } else {
                    ""
                }
            }
        }
    }

    private fun deriveNameFromDocumentId(documentId: String?): String? {
        if (documentId.isNullOrBlank()) return null
        val path = documentId.substringAfter(':', documentId).trim('/', '\\')
        if (path.isEmpty()) return null
        return path.substringAfterLast('/').trim().ifEmpty { null }
    }

    fun saveFontScalePreference(preference: FontScalePreference) {
        settingsPrefs.edit().putInt(KEY_FONT_SCALE, preference.id).apply()
        _fontScalePreference.value = preference
    }

    fun saveMaxToolSteps(steps: Int) {
        require(ToolStepLimit.isValid(steps)) {
            "工具步骤上限必须在 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX} 之间（含边界）"
        }
        settingsPrefs.edit().putInt(KEY_MAX_TOOL_STEPS, steps).apply()
        _maxToolSteps.value = steps
    }

    fun saveH5WebServerLanEnabled(enabled: Boolean) {
        settingsPrefs.edit().putBoolean(KEY_H5_WEB_SERVER_LAN_ENABLED, enabled).apply()
        _h5WebServerLanEnabled.value = enabled
    }

    fun saveDefaultModelId(modelId: String) {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) {
            settingsPrefs.edit().remove(KEY_DEFAULT_MODEL_ID).apply()
            _defaultModelId.value = null
            return
        }
        settingsPrefs.edit().putString(KEY_DEFAULT_MODEL_ID, trimmed).apply()
        _defaultModelId.value = trimmed
    }

    fun hasPublicStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            appContext.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED &&
                appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun publicStoragePermissionIntent(): Intent {
        val packageUri = Uri.parse("package:${appContext.packageName}")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        }
    }

    suspend fun importAttachment(
        uri: Uri,
        displayName: String?,
        mimeType: String?,
        workspace: Workspace,
        kind: AttachmentKind,
    ): Attachment = withContext(Dispatchers.IO) {
        val resolvedName = resolveDisplayName(uri) ?: displayName?.takeIf { it.isNotBlank() } ?: "attachment"
        val safeName = sanitizeFileName(resolvedName).ifEmpty { "attachment" }
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
            ?: appContext.contentResolver.getType(uri)
            ?: defaultMimeType(kind)
        if (!workspace.treeUri.isNullOrBlank()) {
            return@withContext importAttachmentToSaf(
                uri = uri,
                resolvedName = resolvedName,
                safeName = safeName,
                resolvedMime = resolvedMime,
                workspace = workspace,
                kind = kind,
            )
        }
        if (workspace.rootPath.isBlank()) {
            throw IllegalStateException("工作区未配置本地路径或目录授权，无法保存附件")
        }
        val workspaceRoot = File(workspace.rootPath).canonicalFile
        if (isWithin(workspaceRoot, globalDir.canonicalFile)) {
            throw SecurityException("禁止访问全局数据目录")
        }
        val attachmentsDir = File(workspaceRoot, ".agent/attachments")
        ensureDirectory(attachmentsDir)
        val dest = File(attachmentsDir, "${UUID.randomUUID()}-$safeName")
        var textContent: String? = null
        try {
            val input = openSourceStream(uri, resolvedName)
            input.use { stream ->
                if (kind == AttachmentKind.TEXT_CONTENT) {
                    val bytes = readTextBytesLimited(stream, resolvedName)
                    dest.writeBytes(bytes)
                    textContent = String(bytes, Charsets.UTF_8)
                } else {
                    copyStreamToFile(stream, dest)
                }
            }
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }
        Attachment(
            displayName = resolvedName,
            path = dest.absolutePath,
            mimeType = resolvedMime,
            kind = kind,
            textContent = textContent,
        )
    }

    private fun importAttachmentToSaf(
        uri: Uri,
        resolvedName: String,
        safeName: String,
        resolvedMime: String,
        workspace: Workspace,
        kind: AttachmentKind,
    ): Attachment {
        val treeUriString = workspace.treeUri?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("工作区未配置目录授权 (treeUri)")
        val treeUri = Uri.parse(treeUriString)
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法访问工作区目录授权")
        if (!root.isDirectory) {
            throw IllegalStateException("工作区目录授权无效")
        }
        val agentDir = root.findFile(".agent") ?: root.createDirectory(".agent")
            ?: throw IOException("无法创建 .agent 目录")
        if (!agentDir.isDirectory) {
            throw IllegalStateException(".agent 路径不是目录")
        }
        val attachmentsDir = agentDir.findFile("attachments")
            ?: agentDir.createDirectory("attachments")
            ?: throw IOException("无法创建附件目录")
        if (!attachmentsDir.isDirectory) {
            throw IllegalStateException("附件路径不是目录")
        }
        val destName = "${UUID.randomUUID()}-$safeName"
        val doc = attachmentsDir.createFile(resolvedMime, destName)
            ?: throw IOException("无法创建附件文件: $safeName")
        var textContent: String? = null
        try {
            val input = openSourceStream(uri, resolvedName)
            input.use { stream ->
                val output = appContext.contentResolver.openOutputStream(doc.uri, "w")
                    ?: throw IOException("无法写入附件文件: $safeName")
                output.use { out ->
                    if (kind == AttachmentKind.TEXT_CONTENT) {
                        val bytes = readTextBytesLimited(stream, resolvedName)
                        out.write(bytes)
                        out.flush()
                        textContent = String(bytes, Charsets.UTF_8)
                    } else {
                        copyStreamToOutput(stream, out)
                    }
                }
            }
        } catch (e: Throwable) {
            runCatching { doc.delete() }
            throw e
        }
        val attachmentPath = if (kind == AttachmentKind.IMAGE) {
            cacheSafImage(uri, safeName).absolutePath
        } else {
            doc.uri.toString()
        }
        return Attachment(
            displayName = resolvedName,
            path = attachmentPath,
            mimeType = resolvedMime,
            kind = kind,
            textContent = textContent,
        )
    }

    private fun cacheSafImage(uri: Uri, safeName: String): File {
        val dir = File(appContext.cacheDir, "attachments")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("无法创建图片附件缓存目录")
        }
        val dest = File(dir, "${UUID.randomUUID()}-$safeName")
        try {
            openSourceStream(uri, displayName = safeName).use { input ->
                copyStreamToFile(input, dest)
            }
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }
        return dest
    }

    suspend fun saveSharedFileToWorkspace(
        sourceFile: File,
        displayName: String,
        mimeType: String?,
        workspace: Workspace,
    ): SavedWorkspaceFile = withContext(Dispatchers.IO) {
        if (!sourceFile.isFile) {
            throw FileNotFoundException("暂存文件不存在: $displayName")
        }
        val safeName = sanitizeFileName(displayName).ifEmpty { "shared_file" }
        if (!workspace.treeUri.isNullOrBlank()) {
            return@withContext saveFileToSafRoot(sourceFile, safeName, mimeType, workspace)
        }
        if (workspace.rootPath.isBlank()) {
            throw IllegalStateException("工作区未配置本地路径或目录授权")
        }
        val root = File(workspace.rootPath).canonicalFile
        if (isWithin(root, globalDir.canonicalFile)) {
            throw SecurityException("禁止写入全局数据目录")
        }
        ensureDirectory(root)
        val targetName = uniqueFileName(root, safeName)
        val target = File(root, targetName)
        try {
            sourceFile.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        SavedWorkspaceFile(
            name = target.name,
            path = target.absolutePath,
        )
    }

    private fun saveFileToSafRoot(
        sourceFile: File,
        safeName: String,
        mimeType: String?,
        workspace: Workspace,
    ): SavedWorkspaceFile {
        val treeUriString = workspace.treeUri?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("工作区未配置目录授权 (treeUri)")
        val treeUri = Uri.parse(treeUriString)
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法访问工作区目录授权")
        if (!root.isDirectory) {
            throw IllegalStateException("工作区目录授权无效")
        }
        val targetName = uniqueSafFileName(root, safeName)
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
            ?: mimeTypeForName(targetName)
            ?: "application/octet-stream"
        val doc = root.createFile(resolvedMime, targetName)
            ?: throw IOException("无法在工作区创建文件: $targetName")
        try {
            sourceFile.inputStream().use { input ->
                val output = appContext.contentResolver.openOutputStream(doc.uri, "w")
                    ?: throw IOException("无法写入文件: $targetName")
                output.use { out -> input.copyTo(out) }
            }
        } catch (e: Throwable) {
            runCatching { doc.delete() }
            throw e
        }
        val actualName = doc.name ?: targetName
        val displayPath = if (workspace.rootPath.isNotBlank()) {
            File(workspace.rootPath, actualName).absolutePath
        } else {
            doc.uri.toString()
        }
        return SavedWorkspaceFile(
            name = actualName,
            path = displayPath,
        )
    }

    private fun openSourceStream(uri: Uri, displayName: String): InputStream {
        return appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取文件: $displayName")
    }

    private fun isWithin(file: File, root: File): Boolean {
        val path = file.path
        val rootPath = root.path
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    private fun uniqueFileName(dir: File, desiredName: String): String {
        if (!File(dir, desiredName).exists()) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = "$base ($index)$ext"
            if (!File(dir, candidate).exists()) return candidate
            index += 1
        }
    }

    private fun uniqueSafFileName(dir: DocumentFile, desiredName: String): String {
        if (dir.findFile(desiredName) == null) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = "$base ($index)$ext"
            if (dir.findFile(candidate) == null) return candidate
            index += 1
        }
    }

    private fun mimeTypeForName(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val extension = name.substring(dot + 1).lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readTextBytesLimited(stream: InputStream, name: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_TEXT_BYTES) {
                throw IllegalArgumentException("文本文件过大，超过 1 MiB 上限: $name")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun copyStreamToFile(stream: InputStream, dest: File) {
        dest.outputStream().use { output ->
            copyStreamToOutput(stream, output)
        }
    }

    private fun copyStreamToOutput(stream: InputStream, output: OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
        output.flush()
    }

    private fun defaultMimeType(kind: AttachmentKind): String {
        return when (kind) {
            AttachmentKind.TEXT_CONTENT -> "text/plain"
            AttachmentKind.IMAGE -> "image/*"
            AttachmentKind.TEXT_PATH, AttachmentKind.OTHER_PATH -> "application/octet-stream"
        }
    }

    private fun ensureDirectory(dir: File) {
        if (dir.exists()) {
            if (!dir.isDirectory) {
                throw IllegalStateException("目标路径已存在且不是目录: ${dir.absolutePath}")
            }
            return
        }
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("无法创建目录: ${dir.absolutePath}")
        }
    }

    private fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .trim()
            .trim('.')
        return cleaned.take(120)
    }

    companion object {
        private const val MAX_TEXT_BYTES = 1024 * 1024
        private const val PREFS_NAME = "agent_prefs"
        private const val KEY_DEFAULT_MODEL_ID = "default_model_id"
        private const val KEY_FONT_SCALE = "font_scale"
        private const val KEY_MAX_TOOL_STEPS = "max_tool_steps"
        private const val KEY_H5_WEB_SERVER_LAN_ENABLED = "h5_web_server_lan_enabled"

        fun isH5WebServerLanEnabled(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_H5_WEB_SERVER_LAN_ENABLED, false)
    }
}

data class SavedWorkspaceFile(
    val name: String,
    val path: String,
)
