package com.wmobile.agent.web

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.wmobile.agent.tools.WorkspaceFs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

data class LocalWebEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
)

sealed interface LocalWebResource {
    val name: String

    data class FileResource(
        override val name: String,
        val size: Long,
        val openStream: () -> InputStream,
    ) : LocalWebResource

    data class DirectoryResource(
        override val name: String,
        val entries: List<LocalWebEntry>,
    ) : LocalWebResource
}

fun interface LocalWebRoot {
    fun resolve(relativePath: String): LocalWebResource?
}

/**
 * 将 WorkspaceFs（本地目录或 SAF 工作区）暴露为静态 Web 根目录。
 * prefix 为工作区内的相对目录，用于只暴露工作区的某个子目录。
 * hiddenTopLevelNames 用于在私有根目录中隐藏 global 等敏感顶层目录。
 */
internal class WorkspaceFsWebRoot(
    private val fs: WorkspaceFs,
    prefix: String = "",
    private val hiddenTopLevelNames: Set<String> = emptySet(),
) : LocalWebRoot {
    private val normalizedPrefix = normalizeRelativePath(prefix)
        ?: throw IllegalArgumentException("Web 根目录包含非法路径：$prefix")

    override fun resolve(relativePath: String): LocalWebResource? {
        val normalized = normalizeRelativePath(relativePath) ?: return null
        if (normalized.isNotEmpty() && normalized.substringBefore('/') in hiddenTopLevelNames) {
            return null
        }
        val fullPath = joinRelative(normalizedPrefix, normalized).ifBlank { "." }
        val entry = try {
            fs.resolveEntry(fullPath, allowRoot = true)
        } catch (_: Exception) {
            return null
        }
        if (!entry.exists) return null
        if (entry.isDirectory) {
            val children = try {
                fs.list(entry)
            } catch (_: Exception) {
                return null
            }
            val entries = children.mapNotNull { child ->
                if (normalized.isEmpty() && child.name in hiddenTopLevelNames) {
                    null
                } else {
                    LocalWebEntry(
                        name = child.name,
                        isDirectory = child.isDirectory,
                        size = if (child.isDirectory) 0L else child.size.coerceAtLeast(0L),
                    )
                }
            }
            return LocalWebResource.DirectoryResource(
                name = entry.name,
                entries = entries,
            )
        }
        return LocalWebResource.FileResource(
            name = entry.name,
            size = entry.size.coerceAtLeast(0L),
            openStream = { fs.openInputStream(entry) },
        )
    }
}

/**
 * 将单次通过系统文件选择器选中的 content:// 文档作为 index.html 暴露。
 */
class SingleDocumentWebRoot(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val documentName: String = "index.html",
) : LocalWebRoot {
    private val size: Long by lazy {
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use 0L
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index).coerceAtLeast(0L) else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }

    override fun resolve(relativePath: String): LocalWebResource? {
        if (relativePath.isNotEmpty() && relativePath != documentName) return null
        val open: () -> InputStream = {
            resolver.openInputStream(uri) ?: throw IOException("无法读取所选文档：$uri")
        }
        return LocalWebResource.FileResource(
            name = documentName,
            size = size,
            openStream = open,
        )
    }
}

/**
 * 本地只读静态 HTTP 服务，用于 H5 调试浏览器的本地资源加载。
 * 默认仅监听 127.0.0.1；开启 listenOnLan 时监听 0.0.0.0，允许同局域网设备访问。
 * 支持 GET/HEAD、Range、目录 index.html 与目录列表，阻止路径穿越。
 */
class LocalWebServer(
    private val root: LocalWebRoot,
    private val listenOnLan: Boolean = false,
) : Closeable {
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private val clients = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var running = false

    var port: Int = 0
        private set

    val isLanEnabled: Boolean
        get() = listenOnLan

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    /** 当前可用的局域网访问根地址（仅 listenOnLan=true 且存在非回环 IPv4 地址时返回）。 */
    fun lanBaseUrls(): List<String> {
        if (!listenOnLan || port <= 0) return emptyList()
        val addresses = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter { iface -> runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false) }
                .flatMap { iface -> Collections.list(iface.inetAddresses).asSequence() }
                .filterIsInstance<Inet4Address>()
                .filter { address ->
                    !address.isLoopbackAddress && !address.isAnyLocalAddress && address.isSiteLocalAddress
                }
                .mapNotNull { it.hostAddress }
                .toCollection(LinkedHashSet())
        } catch (_: Exception) {
            emptySet()
        }
        return addresses.map { "http://$it:$port" }
    }

    fun start(): LocalWebServer {
        if (running) return this
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            val bindAddress = if (listenOnLan) LAN_WILDCARD else LOOPBACK
            socket.bind(InetSocketAddress(InetAddress.getByName(bindAddress), 0))
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        serverSocket = socket
        port = socket.localPort
        running = true
        executor = Executors.newFixedThreadPool(
            MAX_CLIENT_THREADS,
            object : ThreadFactory {
                override fun newThread(runnable: Runnable): Thread =
                    Thread(runnable, "LocalWebServer-${threadCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
            },
        )
        acceptThread = Thread({ acceptLoop(socket) }, "LocalWebServer-accept").apply {
            isDaemon = true
            start()
        }
        return this
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running) break
                continue
            }
            if (!running) {
                runCatching { client.close() }
                break
            }
            clients.add(client)
            val currentExecutor = executor
            if (currentExecutor == null) {
                clients.remove(client)
                runCatching { client.close() }
                continue
            }
            try {
                currentExecutor.execute { handleClient(client) }
            } catch (_: Exception) {
                clients.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = CLIENT_SO_TIMEOUT_MS
            socket.tcpNoDelay = true
            socket.use { client ->
                val input = BufferedInputStream(client.getInputStream())
                val output = BufferedOutputStream(client.getOutputStream())
                val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES)
                if (requestLine == null) {
                    writeError(output, 400, "Bad Request", headOnly = false)
                    return
                }
                val parts = requestLine.split(' ')
                if (parts.size < 3) {
                    writeError(output, 400, "Bad Request", headOnly = false)
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val target = parts[1]
                var rangeHeader: String? = null
                var headerBytes = 0
                while (true) {
                    val line = readLine(input, MAX_REQUEST_LINE_BYTES) ?: return
                    if (line.isEmpty()) break
                    headerBytes += line.length + 2
                    if (headerBytes > MAX_HEADER_BYTES) {
                        writeError(output, 431, "Request Header Fields Too Large", headOnly = false)
                        return
                    }
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        if (name == "range") {
                            rangeHeader = line.substring(colon + 1).trim()
                        }
                    }
                }
                handleRequest(method, target, rangeHeader, output)
            }
        } catch (_: Exception) {
            // 客户端断开或服务停止，忽略。
        } finally {
            clients.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun handleRequest(
        method: String,
        target: String,
        rangeHeader: String?,
        output: OutputStream,
    ) {
        if (method != "GET" && method != "HEAD") {
            writeResponse(
                output = output,
                status = 405,
                reason = "Method Not Allowed",
                headers = listOf("Allow" to "GET, HEAD"),
                body = "Method Not Allowed\n".toByteArray(Charsets.UTF_8),
                contentType = "text/plain; charset=utf-8",
                headOnly = false,
            )
            return
        }
        val headOnly = method == "HEAD"
        val parsed = when (val result = parseRequestPath(target)) {
            is PathParseResult.Ok -> result.path
            PathParseResult.Forbidden -> {
                writeError(output, 403, "Forbidden", headOnly)
                return
            }
            PathParseResult.BadRequest -> {
                writeError(output, 400, "Bad Request", headOnly)
                return
            }
        }

        val resolved = root.resolve(parsed.normalized)
        if (resolved == null) {
            writeError(output, 404, "Not Found", headOnly)
            return
        }
        when (resolved) {
            is LocalWebResource.FileResource -> serveFile(resolved, rangeHeader, output, headOnly)
            is LocalWebResource.DirectoryResource -> {
                if (!parsed.directoryHint && parsed.normalized.isNotEmpty()) {
                    val location = "/" + encodePath(parsed.normalized) + "/"
                    writeResponse(
                        output = output,
                        status = 301,
                        reason = "Moved Permanently",
                        headers = listOf("Location" to location),
                        body = "Moved Permanently\n".toByteArray(Charsets.UTF_8),
                        contentType = "text/plain; charset=utf-8",
                        headOnly = headOnly,
                    )
                    return
                }
                val indexRelative = joinRelative(parsed.normalized, "index.html")
                val index = root.resolve(indexRelative)
                if (index is LocalWebResource.FileResource) {
                    serveFile(index, rangeHeader, output, headOnly)
                } else {
                    val html = buildDirectoryListing(parsed.normalized, resolved.entries)
                    writeResponse(
                        output = output,
                        status = 200,
                        reason = "OK",
                        headers = listOf("Cache-Control" to "no-store"),
                        body = html.toByteArray(Charsets.UTF_8),
                        contentType = "text/html; charset=utf-8",
                        headOnly = headOnly,
                    )
                }
            }
        }
    }

    private fun serveFile(
        resource: LocalWebResource.FileResource,
        rangeHeader: String?,
        output: OutputStream,
        headOnly: Boolean,
    ) {
        val size = resource.size.coerceAtLeast(0L)
        val range = parseRangeHeader(rangeHeader, size)
        if (range is RangeResult.Unsatisfiable) {
            writeResponse(
                output = output,
                status = 416,
                reason = "Range Not Satisfiable",
                headers = listOf("Content-Range" to "bytes */$size", "Accept-Ranges" to "bytes"),
                body = ByteArray(0),
                contentType = "text/plain; charset=utf-8",
                headOnly = headOnly,
            )
            return
        }
        val start: Long
        val end: Long
        val partial = range is RangeResult.Partial
        if (range is RangeResult.Partial) {
            start = range.start
            end = range.end
        } else {
            start = 0L
            end = if (size > 0L) size - 1L else 0L
        }
        val length = if (size <= 0L) 0L else (end - start + 1L).coerceAtLeast(0L)
        val contentType = mimeTypeForName(resource.name)
        val input: InputStream? = if (headOnly) {
            null
        } else {
            try {
                resource.openStream()
            } catch (_: Exception) {
                writeError(output, 404, "Not Found", headOnly = false)
                return
            }
        }
        try {
            if (input != null && start > 0L) {
                skipFully(input, start)
            }
            val headers = buildList {
                add("Content-Type" to contentType)
                add("Content-Length" to length.toString())
                add("Accept-Ranges" to "bytes")
                add("Cache-Control" to "no-store")
                add("X-Content-Type-Options" to "nosniff")
                if (partial) add("Content-Range" to "bytes $start-$end/$size")
            }
            val status = if (partial) 206 else 200
            val reason = if (partial) "Partial Content" else "OK"
            writeHeaders(output, status, reason, headers)
            if (!headOnly && input != null) {
                copyLimited(input, output, length)
            }
            output.flush()
        } catch (_: Exception) {
            // 连接被客户端中断或读取失败，不再尝试写响应。
        } finally {
            runCatching { input?.close() }
        }
    }

    private fun buildDirectoryListing(path: String, entries: List<LocalWebEntry>): String {
        val displayPath = if (path.isEmpty()) "/" else "/$path/"
        val sorted = entries.sortedWith(
            compareBy<LocalWebEntry>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }),
        )
        return buildString {
            append("<!doctype html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<title>Index of ").append(escapeHtml(displayPath)).append("</title>")
            append("<style>body{font-family:sans-serif;padding:16px;line-height:1.7}code{color:#666}</style>")
            append("</head><body><h3>Index of ").append(escapeHtml(displayPath)).append("</h3><ul>")
            if (path.isNotEmpty()) {
                val parent = path.substringBeforeLast('/', "")
                val href = if (parent.isEmpty()) "/" else "/${encodePath(parent)}/"
                append("<li><a href=\"").append(href).append("\">../</a></li>")
            }
            for (entry in sorted) {
                val name = entry.name
                val href = encodePathSegment(name) + if (entry.isDirectory) "/" else ""
                append("<li><a href=\"").append(href).append("\">")
                    .append(escapeHtml(name))
                    .append(if (entry.isDirectory) "/" else "")
                    .append("</a>")
                if (!entry.isDirectory) {
                    append(" <code>(").append(entry.size).append(" B)</code>")
                }
                append("</li>")
            }
            append("</ul></body></html>")
        }
    }

    private fun writeError(output: OutputStream, status: Int, reason: String, headOnly: Boolean) {
        writeResponse(
            output = output,
            status = status,
            reason = reason,
            headers = listOf("Cache-Control" to "no-store"),
            body = "$reason\n".toByteArray(Charsets.UTF_8),
            contentType = "text/plain; charset=utf-8",
            headOnly = headOnly,
        )
    }

    private fun writeResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        headers: List<Pair<String, String>>,
        body: ByteArray,
        contentType: String,
        headOnly: Boolean,
    ) {
        val allHeaders = buildList {
            add("Content-Type" to contentType)
            add("Content-Length" to body.size.toString())
            addAll(headers)
        }
        writeHeaders(output, status, reason, allHeaders)
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun writeHeaders(
        output: OutputStream,
        status: Int,
        reason: String,
        headers: List<Pair<String, String>>,
    ) {
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        for ((name, value) in headers) {
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        builder.append("Connection: close\r\n\r\n")
        output.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
    }

    override fun close() {
        running = false
        val socket = serverSocket
        serverSocket = null
        runCatching { socket?.close() }
        acceptThread?.interrupt()
        acceptThread = null
        val toClose = synchronized(clients) { clients.toList() }
        for (client in toClose) {
            runCatching { client.close() }
        }
        clients.clear()
        executor?.shutdownNow()
        executor = null
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val buffer = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val value = input.read()
            if (value < 0) {
                return if (sawAny) buffer.toString(Charsets.ISO_8859_1.name()) else null
            }
            sawAny = true
            if (value == '\n'.code) {
                var bytes = buffer.toByteArray()
                if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes = bytes.copyOf(bytes.size - 1)
                }
                return String(bytes, Charsets.ISO_8859_1)
            }
            if (buffer.size() >= maxBytes) {
                return null
            }
            buffer.write(value)
        }
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            if (input.read() < 0) throw IOException("无法跳过请求的字节范围")
            remaining -= 1L
        }
    }

    private fun copyLimited(input: InputStream, output: OutputStream, count: Long) {
        if (count <= 0L) return
        var remaining = count
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read.toLong()
        }
    }

    companion object {
        private const val LOOPBACK = "127.0.0.1"
        private const val LAN_WILDCARD = "0.0.0.0"
        private const val MAX_CLIENT_THREADS = 12
        private const val CLIENT_SO_TIMEOUT_MS = 15_000
        private const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
    }
}

internal sealed interface PathParseResult {
    data class Ok(val path: ParsedRequestPath) : PathParseResult
    data object Forbidden : PathParseResult
    data object BadRequest : PathParseResult
}

internal data class ParsedRequestPath(
    val normalized: String,
    val directoryHint: Boolean,
)

internal fun parseRequestPath(target: String): PathParseResult {
    if (target.isEmpty()) return PathParseResult.BadRequest
    if (target.any { it.code < 0x20 || it.code == 0x7F }) return PathParseResult.BadRequest
    val noFragment = target.substringBefore('#')
    val rawPath = noFragment.substringBefore('?').ifEmpty { "/" }
    if (!rawPath.startsWith("/")) return PathParseResult.BadRequest
    val decoded = try {
        URLDecoder.decode(rawPath.replace("+", "%2B"), Charsets.UTF_8.name())
    } catch (_: Exception) {
        return PathParseResult.BadRequest
    }
    if (decoded.indexOf('\u0000') >= 0 || decoded.indexOf('\\') >= 0) {
        return PathParseResult.BadRequest
    }
    val parts = ArrayList<String>()
    for (segment in decoded.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> return PathParseResult.Forbidden
            else -> parts.add(segment)
        }
    }
    val normalized = parts.joinToString("/")
    val directoryHint = decoded.endsWith("/") || normalized.isEmpty()
    return PathParseResult.Ok(ParsedRequestPath(normalized, directoryHint))
}

internal sealed interface RangeResult {
    data object None : RangeResult
    data class Partial(val start: Long, val end: Long) : RangeResult
    data object Unsatisfiable : RangeResult
}

internal fun parseRangeHeader(header: String?, size: Long): RangeResult {
    val value = header?.trim().orEmpty()
    if (value.isEmpty()) return RangeResult.None
    if (!value.startsWith("bytes=", ignoreCase = true)) return RangeResult.None
    val spec = value.substringAfter('=').trim()
    if (spec.isEmpty() || spec.contains(',')) return RangeResult.None
    if (size <= 0L) return RangeResult.Unsatisfiable
    val dash = spec.indexOf('-')
    if (dash < 0) return RangeResult.None
    val startPart = spec.substring(0, dash).trim()
    val endPart = spec.substring(dash + 1).trim()
    if (startPart.isEmpty() && endPart.isEmpty()) return RangeResult.None
    if (startPart.isEmpty()) {
        val suffix = endPart.toLongOrNull() ?: return RangeResult.None
        if (suffix <= 0L) return RangeResult.Unsatisfiable
        val start = (size - suffix).coerceAtLeast(0L)
        return RangeResult.Partial(start, size - 1L)
    }
    val start = startPart.toLongOrNull() ?: return RangeResult.None
    if (start < 0L) return RangeResult.None
    if (start >= size) return RangeResult.Unsatisfiable
    val end = if (endPart.isEmpty()) {
        size - 1L
    } else {
        val parsedEnd = endPart.toLongOrNull() ?: return RangeResult.None
        if (parsedEnd < start) return RangeResult.Unsatisfiable
        parsedEnd.coerceAtMost(size - 1L)
    }
    return RangeResult.Partial(start, end)
}

internal fun mimeTypeForName(name: String): String {
    val dot = name.lastIndexOf('.')
    val ext = if (dot >= 0 && dot < name.length - 1) {
        name.substring(dot + 1).lowercase(Locale.ROOT)
    } else {
        ""
    }
    return when (ext) {
        "html", "htm", "xhtml" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js", "mjs", "cjs" -> "text/javascript; charset=utf-8"
        "json", "map" -> "application/json; charset=utf-8"
        "xml" -> "application/xml; charset=utf-8"
        "txt", "md", "markdown", "log", "csv", "tsv", "ini", "conf", "toml", "yaml", "yml", "obj", "mtl" ->
            "text/plain; charset=utf-8"
        "wasm" -> "application/wasm"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "bmp" -> "image/bmp"
        "ico" -> "image/x-icon"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg", "oga" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "ogv" -> "video/ogg"
        "glb" -> "model/gltf-binary"
        "gltf" -> "model/gltf+json"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "hdr" -> "application/octet-stream"
        else -> "application/octet-stream"
    }
}

private fun normalizeRelativePath(raw: String): String? {
    val replaced = raw.replace('\\', '/')
    if (replaced.startsWith("/")) return null
    val parts = ArrayList<String>()
    for (segment in replaced.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> return null
            else -> parts.add(segment)
        }
    }
    return parts.joinToString("/")
}

private fun joinRelative(parent: String, child: String): String = when {
    parent.isEmpty() -> child
    child.isEmpty() -> parent
    else -> "$parent/$child"
}

private fun encodePath(path: String): String =
    path.split('/').joinToString("/") { encodePathSegment(it) }

private fun encodePathSegment(segment: String): String =
    URLEncoder.encode(segment, Charsets.UTF_8.name()).replace("+", "%20")

private fun escapeHtml(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}
