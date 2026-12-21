package com.wmobile.agent.network

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface WebFetchCallResult {
    data class Success(
        val title: String?,
        val content: String,
    ) : WebFetchCallResult

    data class Failure(val message: String) : WebFetchCallResult
}

interface WebFetchService {
    suspend fun fetch(
        baseUrl: String,
        apiKey: String,
        url: String,
        timeoutSeconds: Int,
    ): WebFetchCallResult
}

@Serializable
private data class FetchRequest(
    val url: String,
)

@Serializable
private data class FetchResponse(
    val title: String? = null,
    val content: String? = null,
)

private class FetchResponseTooLargeException : IOException("响应体超过大小限制")

class DeepSeekWebFetchService(
    private val baseClient: OkHttpClient = defaultClient(),
) : WebFetchService {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

    override suspend fun fetch(
        baseUrl: String,
        apiKey: String,
        url: String,
        timeoutSeconds: Int,
    ): WebFetchCallResult {
        val endpoint = baseUrl.trim().toHttpUrlOrNull()
            ?: return WebFetchCallResult.Failure(
                "网页获取 API 地址无效：请前往“设置 → 网页与浏览器（网页获取）”配置有效的 http/https 地址"
            )
        val timeout = timeoutSeconds.coerceIn(1, 120).toLong()
        val client = baseClient.newBuilder()
            .callTimeout(timeout, TimeUnit.SECONDS)
            .connectTimeout(timeout, TimeUnit.SECONDS)
            .readTimeout(timeout, TimeUnit.SECONDS)
            .writeTimeout(timeout, TimeUnit.SECONDS)
            .build()
        val payload = json.encodeToString(FetchRequest(url = url))
        val cleanKey = apiKey.trim()
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $cleanKey")
                .header("Content-Type", "application/json; charset=utf-8")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            return WebFetchCallResult.Failure(
                "网页获取 API 地址无效：请前往“设置 → 网页与浏览器（网页获取）”检查 API 地址"
            )
        }
        return when (val response = execute(client, request, timeoutSeconds, cleanKey)) {
            is CallOutcome.Failure -> WebFetchCallResult.Failure(response.message)
            is CallOutcome.Success -> parseSuccess(response.body, cleanKey)
        }
    }

    private fun parseSuccess(body: String, apiKey: String): WebFetchCallResult {
        val parsed = try {
            json.decodeFromString<FetchResponse>(body)
        } catch (e: Exception) {
            return WebFetchCallResult.Failure("解析网页获取结果失败：响应格式不符合预期")
        }
        val content = parsed.content
            ?: return WebFetchCallResult.Failure("解析网页获取结果失败：响应缺少 content 字段")
        return WebFetchCallResult.Success(
            title = parsed.title?.let { sanitize(it, apiKey) },
            content = content,
        )
    }

    private suspend fun execute(
        client: OkHttpClient,
        request: Request,
        timeoutSeconds: Int,
        apiKey: String,
    ): CallOutcome = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val message = when {
                    call.isCanceled() -> "网页获取请求已取消"
                    e is SocketTimeoutException || e is InterruptedIOException ||
                        e.message?.contains("timeout", ignoreCase = true) == true ->
                        "网页获取请求超时（${timeoutSeconds} 秒）"
                    else -> "网页获取请求失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}"
                }
                continuation.resume(CallOutcome.Failure(message))
            }

            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) {
                    response.close()
                    return
                }
                val outcome = try {
                    response.use { resp ->
                        val contentLength = resp.body?.contentLength() ?: -1L
                        if (contentLength > MAX_RESPONSE_BYTES) {
                            throw FetchResponseTooLargeException()
                        }
                        val bodyText = readLimitedBody(resp)
                        if (resp.isSuccessful) {
                            CallOutcome.Success(bodyText)
                        } else {
                            CallOutcome.Failure(formatHttpError(resp.code, bodyText, apiKey))
                        }
                    }
                } catch (e: FetchResponseTooLargeException) {
                    call.cancel()
                    CallOutcome.Failure("网页获取响应体超过 5 MB 限制")
                } catch (e: IOException) {
                    if (call.isCanceled()) {
                        CallOutcome.Failure("网页获取请求已取消")
                    } else if (e is SocketTimeoutException || e is InterruptedIOException) {
                        CallOutcome.Failure("网页获取请求超时（${timeoutSeconds} 秒）")
                    } else {
                        CallOutcome.Failure("读取网页获取响应失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}")
                    }
                } catch (e: Exception) {
                    CallOutcome.Failure("读取网页获取响应失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}")
                }
                if (continuation.isActive) {
                    continuation.resume(outcome)
                }
            }
        })
    }

    private fun readLimitedBody(response: Response): String {
        val stream = response.body?.byteStream() ?: return ""
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) throw FetchResponseTooLargeException()
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun formatHttpError(code: Int, body: String, apiKey: String): String {
        val serverMessage = runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            (root["error"]?.jsonObject?.get("message") as? JsonPrimitive)?.contentOrNull
                ?: (root["message"] as? JsonPrimitive)?.contentOrNull
        }.getOrNull()
        val detail = serverMessage
            ?.takeIf { it.isNotBlank() }
            ?.let { "：${sanitize(it, apiKey).take(300)}" }
            .orEmpty()
        return when {
            code == 401 -> "API Key 无效或未授权（401）$detail"
            code == 402 -> "账户余额不足（402）$detail"
            code == 403 -> "请求被安全策略拒绝（403）$detail"
            code == 404 -> "无法获取该网页的可用内容（404）$detail"
            code == 429 -> "请求过于频繁或已限速（429）$detail"
            code in 500..599 -> "网页获取服务暂时不可用（HTTP $code）$detail"
            else -> "网页获取请求失败（HTTP $code）$detail"
        }
    }

    private fun sanitize(text: String, apiKey: String): String {
        if (apiKey.isEmpty()) return text
        return text.replace(apiKey, "***")
    }

    private sealed interface CallOutcome {
        data class Success(val body: String) : CallOutcome
        data class Failure(val message: String) : CallOutcome
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 5L * 1024L * 1024L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder().enforceLocalhostOnlyCleartext().build()
    }
}
