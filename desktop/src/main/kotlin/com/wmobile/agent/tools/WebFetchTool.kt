package com.wmobile.agent.tools

import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.browser.WebFetchRenderPolicy
import com.wmobile.agent.browser.WebRenderEngine
import com.wmobile.agent.browser.WebRenderMode
import com.wmobile.agent.browser.WebRenderRequest
import com.wmobile.agent.browser.WebRenderResult
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebFetchConfigStore
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.isValidHttpUrl
import com.wmobile.agent.network.enforceLocalhostOnlyCleartext
import com.wmobile.agent.network.WebFetchCallResult
import com.wmobile.agent.network.WebFetchService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private const val MAX_RESPONSE_BYTES = 5L * 1024L * 1024L
private const val MAX_EXTRACTED_LINKS = 100

private enum class FetchProvider(val value: String) {
    LOCAL("local"),
    DEEPSEEK("deepseek"),
}

private enum class FetchMode(val value: String) {
    STATIC("static"),
    RENDER("render"),
    SCREENSHOT("screenshot"),
}

private enum class FetchOutput(val value: String) {
    INLINE("inline"),
    FILE("file"),
}

private enum class FetchContent(val value: String) {
    TEXT("text"),
    HTML("html"),
}

private data class FetchParams(
    val originalUrl: String,
    val url: HttpUrl?,
    val provider: FetchProvider,
    val mode: FetchMode,
    val output: FetchOutput,
    val content: FetchContent,
    val path: String?,
    val timeoutSeconds: Int,
    val waitMillis: Int,
    val maxChars: Int,
    val fullPage: Boolean,
    val selector: String?,
    val waitForSelector: String?,
    val viewportWidth: Int,
    val viewportHeight: Int,
    val deviceScaleFactor: Double,
)

private data class ProcessedText(
    val content: String,
    val contentType: String,
)

private data class RenderFileAccess(
    val normalizedUrl: String,
    val allowedFileRoot: String,
)

private class ResponseTooLargeException : IOException("响应体超过大小限制")

class WebFetchTool(
    private val renderEngine: WebRenderEngine,
    private val configStore: WebFetchConfigStore,
    private val fetchService: WebFetchService,
    private val baseClient: OkHttpClient = defaultClient(),
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "web_fetch",
        description = "获取指定 http/https 网页内容；provider=local 的 render/screenshot 也支持打开当前工作区内的 file:// 本地 HTML 文件。" +
            "选择供应商前可用 web_provider_status 查询配置状态。" +
            "如果 DeepSeek 已正确配置且任务只需要静态网页正文或 Markdown，应优先使用 provider=deepseek；" +
            "供应商未配置、已禁用或调用失败时，应对同一任务改用 provider=local 回退；" +
            "需要原始 HTML、JavaScript 渲染、截图或供应商无法满足的其他要求时，也使用 provider=local。" +
            "provider 选择获取方式：" +
            "local（默认）在本机直接请求或使用 Playwright Chromium 无头浏览器渲染，支持 static/render/screenshot 与 text/html；" +
            "deepseek 使用“设置 → 网页与浏览器（网页获取）”中配置的 DeepSeek Fetch API 静态获取网页并返回 Markdown，" +
            "仅支持 mode=static 和 content=text，不支持 render、screenshot 或 content=html，" +
            "未配置或禁用时不会发请求，成功请求可能计费，需要 JavaScript 渲染或截图时请改用 local。" +
            "mode=static（默认）用 OkHttp 静态请求并解析 HTML；" +
            "mode=render 用无头 Chromium 执行 JavaScript 后提取渲染结果；" +
            "mode=screenshot 渲染页面并截图返回 PNG 图片。" +
            "provider=local 且 mode=render/screenshot 时，url 还支持当前本地工作区内的 file:// 绝对路径；" +
            "file:// 页面只能加载工作区内的本地子资源，静态获取与 deepseek 不支持 file://；" +
            "包含 ES Module、fetch 或跨文件资源的页面仍建议使用本地 http://127.0.0.1 静态服务（可在“H5 调试”页启动）。" +
            "output=inline（默认）直接返回文本或图片附件，output=file 保存到工作区（省略 path 时自动使用 .agent/web/ 目录，deepseek 默认扩展名为 .md）。" +
            "content=text（默认）返回可读文本，content=html 返回原始或渲染后的 HTML（截图模式忽略，deepseek 不支持）。" +
            "selector 可选：render 时只提取该 CSS 选择器匹配的元素文本/HTML，screenshot 时只截取该元素。" +
            "waitForSelector 可选：render/screenshot 时等待该 CSS 选择器对应元素可见后再读取/截图。" +
            "整个操作默认超时 10 秒（timeoutSeconds 范围 1～120）；render/screenshot 在页面完成后额外等待 waitMillis（默认 500 毫秒，计入总超时）；" +
            "viewportWidth/viewportHeight/deviceScaleFactor 可调整无头浏览器视口（默认 1280x800 @1x）。" +
            "maxChars（默认 30000）仅用于 inline 文本截断；fullPage（默认 false）仅用于截图完整页面（超出 32768px 或 6400 万像素时截取顶部并在结果中说明）。" +
            "不支持包含用户名或密码的 URL。更复杂的浏览器交互（点击、输入、PDF、Cookie、控制台/网络日志）请使用 browser 工具。",
        parameters = objectSchema(
            properties = mapOf(
                "url" to stringSchema("要获取的网页地址：有效的 http/https URL（不能包含用户名或密码）；provider=local 且 mode=render/screenshot 时也支持当前本地工作区内的 file:// 绝对路径"),
                "provider" to stringEnumSchema(
                    "获取供应商：local（默认，本机静态请求/无头渲染/截图，不依赖外部 API）、" +
                        "deepseek（使用设置中的 DeepSeek Fetch API 静态获取并返回 Markdown，仅支持 mode=static、content=text，可能计费）",
                    listOf("local", "deepseek"),
                ),
                "mode" to stringEnumSchema(
                    "获取模式：static（默认，静态 HTTP 请求）、render（Chromium 无头渲染后提取，仅 local）、screenshot（Chromium 渲染并截图，仅 local）",
                    listOf("static", "render", "screenshot"),
                ),
                "output" to stringEnumSchema(
                    "输出方式：inline（默认，直接返回内容或图片附件）、file（保存到工作区）",
                    listOf("inline", "file"),
                ),
                "content" to stringEnumSchema(
                    "内容类型：text（默认，提取可读文本；deepseek 返回 Markdown）、html（原始或渲染后 HTML，仅 local）；截图模式忽略",
                    listOf("text", "html"),
                ),
                "path" to stringSchema("可选输出路径，仅在 output=file 时有意义；省略时自动生成 .agent/web/<时间戳>-<URLhash>.<扩展名>（deepseek 为 .md）"),
                "selector" to stringSchema("可选 CSS 选择器，仅 local render/screenshot 支持：render 只提取匹配元素的文本/HTML，screenshot 只截取匹配元素"),
                "waitForSelector" to stringSchema("可选 CSS 选择器，仅 local render/screenshot 支持：等待该元素可见后再读取/截图，可减少用固定 waitMillis 等待的时间"),
                "viewportWidth" to integerSchema("无头浏览器视口宽度（仅 local render/screenshot），默认 1280，范围 320～7680", minimum = 320, maximum = 7680),
                "viewportHeight" to integerSchema("无头浏览器视口高度（仅 local render/screenshot），默认 800，范围 240～7680", minimum = 240, maximum = 7680),
                "deviceScaleFactor" to stringSchema("无头浏览器设备像素比（仅 local render/screenshot），默认 1.0，范围 0.5～4.0"),
                "timeoutSeconds" to integerSchema(
                    "整个 web_fetch 操作的超时时间（秒），默认 10，范围 1～120",
                    minimum = 1,
                    maximum = 120,
                ),
                "waitMillis" to integerSchema(
                    "render/screenshot 在页面完成并提交视觉状态后额外等待的毫秒数，默认 500，范围 0～10000；计入总超时",
                    minimum = 0,
                    maximum = 10000,
                ),
                "maxChars" to integerSchema(
                    "output=inline 文本正文的最大字符数，默认 30000，范围 1000～100000",
                    minimum = 1000,
                    maximum = 100000,
                ),
                "fullPage" to booleanSchema("仅 screenshot 模式：是否尝试截取完整页面，默认 false"),
            ),
            required = listOf("url"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val params = parseArguments(arguments)
        val outcome = withTimeoutOrNull(params.timeoutSeconds * 1000L) {
            fetch(params, context)
        }
        outcome ?: ToolResult(
            "web_fetch 操作超时（${params.timeoutSeconds} 秒）",
            isError = true,
        )
    }

    private suspend fun fetch(params: FetchParams, context: ToolContext): ToolResult =
        when (params.provider) {
            FetchProvider.DEEPSEEK -> fetchDeepSeek(params, context)
            FetchProvider.LOCAL -> when (params.mode) {
                FetchMode.STATIC -> fetchStatic(params, context)
                FetchMode.RENDER -> fetchRendered(params, context)
                FetchMode.SCREENSHOT -> fetchScreenshot(params, context)
            }
        }

    private fun parseArguments(arguments: JsonObject): FetchParams {
        val rawUrl = arguments.optionalString("url") ?: throw IllegalArgumentException("缺少必需参数：url")
        val trimmedUrl = rawUrl.trim()
        if (trimmedUrl.isEmpty()) throw IllegalArgumentException("参数 url 不能为空")
        val url = parseFetchUrl(trimmedUrl)
        val provider = parseProvider(arguments.optionalString("provider") ?: FetchProvider.LOCAL.value)
        val mode = parseMode(arguments.optionalString("mode") ?: FetchMode.STATIC.value)
        val output = parseOutput(arguments.optionalString("output") ?: FetchOutput.INLINE.value)
        val content = parseContent(arguments.optionalString("content") ?: FetchContent.TEXT.value)
        if (provider == FetchProvider.DEEPSEEK) {
            if (mode != FetchMode.STATIC) {
                throw IllegalArgumentException(
                    "参数冲突：provider=deepseek 仅支持 mode=static（当前 mode=${mode.value}）；" +
                        "如需 render 或 screenshot 请改用 provider=local"
                )
            }
            if (content != FetchContent.TEXT) {
                throw IllegalArgumentException(
                    "参数冲突：provider=deepseek 返回 Markdown，仅支持 content=text，不支持 content=html；" +
                        "请改用 content=text 或 provider=local"
                )
            }
        }
        if (url == null && (provider == FetchProvider.DEEPSEEK || mode == FetchMode.STATIC)) {
            throw IllegalArgumentException(
                "参数 url 无效：file:// 仅支持 provider=local 的 mode=render/screenshot（静态获取与 deepseek 仅支持 http/https）",
            )
        }
        val path = arguments.optionalString("path")?.takeIf { it.isNotBlank() }
        val timeoutSeconds = arguments.optionalInt("timeoutSeconds") ?: 10
        if (timeoutSeconds !in 1..120) {
            throw IllegalArgumentException("参数 timeoutSeconds 必须在 1～120 之间（当前 $timeoutSeconds）")
        }
        val waitMillis = arguments.optionalInt("waitMillis") ?: 500
        if (waitMillis !in 0..10000) {
            throw IllegalArgumentException("参数 waitMillis 必须在 0～10000 之间（当前 $waitMillis）")
        }
        val maxChars = arguments.optionalInt("maxChars") ?: 30000
        if (maxChars !in 1000..100000) {
            throw IllegalArgumentException("参数 maxChars 必须在 1000～100000 之间（当前 $maxChars）")
        }
        val fullPage = arguments.optionalBoolean("fullPage") ?: false
        val selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() }
        val waitForSelector = arguments.optionalString("waitForSelector")?.trim()?.takeIf { it.isNotEmpty() }
        val viewportWidth = arguments.optionalInt("viewportWidth") ?: 1280
        if (viewportWidth !in 320..7680) {
            throw IllegalArgumentException("参数 viewportWidth 必须在 320～7680 之间（当前 $viewportWidth）")
        }
        val viewportHeight = arguments.optionalInt("viewportHeight") ?: 800
        if (viewportHeight !in 240..7680) {
            throw IllegalArgumentException("参数 viewportHeight 必须在 240～7680 之间（当前 $viewportHeight）")
        }
        val deviceScaleFactor = when (val element = arguments["deviceScaleFactor"]) {
            null, is kotlinx.serialization.json.JsonNull -> 1.0
            is kotlinx.serialization.json.JsonPrimitive -> element.content.trim().toDoubleOrNull()
                ?: throw IllegalArgumentException("参数 deviceScaleFactor 必须是数字（0.5～4.0）")
            else -> throw IllegalArgumentException("参数 deviceScaleFactor 必须是数字（0.5～4.0）")
        }
        if (deviceScaleFactor !in 0.5..4.0) {
            throw IllegalArgumentException("参数 deviceScaleFactor 必须在 0.5～4.0 之间（当前 $deviceScaleFactor）")
        }
        val visualOptionsUsed = selector != null || waitForSelector != null
        if (visualOptionsUsed && (provider == FetchProvider.DEEPSEEK || mode == FetchMode.STATIC)) {
            throw IllegalArgumentException(
                "参数冲突：selector、waitForSelector 仅支持 provider=local 的 mode=render/screenshot",
            )
        }
        if (fullPage && selector != null) {
            throw IllegalArgumentException("参数冲突：fullPage 与 selector 不能同时使用（元素截图不支持整页）")
        }
        return FetchParams(
            originalUrl = trimmedUrl,
            url = url,
            provider = provider,
            mode = mode,
            output = output,
            content = content,
            path = path,
            timeoutSeconds = timeoutSeconds,
            waitMillis = waitMillis,
            maxChars = maxChars,
            fullPage = fullPage,
            selector = selector,
            waitForSelector = waitForSelector,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            deviceScaleFactor = deviceScaleFactor,
        )
    }

    private fun parseFetchUrl(raw: String): HttpUrl? {
        val schemePrefix = raw.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
        if (schemePrefix == "file") {
            if (raw.any { it.code < 0x20 || it.code == 0x7F }) {
                throw IllegalArgumentException("参数 url 无效：file:// 地址包含非法控制字符")
            }
            WebFetchRenderPolicy.resolveFileUrl(raw)
                ?: throw IllegalArgumentException("参数 url 无效：不是合法的 file:// 绝对路径")
            return null
        }
        if (raw.any { it.isWhitespace() }) {
            throw IllegalArgumentException("参数 url 无效：地址不能包含空白字符")
        }
        val uri = try {
            URI(raw)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException("参数 url 无效：不是合法的 http/https 地址")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("参数 url 无效：仅支持 http/https 地址，或 render/screenshot 使用当前工作区内的 file:// 地址")
        }
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
            throw IllegalArgumentException("参数 url 无效：不支持包含用户名或密码的 URL")
        }
        val url = raw.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("参数 url 无效：不是合法的 http/https 地址")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IllegalArgumentException("参数 url 无效：不支持包含用户名或密码的 URL")
        }
        if (url.host.isBlank()) {
            throw IllegalArgumentException("参数 url 无效：缺少主机名")
        }
        val host = url.host
        if (!url.isHttps && !EndpointSecurityPolicy.isLocalHost(host)) {
            throw IllegalArgumentException("参数 url 无效：仅支持 https:// 地址（本机地址可使用 http://）")
        }
        return url
    }

    private fun parseProvider(raw: String): FetchProvider {
        val value = raw.trim().lowercase(Locale.ROOT)
        return FetchProvider.entries.firstOrNull { it.value == value }
            ?: throw IllegalArgumentException("参数 provider 无效：$raw（可选值：local、deepseek）")
    }

    private fun parseMode(raw: String): FetchMode {
        val value = raw.trim().lowercase(Locale.ROOT)
        return FetchMode.entries.firstOrNull { it.value == value }
            ?: throw IllegalArgumentException("参数 mode 无效：$raw（可选值：static、render、screenshot）")
    }

    private fun parseOutput(raw: String): FetchOutput {
        val value = raw.trim().lowercase(Locale.ROOT)
        return FetchOutput.entries.firstOrNull { it.value == value }
            ?: throw IllegalArgumentException("参数 output 无效：$raw（可选值：inline、file）")
    }

    private fun parseContent(raw: String): FetchContent {
        val value = raw.trim().lowercase(Locale.ROOT)
        return FetchContent.entries.firstOrNull { it.value == value }
            ?: throw IllegalArgumentException("参数 content 无效：$raw（可选值：text、html）")
    }

    private suspend fun fetchDeepSeek(params: FetchParams, context: ToolContext): ToolResult {
        val status = configStore.getConfigStatus()
        val config = when (status) {
            WebFetchConfigStatus.NotConfigured -> {
                return ToolResult(
                    "网页获取尚未配置：请前往“设置 → 网页与浏览器（网页获取）”填写 DeepSeek API Key、API 地址并保存启用。",
                    isError = true,
                )
            }
            is WebFetchConfigStatus.DecryptionFailed -> {
                return ToolResult(status.message, isError = true)
            }
            is WebFetchConfigStatus.Ready -> status.config
        }
        if (!config.enabled) {
            return ToolResult(
                "网页获取已禁用：请前往“设置 → 网页与浏览器（网页获取）”启用后重试。",
                isError = true,
            )
        }
        if (config.apiKey.isBlank()) {
            return ToolResult(
                "网页获取未配置 API Key：请前往“设置 → 网页与浏览器（网页获取）”填写 API Key 后重试。",
                isError = true,
            )
        }
        if (!isValidHttpUrl(config.baseUrl)) {
            return ToolResult(
                "网页获取 API 地址无效：请前往“设置 → 网页与浏览器（网页获取）”填写有效的 http/https 地址。",
                isError = true,
            )
        }
        EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint(config.baseUrl)?.let { error ->
            return ToolResult("网页获取 API 地址无效：$error。", isError = true)
        }
        currentCoroutineContext().ensureActive()
        return when (
            val result = fetchService.fetch(
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                url = params.originalUrl,
                timeoutSeconds = params.timeoutSeconds,
            )
        ) {
            is WebFetchCallResult.Failure -> ToolResult(result.message, isError = true)
            is WebFetchCallResult.Success -> deliverTextResult(
                params = params,
                context = context,
                content = result.content,
                contentType = "text/markdown",
                modeLabel = FetchMode.STATIC.value,
                finalUrl = params.originalUrl,
                title = result.title?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }

    private suspend fun fetchStatic(params: FetchParams, context: ToolContext): ToolResult {
        val httpUrl = params.url
            ?: return ToolResult("内部错误：静态获取不支持 file:// 地址", isError = true)
        val timeoutSeconds = params.timeoutSeconds.toLong()
        val client = baseClient.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(httpUrl)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.5")
            .get()
            .build()
        return when (val outcome = executeStaticRequest(client, request, params.timeoutSeconds)) {
            is StaticOutcome.Failure -> ToolResult(outcome.message, isError = true)
            is StaticOutcome.Success -> {
                currentCoroutineContext().ensureActive()
                val processed = processStaticBody(outcome, params.content)
                currentCoroutineContext().ensureActive()
                deliverTextResult(
                    params = params,
                    context = context,
                    content = processed.content,
                    contentType = processed.contentType,
                    modeLabel = FetchMode.STATIC.value,
                    finalUrl = outcome.finalUrl,
                )
            }
        }
    }

    private suspend fun executeStaticRequest(
        client: OkHttpClient,
        request: Request,
        timeoutSeconds: Int,
    ): StaticOutcome = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val message = when {
                    call.isCanceled() -> "网页请求已取消"
                    e is SocketTimeoutException || e is InterruptedIOException ||
                        e.message?.contains("timeout", ignoreCase = true) == true ->
                        "网页请求超时（$timeoutSeconds 秒）"
                    else -> "网页请求失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
                }
                continuation.resume(StaticOutcome.Failure(message))
            }

            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) {
                    response.close()
                    return
                }
                val finalUrl = response.request.url.toString()
                val outcome = try {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            val reason = resp.message.takeIf { it.isNotBlank() }
                            val suffix = if (reason != null) " $reason" else ""
                            StaticOutcome.Failure(
                                "获取网页失败：HTTP ${resp.code}$suffix（最终 URL: $finalUrl）",
                            )
                        } else {
                            val body = resp.body
                            val contentLength = body?.contentLength() ?: -1L
                            if (contentLength > MAX_RESPONSE_BYTES) {
                                StaticOutcome.Failure(
                                    "网页响应体超过 5 MB 限制（最终 URL: $finalUrl）",
                                )
                            } else {
                                val bytes = readLimitedBody(resp)
                                val contentType = resp.header("Content-Type")
                                StaticOutcome.Success(
                                    finalUrl = finalUrl,
                                    contentType = contentType,
                                    bytes = bytes,
                                    headerCharset = charsetFromContentType(contentType),
                                )
                            }
                        }
                    }
                } catch (e: ResponseTooLargeException) {
                    call.cancel()
                    StaticOutcome.Failure("网页响应体超过 5 MB 限制（最终 URL: $finalUrl）")
                } catch (e: IOException) {
                    if (call.isCanceled()) {
                        StaticOutcome.Failure("网页请求已取消")
                    } else if (e is SocketTimeoutException || e is InterruptedIOException) {
                        StaticOutcome.Failure("网页请求超时（$timeoutSeconds 秒）")
                    } else {
                        StaticOutcome.Failure(
                            "读取网页响应失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                        )
                    }
                } catch (e: Exception) {
                    StaticOutcome.Failure(
                        "读取网页响应失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    )
                }
                if (continuation.isActive) {
                    continuation.resume(outcome)
                }
            }
        })
    }

    private fun readLimitedBody(response: Response): ByteArray {
        val stream = response.body?.byteStream() ?: return ByteArray(0)
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) throw ResponseTooLargeException()
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    private fun processStaticBody(outcome: StaticOutcome.Success, content: FetchContent): ProcessedText {
        val mediaType = outcome.contentType?.toMediaTypeOrNull()
        val isHtml = isHtmlContentType(mediaType) || (mediaType == null && looksLikeHtml(outcome.bytes))
        if (!isHtml) {
            val charset = outcome.headerCharset ?: Charsets.UTF_8
            val text = String(outcome.bytes, charset)
            val contentType = outcome.contentType?.takeIf { it.isNotBlank() }
                ?: "text/plain; charset=${charset.name()}"
            return ProcessedText(text, contentType)
        }
        val document = try {
            Jsoup.parse(
                ByteArrayInputStream(outcome.bytes),
                outcome.headerCharset?.name(),
                outcome.finalUrl,
            )
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "解析 HTML 失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
            )
        }
        val detectedCharset = document.charset() ?: outcome.headerCharset ?: Charsets.UTF_8
        val rawHtml = String(outcome.bytes, detectedCharset)
        val contentType = buildContentTypeLabel(outcome.contentType, detectedCharset)
        val bodyText = if (content == FetchContent.HTML) {
            rawHtml
        } else {
            extractReadableText(document)
        }
        return ProcessedText(bodyText, contentType)
    }

    private fun isHtmlContentType(mediaType: okhttp3.MediaType?): Boolean {
        val type = mediaType?.type?.lowercase(Locale.ROOT) ?: return false
        val subtype = mediaType.subtype.lowercase(Locale.ROOT)
        return (type == "text" && subtype == "html") ||
            (type == "application" && subtype == "xhtml+xml")
    }

    private fun looksLikeHtml(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val length = minOf(bytes.size, 512)
        val prefix = String(bytes, 0, length, Charsets.ISO_8859_1)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .take(64)
            .lowercase(Locale.ROOT)
        return prefix.startsWith("<!doctype html") ||
            prefix.startsWith("<html") ||
            prefix.startsWith("<head") ||
            prefix.startsWith("<body")
    }

    private fun buildContentTypeLabel(header: String?, charset: java.nio.charset.Charset): String {
        val value = header?.trim().orEmpty()
        return when {
            value.isEmpty() -> "text/html; charset=${charset.name()}"
            value.contains("charset", ignoreCase = true) -> value
            else -> "$value; charset=${charset.name()}"
        }
    }

    private fun extractReadableText(document: Document): String {
        applyBaseHref(document)
        val title = document.title().trim()
        val copy = document.clone()
        copy.select("script, style, noscript, template, svg, canvas").remove()
        val links = LinkedHashMap<String, String>()
        var linksTruncated = false
        for (anchor in copy.select("a[href]")) {
            val absoluteUrl = anchor.absUrl("href").trim()
            if (absoluteUrl.isEmpty()) continue
            val scheme = absoluteUrl.substringBefore(':', missingDelimiterValue = "")
                .lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") continue
            val label = anchor.text().trim().ifBlank { absoluteUrl }
            if (links.containsKey(absoluteUrl)) continue
            if (links.size >= MAX_EXTRACTED_LINKS) {
                linksTruncated = true
                continue
            }
            links[absoluteUrl] = label
        }
        val body = copy.body()
        val bodyText = (body ?: copy).text().trim()
        return buildString {
            if (title.isNotEmpty()) appendLine("标题：$title")
            appendLine("正文：")
            append(if (bodyText.isEmpty()) "（无正文）" else bodyText)
            if (links.isNotEmpty()) {
                append("\n\n链接：\n")
                links.forEach { (url, text) ->
                    append("- ").append(text).append(" -> ").append(url).append('\n')
                }
                if (linksTruncated) {
                    append("…（链接超过 $MAX_EXTRACTED_LINKS 个，仅保留前 $MAX_EXTRACTED_LINKS 个）")
                }
            }
        }.trimEnd()
    }

    private fun applyBaseHref(document: Document) {
        val base = document.selectFirst("base[href]") ?: return
        val href = base.attr("href").trim()
        if (href.isEmpty()) return
        val resolved = runCatching {
            val baseUri = document.baseUri()
            baseUri.toHttpUrlOrNull()?.resolve(href)?.toString()
                ?: URI(baseUri).resolve(href).toString()
        }.getOrNull()
        if (!resolved.isNullOrBlank()) {
            document.setBaseUri(resolved)
        }
    }

    private fun charsetFromContentType(contentType: String?): java.nio.charset.Charset? {
        if (contentType.isNullOrBlank()) return null
        val mediaType = contentType.toMediaTypeOrNull() ?: return null
        val name = mediaType.parameter("charset")?.trim()?.trim('"') ?: return null
        if (name.isEmpty()) return null
        return runCatching { java.nio.charset.Charset.forName(name) }.getOrNull()
    }

    private fun resolveRenderFileAccess(url: String, context: ToolContext): Result<RenderFileAccess?> {
        if (WebFetchRenderPolicy.schemeOf(url) != "file") return Result.success(null)
        val workspace = context.workspace
        val rootPath = workspace.rootPath.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalArgumentException("当前工作区未配置本地路径，无法打开 file:// 文件"))
        val root = runCatching { File(rootPath).canonicalFile }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("当前工作区路径无效：$rootPath"))
        if (!root.isDirectory) {
            return Result.failure(IllegalArgumentException("当前工作区目录不存在：$rootPath"))
        }
        val file = WebFetchRenderPolicy.resolveFileUrl(url)
            ?: return Result.failure(IllegalArgumentException("参数 url 无效：不是合法的 file:// 绝对路径"))
        if (!WebFetchRenderPolicy.isWithinRoot(file, root)) {
            return Result.failure(IllegalArgumentException("file:// 地址超出当前工作区范围：${file.path}"))
        }
        if (!file.exists()) {
            return Result.failure(IllegalArgumentException("工作区文件不存在：${file.path}"))
        }
        if (!file.isFile) {
            return Result.failure(IllegalArgumentException("file:// 只能打开工作区内的普通文件：${file.path}"))
        }
        return Result.success(
            RenderFileAccess(
                normalizedUrl = file.toPath().toUri().toString(),
                allowedFileRoot = root.absolutePath,
            ),
        )
    }

    private suspend fun fetchRendered(params: FetchParams, context: ToolContext): ToolResult {
        val mode = if (params.content == FetchContent.HTML) {
            WebRenderMode.HTML
        } else {
            WebRenderMode.TEXT
        }
        val fileAccess = resolveRenderFileAccess(params.originalUrl, context).getOrElse { error ->
            return ToolResult(error.message?.takeIf { it.isNotBlank() } ?: "无法打开本地文件", isError = true)
        }
        val result = renderEngine.render(
            WebRenderRequest(
                url = fileAccess?.normalizedUrl ?: params.originalUrl,
                mode = mode,
                waitMillis = params.waitMillis,
                fullPage = false,
                allowedFileRoot = fileAccess?.allowedFileRoot,
                waitForSelector = params.waitForSelector,
                selector = params.selector,
                viewportWidth = params.viewportWidth,
                viewportHeight = params.viewportHeight,
                deviceScaleFactor = params.deviceScaleFactor,
                timeoutMillis = params.timeoutSeconds * 1000L,
            ),
        )
        return when (result) {
            is WebRenderResult.Failure -> ToolResult(result.message, isError = true)
            is WebRenderResult.Content -> {
                val contentType = if (params.content == FetchContent.HTML) {
                    "text/html（渲染后 DOM）"
                } else {
                    "text/plain（渲染后正文）"
                }
                deliverTextResult(
                    params = params,
                    context = context,
                    content = result.text,
                    contentType = contentType,
                    modeLabel = FetchMode.RENDER.value,
                    finalUrl = result.finalUrl,
                )
            }
            is WebRenderResult.Screenshot -> ToolResult("内部错误：渲染模式返回了截图结果", isError = true)
        }
    }

    private suspend fun fetchScreenshot(params: FetchParams, context: ToolContext): ToolResult {
        val fileAccess = resolveRenderFileAccess(params.originalUrl, context).getOrElse { error ->
            return ToolResult(error.message?.takeIf { it.isNotBlank() } ?: "无法打开本地文件", isError = true)
        }
        val result = renderEngine.render(
            WebRenderRequest(
                url = fileAccess?.normalizedUrl ?: params.originalUrl,
                mode = WebRenderMode.SCREENSHOT,
                waitMillis = params.waitMillis,
                fullPage = params.fullPage,
                allowedFileRoot = fileAccess?.allowedFileRoot,
                waitForSelector = params.waitForSelector,
                selector = params.selector,
                viewportWidth = params.viewportWidth,
                viewportHeight = params.viewportHeight,
                deviceScaleFactor = params.deviceScaleFactor,
                timeoutMillis = params.timeoutSeconds * 1000L,
            ),
        )
        return when (result) {
            is WebRenderResult.Failure -> ToolResult(result.message, isError = true)
            is WebRenderResult.Screenshot -> deliverScreenshotResult(params, context, result)
            is WebRenderResult.Content -> ToolResult("内部错误：截图模式返回了文本结果", isError = true)
        }
    }

    private fun deliverTextResult(
        params: FetchParams,
        context: ToolContext,
        content: String,
        contentType: String,
        modeLabel: String,
        finalUrl: String,
        title: String? = null,
    ): ToolResult = when (params.output) {
        FetchOutput.INLINE -> {
            val body = if (content.length > params.maxChars) {
                truncateInlineContent(content, params.maxChars)
            } else {
                content
            }
            val metadata = buildString {
                appendLine("原始 URL: ${params.originalUrl}")
                appendLine("最终 URL: $finalUrl")
                if (params.provider == FetchProvider.DEEPSEEK) {
                    appendLine("Provider: deepseek")
                    appendLine("标题: ${title ?: "（无标题）"}")
                }
                appendLine("模式: $modeLabel")
                appendLine("内容类型: $contentType")
                appendLine("输出: inline（文本）")
            }
            ToolResult(metadata + "\n" + body)
        }
        FetchOutput.FILE -> writeTextFile(
            params = params,
            context = context,
            content = content,
            contentType = contentType,
            modeLabel = modeLabel,
            finalUrl = finalUrl,
            title = title,
        )
    }

    private fun writeTextFile(
        params: FetchParams,
        context: ToolContext,
        content: String,
        contentType: String,
        modeLabel: String,
        finalUrl: String,
        title: String? = null,
    ): ToolResult {
        val fs = WorkspaceFs(context.workspace.rootPath)
        val extension = when {
            params.provider == FetchProvider.DEEPSEEK -> "md"
            params.content == FetchContent.HTML -> "html"
            else -> "txt"
        }
        val targetPath = params.path ?: defaultWebPath(extension, finalUrl)
        val entry = fs.resolveEntry(targetPath)
        if (entry.exists && entry.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法写入文件：${entry.relativePath}")
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        fs.writeBytes(entry, bytes)
        return ToolResult(
            buildString {
                appendLine("已保存网页内容到工作区")
                appendLine("原始 URL: ${params.originalUrl}")
                appendLine("最终 URL: $finalUrl")
                if (params.provider == FetchProvider.DEEPSEEK) {
                    appendLine("Provider: deepseek")
                    appendLine("标题: ${title ?: "（无标题）"}")
                }
                appendLine("模式: $modeLabel")
                appendLine("内容类型: $contentType")
                appendLine("路径: ${entry.relativePath}")
                entry.file?.let { file ->
                    if (file.path != entry.relativePath) appendLine("绝对路径: ${file.path}")
                }
                append("大小: ${formatByteSize(bytes.size.toLong())}（${bytes.size} 字节）")
            },
        )
    }

    private fun deliverScreenshotResult(
        params: FetchParams,
        context: ToolContext,
        screenshot: WebRenderResult.Screenshot,
    ): ToolResult = when (params.output) {
        FetchOutput.INLINE -> {
            val cacheFile = writeScreenshotCache(context, screenshot.pngBytes)
            val attachment = Attachment(
                displayName = "web_fetch.png",
                path = cacheFile.path,
                mimeType = "image/png",
                kind = AttachmentKind.IMAGE,
            )
            ToolResult(
                content = buildScreenshotMetadata(
                    params = params,
                    screenshot = screenshot,
                    outputLabel = "inline（图片附件）",
                    pathLabel = "缓存文件",
                    pathValue = cacheFile.path,
                    extraLine = null,
                ),
                attachments = listOf(attachment),
            )
        }
        FetchOutput.FILE -> {
            val fs = WorkspaceFs(context.workspace.rootPath)
            val targetPath = params.path ?: defaultWebPath("png", screenshot.finalUrl)
            val entry = fs.resolveEntry(targetPath)
            if (entry.exists && entry.isDirectory) {
                throw IllegalArgumentException("目标路径是目录，无法写入文件：${entry.relativePath}")
            }
            fs.writeBytes(entry, screenshot.pngBytes)
            val attachmentFile = entry.file ?: throw IllegalStateException("文件信息缺失：${entry.relativePath}")
            val attachment = Attachment(
                displayName = entry.name.ifBlank { attachmentFile.name },
                path = attachmentFile.path,
                mimeType = "image/png",
                kind = AttachmentKind.IMAGE,
            )
            val extra = buildString {
                entry.file?.let { file ->
                    if (file.path != entry.relativePath) append("绝对路径: ${file.path}\n")
                }
            }.trimEnd()
            ToolResult(
                content = buildScreenshotMetadata(
                    params = params,
                    screenshot = screenshot,
                    outputLabel = "file（已保存到工作区）",
                    pathLabel = "路径",
                    pathValue = entry.relativePath,
                    extraLine = extra.takeIf { it.isNotEmpty() },
                ),
                attachments = listOf(attachment),
            )
        }
    }

    private fun buildScreenshotMetadata(
        params: FetchParams,
        screenshot: WebRenderResult.Screenshot,
        outputLabel: String,
        pathLabel: String,
        pathValue: String,
        extraLine: String?,
    ): String = buildString {
        appendLine("原始 URL: ${params.originalUrl}")
        appendLine("最终 URL: ${screenshot.finalUrl}")
        appendLine("模式: screenshot")
        appendLine("内容类型: image/png")
        appendLine("输出: $outputLabel")
        appendLine("尺寸: ${screenshot.width} x ${screenshot.height}")
        appendLine("大小: ${formatByteSize(screenshot.pngBytes.size.toLong())}（${screenshot.pngBytes.size} 字节）")
        appendLine("$pathLabel: $pathValue")
        if (extraLine != null) appendLine(extraLine)
        if (params.fullPage) {
            val truncatedLabel = if (screenshot.fullPageTruncated) "（已截断）" else "（完整）"
            appendLine("fullPage: true$truncatedLabel")
        } else {
            appendLine("fullPage: false")
        }
        if (screenshot.fullPageTruncated) {
            appendLine(
                "说明: 完整页面高度约 ${screenshot.requestedHeight} px，超过最大高度 32768 px 或 6400 万像素限制" +
                    "（当前宽度下最多 ${screenshot.maxAllowedHeight} px），仅截取顶部 ${screenshot.height} px。",
            )
        }
        append("图片已作为附件提供，可直接查看。")
    }

    private fun writeScreenshotCache(context: ToolContext, bytes: ByteArray): File {
        val sessionDirName = sanitizeSessionDir(context.sessionId)
        val baseCache = context.paths?.cacheDir?.toFile()
            ?: File(System.getProperty("java.io.tmpdir"), "wmobile-agent-cache")
        val dir = File(File(baseCache, "web_fetch"), sessionDirName)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IOException("无法创建截图缓存目录：${dir.absolutePath}")
        }
        val file = File(dir, UUID.randomUUID().toString() + ".png")
        try {
            FileOutputStream(file).use { output ->
                output.write(bytes)
                output.flush()
            }
        } catch (e: IOException) {
            file.delete()
            throw IOException("无法写入截图缓存：${e.message?.takeIf { it.isNotBlank() } ?: "写入失败"}", e)
        }
        return file
    }

    private fun sanitizeSessionDir(sessionId: String): String = buildString {
        for (ch in sessionId.take(80)) {
            append(if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_')
        }
    }.ifBlank { "session" }

    private fun defaultWebPath(extension: String, url: String): String {
        val hash = urlHash(url)
        return ".agent/web/${System.currentTimeMillis()}-$hash.$extension"
    }

    private fun urlHash(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(8)
        for (index in 0 until 4) {
            val value = digest[index].toInt() and 0xFF
            if (value < 0x10) builder.append('0')
            builder.append(value.toString(16))
        }
        return builder.toString()
    }

    private fun truncateInlineContent(text: String, maxChars: Int): String {
        val originalLength = text.length
        var actualReturned = maxChars
        var suffix = truncationSuffix(originalLength, actualReturned)
        var prefixLength = (maxChars - suffix.length).coerceAtLeast(0)
        var prefix = takeSafely(text, prefixLength)
        actualReturned = prefix.length + suffix.length
        if (actualReturned != maxChars) {
            suffix = truncationSuffix(originalLength, actualReturned)
            prefixLength = (maxChars - suffix.length).coerceAtLeast(0)
            prefix = takeSafely(text, prefixLength)
            actualReturned = prefix.length + suffix.length
            if (actualReturned != maxChars) {
                suffix = truncationSuffix(originalLength, actualReturned)
            }
        }
        return prefix + suffix
    }

    private fun truncationSuffix(originalLength: Int, actualReturned: Int): String =
        "\n\n…（内容过长已截断：原始 $originalLength 字符，实际返回 $actualReturned 字符）"

    private fun takeSafely(text: String, length: Int): String {
        if (length <= 0) return ""
        if (length >= text.length) return text
        var end = length
        if (text[end - 1].isHighSurrogate() && end < text.length) {
            end -= 1
        }
        return text.substring(0, end)
    }

    private sealed interface StaticOutcome {
        data class Success(
            val finalUrl: String,
            val contentType: String?,
            val bytes: ByteArray,
            val headerCharset: java.nio.charset.Charset?,
        ) : StaticOutcome

        data class Failure(val message: String) : StaticOutcome
    }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().enforceLocalhostOnlyCleartext().build()
    }
}
