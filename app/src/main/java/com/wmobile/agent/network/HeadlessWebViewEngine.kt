package com.wmobile.agent.network

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.min

enum class WebRenderMode { TEXT, HTML, SCREENSHOT }

data class WebRenderRequest(
    val url: String,
    val mode: WebRenderMode,
    val waitMillis: Int,
    val fullPage: Boolean,
)

sealed interface WebRenderResult {
    data class Content(val finalUrl: String, val text: String) : WebRenderResult

    data class Screenshot(
        val finalUrl: String,
        val pngBytes: ByteArray,
        val width: Int,
        val height: Int,
        val fullPageTruncated: Boolean,
        val requestedHeight: Int,
        val maxAllowedHeight: Int,
    ) : WebRenderResult

    data class Failure(val message: String) : WebRenderResult
}

class HeadlessWebViewEngine {
    private val renderMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class Host(
        val activity: ComponentActivity,
        val root: ViewGroup,
        val container: FrameLayout,
    )

    private var host: Host? = null
    private var activeSession: RenderSession? = null

    @Volatile
    private var appInForeground: Boolean = false

    fun setAppInForeground(inForeground: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { setAppInForeground(inForeground) }
            return
        }
        if (appInForeground == inForeground) return
        appInForeground = inForeground
        if (!inForeground) {
            activeSession?.abort(BACKGROUND_RENDER_FAILURE)
        }
    }

    fun attach(activity: ComponentActivity) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { attach(activity) }
            return
        }
        if (host?.activity === activity) return
        detachInternal("界面已切换，当前网页渲染已中断，请稍后重试")
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val container = FrameLayout(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            isLongClickable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setWillNotDraw(true)
        }
        root.addView(
            container,
            0,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        host = Host(activity, root, container)
    }

    fun detach(
        activity: ComponentActivity,
        reason: String = "界面已销毁，当前网页渲染已中断，请重新打开应用后重试",
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { detach(activity, reason) }
            return
        }
        if (host?.activity !== activity) return
        activeSession?.abort(reason)
        detachInternal(reason)
    }

    private fun detachInternal(reason: String) {
        val current = host ?: return
        activeSession?.abort(reason)
        activeSession = null
        host = null
        runCatching { current.container.removeAllViews() }
        runCatching { current.root.removeView(current.container) }
    }

    private suspend fun renderInForeground(request: WebRenderRequest): WebRenderResult {
        if (!appInForeground) {
            return WebRenderResult.Failure(BACKGROUND_RENDER_FAILURE)
        }
        return renderMutex.withLock {
            if (!appInForeground) {
                return@withLock WebRenderResult.Failure(BACKGROUND_RENDER_FAILURE)
            }
            val mainOutcome = withContext(Dispatchers.Main.immediate) {
                if (!appInForeground) {
                    return@withContext MainOutcome.Failure(BACKGROUND_RENDER_FAILURE)
                }
                val currentHost = host
                if (currentHost == null) {
                    return@withContext MainOutcome.Failure(
                        "当前没有可用的应用界面来渲染网页，请保持应用界面打开后重试",
                    )
                }
                val session = RenderSession(currentHost, request)
                activeSession = session
                try {
                    session.start()
                    session.await()
                } finally {
                    session.cleanup()
                    if (activeSession === session) activeSession = null
                }
            }
            when (mainOutcome) {
                is MainOutcome.ContentRaw -> decodeContent(mainOutcome)
                is MainOutcome.ScreenshotBitmap -> compressScreenshot(mainOutcome)
                is MainOutcome.Failure -> WebRenderResult.Failure(mainOutcome.message)
            }
        }
    }

    suspend fun render(request: WebRenderRequest): WebRenderResult = renderInForeground(request)

    private suspend fun decodeContent(outcome: MainOutcome.ContentRaw): WebRenderResult =
        withContext(Dispatchers.IO) {
            try {
                val decoded = decodeJsString(outcome.rawJs)
                val size = decoded.toByteArray(Charsets.UTF_8).size
                if (size > MAX_CONTENT_BYTES) {
                    WebRenderResult.Failure("页面渲染内容超过 5 MB 限制（$size 字节）")
                } else {
                    WebRenderResult.Content(outcome.finalUrl, decoded)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                WebRenderResult.Failure(
                    "解析网页脚本返回结果失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
        }

    private suspend fun compressScreenshot(outcome: MainOutcome.ScreenshotBitmap): WebRenderResult {
        try {
            val pngBytes = withContext(Dispatchers.IO) {
                val output = ByteArrayOutputStream()
                val compressed = outcome.bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                if (!compressed) throw IllegalStateException("PNG 压缩失败")
                output.toByteArray()
            }
            return WebRenderResult.Screenshot(
                finalUrl = outcome.finalUrl,
                pngBytes = pngBytes,
                width = outcome.width,
                height = outcome.height,
                fullPageTruncated = outcome.fullPageTruncated,
                requestedHeight = outcome.requestedHeight,
                maxAllowedHeight = outcome.maxAllowedHeight,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return WebRenderResult.Failure(
                "截图编码失败：${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            outcome.bitmap.recycle()
        }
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

    private sealed interface MainOutcome {
        data class ContentRaw(val finalUrl: String, val rawJs: String) : MainOutcome
        data class ScreenshotBitmap(
            val finalUrl: String,
            val bitmap: Bitmap,
            val width: Int,
            val height: Int,
            val fullPageTruncated: Boolean,
            val requestedHeight: Int,
            val maxAllowedHeight: Int,
        ) : MainOutcome

        data class Failure(val message: String) : MainOutcome
    }

    private inner class RenderSession(
        private val attachedHost: Host,
        private val request: WebRenderRequest,
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private var webView: WebView? = null
        private var continuation: CancellableContinuation<MainOutcome>? = null
        private var pendingResult: MainOutcome? = null
        private var completed = false
        private var cleaned = false
        private var pageFinishedHandled = false
        private var visualStateRequestId = 0L
        private var layoutListener: View.OnLayoutChangeListener? = null
        private var lastFinalUrl: String = request.url

        fun start() {
            val view = try {
                createWebView(attachedHost.activity)
            } catch (e: Throwable) {
                complete(
                    MainOutcome.Failure(
                        "无法创建 WebView：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    ),
                )
                return
            }
            webView = view
            view.webViewClient = FetchWebViewClient()
            attachedHost.container.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            try {
                view.loadUrl(request.url)
            } catch (e: Exception) {
                complete(
                    MainOutcome.Failure(
                        "无法加载网页：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    ),
                )
            }
        }

        @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
        private fun createWebView(context: Context): WebView =
            WebView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false
                isLongClickable = false
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setOnTouchListener { _, _ -> true }
                isHorizontalScrollBarEnabled = false
                isVerticalScrollBarEnabled = false
                setBackgroundColor(Color.WHITE)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    setSupportMultipleWindows(false)
                    setJavaScriptCanOpenWindowsAutomatically(false)
                }
            }

        suspend fun await(): MainOutcome = suspendCancellableCoroutine { cont ->
            continuation = cont
            val pending = pendingResult
            if (pending != null) {
                pendingResult = null
                if (cont.isActive) {
                    continuation = null
                    cont.resume(pending)
                } else {
                    recycleOutcomeBitmap(pending)
                }
            }
        }

        fun abort(reason: String) {
            if (completed) return
            complete(MainOutcome.Failure(reason))
            cleanup()
        }

        fun handlePageFinished(url: String?) {
            if (completed || pageFinishedHandled) return
            pageFinishedHandled = true
            viewUrl()?.let { if (it.isNotBlank()) lastFinalUrl = it }
            if (url?.isNotBlank() == true) lastFinalUrl = url
            requestVisualStateThenWait()
        }

        private fun requestVisualStateThenWait() {
            val view = webView ?: return
            val requestId = ++visualStateRequestId
            try {
                view.postVisualStateCallback(
                    requestId,
                    object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (completed) return
                            scheduleWait()
                        }
                    },
                )
            } catch (e: Exception) {
                complete(
                    MainOutcome.Failure(
                        "等待页面渲染状态失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    ),
                )
            }
        }

        private fun scheduleWait() {
            if (completed) return
            val wait = request.waitMillis
            if (wait <= 0) {
                onWaitFinished()
            } else {
                handler.postDelayed(
                    {
                        if (!completed) onWaitFinished()
                    },
                    wait.toLong(),
                )
            }
        }

        private fun onWaitFinished() {
            if (completed) return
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
            val view = webView ?: return
            view.evaluateJavascript(script) { raw ->
                if (completed) return@evaluateJavascript
                complete(MainOutcome.ContentRaw(currentFinalUrl(), raw))
            }
        }

        private fun prepareScreenshot() {
            val view = webView ?: return
            if (view.width <= 0 || view.height <= 0) {
                waitForLayout { prepareScreenshot() }
                return
            }
            if (!request.fullPage) {
                drawScreenshot(
                    view = view,
                    width = view.width,
                    height = view.height,
                    requestedHeight = view.height,
                    maxAllowedHeight = view.height,
                    truncated = false,
                )
                return
            }
            measureFullPage(view)
        }

        private fun measureFullPage(view: WebView) {
            val script =
                "(function(){try{var de=document.documentElement,b=document.body;" +
                    "var h=Math.max(de?de.scrollHeight:0,de?de.offsetHeight:0,b?b.scrollHeight:0,b?b.offsetHeight:0);" +
                    "var w=window.innerWidth||0;return h+':'+w;}catch(e){return '0:0';}})()"
            view.evaluateJavascript(script) { raw ->
                if (completed) return@evaluateJavascript
                val decoded = runCatching { decodeJsString(raw) }.getOrNull() ?: "0:0"
                val parts = decoded.split(':', limit = 2)
                val contentCssHeight = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                val viewportCssWidth = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                val width = view.width
                val currentHeight = view.height
                if (width <= 0 || currentHeight <= 0) {
                    complete(MainOutcome.Failure("WebView 尺寸无效，无法截图"))
                    return@evaluateJavascript
                }
                val scale = if (viewportCssWidth > 0) {
                    width.toDouble() / viewportCssWidth.toDouble()
                } else {
                    attachedHost.activity.resources.displayMetrics.density.toDouble()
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
                    min(MAX_SCREENSHOT_HEIGHT, MAX_SCREENSHOT_PIXELS / width),
                )
                val targetHeight = min(desiredHeight, maxAllowedHeight)
                val truncated = desiredHeight > targetHeight
                if (targetHeight != currentHeight) {
                    resizeAndCapture(
                        view = view,
                        width = width,
                        targetHeight = targetHeight,
                        requestedHeight = desiredHeight,
                        maxAllowedHeight = maxAllowedHeight,
                        truncated = truncated,
                    )
                } else {
                    drawScreenshot(
                        view = view,
                        width = width,
                        height = targetHeight,
                        requestedHeight = desiredHeight,
                        maxAllowedHeight = maxAllowedHeight,
                        truncated = truncated,
                    )
                }
            }
        }

        private fun resizeAndCapture(
            view: WebView,
            width: Int,
            targetHeight: Int,
            requestedHeight: Int,
            maxAllowedHeight: Int,
            truncated: Boolean,
        ) {
            removeLayoutListener()
            val listener = View.OnLayoutChangeListener { changedView, _, _, _, _, _, _, _, _ ->
                if (completed) return@OnLayoutChangeListener
                if (changedView.width == width && changedView.height == targetHeight) {
                    removeLayoutListener(changedView as? WebView)
                    try {
                        view.postVisualStateCallback(
                            ++visualStateRequestId,
                            object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) {
                                    if (completed) return
                                    drawScreenshot(
                                        view = view,
                                        width = width,
                                        height = targetHeight,
                                        requestedHeight = requestedHeight,
                                        maxAllowedHeight = maxAllowedHeight,
                                        truncated = truncated,
                                    )
                                }
                            },
                        )
                    } catch (e: Exception) {
                        complete(
                            MainOutcome.Failure(
                                "等待完整页面渲染失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                            ),
                        )
                    }
                }
            }
            layoutListener = listener
            view.addOnLayoutChangeListener(listener)
            val params = view.layoutParams
                ?: FrameLayout.LayoutParams(width, targetHeight)
            params.width = width
            params.height = targetHeight
            view.layoutParams = params
            view.requestLayout()
        }

        private fun drawScreenshot(
            view: WebView,
            width: Int,
            height: Int,
            requestedHeight: Int,
            maxAllowedHeight: Int,
            truncated: Boolean,
        ) {
            if (width <= 0 || height <= 0) {
                complete(MainOutcome.Failure("WebView 尺寸无效，无法截图"))
                return
            }
            val bitmap = try {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                complete(
                    MainOutcome.Failure(
                        "截图尺寸 ${width}x${height} 过大，内存不足；请关闭 fullPage 或缩小页面后重试",
                    ),
                )
                return
            } catch (e: Exception) {
                complete(
                    MainOutcome.Failure(
                        "创建截图位图失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    ),
                )
                return
            }
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.WHITE)
                view.scrollTo(0, 0)
                view.draw(canvas)
            } catch (e: Throwable) {
                bitmap.recycle()
                complete(
                    MainOutcome.Failure(
                        "绘制网页截图失败：${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}",
                    ),
                )
                return
            }
            complete(
                MainOutcome.ScreenshotBitmap(
                    finalUrl = currentFinalUrl(),
                    bitmap = bitmap,
                    width = width,
                    height = height,
                    fullPageTruncated = truncated,
                    requestedHeight = requestedHeight,
                    maxAllowedHeight = maxAllowedHeight,
                ),
            )
        }

        private fun waitForLayout(action: () -> Unit) {
            if (completed) return
            val view = webView ?: return
            removeLayoutListener()
            val listener = View.OnLayoutChangeListener { changedView, _, _, _, _, _, _, _, _ ->
                if (completed) return@OnLayoutChangeListener
                if (changedView.width > 0 && changedView.height > 0) {
                    removeLayoutListener(changedView as? WebView)
                    action()
                }
            }
            layoutListener = listener
            view.addOnLayoutChangeListener(listener)
        }

        private fun removeLayoutListener(target: WebView? = webView) {
            val listener = layoutListener ?: return
            layoutListener = null
            target?.removeOnLayoutChangeListener(listener)
        }

        private fun currentFinalUrl(): String {
            val viewUrl = viewUrl()?.takeIf { it.isNotBlank() }
            return viewUrl ?: lastFinalUrl.ifBlank { request.url }
        }

        private fun viewUrl(): String? = webView?.url

        private fun complete(outcome: MainOutcome) {
            if (completed) {
                recycleOutcomeBitmap(outcome)
                return
            }
            completed = true
            handler.removeCallbacksAndMessages(null)
            removeLayoutListener()
            val cont = continuation
            if (cont != null && cont.isActive) {
                continuation = null
                cont.resume(outcome)
            } else if (continuation == null && pendingResult == null) {
                pendingResult = outcome
            } else {
                recycleOutcomeBitmap(outcome)
            }
        }

        private fun recycleOutcomeBitmap(outcome: MainOutcome) {
            if (outcome is MainOutcome.ScreenshotBitmap && !outcome.bitmap.isRecycled) {
                outcome.bitmap.recycle()
            }
        }

        fun cleanup() {
            if (cleaned) return
            cleaned = true
            completed = true
            handler.removeCallbacksAndMessages(null)
            removeLayoutListener()
            val pending = pendingResult
            pendingResult = null
            if (pending != null) recycleOutcomeBitmap(pending)
            continuation = null
            val view = webView
            webView = null
            if (view != null) {
                runCatching { view.stopLoading() }
                runCatching { view.webViewClient = WebViewClient() }
                runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                runCatching { view.removeAllViews() }
                runCatching { view.destroy() }
            }
        }

        private inner class FetchWebViewClient : WebViewClient() {
            private fun isBlockedHttpHost(host: String?): Boolean =
                host.isNullOrBlank() || !EndpointSecurityPolicy.isLocalHost(host)

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (completed) return true
                val scheme = request.url.scheme?.lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") {
                    if (request.isForMainFrame) {
                        fail("已拦截非 http/https 跳转：${request.url}")
                    }
                    return true
                }
                if (scheme == "http" && isBlockedHttpHost(request.url.host)) {
                    if (request.isForMainFrame) {
                        fail("已拦截非本机 HTTP 明文跳转：${request.url}")
                    }
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val scheme = request.url.scheme?.lowercase(Locale.ROOT)
                if (scheme == "http" || scheme == "https") {
                    if (scheme == "http" && isBlockedHttpHost(request.url.host)) {
                        if (request.isForMainFrame) {
                            view.post {
                                if (!completed) {
                                    complete(
                                        MainOutcome.Failure(
                                            "已拦截非本机 HTTP 明文请求：${request.url}",
                                        ),
                                    )
                                }
                            }
                            return blockedResponse()
                        }
                        return blockedResponse()
                    }
                    return null
                }
                if (request.isForMainFrame) {
                    if (scheme != "about") {
                        view.post {
                            if (!completed) {
                                complete(
                                    MainOutcome.Failure(
                                        "已拦截非 http/https 主文档请求：${request.url}",
                                    ),
                                )
                            }
                        }
                        return blockedResponse()
                    }
                    return null
                }
                if (scheme == "file" || scheme == "content" || scheme == "javascript") {
                    return blockedResponse()
                }
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (completed) return
                val parsed = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
                if (url != null && scheme != "http" && scheme != "https") {
                    fail("已拦截非 http/https 页面：$url")
                    return
                }
                if (scheme == "http" && isBlockedHttpHost(parsed?.host)) {
                    fail("已拦截非本机 HTTP 明文页面：$url")
                    return
                }
                if (!url.isNullOrBlank()) lastFinalUrl = url
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (completed) return
                handlePageFinished(url)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (completed) return
                if (!request.isForMainFrame) return
                val description = error.description?.takeIf { it.isNotBlank() }
                    ?: "网络错误"
                fail("网页加载失败：${error.errorCode} $description（${request.url}）")
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (completed) return
                if (!request.isForMainFrame) return
                val reason = errorResponse.reasonPhrase?.takeIf { it.isNotBlank() }
                val suffix = if (reason != null) " $reason" else ""
                fail("网页返回 HTTP 错误：${errorResponse.statusCode}$suffix（${request.url}）")
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: android.net.http.SslError,
            ) {
                handler.cancel()
                if (completed) return
                fail("网页 SSL 证书错误（错误码 ${error.primaryError}，URL: ${error.url}）")
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                if (!completed) {
                    val reason = if (detail.didCrash()) "渲染进程崩溃" else "渲染进程已退出"
                    fail("WebView $reason，无法完成网页渲染")
                }
                return true
            }

            private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                "Blocked",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0)),
            )

            private fun fail(message: String) {
                complete(MainOutcome.Failure(message))
            }
        }
    }

    private companion object {
        const val BACKGROUND_RENDER_FAILURE =
            "应用当前不在前台，网页渲染与截图需要应用处于前台，请返回应用后重试"
        const val MAX_CONTENT_BYTES = 5 * 1024 * 1024
        const val MAX_JS_RAW_CHARS = 32 * 1024 * 1024
        const val MAX_SCREENSHOT_PIXELS = 32_000_000
        const val MAX_SCREENSHOT_HEIGHT = 16_384
    }
}
