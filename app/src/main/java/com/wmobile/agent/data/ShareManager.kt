package com.wmobile.agent.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.Locale

data class SharedFile(
    val originalName: String,
    val mimeType: String,
    val size: Long,
    val stagedFile: File,
)

data class StagedShareBatch(
    val batchId: String,
    val directory: File,
    val files: List<SharedFile>,
)

class ShareManager(context: Context) {
    private val appContext = context.applicationContext

    private val incomingRoot: File
        get() = File(appContext.cacheDir, INCOMING_ROOT_NAME)

    suspend fun stageShareIntent(intent: Intent, batchId: String): StagedShareBatch =
        withContext(Dispatchers.IO) {
            val uris = extractShareUris(intent)
            if (uris.isEmpty()) {
                throw IllegalArgumentException("未收到可分享的文件")
            }
            if (uris.size > MAX_SHARE_FILES) {
                throw IllegalArgumentException("一次最多分享 $MAX_SHARE_FILES 个文件，本次收到 ${uris.size} 个")
            }
            val root = incomingRoot
            if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
                throw IllegalStateException("无法创建分享暂存目录")
            }
            val batchDir = File(root, batchId)
            if (!batchDir.exists() && !batchDir.mkdirs() && !batchDir.isDirectory) {
                throw IllegalStateException("无法创建分享暂存目录")
            }
            val intentMime = intent.type?.takeIf { it.isNotBlank() && it != "*/*" }
            val files = mutableListOf<SharedFile>()
            var totalBytes = 0L
            try {
                uris.forEachIndexed { index, uri ->
                    currentCoroutineContext().ensureActive()
                    val displayName = resolveDisplayName(uri)
                        ?: fallbackDisplayName(uri, index, intentMime)
                    val mimeType = resolveMimeType(uri, displayName, intentMime)
                    val safeName = sanitizeFileName(displayName).ifEmpty { "shared_${index + 1}" }
                    val targetName = uniqueFileName(batchDir, safeName)
                    val declaredSize = resolveFileSize(uri)
                    if (declaredSize != null && declaredSize > MAX_SHARE_FILE_BYTES) {
                        throw IllegalArgumentException(
                            "文件过大：$displayName（单个文件上限 ${formatSize(MAX_SHARE_FILE_BYTES)}）"
                        )
                    }
                    val destination = File(batchDir, targetName)
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("无法读取分享文件：$displayName")
                    try {
                        copyStreamLimited(input, destination, displayName)
                    } catch (t: Throwable) {
                        destination.delete()
                        throw t
                    }
                    val actualSize = destination.length()
                    totalBytes += actualSize
                    if (totalBytes > MAX_SHARE_TOTAL_BYTES) {
                        throw IllegalArgumentException(
                            "分享文件总大小超过上限 ${formatSize(MAX_SHARE_TOTAL_BYTES)}"
                        )
                    }
                    files.add(
                        SharedFile(
                            originalName = displayName,
                            mimeType = mimeType,
                            size = actualSize,
                            stagedFile = destination,
                        )
                    )
                }
                StagedShareBatch(
                    batchId = batchId,
                    directory = batchDir,
                    files = files,
                )
            } catch (t: Throwable) {
                runCatching { batchDir.deleteRecursively() }
                throw t
            }
        }

    fun cleanupBatch(batchId: String) {
        if (batchId.isBlank()) return
        runCatching { File(incomingRoot, batchId).deleteRecursively() }
    }

    fun cleanupAll() {
        runCatching { incomingRoot.deleteRecursively() }
    }

    private fun extractShareUris(intent: Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                collectExtraUris(intent, uris)
                if (uris.isEmpty()) {
                    collectClipDataUris(intent.clipData, uris)
                }
            }
        }
        return uris.distinctBy { it.toString() }
    }

    @Suppress("DEPRECATION")
    private fun collectExtraUris(intent: Intent, out: MutableList<Uri>) {
        val raw = runCatching { intent.extras?.get(Intent.EXTRA_STREAM) }.getOrNull() ?: return
        when (raw) {
            is Uri -> out.add(raw)
            is String -> parseUri(raw)?.let { out.add(it) }
            is Array<*> -> raw.forEach { element -> parseUriElement(element)?.let { out.add(it) } }
            is Iterable<*> -> raw.forEach { element -> parseUriElement(element)?.let { out.add(it) } }
        }
    }

    private fun parseUriElement(value: Any?): Uri? = when (value) {
        is Uri -> value
        is String -> parseUri(value)
        else -> null
    }

    private fun parseUri(text: String): Uri? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { Uri.parse(trimmed) }.getOrNull()
    }

    private fun collectClipDataUris(clipData: ClipData?, out: MutableList<Uri>) {
        if (clipData == null) return
        for (index in 0 until clipData.itemCount) {
            clipData.getItemAt(index).uri?.let { out.add(it) }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun resolveFileSize(uri: Uri): Long? {
        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) {
                        val size = cursor.getLong(index)
                        if (size >= 0L) size else null
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun resolveMimeType(uri: Uri, displayName: String, intentMime: String?): String {
        val resolverType = runCatching { appContext.contentResolver.getType(uri) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (resolverType != null) return resolverType
        if (intentMime != null) return intentMime
        val extension = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.let { return it }
        }
        return "application/octet-stream"
    }

    private fun fallbackDisplayName(uri: Uri, index: Int, intentMime: String?): String {
        val fromUri = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
        if (fromUri != null) return fromUri
        val extension = intentMime
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?.takeIf { it.isNotBlank() }
        return if (extension != null) "shared_${index + 1}.$extension" else "shared_${index + 1}"
    }

    private suspend fun copyStreamLimited(input: InputStream, destination: File, displayName: String) {
        var total = 0L
        input.use { source ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_SHARE_FILE_BYTES) {
                        throw IllegalArgumentException(
                            "文件过大：$displayName（单个文件上限 ${formatSize(MAX_SHARE_FILE_BYTES)}）"
                        )
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
    }

    private fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .trim()
            .trim('.')
        if (cleaned == "." || cleaned == "..") return ""
        return cleaned.take(120)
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

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        }
    }

    companion object {
        const val MAX_SHARE_FILES = 20
        const val MAX_SHARE_FILE_BYTES = 100L * 1024 * 1024
        const val MAX_SHARE_TOTAL_BYTES = 200L * 1024 * 1024
        private const val INCOMING_ROOT_NAME = "incoming_shares"

        fun isShareIntent(intent: Intent): Boolean {
            return intent.action == Intent.ACTION_SEND ||
                intent.action == Intent.ACTION_SEND_MULTIPLE
        }
    }
}
