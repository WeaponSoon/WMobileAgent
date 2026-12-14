package com.wmobile.agent.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID

class StorageManager(context: Context) {
    private val appContext = context.applicationContext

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

    suspend fun createPrivateWorkspace(name: String): Workspace = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val displayName = name.trim().ifEmpty { "工作区" }
        val safeName = sanitizeFileName(displayName).ifEmpty { "workspace" }
        val dirName = "$safeName-${id.take(8)}"
        val root = File(workspacesDir, dirName)
        ensureDirectory(root)
        Workspace(
            id = id,
            name = displayName,
            rootPath = root.absolutePath,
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
                isPublic = true,
                createdAt = System.currentTimeMillis(),
            )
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
        val attachmentsDir = File(File(workspace.rootPath), ".agent/attachments")
        ensureDirectory(attachmentsDir)
        val dest = File(attachmentsDir, "${UUID.randomUUID()}-$safeName")
        var textContent: String? = null
        try {
            val input = appContext.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法读取所选文件: $resolvedName")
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
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
        }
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

    private companion object {
        const val MAX_TEXT_BYTES = 1024 * 1024
    }
}
