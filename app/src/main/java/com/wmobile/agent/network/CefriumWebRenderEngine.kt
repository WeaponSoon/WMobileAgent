package com.wmobile.agent.network

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.cefrium.CefriumBrowser
import com.cefrium.CefriumChromeClient
import com.cefrium.CefriumClientCertificateCallback
import com.cefrium.CefriumConsoleMessage
import com.cefrium.CefriumDialogHandler
import com.cefrium.CefriumFileChooserCallback
import com.cefrium.CefriumFileChooserParams
import com.cefrium.CefriumJsDialogType
import com.cefrium.CefriumLoadError
import com.cefrium.CefriumNavigationClient
import com.cefrium.CefriumNavigationRequest
import com.cefrium.CefriumPermissionRequest
import com.cefrium.CefriumProfile
import com.cefrium.CefriumRenderHandler
import com.cefrium.CefriumRendererTerminationStatus
import com.cefrium.CefriumSslError
import com.wmobile.agent.domain.EndpointSecurityPolicy
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.min

/**
 * Cefrium OSR（离屏渲染）实现。
 *
 * 所有 Cefrium 调用与回调都在主线程串行执行；每次渲染使用独立临时 Profile，
 * 渲染完成后关闭 Browser、回收未使用的 renderer 并删除临时 Profile。
 */
class CefriumWebRenderEngine(
    context: Context,
) : WebRenderEngine {
    private val appContext = context.applicationContext
    private val renderMutex = Mutex()

    override suspend fun render(request: WebRenderRequest): WebRenderResult =
        renderMutex.withLock {
            val raw = withContext(Dispatchers.Main.immediate) {
                val session = RenderSession(appContext, request)
                try {
                    session.start()
                    session.await()
                } finally {
                    session.cleanup()
                }
            }
            withContext(Dispatchers.IO) {
                when (raw) {
                    is RawOutcome.Content -> decodeContent(raw)
                    is RawOutcome.Pixels -> encodeScreenshot(raw)
                    is RawOutcome.Failure -> WebRenderResult.Failure(raw.message)
                }
            }
        }

    private fun decodeContent(raw: RawOutcome.Content): WebRenderResult = try {
        val decoded = decodeJsString(raw.rawJs)
        val size = decoded.toByteArray(Charsets.UTF_8).size
        if (size > MAX_CONTENT_BYTES) {
            WebRenderResult.Failure("页面渲染内容超过 5 MB 限制（$size 字节）")
        } else {
            WebRenderResult.Content(raw.finalUrl, decoded)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        WebRenderResult.Failure(
            "解析网页脚本返回结果失败：${e.message ?: e.javaClass.simpleName}",
        )
    }

    private fun encodeScreenshot(raw: RawOutcome.Pixels): WebRenderResult = try {
        if (raw.width <= 0 || raw.height <= 0 || raw.pixels.isEmpty()) {
            return WebRenderResult.Failure("网页截图像素数据无效")
        }
        val expected = raw.width.toLong() * raw.height.toLong() * 4L
        if (expected != raw.pixels.size.toLong()) {
            return WebRenderResult.Failure(
                "网页截图像素大小不匹配：${raw.pixels.size} 字节，期望 $expected 字节",
            )
        }
        val bitmap = Bitmap.createBitmap(raw.width, raw.height, Bitmap.Config.ARGB_8888)
        try {
            // Cefrium OnPaint 返回的像素与 Bitmap.Config.ARGB_8888 的内存布局一致（RGBA）。
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(raw.pixels))
            val output = ByteArrayOutputStream()
            val compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            if (!compressed) throw IllegalStateException("PNG 压缩失败")
            WebRenderResult.Screenshot(
                finalUrl = raw.finalUrl,
                pngBytes = output.toByteArray(),
                width = raw.width,
                height = raw.height,
                fullPageTruncated = raw.fullPageTruncated,
                requestedHeight = raw.requestedHeight,
                maxAllowedHeight = raw.maxAllowedHeight,
            )
        } finally {
            bitmap.recycle()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        WebRenderResult.Failure(
            "截图编码失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
        )
    }

    private fun decodeJsString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        if (raw.length > MAX_JS_RAW_CHARS) {
            throw IllegalArgumentException("脚本返回内容超过大小限制")
        }
        val element = Json.parseToJsonElement(raw)
        return when (element) {
            is JsonPrimitive -> element.contentOrNull ?: ""
            else -> element.toString()
        }
    }

    private sealed interface RawOutcome {
        data class Content(val finalUrl: String, val rawJs: String) : RawOutcome

        data class Pixels(
            val finalUrl: String,
            val pixels: ByteArray,
            val width: Int,
            val height: Int,
            val fullPageTruncated: Boolean,
            val requestedHeight: Int,
            val maxAllowedHeight: Int,
        ) : RawOutcome

        data class Failure(val message: String) : RawOutcome
    }

    private data class Frame(
        val width: Int,
        val height: Int,
        val pixels: ByteArray,
        val sequence: Long,
    )

    private class RenderSession(
        private val context: Context,
        private val request: WebRenderRequest,
    ) {
        private val mainHandler = Handler(Looper.getMainLooper())
        private var profileName: String? = null
        private var browser: CefriumBrowser? = null
        private val density: Float
        private val osrWidth: Int
        private val osrHeight: Int

        private var continuation: CancellableContinuation<RawOutcome>? = null
        private var pendingOutcome: RawOutcome? = null
        private var finished = false
        private var cleaned = false
        private var waitScheduled = false
        private var mainNavigationAllowed = false
        private var loaded = false
        private var resizeInProgress = false
        private var finalUrl = request.url
        private val allowedFileRoot: String? = request.allowedFileRoot
            ?.takeIf { it.isNotBlank() }
            ?.let { path -> runCatching { File(path).canonicalPath }.getOrNull() }

        private var latestFrame: Frame? = null
        private var frameSequence = 0L
        private var pendingFrameAction: ((Frame) -> Unit)? = null
        private var pendingFramePredicate: ((Frame) -> Boolean)? = null
        private var pendingFrameFallback: Runnable? = null

        init {
            val metrics = context.resources.displayMetrics
            density = metrics.density.takeIf { it > 0f } ?: 1f
            osrWidth = metrics.widthPixels.takeIf { it > 0 } ?: DEFAULT_WIDTH
            osrHeight = metrics.heightPixels.takeIf { it > 0 } ?: DEFAULT_HEIGHT
        }

        fun start() {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                complete(RawOutcome.Failure("网页渲染引擎必须在主线程启动"))
                return
            }
            val name = "wmrend-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
            profileName = name
            try {
                val profile = CefriumProfile.ephemeral(name)
                val created = CefriumBrowser(osrWidth, osrHeight, density, profile)
                browser = created
                configureBrowser(created)
                created.loadUrl(request.url)
            } catch (e: Throwable) {
                complete(
                    RawOutcome.Failure(
                        "无法启动网页渲染引擎：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    ),
                )
            }
        }

        suspend fun await(): RawOutcome = suspendCancellableCoroutine { cont ->
            continuation = cont
            val pending = pendingOutcome
            if (pending != null) {
                pendingOutcome = null
                continuation = null
                cont.resume(pending)
            } else {
                cont.invokeOnCancellation {
                    mainHandler.post {
                        if (!finished) complete(RawOutcome.Failure("网页渲染已取消"))
                    }
                }
            }
        }

        private fun configureBrowser(target: CefriumBrowser) {
            target.setBackgroundColor(Color.WHITE)
            target.setMediaPlaybackRequiresUserGesture(true)
            target.setPinchToZoomEnabled(false)
            target.setRenderHandler(object : CefriumRenderHandler {
                override fun onPaint(width: Int, height: Int, pixels: ByteBuffer?) {
                    handlePaint(width, height, pixels)
                }
            })
            target.setSslErrorHandler { url, code, callback ->
                callback.cancel()
                failFromAnyThread("网页 SSL 证书错误（错误码 $code，URL: $url）")
            }
            target.setPermissionHandler { _, _, callback -> callback.respond(false) }
            target.setPopupHandler { _, _ -> false }
            target.setDownloadHandler(object : CefriumBrowser.CefriumDownloadHandler {
                override fun onBeforeDownload(
                    item: CefriumBrowser.DownloadItem?,
                    callback: CefriumBrowser.BeforeDownloadCallback?,
                ) {
                    callback?.cancel()
                }

                override fun onDownloadUpdated(item: CefriumBrowser.DownloadItem?) = Unit
            })
            target.setDialogHandler(object : CefriumDialogHandler {
                override fun onFileDialog(
                    mode: Int,
                    title: String?,
                    acceptFilters: Array<out String>?,
                    callback: CefriumDialogHandler.FileDialogCallback?,
                ) {
                    callback?.cancel()
                }
            })
            target.setChromeClient(object : CefriumChromeClient {
                override fun onJsDialog(
                    browser: CefriumBrowser?,
                    type: CefriumJsDialogType?,
                    url: String?,
                    message: String?,
                    callback: CefriumBrowser.JsDialogCallback?,
                ): Boolean {
                    val accept = type == CefriumJsDialogType.ALERT
                    callback?.continueDialog(accept, "")
                    return true
                }

                override fun onBeforeUnloadDialog(
                    browser: CefriumBrowser?,
                    message: String?,
                    isReload: Boolean,
                    callback: CefriumBrowser.JsDialogCallback?,
                ): Boolean {
                    callback?.continueDialog(true, "")
                    return true
                }

                override fun onShowFileChooser(
                    browser: CefriumBrowser?,
                    params: CefriumFileChooserParams?,
                    callback: CefriumFileChooserCallback?,
                ): Boolean {
                    callback?.cancel()
                    return true
                }

                override fun onPermissionRequest(
                    browser: CefriumBrowser?,
                    request: CefriumPermissionRequest?,
                ) {
                    request?.deny()
                }

                override fun onCreateWindow(
                    browser: CefriumBrowser?,
                    newBrowser: CefriumBrowser?,
                    url: String?,
                    userGesture: Boolean,
                ): Boolean = false

                override fun onContextMenu(browser: CefriumBrowser?, menu: com.cefrium.CefriumContextMenu?): Boolean = true

                override fun onConsoleMessage(
                    browser: CefriumBrowser?,
                    message: CefriumConsoleMessage?,
                ) = Unit
            })
            target.setRequestInterceptor(object : CefriumBrowser.RequestInterceptor {
                override fun shouldBlockRequest(
                    url: String?,
                    method: String?,
                    isMainFrame: Boolean,
                ): Boolean = handleRequestCheck(url, isMainFrame)

                override fun shouldBlockRequest(request: CefriumBrowser.ResourceRequest?): Boolean {
                    if (request == null) return true
                    // Cefrium 0.23.0 的 ResourceRequest.isMainFrame 对子资源也会返回 true，
                    // 这里必须以 resourceType / type 判断真正的主文档请求。
                    val isMain = request.resourceType == CefriumBrowser.ResourceRequest.TYPE_MAIN_FRAME ||
                        request.resourceType == CefriumBrowser.ResourceRequest.TYPE_NAVIGATION_PRELOAD_MAIN_FRAME ||
                        request.type == com.cefrium.CefriumResourceType.MAIN_FRAME
                    return handleRequestCheck(request.url, isMain)
                }
            })
            target.setNavigationClient(object : CefriumNavigationClient {
                override fun onBeforeNavigate(
                    browser: CefriumBrowser?,
                    request: CefriumNavigationRequest?,
                ): Boolean {
                    val url = request?.url
                    val isMain = request?.isForMainFrame ?: true
                    val allowed = if (isMain) {
                        val allowBlank = !mainNavigationAllowed && url.equals("about:blank", ignoreCase = true)
                        allowBlank || isAllowedPageUrl(url)
                    } else {
                        val allowBlank = url.equals("about:blank", ignoreCase = true)
                        allowBlank || isAllowedPageUrl(url)
                    }
                    if (!allowed) {
                        if (isMain) {
                            failFromAnyThread(blockedNavigationMessage(url))
                        } else {
                            Log.w(TAG, "已拦截子框架导航：$url")
                        }
                        return true
                    }
                    if (isMain) {
                        if (!url.equals("about:blank", ignoreCase = true)) {
                            mainNavigationAllowed = true
                            if (!url.isNullOrBlank()) finalUrl = url
                        }
                    }
                    return false
                }

                override fun onUrlChanged(browser: CefriumBrowser?, url: String?) {
                    if (!url.isNullOrBlank() && isAllowedPageUrl(url)) {
                        finalUrl = url
                    }
                }

                override fun onLoadStart(browser: CefriumBrowser?, url: String?) {
                    if (!url.isNullOrBlank() && isAllowedPageUrl(url)) {
                        finalUrl = url
                    }
                }

                override fun onDocumentAvailable(browser: CefriumBrowser?) = Unit

                override fun onLoadingStateChanged(
                    browser: CefriumBrowser?,
                    isLoading: Boolean,
                    canGoBack: Boolean,
                    canGoForward: Boolean,
                ) {
                    if (!isLoading) handleLoadFinished()
                }

                override fun onLoadError(browser: CefriumBrowser?, error: CefriumLoadError?) {
                    if (error == null || finished) return
                    val code = error.errorCode
                    if (code == ERR_ABORTED) return
                    val failedUrl = error.failedUrl
                    val currentUrl = browser?.url
                    val isMain = failedUrl.isBlank() ||
                        failedUrl == currentUrl ||
                        failedUrl == finalUrl ||
                        failedUrl == request.url
                    if (!isMain) return
                    val description = error.description.takeIf { it.isNotBlank() } ?: "网络错误"
                    val target = failedUrl.takeIf { it.isNotBlank() } ?: finalUrl
                    failFromAnyThread("网页加载失败：$code $description（$target）")
                }

                override fun onSslError(
                    browser: CefriumBrowser?,
                    error: CefriumSslError?,
                    callback: CefriumBrowser.SslErrorCallback?,
                ) {
                    callback?.cancel()
                    val url = error?.url ?: finalUrl
                    val code = error?.errorCode ?: -1
                    failFromAnyThread("网页 SSL 证书错误（错误码 $code，URL: $url）")
                }

                override fun onHttpAuthRequest(
                    browser: CefriumBrowser?,
                    origin: String?,
                    realm: String?,
                    errorCode: Int,
                    isProxy: Boolean,
                    callback: CefriumBrowser.HttpAuthCallback?,
                ) {
                    callback?.cancel()
                    failFromAnyThread("网页要求 HTTP 认证，已拒绝（${origin ?: finalUrl}）")
                }

                override fun onSelectClientCertificate(
                    browser: CefriumBrowser?,
                    isProxy: Boolean,
                    host: String?,
                    port: Int,
                    keyTypes: MutableList<String>?,
                    callback: CefriumClientCertificateCallback?,
                ) {
                    callback?.cancel()
                    failFromAnyThread("网页要求客户端证书，已拒绝（${host ?: finalUrl}）")
                }

                override fun onRenderProcessTerminated(
                    browser: CefriumBrowser?,
                    status: CefriumRendererTerminationStatus?,
                    errorCode: Int,
                ) {
                    failFromAnyThread("网页渲染进程已终止（$status，错误码 $errorCode）")
                }

                override fun onRenderProcessUnresponsive(browser: CefriumBrowser?) {
                    failFromAnyThread("网页渲染进程无响应")
                }
            })
        }

        private fun isAllowedPageUrl(url: String?): Boolean =
            WebFetchRenderPolicy.isHttpUrlAllowed(url) ||
                WebFetchRenderPolicy.isWorkspaceFileAllowed(url, allowedFileRoot)

        private fun isAllowedSubresourceUrl(url: String?): Boolean =
            WebFetchRenderPolicy.isSubresourceAllowed(url, allowedFileRoot)

        private fun handleRequestCheck(url: String?, isMainFrame: Boolean): Boolean {
            val blocked = if (isMainFrame) {
                !url.equals("about:blank", ignoreCase = true) && !isAllowedPageUrl(url)
            } else {
                !isAllowedSubresourceUrl(url)
            }
            if (blocked) {
                if (isMainFrame) {
                    failFromAnyThread(blockedNavigationMessage(url))
                } else {
                    Log.w(TAG, "已拦截网页子资源：$url")
                }
            }
            return blocked
        }

        private fun blockedNavigationMessage(url: String?): String {
            val scheme = WebFetchRenderPolicy.schemeOf(url)
            return when {
                (scheme == "http" || scheme == "https") && !WebFetchRenderPolicy.isHttpUrlAllowed(url) ->
                    "已拦截非本机 HTTP 明文请求：${url ?: "(空)"}"

                scheme == "file" -> {
                    if (allowedFileRoot == null) {
                        "已拦截 file:// 访问（仅允许当前工作区内的本地文件）：${url ?: "(空)"}"
                    } else {
                        "已拦截当前工作区之外的 file:// 文件：${url ?: "(空)"}"
                    }
                }

                else -> "已拦截非 http/https/file 主文档请求：${url ?: "(空)"}"
            }
        }

        private fun handlePaint(width: Int, height: Int, pixels: ByteBuffer?) {
            if (finished || width <= 0 || height <= 0 || pixels == null) return
            val expectedLong = width.toLong() * height.toLong() * 4L
            if (expectedLong <= 0L || expectedLong > MAX_FRAME_BYTES) {
                failFromAnyThread("网页渲染帧过大（${width}x$height）")
                return
            }
            val expected = expectedLong.toInt()
            val copy = ByteArray(expected)
            try {
                val duplicate = pixels.duplicate()
                if (duplicate.remaining() < expected) return
                duplicate.position(0)
                duplicate.get(copy, 0, expected)
            } catch (t: Throwable) {
                failFromAnyThread(
                    "复制网页渲染帧失败：${t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName}",
                )
                return
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handleFrame(width, height, copy)
            } else {
                mainHandler.post {
                    if (!finished) handleFrame(width, height, copy)
                }
            }
        }

        private fun handleFrame(width: Int, height: Int, pixels: ByteArray) {
            if (finished) return
            frameSequence += 1
            val frame = Frame(width, height, pixels, frameSequence)
            latestFrame = frame
            val predicate = pendingFramePredicate
            if (predicate != null && !predicate(frame)) return
            val action = pendingFrameAction ?: return
            clearPendingFrameWait()
            action(frame)
        }

        private fun awaitNextFrame(
            timeoutMs: Long,
            predicate: ((Frame) -> Boolean)? = null,
            onFrame: (Frame) -> Unit,
        ) {
            if (finished) return
            clearPendingFrameWait()
            pendingFramePredicate = predicate
            pendingFrameAction = onFrame
            val fallback = Runnable {
                if (finished) return@Runnable
                val action = pendingFrameAction ?: return@Runnable
                clearPendingFrameWait()
                val frame = latestFrame
                if (frame == null || (predicate != null && !predicate(frame))) {
                    complete(RawOutcome.Failure("页面未产生可截图的渲染帧"))
                } else {
                    action(frame)
                }
            }
            pendingFrameFallback = fallback
            mainHandler.postDelayed(fallback, timeoutMs)
            val current = browser
            if (current == null) {
                clearPendingFrameWait()
                complete(RawOutcome.Failure("网页渲染引擎已关闭"))
                return
            }
            try {
                current.invalidate()
            } catch (t: Throwable) {
                failFromAnyThread("请求网页渲染帧失败：${t.message ?: t.javaClass.simpleName}")
            }
        }

        private fun clearPendingFrameWait() {
            pendingFrameAction = null
            pendingFramePredicate = null
            pendingFrameFallback?.let { mainHandler.removeCallbacks(it) }
            pendingFrameFallback = null
        }

        private fun handleLoadFinished() {
            if (finished || loaded || waitScheduled) return
            waitScheduled = true
            val wait = request.waitMillis.coerceAtLeast(0).toLong()
            if (wait <= 0L) {
                mainHandler.post { onLoadWaitFinished() }
            } else {
                mainHandler.postDelayed({ onLoadWaitFinished() }, wait)
            }
        }

        private fun onLoadWaitFinished() {
            if (finished) return
            loaded = true
            when (request.mode) {
                WebRenderMode.TEXT -> evaluateContent(
                    "(function(){try{var b=document.body;if(!b)return '';return b.innerText||'';}catch(e){return '';}})()",
                )

                WebRenderMode.HTML -> evaluateContent(
                    "(function(){try{var d=document.documentElement;if(!d)return '';return d.outerHTML||'';}catch(e){return '';}})()",
                )

                WebRenderMode.SCREENSHOT -> prepareScreenshot()
            }
        }

        private fun evaluateContent(script: String) {
            val current = browser ?: run {
                complete(RawOutcome.Failure("网页渲染引擎已关闭"))
                return
            }
            try {
                current.evaluateJavaScript(script) { raw ->
                    if (finished) return@evaluateJavaScript
                    if (raw == null) {
                        failFromAnyThread("网页脚本未返回结果")
                    } else {
                        complete(RawOutcome.Content(currentUrl(), raw))
                    }
                }
            } catch (t: Throwable) {
                failFromAnyThread("执行网页脚本失败：${t.message ?: t.javaClass.simpleName}")
            }
        }

        private fun prepareScreenshot() {
            awaitNextFrame(FRAME_WAIT_TIMEOUT_MS) { frame ->
                if (request.fullPage) {
                    measureFullPage(frame)
                } else {
                    complete(
                        RawOutcome.Pixels(
                            finalUrl = currentUrl(),
                            pixels = frame.pixels,
                            width = frame.width,
                            height = frame.height,
                            fullPageTruncated = false,
                            requestedHeight = frame.height,
                            maxAllowedHeight = frame.height,
                        ),
                    )
                }
            }
        }

        private fun measureFullPage(frame: Frame) {
            val current = browser ?: run {
                complete(RawOutcome.Failure("网页渲染引擎已关闭"))
                return
            }
            val script = "(function(){try{var de=document.documentElement,b=document.body;" +
                "var h=Math.max(de?de.scrollHeight:0,de?de.offsetHeight:0,b?b.scrollHeight:0,b?b.offsetHeight:0);" +
                "var w=window.innerWidth||0;return h+':'+w;}catch(e){return '0:0';}})()"
            try {
                current.evaluateJavaScript(script) { raw ->
                    if (finished) return@evaluateJavaScript
                    val decoded = runCatching { decodeRawJsString(raw) }.getOrNull() ?: "0:0"
                    val parts = decoded.split(':', limit = 2)
                    val contentCssHeight = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                    val viewportCssWidth = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    val actualWidth = frame.width
                    val currentHeight = frame.height
                    if (actualWidth <= 0 || currentHeight <= 0) {
                        complete(RawOutcome.Failure("网页尺寸无效，无法截图"))
                        return@evaluateJavaScript
                    }
                    val scale = if (viewportCssWidth > 0) {
                        actualWidth.toDouble() / viewportCssWidth.toDouble()
                    } else {
                        density.toDouble()
                    }
                    val computedHeight = if (contentCssHeight > 0) {
                        ceil(contentCssHeight * scale)
                            .toLong()
                            .coerceAtMost(Int.MAX_VALUE.toLong())
                            .toInt()
                    } else {
                        currentHeight
                    }
                    val desiredHeight = maxOf(currentHeight, computedHeight)
                    val maxAllowedHeight = maxOf(
                        1,
                        min(MAX_SCREENSHOT_HEIGHT, MAX_SCREENSHOT_PIXELS / actualWidth),
                    )
                    val targetHeight = min(desiredHeight, maxAllowedHeight)
                    val truncated = desiredHeight > targetHeight
                    if (targetHeight > currentHeight) {
                        resizeAndCapture(
                            width = osrWidth,
                            targetHeight = targetHeight,
                            currentWidth = actualWidth,
                            previousHeight = currentHeight,
                            requestedHeight = desiredHeight,
                            maxAllowedHeight = maxAllowedHeight,
                            truncated = truncated,
                        )
                    } else {
                        complete(
                            RawOutcome.Pixels(
                                finalUrl = currentUrl(),
                                pixels = frame.pixels,
                                width = frame.width,
                                height = frame.height,
                                fullPageTruncated = truncated,
                                requestedHeight = desiredHeight,
                                maxAllowedHeight = maxAllowedHeight,
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                failFromAnyThread("测量页面高度失败：${t.message ?: t.javaClass.simpleName}")
            }
        }

        private fun resizeAndCapture(
            width: Int,
            targetHeight: Int,
            currentWidth: Int,
            previousHeight: Int,
            requestedHeight: Int,
            maxAllowedHeight: Int,
            truncated: Boolean,
        ) {
            val current = browser ?: run {
                complete(RawOutcome.Failure("网页渲染引擎已关闭"))
                return
            }
            if (resizeInProgress) return
            resizeInProgress = true
            awaitNextFrame(
                timeoutMs = RESIZE_FRAME_TIMEOUT_MS,
                predicate = { frame -> frame.height != previousHeight || frame.width != currentWidth },
            ) { frame ->
                resizeInProgress = false
                complete(
                    RawOutcome.Pixels(
                        finalUrl = currentUrl(),
                        pixels = frame.pixels,
                        width = frame.width,
                        height = frame.height,
                        fullPageTruncated = truncated,
                        requestedHeight = requestedHeight,
                        maxAllowedHeight = maxAllowedHeight,
                    ),
                )
            }
            try {
                current.setSize(width, targetHeight)
                current.invalidate()
            } catch (t: Throwable) {
                failFromAnyThread("调整完整页面截图尺寸失败：${t.message ?: t.javaClass.simpleName}")
            }
        }

        private fun decodeRawJsString(raw: String?): String {
            if (raw == null || raw == "null") return ""
            if (raw.length > MAX_JS_RAW_CHARS) {
                throw IllegalArgumentException("脚本返回内容超过大小限制")
            }
            val element = Json.parseToJsonElement(raw)
            return when (element) {
                is JsonPrimitive -> element.contentOrNull ?: ""
                else -> element.toString()
            }
        }

        private fun currentUrl(): String {
            val live = browser?.url
            if (!live.isNullOrBlank() && isAllowedPageUrl(live)) return live
            return finalUrl.ifBlank { request.url }
        }

        private fun failFromAnyThread(message: String) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                fail(message)
            } else {
                mainHandler.post { fail(message) }
            }
        }

        private fun fail(message: String) {
            if (finished) return
            complete(RawOutcome.Failure(message))
        }

        private fun complete(outcome: RawOutcome) {
            if (finished) return
            finished = true
            clearPendingFrameWait()
            mainHandler.removeCallbacksAndMessages(null)
            latestFrame = null
            // 不要在 Cefrium 原生回调栈内恢复协程并执行 cleanup/close，
            // 否则会在 nativeClose 中重入 CEF 回调导致 SIGTRAP 崩溃。
            mainHandler.post { deliverOutcome(outcome) }
        }

        private fun deliverOutcome(outcome: RawOutcome) {
            if (cleaned) return
            val cont = continuation
            if (cont != null && cont.isActive) {
                continuation = null
                cont.resume(outcome)
            } else {
                pendingOutcome = outcome
            }
        }

        fun cleanup() {
            if (cleaned) return
            cleaned = true
            finished = true
            clearPendingFrameWait()
            mainHandler.removeCallbacksAndMessages(null)
            continuation = null
            pendingOutcome = null
            latestFrame = null
            val current = browser
            browser = null
            if (current != null) {
                runCatching { current.close() }
            }
            runCatching { CefriumBrowser.reapUnusedRenderers() }
            val name = profileName
            profileName = null
            if (name != null) {
                runCatching { CefriumProfile.delete(name) }
            }
        }
    }

    companion object {
        private const val TAG = "CefriumWebRender"
        private const val DEFAULT_WIDTH = 1080
        private const val DEFAULT_HEIGHT = 1920
        private const val ERR_ABORTED = -3
        private const val MAX_CONTENT_BYTES = 5 * 1024 * 1024
        private const val MAX_JS_RAW_CHARS = 32 * 1024 * 1024
        private const val MAX_SCREENSHOT_PIXELS = 32_000_000
        private const val MAX_SCREENSHOT_HEIGHT = 16_384
        private const val MAX_FRAME_BYTES = 160L * 1024L * 1024L
        private const val FRAME_WAIT_TIMEOUT_MS = 2_500L
        private const val RESIZE_FRAME_TIMEOUT_MS = 4_000L
    }
}

/**
 * web_fetch 本地渲染的统一 URL 安全策略。
 */
internal object WebFetchRenderPolicy {
    fun schemeOf(url: String?): String? {
        val value = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val index = value.indexOf(':')
        if (index <= 0) return null
        val scheme = value.substring(0, index).lowercase(Locale.ROOT)
        return scheme.takeIf { it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.' } }
    }

    fun isHttpUrlAllowed(url: String?): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val parsed = raw.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        if (parsed.isHttps) return true
        return EndpointSecurityPolicy.isLocalHost(parsed.host)
    }

    fun isSubresourceAllowed(url: String?, allowedFileRoot: String? = null): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return when (schemeOf(raw)) {
            "http", "https" -> isHttpUrlAllowed(raw)
            "data", "blob", "about" -> true
            "file" -> isWorkspaceFileAllowed(raw, allowedFileRoot)
            else -> false
        }
    }

    /**
     * 将 file:// 地址解析为规范本地文件路径。支持：
     * - file:///absolute/path
     * - file://localhost/absolute/path
     * - file:/absolute/path
     * 支持未编码空格与 UTF-8 百分号编码；拒绝远程主机名、相对路径、NUL 字节和非法转义。
     */
    fun resolveFileUrl(url: String?): File? {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!raw.startsWith("file:", ignoreCase = true)) return null
        var rest = raw.substring(5)
        if (rest.any { it == '\u0000' || it == '\r' || it == '\n' }) return null
        rest = rest.substringBefore('#').substringBefore('?')
        val pathPart: String
        if (rest.startsWith("//")) {
            val afterSlashes = rest.substring(2)
            val slash = afterSlashes.indexOf('/')
            val authority = if (slash >= 0) afterSlashes.substring(0, slash) else afterSlashes
            if (authority.isNotEmpty() && !authority.equals("localhost", ignoreCase = true)) return null
            pathPart = if (slash >= 0) afterSlashes.substring(slash) else "/"
        } else if (rest.startsWith("/")) {
            pathPart = rest
        } else {
            return null
        }
        if (pathPart.isEmpty() || !pathPart.startsWith("/")) return null
        val decoded = try {
            URLDecoder.decode(pathPart.replace("+", "%2B"), Charsets.UTF_8.name())
        } catch (_: Exception) {
            return null
        }
        if (decoded.isEmpty() || !decoded.startsWith("/") || decoded.any { it.code < 0x20 || it.code == 0x7F }) return null
        return try {
            File(decoded).canonicalFile
        } catch (_: Exception) {
            null
        }
    }

    fun isWithinRoot(file: File, root: File): Boolean {
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return false
        val filePath = canonicalFile.path
        val rootPath = canonicalRoot.path
        return filePath == rootPath || filePath.startsWith(rootPath + File.separator)
    }

    fun isWorkspaceFileAllowed(url: String?, allowedFileRoot: String?): Boolean {
        val rootRaw = allowedFileRoot?.takeIf { it.isNotBlank() } ?: return false
        val root = runCatching { File(rootRaw).canonicalFile }.getOrNull() ?: return false
        if (!root.isDirectory) return false
        val file = resolveFileUrl(url) ?: return false
        if (!file.exists() || !file.isFile) return false
        return isWithinRoot(file, root)
    }
}
