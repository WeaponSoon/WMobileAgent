package com.wmobile.agent.remote

import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.normalizeRemoteRelayUrl
import com.wmobile.agent.runtime.SessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class RemoteHostPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

data class RemoteHostStatus(
    val phase: RemoteHostPhase,
    val message: String? = null,
)

/**
 * 桌面端主动外连中继服务器的客户端：通过 HTTP 长轮询接收手机命令、通过 POST 推送事件，
 * 断线自动重连；中继只负责转发 JSON，不接触本机文件、模型 Key 或工具。
 */
class RemoteHostClient(
    relayUrl: String,
    private val token: String,
    private val deviceId: String,
    e2eKey: String,
    e2eStateStore: RemoteE2EStateStore,
    repository: AgentRepository,
    sessionManager: SessionManager,
    private val scope: CoroutineScope,
    private val defaultModelIdProvider: () -> String? = { null },
    private val deviceName: String = "WMobileAgent Desktop",
    httpClient: OkHttpClient? = null,
) {
    private val baseUrl = normalizeRemoteRelayUrl(relayUrl)
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val e2e = RemoteHostE2ECodec(deviceId = deviceId, e2eKey = e2eKey, stateStore = e2eStateStore)
    private val http: OkHttpClient = httpClient ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()
    private val clientJob = kotlinx.coroutines.SupervisorJob(scope.coroutineContext[Job])
    private val clientScope = CoroutineScope(scope.coroutineContext + clientJob)
    private val controller = RemoteHostController(
        repository = repository,
        sessionManager = sessionManager,
        scope = clientScope,
        defaultModelIdProvider = defaultModelIdProvider,
        deviceName = deviceName,
        send = { payload -> sendToRelay(payload) },
    )

    private val _status = MutableStateFlow(RemoteHostStatus(RemoteHostPhase.DISCONNECTED))
    val status: StateFlow<RemoteHostStatus> = _status.asStateFlow()

    private var loopJob: Job? = null

    @Volatile
    private var stopped = false

    fun start() {
        if (loopJob?.isActive == true) return
        stopped = false
        _status.value = RemoteHostStatus(RemoteHostPhase.CONNECTING, "正在连接中继服务器…")
        loopJob = clientScope.launch(Dispatchers.IO) { runLoop() }
    }

    fun stop() {
        stopped = true
        loopJob?.cancel()
        loopJob = null
        controller.close()
        clientJob.cancel()
        _status.value = RemoteHostStatus(RemoteHostPhase.DISCONNECTED)
    }

    private suspend fun runLoop() {
        var after: Long = -1L
        var attempt = 0
        while (currentCoroutineContext().isActive && !stopped) {
            try {
                val result = pollHost(after, waitSeconds = if (after < 0) 0 else POLL_WAIT_SECONDS)
                attempt = 0
                if (after < 0) {
                    after = result.head
                    _status.value = RemoteHostStatus(RemoteHostPhase.CONNECTED, "已连接中继服务器")
                    controller.announceHost()
                    continue
                }
                if (result.head < after) {
                    // 中继重启或队列序号重置：重新对齐到最新位置。
                    after = -1L
                    continue
                }
                for (entry in result.messages) {
                    if (entry.seq > after) {
                        after = entry.seq
                        when (val decrypted = e2e.decrypt(entry.payload)) {
                            is RemoteE2EDecryptResult.Payload -> {
                                clientScope.launch { controller.handle(decrypted.payload) }
                            }
                            is RemoteE2EDecryptResult.KeyMismatch -> {
                                runCatching { postRawEnvelope(e2e.clearErrorFrame("kid_mismatch")) }
                            }
                            is RemoteE2EDecryptResult.E2ERequired -> {
                                runCatching { postRawEnvelope(e2e.clearErrorFrame("e2e_required")) }
                            }
                            RemoteE2EDecryptResult.Incomplete, RemoteE2EDecryptResult.Ignored -> Unit
                        }
                    }
                }
                if (result.gap && result.messages.isEmpty()) {
                    after = result.head
                } else if (result.head > after) {
                    after = result.head
                }
                if (_status.value.phase != RemoteHostPhase.CONNECTED) {
                    _status.value = RemoteHostStatus(RemoteHostPhase.CONNECTED, "已连接中继服务器")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnauthorizedException) {
                _status.value = RemoteHostStatus(RemoteHostPhase.ERROR, "访问令牌无效，请检查中继令牌配置")
                delay(10_000)
            } catch (e: Throwable) {
                if (!currentCoroutineContext().isActive || stopped) break
                attempt++
                val reason = friendlyError(e)
                _status.value = RemoteHostStatus(RemoteHostPhase.RECONNECTING, reason)
                delay(minOf(10_000L, 1_000L * attempt))
            }
        }
        if (!stopped && _status.value.phase != RemoteHostPhase.DISCONNECTED) {
            _status.value = RemoteHostStatus(RemoteHostPhase.DISCONNECTED)
        }
    }

    private data class PollEntry(val seq: Long, val payload: JsonObject)

    private data class PollResult(
        val head: Long,
        val gap: Boolean,
        val messages: List<PollEntry>,
    )

    private suspend fun pollHost(after: Long, waitSeconds: Int): PollResult {
        val encodedDevice = URLEncoder.encode(deviceId, "UTF-8")
        val afterParam = if (after < 0) "latest" else after.toString()
        val url = "$baseUrl/api/host/recv?device=$encodedDevice&after=$afterParam&wait=$waitSeconds"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        http.newCall(request).executeAwait().use { response ->
            if (response.code == 401 || response.code == 403) throw UnauthorizedException()
            if (!response.isSuccessful) throw IOException("中继返回 HTTP ${response.code}")
            val text = response.body?.string().orEmpty()
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse {
                throw IOException("中继响应格式无效")
            }
            if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                throw IOException("中继请求失败")
            }
            val head = root["head"]?.jsonPrimitive?.longOrNull ?: 0L
            val gap = root["gap"]?.jsonPrimitive?.booleanOrNull ?: false
            val messages = (root["messages"] as? JsonArray)?.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val seq = item["seq"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                val payload = item["payload"] as? JsonObject ?: return@mapNotNull null
                PollEntry(seq, payload)
            }.orEmpty()
            return PollResult(head = head, gap = gap, messages = messages)
        }
    }

    private suspend fun sendToRelay(payload: JsonObject) {
        for (envelope in e2e.encrypt(payload)) {
            postRawEnvelope(envelope)
        }
    }

    private suspend fun postRawEnvelope(envelope: JsonObject) {
        val encodedDevice = URLEncoder.encode(deviceId, "UTF-8")
        val url = "$baseUrl/api/host/send?device=$encodedDevice"
        val bodyText = json.encodeToString(JsonObject.serializer(), envelope)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(bodyText.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        http.newCall(request).executeAwait().use { response ->
            if (response.code == 401 || response.code == 403) throw UnauthorizedException()
            if (!response.isSuccessful) throw IOException("中继返回 HTTP ${response.code}")
        }
    }

    private suspend fun Call.executeAwait(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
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

    private fun friendlyError(error: Throwable): String {
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        return "连接中继失败：$raw"
    }

    private class UnauthorizedException : IOException("unauthorized")

    companion object {
        private const val POLL_WAIT_SECONDS = 20
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
