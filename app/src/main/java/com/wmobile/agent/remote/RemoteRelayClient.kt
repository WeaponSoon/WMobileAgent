package com.wmobile.agent.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class RemoteUnauthorizedException : IOException("访问令牌无效")

/**
 * 手机端远程中继传输层：HTTP 长轮询接收电脑端事件，POST 发送请求。
 * 所有业务请求均为 JSON 文本，不接触模型 Key 或文件内容。
 */
class RemoteRelayClient(
    private val config: RemoteRelayConfig,
) : Closeable {
    private val baseUrl = normalizeRemoteRelayUrl(config.relayUrl)
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun poll(after: String?, waitSeconds: Int): RemotePollResponse {
        val encodedDevice = URLEncoder.encode(config.deviceId, "UTF-8")
        val afterParam = after ?: "latest"
        val url = "$baseUrl/api/phone/recv?device=$encodedDevice&after=$afterParam&wait=$waitSeconds"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.token}")
            .get()
            .build()
        val text = execute(request)
        return try {
            RemoteAgentProtocol.parsePollResponse(text)
        } catch (t: Throwable) {
            throw IOException(t.message ?: "中继响应格式无效", t)
        }
    }

    suspend fun send(payload: JsonObject): Long {
        val encodedDevice = URLEncoder.encode(config.deviceId, "UTF-8")
        val url = "$baseUrl/api/phone/send?device=$encodedDevice"
        val bodyText = json.encodeToString(JsonObject.serializer(), payload)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.token}")
            .post(bodyText.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val text = execute(request)
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (t: Throwable) {
            throw IOException("中继响应格式无效", t)
        }
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            throw IOException((root["error"] as? JsonPrimitive)?.contentOrNull ?: "中继请求失败")
        }
        return (root["seq"] as? JsonPrimitive)?.longOrNull ?: 0L
    }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        val response = http.newCall(request).executeAwait()
        response.use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) throw RemoteUnauthorizedException()
            if (!resp.isSuccessful) throw IOException("中继返回 HTTP ${resp.code}")
            body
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

    override fun close() {
        runCatching { http.dispatcher.cancelAll() }
        runCatching { http.connectionPool.evictAll() }
        runCatching { http.dispatcher.executorService.shutdown() }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
