package com.wmobile.agent.remote

import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.network.withProviderEndpointPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ModelRelayException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class ModelRelayResponseHead(
    val status: Int,
    val headers: Map<String, String>,
)

data class ModelRelayHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun bodyText(): String = String(body, StandardCharsets.UTF_8)
}

/**
 * 端到端加密模型中转传输层：手机作为 client 角色，共享长轮询接收循环，
 * 按 rid 分发解密后的响应流。所有业务载荷只以密文形式经过中继。
 */
class ModelRelayTransport(
    baseClient: OkHttpClient = OkHttpClient(),
) {
    private val baseClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
    private val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLock = Any()
    private val connections = HashMap<String, RelayConnection>()

    suspend fun open(
        provider: ProviderConfig,
        method: String,
        path: String,
        body: ByteArray? = null,
    ): ModelRelayExchange {
        ModelRelayConfig.validate(provider)?.let { throw ModelRelayException(it) }
        val keys = ModelRelayE2E.deriveKeys(provider.e2eRelayKey)
            ?: throw ModelRelayException("端到端密钥无效")
        val upperMethod = method.trim().uppercase(Locale.ROOT)
        if (!isAllowedRoute(upperMethod, path)) {
            throw ModelRelayException("不支持的模型中转接口：$upperMethod $path")
        }
        val payload = when (upperMethod) {
            "GET" -> null
            "POST" -> {
                if (body == null || body.isEmpty()) throw ModelRelayException("请求体为空")
                if (body.size > ModelRelayE2E.MAX_REQUEST_BYTES) {
                    throw ModelRelayException("请求体超过 8 MiB 大小限制")
                }
                body
            }
            else -> throw ModelRelayException("不支持的模型中转接口：$upperMethod $path")
        }
        val relayBaseUrl = ModelRelayConfig.relayBaseUrl(provider.baseUrl)
        if (relayBaseUrl.isEmpty()) throw ModelRelayException("中转服务器地址无效")
        val deviceId = provider.e2eRelayDeviceId.trim()
        val token = provider.apiKey.trim()
        val connection = connectionFor(
            provider = provider,
            relayBaseUrl = relayBaseUrl,
            deviceId = deviceId,
            token = token,
            keys = keys,
        )
        val request = RelayRequest(
            rid = ModelRelayE2E.randomRid(),
            keys = keys,
            deviceId = deviceId,
        )
        try {
            connection.submit(request, upperMethod, path, payload)
        } catch (e: CancellationException) {
            connection.abortPending(request)
            throw e
        } catch (t: Throwable) {
            connection.abortPending(request)
            if (t is ModelRelayException) throw t
            throw ModelRelayException(
                "发送模型中转请求失败：${sanitizeRelayText(t.message ?: t.javaClass.simpleName, provider)}",
                t,
            )
        }
        return ModelRelayExchange(connection, request)
    }

    private fun connectionFor(
        provider: ProviderConfig,
        relayBaseUrl: String,
        deviceId: String,
        token: String,
        keys: ModelRelayKeys,
    ): RelayConnection {
        val normalizedKey = ModelRelayE2E.normalizeKey(provider.e2eRelayKey)
        val fingerprint = listOf(
            relayBaseUrl,
            token,
            normalizedKey,
            deviceId,
            provider.allowCleartext.toString(),
        ).joinToString("\u0000")
        val key = "${provider.id}\u0000$fingerprint"
        synchronized(connectionLock) {
            connections[key]?.let { existing ->
                if (!existing.isRetired()) return existing
                connections.remove(key)
            }
            val staleKeys = connections.entries
                .filter { (_, conn) -> conn.providerId == provider.id && conn.key != key }
                .map { it.key }
            staleKeys.forEach { staleKey ->
                connections.remove(staleKey)?.retire()
            }
            val http = baseClient.withProviderEndpointPolicy(
                allowCleartext = provider.allowCleartext,
                restrictDns = relayBaseUrl.startsWith("http://", ignoreCase = true),
            )
            val connection = RelayConnection(
                key = key,
                providerId = provider.id,
                relayBaseUrl = relayBaseUrl,
                token = token,
                deviceId = deviceId,
                keys = keys,
                http = http,
                sendScope = sendScope,
            )
            connections[key] = connection
            return connection
        }
    }

    companion object {
        const val RESPONSE_IDLE_TIMEOUT_MS = 5 * 60 * 1000L
        const val RELAY_WAIT_SECONDS = 20

        private fun isAllowedRoute(method: String, path: String): Boolean =
            (method == "GET" && path == "/models") ||
                (method == "POST" && path == "/chat/completions")
    }
}

class ModelRelayExchange internal constructor(
    private val connection: RelayConnection,
    private val request: RelayRequest,
) {
    suspend fun awaitResponse(): ModelRelayResponseHead {
        while (true) {
            when (val event = nextEvent()) {
                is RelayEvent.Head -> return event.head
                is RelayEvent.Body -> abortLocal("端到端响应协议错误：响应数据出现在状态码之前")
                is RelayEvent.Error -> throw event.error
                RelayEvent.End -> abortLocal("端到端响应协议错误：响应在状态码之前结束")
                null -> throw ModelRelayException("模型响应流意外中断")
            }
        }
    }

    suspend fun readBodyChunk(): ByteArray? {
        while (true) {
            when (val event = nextEvent()) {
                is RelayEvent.Body -> return event.bytes
                is RelayEvent.Head -> Unit
                is RelayEvent.Error -> throw event.error
                RelayEvent.End -> return null
                null -> throw ModelRelayException("模型响应流意外中断")
            }
        }
    }

    suspend fun collectBody(): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val chunk = readBodyChunk() ?: break
            if (chunk.isNotEmpty()) out.write(chunk)
        }
        return out.toByteArray()
    }

    suspend fun collectResponse(): ModelRelayHttpResponse {
        val head = awaitResponse()
        val body = collectBody()
        return ModelRelayHttpResponse(head.status, head.headers, body)
    }

    fun cancel() {
        val shouldCancel = request.markCancelledByClient()
        connection.removeActive(request)
        if (shouldCancel) connection.sendCancelAsync(request)
    }

    fun release() {
        request.markReleased()
        connection.removeActive(request)
    }

    private suspend fun nextEvent(): RelayEvent? {
        val result = withTimeoutOrNull(ModelRelayTransport.RESPONSE_IDLE_TIMEOUT_MS) {
            request.channel.receiveCatching()
        }
        if (result == null) {
            val error = ModelRelayException("等待电脑端模型响应超时，请重试")
            val shouldCancel = request.markFailedLocal(null)
            connection.removeActive(request)
            if (shouldCancel) connection.sendCancelAsync(request)
            throw error
        }
        if (result.isClosed && result.getOrNull() == null) {
            val cause = result.exceptionOrNull()
            if (cause != null) {
                throw ModelRelayException("模型响应流中断：${cause.message ?: "未知错误"}", cause)
            }
            return null
        }
        return result.getOrNull()
    }

    private fun abortLocal(message: String): Nothing {
        val error = ModelRelayException(message)
        val shouldCancel = request.markFailedLocal(error)
        connection.removeActive(request)
        if (shouldCancel) connection.sendCancelAsync(request)
        throw error
    }
}

internal sealed interface RelayEvent {
    data class Head(val head: ModelRelayResponseHead) : RelayEvent
    data class Body(val bytes: ByteArray) : RelayEvent
    data object End : RelayEvent
    data class Error(val error: Throwable) : RelayEvent
}

internal class RelayRequest(
    val rid: String,
    val keys: ModelRelayKeys,
    val deviceId: String,
) {
    private val stateLock = Any()
    private var outboundSeq = 0L
    private var framesSent = 0
    private var cancelFrameRequested = false
    private var responseSeen = false
    var terminal: Boolean = false
        private set
    var terminalError: Throwable? = null
        private set
    var expectedInboundSeq: Long = 1L

    val channel = Channel<RelayEvent>(Channel.UNLIMITED)

    val isTerminal: Boolean
        get() = synchronized(stateLock) { terminal }

    fun nextOutboundSeq(): Long = synchronized(stateLock) { ++outboundSeq }

    fun markFrameSent() = synchronized(stateLock) { framesSent += 1 }

    fun setResponseSeen(): Boolean = synchronized(stateLock) {
        if (terminal || responseSeen) {
            false
        } else {
            responseSeen = true
            true
        }
    }

    fun emitEvent(event: RelayEvent): Boolean = synchronized(stateLock) {
        if (terminal) return false
        channel.trySend(event)
        true
    }

    fun emitHostTerminal(event: RelayEvent): Boolean = synchronized(stateLock) {
        if (terminal) return false
        terminal = true
        if (event is RelayEvent.Error) terminalError = event.error
        cancelFrameRequested = true
        channel.trySend(event)
        channel.close()
        true
    }

    /**
     * 本端失败/超时/协议错误时调用；返回是否需要尽力发送 cancel 控制帧。
     */
    fun markFailedLocal(error: Throwable? = null): Boolean = synchronized(stateLock) {
        if (terminal) return false
        terminal = true
        if (error != null) terminalError = error
        val shouldCancel = framesSent > 0 && !cancelFrameRequested
        cancelFrameRequested = true
        if (error != null) channel.trySend(RelayEvent.Error(error))
        channel.close()
        shouldCancel
    }

    fun markCancelledByClient(): Boolean = synchronized(stateLock) {
        if (terminal) return false
        terminal = true
        val shouldCancel = framesSent > 0 && !cancelFrameRequested
        cancelFrameRequested = true
        channel.close()
        shouldCancel
    }

    fun markReleased(): Boolean = synchronized(stateLock) {
        if (terminal) return false
        terminal = true
        cancelFrameRequested = true
        channel.close()
        true
    }
}

internal class RelayConnection(
    val key: String,
    val providerId: String,
    private val relayBaseUrl: String,
    private val token: String,
    private val deviceId: String,
    private val keys: ModelRelayKeys,
    private val http: OkHttpClient,
    private val sendScope: CoroutineScope,
) {
    private val stateLock = Any()
    private val controlMutex = Mutex()
    private val requests = LinkedHashMap<String, RelayRequest>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deviceQuery = URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name())
    private var initialized = false
    private var pollJob: Job? = null
    private var generation = 0L
    private var hostOnline: Boolean? = null
    private var retired = false

    fun isRetired(): Boolean = synchronized(stateLock) { retired }

    fun retire() {
        var jobToCancel: Job? = null
        synchronized(stateLock) {
            retired = true
            if (requests.isEmpty()) {
                initialized = false
                generation += 1
                jobToCancel = pollJob
                pollJob = null
            }
        }
        jobToCancel?.cancel()
    }

    suspend fun submit(
        request: RelayRequest,
        method: String,
        path: String,
        body: ByteArray?,
    ) {
        synchronized(stateLock) {
            requests[request.rid] = request
        }
        ensurePolling()
        sendRequestFrames(request, method, path, body)
    }

    fun abortPending(request: RelayRequest) {
        val shouldCancel = request.markFailedLocal(null)
        removeActive(request)
        if (shouldCancel) sendCancelAsync(request)
    }

    fun removeActive(request: RelayRequest) {
        var jobToCancel: Job? = null
        synchronized(stateLock) {
            requests.remove(request.rid)
            if (requests.isEmpty()) {
                initialized = false
                generation += 1
                jobToCancel = pollJob
                pollJob = null
            }
        }
        jobToCancel?.cancel()
    }

    fun sendCancelAsync(request: RelayRequest) {
        val plaintext = ModelRelayE2E.makeControlFrame(
            buildJsonObject { put("type", "cancel") },
        )
        sendScope.launch {
            try {
                val seq = request.nextOutboundSeq()
                val frame = ModelRelayE2E.encryptFrame(
                    keys = keys,
                    dir = ModelRelayE2E.DIR_C2H,
                    device = deviceId,
                    rid = request.rid,
                    seq = seq,
                    plaintext = plaintext,
                )
                postFrameWithRetry(ModelRelayE2E.encodeJson(frame), maxAttempts = 1)
            } catch (_: Throwable) {
                // Best effort only.
            }
        }
    }

    private suspend fun ensurePolling() {
        controlMutex.withLock {
            var ready = false
            var cachedOnline: Boolean? = null
            synchronized(stateLock) {
                ready = initialized && pollJob?.isActive == true
                cachedOnline = hostOnline
            }
            if (ready) {
                if (cachedOnline == false) {
                    throw ModelRelayException(ModelRelayConfig.HOST_OFFLINE_MESSAGE)
                }
                return
            }
            val gen = synchronized(stateLock) {
                generation += 1
                initialized = false
                val oldJob = pollJob
                pollJob = null
                oldJob?.cancel()
                generation
            }
            val init = fetchLatest(gen)
            if (init.hostOnline == false) {
                synchronized(stateLock) {
                    if (gen == generation) hostOnline = false
                }
                throw ModelRelayException(ModelRelayConfig.HOST_OFFLINE_MESSAGE)
            }
            var shouldStart = false
            synchronized(stateLock) {
                if (gen == generation && requests.isNotEmpty()) {
                    initialized = true
                    hostOnline = init.hostOnline
                    shouldStart = true
                }
            }
            if (!shouldStart) return
            val job = scope.launch {
                pollLoop(gen, init.head)
            }
            synchronized(stateLock) {
                if (gen == generation && initialized) {
                    pollJob = job
                } else {
                    job.cancel()
                }
            }
        }
    }

    private suspend fun fetchLatest(gen: Long): RelayPollData {
        val start = System.currentTimeMillis()
        var attempt = 0
        var lastError: Throwable? = null
        while (currentCoroutineContext().isActive) {
            val active = synchronized(stateLock) { gen == generation && requests.isNotEmpty() }
            if (!active) throw CancellationException("request cancelled")
            try {
                val url = "$relayBaseUrl/api/client/recv?device=$deviceQuery&after=latest&wait=0"
                val response = executeGet(url)
                if (response.status == 401 || response.status == 403) {
                    throw ModelRelayException(authMessage(response.status))
                }
                if (response.status != 200) {
                    throw IOException("中继返回 HTTP ${response.status}")
                }
                val obj = ModelRelayE2E.parseJsonObject(response.body)
                    ?: throw IOException("中继响应格式无效")
                if (obj.booleanField("ok") != true) {
                    throw IOException("中继返回错误")
                }
                val head = obj.numberField("head") ?: 0L
                val online = obj.booleanField("hostOnline")
                return RelayPollData(
                    head = head,
                    hostOnline = online,
                    messages = emptyList(),
                    gap = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (t is ModelRelayException) throw t
                lastError = t
                if (System.currentTimeMillis() - start >= INIT_RETRY_WINDOW_MS) {
                    throw ModelRelayException(
                        "无法连接模型中继服务器：${sanitizeRelayText(t.message ?: t.javaClass.simpleName)}",
                        t,
                    )
                }
                attempt += 1
                delay(minOf(1000L, 250L * attempt))
            }
        }
        throw ModelRelayException(
            "无法连接模型中继服务器：${sanitizeRelayText(lastError?.message ?: "未知错误")}",
            lastError,
        )
    }

    private suspend fun pollLoop(gen: Long, startCursor: Long) {
        var cursor = startCursor
        var failureSince = 0L
        var failureAttempts = 0
        try {
            while (currentCoroutineContext().isActive) {
                val active = synchronized(stateLock) {
                    gen == generation && initialized && requests.isNotEmpty()
                }
                if (!active) break
                val url = "$relayBaseUrl/api/client/recv?device=$deviceQuery&after=$cursor&wait=${ModelRelayTransport.RELAY_WAIT_SECONDS}"
                try {
                    val response = executeGet(url)
                    if (response.status == 401 || response.status == 403) {
                        failAllAndStop(gen) { ModelRelayException(authMessage(response.status)) }
                        break
                    }
                    if (response.status != 200) {
                        throw IOException("中继返回 HTTP ${response.status}")
                    }
                    val obj = ModelRelayE2E.parseJsonObject(response.body)
                        ?: throw IOException("中继响应格式无效")
                    if (obj.booleanField("ok") != true) {
                        throw IOException("中继返回错误")
                    }
                    failureSince = 0L
                    failureAttempts = 0
                    val head = obj.numberField("head")
                    val online = obj.booleanField("hostOnline")
                    if (online != null) {
                        synchronized(stateLock) {
                            if (gen == generation) hostOnline = online
                        }
                    }
                    if (online == false) {
                        failAllAndStop(gen) {
                            ModelRelayException(ModelRelayConfig.HOST_OFFLINE_MESSAGE)
                        }
                        break
                    }
                    if (obj.booleanField("gap") == true) {
                        failAllAndStop(gen) { ModelRelayException("模型中继消息队列出现缺口，请重试") }
                        if (head != null) cursor = head
                        continue
                    }
                    val messages = obj["messages"] as? JsonArray
                    if (messages != null) {
                        for (element in messages) {
                            if (!currentCoroutineContext().isActive) break
                            val msg = element as? JsonObject ?: continue
                            val payload = msg["payload"] as? JsonObject ?: continue
                            handleIncomingFrame(payload)
                        }
                    }
                    if (head != null) cursor = head
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    val now = System.currentTimeMillis()
                    if (failureSince == 0L) failureSince = now
                    if (now - failureSince >= POLL_FAILURE_WINDOW_MS) {
                        failAllAndStop(gen) {
                            ModelRelayException(
                                "与模型中继服务器的连接已中断：${sanitizeRelayText(t.message ?: t.javaClass.simpleName)}",
                                t,
                            )
                        }
                        break
                    }
                    failureAttempts += 1
                    delay(minOf(1500L, 300L * failureAttempts))
                }
            }
        } finally {
            synchronized(stateLock) {
                if (gen == generation) {
                    initialized = false
                    pollJob = null
                }
            }
        }
    }

    private suspend fun failAllAndStop(gen: Long, errorFactory: () -> Throwable) {
        controlMutex.withLock {
            val active = synchronized(stateLock) { requests.values.toList() }
            active.forEach { req ->
                req.emitHostTerminal(RelayEvent.Error(errorFactory()))
                removeActive(req)
            }
            if (gen == generation) {
                var jobToCancel: Job? = null
                synchronized(stateLock) {
                    if (gen == generation) {
                        generation += 1
                        initialized = false
                        jobToCancel = pollJob
                        pollJob = null
                    }
                }
                jobToCancel?.cancel()
            }
        }
    }

    private fun handleIncomingFrame(payload: JsonObject) {
        val control = payload.stringField("control")
        if (control != null) {
            val rid = payload.stringField("rid").orEmpty()
            if (control == "key_mismatch") {
                val hostKid = payload.stringField("kid")
                val req = findRequest(rid) ?: return
                failRequestFromHost(
                    req,
                    ModelRelayException("端到端密钥不匹配（电脑端指纹：${hostKid ?: "未知"}）"),
                )
            }
            return
        }
        val rid = payload.stringField("rid") ?: return
        val request = findRequest(rid) ?: return
        if (payload.toString().toByteArray(StandardCharsets.UTF_8).size > MAX_INBOUND_FRAME_BYTES) {
            failRequestFromHost(request, ModelRelayException("电脑端响应密文帧超过大小限制"))
            return
        }
        if (payload.numberField("v")?.toInt() != ModelRelayE2E.VERSION) {
            failRequestFromHost(request, ModelRelayException("端到端加密响应帧版本不受支持"))
            return
        }
        val frameKid = payload.stringField("kid")
        if (frameKid != keys.kid) {
            failRequestFromHost(
                request,
                ModelRelayException("端到端密钥不匹配（电脑端指纹：${frameKid ?: "未知"}）"),
            )
            return
        }
        val seq = payload.numberField("seq")
        if (seq == null) {
            failRequestFromHost(request, ModelRelayException("端到端响应帧序号无效"))
            return
        }
        if (request.isTerminal) return
        val expected = request.expectedInboundSeq
        if (seq < expected) {
            // Duplicate outer delivery; ignore.
            return
        }
        if (seq > expected) {
            failRequestFromHost(
                request,
                ModelRelayException("端到端响应帧序号不连续（期望 $expected，收到 $seq）"),
            )
            return
        }
        val plaintext = try {
            ModelRelayE2E.decryptFrame(
                keys = keys,
                dir = ModelRelayE2E.DIR_H2C,
                device = deviceId,
                expectedRid = rid,
                expectedSeq = expected,
                frame = payload,
            )
        } catch (e: ModelRelayCryptoException) {
            val message = when (e.code) {
                "key_mismatch" -> "端到端密钥不匹配（电脑端指纹：${e.remoteKid ?: "未知"}）"
                "decrypt_failed" -> "端到端加密响应校验失败"
                "unsupported_version" -> "端到端加密响应帧版本不受支持"
                "invalid_nonce" -> "端到端加密响应帧格式无效（nonce）"
                else -> "端到端加密响应帧格式无效"
            }
            failRequestFromHost(request, ModelRelayException(message, e))
            return
        }
        if (request.isTerminal) return
        request.expectedInboundSeq = expected + 1
        val parsed = try {
            ModelRelayE2E.parsePlaintext(plaintext)
        } catch (e: ModelRelayCryptoException) {
            failRequestFromHost(request, ModelRelayException("端到端响应明文帧格式无效", e))
            return
        }
        when (parsed) {
            is ModelRelayPlaintext.Control -> handleResponseControl(request, parsed.control)
            is ModelRelayPlaintext.Body -> {
                if (parsed.type != ModelRelayE2E.FT_RESP_BODY) {
                    failRequestFromHost(request, ModelRelayException("端到端响应帧类型不受支持"))
                    return
                }
                if (!request.emitEvent(RelayEvent.Body(parsed.payload))) {
                    removeActive(request)
                }
            }
        }
    }

    private fun handleResponseControl(request: RelayRequest, control: JsonObject) {
        when (val type = control.stringField("type")) {
            "response" -> {
                val status = control.numberField("status")?.toInt()
                if (status == null) {
                    failRequestFromHost(request, ModelRelayException("电脑端响应缺少 HTTP 状态码"))
                    return
                }
                if (!request.setResponseSeen()) {
                    if (!request.isTerminal) {
                        failRequestFromHost(request, ModelRelayException("收到重复的响应头控制帧"))
                    }
                    return
                }
                val headers = parseHeaders(control["headers"])
                if (!request.emitEvent(RelayEvent.Head(ModelRelayResponseHead(status, headers)))) {
                    removeActive(request)
                }
            }
            "end" -> {
                request.emitHostTerminal(RelayEvent.End)
                removeActive(request)
            }
            "error" -> {
                val code = control.stringField("code").orEmpty()
                val message = control.stringField("message").orEmpty()
                val detail = message.ifBlank { code.ifBlank { "未知错误" } }
                failRequestFromHost(request, ModelRelayException("电脑端模型宿主返回错误：$detail"))
            }
            else -> {
                failRequestFromHost(
                    request,
                    ModelRelayException("电脑端返回了未知的响应控制帧：${type ?: "unknown"}"),
                )
            }
        }
    }

    private fun failRequestFromHost(request: RelayRequest, error: Throwable) {
        request.emitHostTerminal(RelayEvent.Error(error))
        removeActive(request)
    }

    private fun findRequest(rid: String): RelayRequest? = synchronized(stateLock) {
        requests[rid]
    }

    private fun parseHeaders(element: JsonElement?): Map<String, String> {
        val obj = element as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        obj.forEach { (rawName, value) ->
            val primitive = value as? JsonPrimitive ?: return@forEach
            if (primitive is JsonNull) return@forEach
            result[rawName.lowercase(Locale.ROOT)] = primitive.content
        }
        return result
    }

    private suspend fun sendRequestFrames(
        request: RelayRequest,
        method: String,
        path: String,
        body: ByteArray?,
    ) {
        val headerObj = buildJsonObject { put("content-type", "application/json") }
        val requestControl = buildJsonObject {
            put("type", "request")
            put("method", method)
            put("path", path)
            put("headers", headerObj)
        }
        sendPlaintext(request, ModelRelayE2E.makeControlFrame(requestControl))
        if (body != null) {
            var offset = 0
            while (offset < body.size) {
                if (request.isTerminal) {
                    throw request.terminalError ?: ModelRelayException("模型请求已中止")
                }
                val end = minOf(body.size, offset + ModelRelayE2E.CHUNK_BYTES)
                val chunk = body.copyOfRange(offset, end)
                sendPlaintext(
                    request,
                    ModelRelayE2E.makeBodyFrame(ModelRelayE2E.FT_REQ_BODY, chunk),
                )
                offset = end
            }
        }
        if (request.isTerminal) {
            throw request.terminalError ?: ModelRelayException("模型请求已中止")
        }
        sendPlaintext(request, ModelRelayE2E.makeControlFrame(buildJsonObject { put("type", "end") }))
    }

    private suspend fun sendPlaintext(request: RelayRequest, plaintext: ByteArray) {
        if (request.isTerminal) {
            throw request.terminalError ?: ModelRelayException("模型请求已中止")
        }
        val seq = request.nextOutboundSeq()
        val frame = ModelRelayE2E.encryptFrame(
            keys = keys,
            dir = ModelRelayE2E.DIR_C2H,
            device = deviceId,
            rid = request.rid,
            seq = seq,
            plaintext = plaintext,
        )
        val frameJson = ModelRelayE2E.encodeJson(frame)
        if (frameJson.toByteArray(StandardCharsets.UTF_8).size > MAX_OUTER_FRAME_BYTES) {
            throw ModelRelayException("加密请求帧超过大小限制")
        }
        postFrameWithRetry(frameJson, maxAttempts = 3)
        request.markFrameSent()
    }

    private suspend fun postFrameWithRetry(frameJson: String, maxAttempts: Int) {
        val url = "$relayBaseUrl/api/client/send?device=$deviceQuery"
        val bodyBytes = frameJson.toByteArray(StandardCharsets.UTF_8)
        if (bodyBytes.size > MAX_OUTER_FRAME_BYTES) {
            throw ModelRelayException("加密请求帧超过大小限制")
        }
        var lastError: Throwable? = null
        for (attempt in 0 until maxAttempts) {
            currentCoroutineContext().ensureActive()
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val response = http.newCall(request).await()
                response.use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.code == 401 || resp.code == 403) {
                        throw RelayAuthException(resp.code)
                    }
                    if (resp.code != 200) throw IOException("中继返回 HTTP ${resp.code}")
                    val obj = ModelRelayE2E.parseJsonObject(text)
                        ?: throw IOException("中继响应格式无效")
                    if (obj.booleanField("ok") != true) {
                        throw IOException(obj.stringField("error") ?: "中继返回错误")
                    }
                    return
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayAuthException) {
                throw ModelRelayException(authMessage(e.status), e)
            } catch (t: Throwable) {
                lastError = t
                if (attempt < maxAttempts - 1) {
                    delay(150L * (attempt + 1))
                }
            }
        }
        throw ModelRelayException(
            "发送加密请求失败：${sanitizeRelayText(lastError?.message ?: "未知错误")}",
            lastError,
        )
    }

    private suspend fun executeGet(url: String): RelayHttpResult {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        val response = http.newCall(request).await()
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            return RelayHttpResult(resp.code, text)
        }
    }

    private fun sanitizeRelayText(text: String): String {
        var value = text
        if (token.isNotEmpty()) value = value.replace(token, "***")
        val keyB64 = ModelRelayE2E.base64UrlEncode(keys.root)
        value = value.replace(keyB64, "***")
        value = value.replace(ModelRelayE2E.KEY_PREFIX + keyB64, "***")
        return value.take(300)
    }

    private fun authMessage(status: Int): String =
        "模型中继令牌无效，请检查 API Key（HTTP $status）"

    private data class RelayHttpResult(val status: Int, val body: String)

    private data class RelayPollData(
        val head: Long,
        val hostOnline: Boolean?,
        val messages: List<JsonObject>,
        val gap: Boolean,
    )

    private class RelayAuthException(val status: Int) : IOException("relay auth rejected")

    private companion object {
        const val INIT_RETRY_WINDOW_MS = 8_000L
        const val POLL_FAILURE_WINDOW_MS = 15_000L
        const val MAX_OUTER_FRAME_BYTES = 64 * 1024
        const val MAX_INBOUND_FRAME_BYTES = 64 * 1024
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) {
                continuation.resumeWithException(e)
            }
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) {
                continuation.resume(response)
            } else {
                response.close()
            }
        }
    })
}

private fun JsonObject.booleanField(name: String): Boolean? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return primitive.content.toBooleanStrictOrNull()
}

private fun sanitizeRelayText(text: String, provider: ProviderConfig): String {
    var value = text
    val token = provider.apiKey.trim()
    if (token.isNotEmpty()) value = value.replace(token, "***")
    val normalizedKey = ModelRelayE2E.normalizeKey(provider.e2eRelayKey)
    if (normalizedKey.isNotEmpty()) value = value.replace(normalizedKey, "***")
    val rawKey = provider.e2eRelayKey.trim()
    if (rawKey.isNotEmpty()) value = value.replace(rawKey, "***")
    return value.take(300)
}
