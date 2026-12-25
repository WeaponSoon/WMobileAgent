package com.wmobile.agent.network

import com.wmobile.agent.domain.DeepSeekBalanceInfo
import com.wmobile.agent.domain.OpenCodeGoWindow
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderQuotaData
import com.wmobile.agent.domain.ProviderQuotaKind
import com.wmobile.agent.domain.ProviderQuotaResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

interface ProviderQuotaService {
    suspend fun query(provider: ProviderConfig): ProviderQuotaResult
}

class DefaultProviderQuotaService(
    private val baseClient: OkHttpClient = defaultClient(),
) : ProviderQuotaService {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

    override suspend fun query(provider: ProviderConfig): ProviderQuotaResult {
        if (provider.e2eRelayEnabled) {
            return ProviderQuotaResult.Success(ProviderQuotaData.Unsupported)
        }
        val kind = ProviderQuotaKind.fromProviderId(provider.id)
            ?: return ProviderQuotaResult.Success(ProviderQuotaData.Unsupported)
        if (kind == ProviderQuotaKind.OPENCODE_ZEN) {
            return ProviderQuotaResult.Success(ProviderQuotaData.OpenCodeZenUnsupported)
        }
        val apiKey = provider.apiKey.trim()
        if (apiKey.isEmpty()) {
            return ProviderQuotaResult.Failure("未配置 API Key")
        }
        val url = when (kind) {
            ProviderQuotaKind.DEEPSEEK -> DEEPSEEK_BALANCE_URL
            ProviderQuotaKind.OPENCODE_GO -> OPENCODE_GO_USAGE_URL
            ProviderQuotaKind.OPENCODE_ZEN -> error("handled above")
        }
        val outcome = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                execute(url, apiKey)
            } ?: return ProviderQuotaResult.Failure("额度查询超时（${TIMEOUT_SECONDS} 秒）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ProviderQuotaResult.Failure(
                "额度查询失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}"
            )
        }
        return when (outcome) {
            is CallOutcome.Failure -> ProviderQuotaResult.Failure(outcome.message)
            is CallOutcome.Success -> when (kind) {
                ProviderQuotaKind.DEEPSEEK -> parseDeepSeek(outcome.body)
                ProviderQuotaKind.OPENCODE_GO -> parseOpenCodeGo(outcome.body)
                ProviderQuotaKind.OPENCODE_ZEN -> ProviderQuotaResult.Success(ProviderQuotaData.OpenCodeZenUnsupported)
            }
        }
    }

    private suspend fun execute(url: String, apiKey: String): CallOutcome {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: return CallOutcome.Failure("额度查询地址无效")
        val client = baseClient.newBuilder()
            .callTimeout(TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .connectTimeout(TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(parsedUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val message = when {
                        call.isCanceled() -> "额度查询请求已取消"
                        e is SocketTimeoutException || e is InterruptedIOException ||
                            e.message?.contains("timeout", ignoreCase = true) == true ->
                            "额度查询超时（${TIMEOUT_SECONDS} 秒）"
                        else -> "额度查询请求失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}"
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
                        CallOutcome.Failure("额度查询响应体超过 1 MB 限制")
                    } catch (e: IOException) {
                        if (call.isCanceled()) {
                            CallOutcome.Failure("额度查询请求已取消")
                        } else if (e is SocketTimeoutException || e is InterruptedIOException) {
                            CallOutcome.Failure("额度查询超时（${TIMEOUT_SECONDS} 秒）")
                        } else {
                            CallOutcome.Failure("读取额度查询响应失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}")
                        }
                    } catch (e: Exception) {
                        CallOutcome.Failure("读取额度查询响应失败：${sanitize(e.message ?: e.javaClass.simpleName, apiKey)}")
                    }
                    if (continuation.isActive) {
                        continuation.resume(outcome)
                    }
                }
            })
        }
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

    private fun parseDeepSeek(body: String): ProviderQuotaResult {
        val root = runCatching {
            json.parseToJsonElement(body) as? JsonObject
        }.getOrNull() ?: return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：响应不是有效的 JSON 对象")
        val available = root["is_available"].boolOrNull()
            ?: return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：响应缺少 is_available 字段")
        val infos = root["balance_infos"] as? JsonArray
            ?: return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：响应缺少 balance_infos 字段")
        val balances = mutableListOf<DeepSeekBalanceInfo>()
        for (item in infos) {
            val obj = item as? JsonObject
                ?: return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：balance_infos 包含无效条目")
            val currency = obj["currency"].stringOrNull()?.trim()
                ?: return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：余额条目缺少 currency 字段")
            if (currency.isEmpty()) {
                return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：余额条目 currency 为空")
            }
            val total = obj["total_balance"].amountOrNull()
                ?: return ProviderQuotaResult.Failure("解析 DeepSeek 余额失败：余额条目缺少 total_balance 字段")
            val granted = obj["granted_balance"].amountOrNull()
            val toppedUp = obj["topped_up_balance"].amountOrNull()
            balances += DeepSeekBalanceInfo(
                currency = currency,
                totalBalance = total,
                grantedBalance = granted,
                toppedUpBalance = toppedUp,
            )
        }
        return ProviderQuotaResult.Success(
            ProviderQuotaData.DeepSeek(
                isAvailable = available,
                balances = balances,
            )
        )
    }

    private fun parseOpenCodeGo(body: String): ProviderQuotaResult {
        val root = runCatching {
            json.parseToJsonElement(body) as? JsonObject
        }.getOrNull() ?: return ProviderQuotaResult.Failure("解析 OpenCode Go 用量失败：响应不是有效的 JSON 对象")
        val usage = root["usage"] as? JsonObject
            ?: return ProviderQuotaResult.Failure("解析 OpenCode Go 用量失败：响应缺少 usage 字段")
        val specs = listOf(
            Triple("rolling", "5小时", "rolling 窗口"),
            Triple("weekly", "每周", "weekly 窗口"),
            Triple("monthly", "每月", "monthly 窗口"),
        )
        val windows = mutableListOf<OpenCodeGoWindow>()
        for ((id, label, fieldName) in specs) {
            val window = usage[id] as? JsonObject
                ?: return ProviderQuotaResult.Failure("解析 OpenCode Go 用量失败：响应缺少 $fieldName 字段")
            val percent = window["percent"].doubleOrNull()
                ?: return ProviderQuotaResult.Failure("解析 OpenCode Go 用量失败：$fieldName 缺少 percent 字段")
            val used = percent.coerceIn(0.0, 100.0)
            windows += OpenCodeGoWindow(
                id = id,
                label = label,
                status = window["status"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                usedPercent = used,
                remainingPercent = (100.0 - used).coerceAtLeast(0.0),
                resetsAt = window["resetsAt"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        return ProviderQuotaResult.Success(ProviderQuotaData.OpenCodeGo(windows))
    }

    private fun formatHttpError(code: Int, body: String, apiKey: String): String {
        val serverMessage = runCatching {
            val root = json.parseToJsonElement(body) as? JsonObject
            val errorElement = root?.get("error")
            (errorElement as? JsonObject)?.get("message").stringOrNull()
                ?: errorElement.stringOrNull()
                ?: root?.get("message").stringOrNull()
        }.getOrNull()
        val detail = serverMessage
            ?.takeIf { it.isNotBlank() }
            ?.let { "：${sanitize(it, apiKey).take(300)}" }
            .orEmpty()
        return when {
            code == 401 -> "API Key 无效或未授权（401）$detail"
            code == 403 -> "无权访问额度查询接口（403）$detail"
            code == 404 -> "额度查询接口不存在（404）$detail"
            code == 429 -> "请求过于频繁或已限速（429）$detail"
            code in 500..599 -> "额度查询服务暂时不可用（HTTP $code）$detail"
            else -> "额度查询请求失败（HTTP $code）$detail"
        }
    }

    private fun sanitize(text: String, apiKey: String): String {
        if (apiKey.isEmpty()) return text
        return text.replace(apiKey, "***")
    }

    private fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.amountOrNull(): String? =
        stringOrNull()?.trim()?.takeIf { it.isNotEmpty() && it.toDoubleOrNull() != null }

    private fun JsonElement?.doubleOrNull(): Double? =
        stringOrNull()?.trim()?.toDoubleOrNull()

    private fun JsonElement?.boolOrNull(): Boolean? =
        stringOrNull()?.trim()?.lowercase()?.let {
            when (it) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }

    private sealed interface CallOutcome {
        data class Success(val body: String) : CallOutcome
        data class Failure(val message: String) : CallOutcome
    }

    private class ResponseTooLargeException : IOException("响应体超过大小限制")

    companion object {
        private const val DEEPSEEK_BALANCE_URL = "https://api.deepseek.com/user/balance"
        private const val OPENCODE_GO_USAGE_URL = "https://opencode.ai/zen/go/v1/usage"
        private const val TIMEOUT_SECONDS = 15
        private const val TIMEOUT_MS = 15_000L
        private const val MAX_RESPONSE_BYTES = 1L * 1024L * 1024L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder().enforceLocalhostOnlyCleartext().build()
    }
}
