package com.wmobile.agent.network

import com.wmobile.agent.domain.WebSearchResultItem
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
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

sealed interface WebSearchCallResult {
    data class Success(val results: List<WebSearchResultItem>) : WebSearchCallResult
    data class Failure(val message: String) : WebSearchCallResult
}

interface WebSearchService {
    suspend fun search(
        baseUrl: String,
        apiKey: String,
        query: String,
        count: Int,
        includeContent: Boolean,
        timeoutSeconds: Int,
    ): WebSearchCallResult
}

@Serializable
private data class SearchRequest(
    val query: String,
    val count: Int,
    @SerialName("need_content") val needContent: Boolean,
)

@Serializable
private data class SearchResponse(
    val results: List<WebSearchResultItem>? = null,
)

private class ResponseTooLargeException : IOException("响应体超过大小限制")

class DeepSeekWebSearchService(
    private val baseClient: OkHttpClient = defaultClient(),
) : WebSearchService {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

    override suspend fun search(
        baseUrl: String,
        apiKey: String,
        query: String,
        count: Int,
        includeContent: Boolean,
        timeoutSeconds: Int,
    ): WebSearchCallResult {
        val url = baseUrl.trim().toHttpUrlOrNull()
            ?: return WebSearchCallResult.Failure(
                "搜索 API 地址无效：请前往“设置 → 网页与浏览器（网页搜索）”配置有效的 http/https 地址"
            )
        val timeout = timeoutSeconds.coerceIn(1, 120).toLong()
        val client = baseClient.newBuilder()
            .callTimeout(timeout, TimeUnit.SECONDS)
            .connectTimeout(timeout, TimeUnit.SECONDS)
            .readTimeout(timeout, TimeUnit.SECONDS)
            .writeTimeout(timeout, TimeUnit.SECONDS)
            .build()
        val payload = json.encodeToString(
            SearchRequest(
                query = query,
                count = count,
                needContent = includeContent,
            )
        )
        val request = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .header("Content-Type", "application/json; charset=utf-8")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            return WebSearchCallResult.Failure("搜索 API 地址无效：请前往“设置 → 网页与浏览器（网页搜索）”检查 API 地址")
        }
        val cleanKey = apiKey.trim()
        return when (val response = execute(client, request, timeoutSeconds, cleanKey)) {
            is CallOutcome.Failure -> WebSearchCallResult.Failure(response.message)
            is CallOutcome.Success -> parseSuccess(response.body)
        }
    }

    private fun parseSuccess(body: String): WebSearchCallResult {
        val parsed = try {
            json.decodeFromString<SearchResponse>(body)
        } catch (e: Exception) {
            return WebSearchCallResult.Failure("解析搜索结果失败：响应格式不符合预期")
        }
        return WebSearchCallResult.Success(parsed.results.orEmpty())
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
                    call.isCanceled() -> "搜索请求已取消"
                    e is SocketTimeoutException || e is InterruptedIOException ||
                        e.message?.contains("timeout", ignoreCase = true) == true ->
                        "搜索请求超时（${timeoutSeconds} 秒）"
                    else -> "搜索请求失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}"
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
                            throw ResponseTooLargeException()
                        }
                        val bodyText = readLimitedBody(resp)
                        if (resp.isSuccessful) {
                            CallOutcome.Success(bodyText)
                        } else {
                            CallOutcome.Failure(formatHttpError(resp.code, bodyText, apiKey))
                        }
                    }
                } catch (e: ResponseTooLargeException) {
                    call.cancel()
                    CallOutcome.Failure("搜索响应体超过 5 MB 限制")
                } catch (e: IOException) {
                    if (call.isCanceled()) {
                        CallOutcome.Failure("搜索请求已取消")
                    } else if (e is SocketTimeoutException || e is InterruptedIOException) {
                        CallOutcome.Failure("搜索请求超时（${timeoutSeconds} 秒）")
                    } else {
                        CallOutcome.Failure("读取搜索响应失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}")
                    }
                } catch (e: Exception) {
                    CallOutcome.Failure("读取搜索响应失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}")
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
                if (total > MAX_RESPONSE_BYTES) throw ResponseTooLargeException()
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
            code == 429 -> "请求过于频繁或已限速（429）$detail"
            code in 500..599 -> "搜索服务暂时不可用（HTTP $code）$detail"
            else -> "搜索请求失败（HTTP $code）$detail"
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
