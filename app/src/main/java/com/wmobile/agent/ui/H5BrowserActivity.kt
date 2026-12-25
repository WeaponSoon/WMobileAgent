package com.wmobile.agent.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.cefrium.Cefrium
import com.cefrium.CefriumBrowser
import com.cefrium.CefriumChromeClient
import com.cefrium.CefriumClientCertificateCallback
import com.cefrium.CefriumConsoleMessage
import com.cefrium.CefriumFileChooserCallback
import com.cefrium.CefriumFileChooserParams
import com.cefrium.CefriumLoadError
import com.cefrium.CefriumNavigationClient
import com.cefrium.CefriumNavigationRequest
import com.cefrium.CefriumPermissionRequest
import com.cefrium.CefriumProfile
import com.cefrium.CefriumRendererTerminationStatus
import com.cefrium.CefriumSslError
import com.wmobile.agent.WebsiteServerService
import com.wmobile.agent.data.StorageManager
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.tools.WorkspaceFs
import com.wmobile.agent.web.LocalWebRoot
import com.wmobile.agent.web.LocalWebServer
import com.wmobile.agent.web.SingleDocumentWebRoot
import com.wmobile.agent.web.WorkspaceFsWebRoot
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.util.Locale

data class H5BrowserUiState(
    val address: String = "",
    val title: String = "",
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val fullscreen: Boolean = false,
    val pageError: String? = null,
    val initialError: String? = null,
    val serverBaseUrl: String? = null,
    val serverLanUrls: List<String> = emptyList(),
    val serverLanEnabled: Boolean = false,
    val canToggleRemoteDebugging: Boolean = false,
    val remoteDebuggingEnabled: Boolean = false,
)

class H5BrowserActivity : ComponentActivity() {
    private var browser: CefriumBrowser? = null
    private var webServer: LocalWebServer? = null
    private var persistentDirectoryServer = false
    private val uiState = mutableStateOf(H5BrowserUiState())
    private val debuggable: Boolean by lazy {
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initial = resolveInitialTarget(intent)
        if (initial.error != null) {
            uiState.value = H5BrowserUiState(
                initialError = initial.error,
                serverBaseUrl = webServer?.baseUrl,
                serverLanUrls = webServer?.lanBaseUrls().orEmpty(),
                serverLanEnabled = webServer?.isLanEnabled == true,
                canToggleRemoteDebugging = debuggable,
                remoteDebuggingEnabled = false,
            )
            setContent { H5BrowserScreen(activity = this, state = uiState.value) }
            return
        }
        val initialUrl = initial.url ?: run {
            uiState.value = H5BrowserUiState(
                initialError = "缺少要打开的地址",
                canToggleRemoteDebugging = debuggable,
            )
            setContent { H5BrowserScreen(activity = this, state = uiState.value) }
            return
        }
        var remoteDebuggingEnabled = false
        if (debuggable) {
            remoteDebuggingEnabled = runCatching {
                Cefrium.setRemoteDebuggingEnabled(true)
                true
            }.getOrElse { error ->
                Log.w(TAG, "开启远程调试失败", error)
                false
            }
        }
        uiState.value = H5BrowserUiState(
            address = initialUrl,
            serverBaseUrl = webServer?.baseUrl,
            serverLanUrls = webServer?.lanBaseUrls().orEmpty(),
            serverLanEnabled = webServer?.isLanEnabled == true,
            canToggleRemoteDebugging = debuggable,
            remoteDebuggingEnabled = remoteDebuggingEnabled,
        )
        createBrowser(initialUrl)
        setContent { H5BrowserScreen(activity = this, state = uiState.value) }
    }

    private fun createBrowser(initialUrl: String) {
        try {
            val created = CefriumBrowser.createWithSurface(this, CefriumProfile.getDefault())
            browser = created
            created.setBackgroundColor(Color.WHITE)
            created.setMediaPlaybackRequiresUserGesture(false)
            created.setPinchToZoomEnabled(true)
            created.setSslErrorHandler { url, code, callback ->
                callback.cancel()
                showPageError("SSL 证书错误（错误码 $code，URL: $url）")
            }
            created.setPermissionHandler { _, _, callback -> callback.respond(false) }
            created.setPopupHandler { _, _ -> false }
            created.setDownloadHandler(object : CefriumBrowser.CefriumDownloadHandler {
                override fun onBeforeDownload(
                    item: CefriumBrowser.DownloadItem?,
                    callback: CefriumBrowser.BeforeDownloadCallback?,
                ) {
                    callback?.cancel()
                    runOnUiThread { toast("调试浏览器不处理网页下载") }
                }

                override fun onDownloadUpdated(item: CefriumBrowser.DownloadItem?) = Unit
            })
            created.setChromeClient(object : CefriumChromeClient {
                override fun onShowFileChooser(
                    browser: CefriumBrowser?,
                    params: CefriumFileChooserParams?,
                    callback: CefriumFileChooserCallback?,
                ): Boolean {
                    callback?.cancel()
                    runOnUiThread { toast("调试浏览器暂不支持网页文件选择") }
                    return true
                }

                override fun onPermissionRequest(
                    browser: CefriumBrowser?,
                    request: CefriumPermissionRequest?,
                ) {
                    request?.deny()
                }

                override fun onConsoleMessage(
                    browser: CefriumBrowser?,
                    message: CefriumConsoleMessage?,
                ) {
                    if (debuggable && message != null) {
                        Log.i(
                            TAG,
                            "console[${message.level()}] ${message.message()} " +
                                "(${message.sourceId()}:${message.lineNumber()})",
                        )
                    }
                }

                override fun onCreateWindow(
                    browser: CefriumBrowser?,
                    newBrowser: CefriumBrowser?,
                    url: String?,
                    userGesture: Boolean,
                ): Boolean = false
            })
            created.setRequestInterceptor(object : CefriumBrowser.RequestInterceptor {
                override fun shouldBlockRequest(
                    url: String?,
                    method: String?,
                    isMainFrame: Boolean,
                ): Boolean = blockRequestIfNeeded(url, isMainFrame)

                override fun shouldBlockRequest(request: CefriumBrowser.ResourceRequest?): Boolean {
                    if (request == null) return true
                    // Cefrium 0.23.0 的 ResourceRequest.isMainFrame 对子资源也会返回 true，
                    // 这里必须以 resourceType / type 判断真正的主文档请求。
                    val isMain = request.resourceType == CefriumBrowser.ResourceRequest.TYPE_MAIN_FRAME ||
                        request.resourceType == CefriumBrowser.ResourceRequest.TYPE_NAVIGATION_PRELOAD_MAIN_FRAME ||
                        request.type == com.cefrium.CefriumResourceType.MAIN_FRAME
                    return blockRequestIfNeeded(request.url, isMain)
                }
            })
            created.setNavigationClient(object : CefriumNavigationClient {
                override fun onBeforeNavigate(
                    browser: CefriumBrowser?,
                    request: CefriumNavigationRequest?,
                ): Boolean {
                    val url = request?.url
                    val isMain = request?.isForMainFrame ?: true
                    val allowed = if (isMain) {
                        isDebugNavigationAllowed(url)
                    } else {
                        isDebugSubresourceAllowed(url)
                    }
                    if (!allowed) {
                        if (isMain) {
                            runOnUiThread {
                                toast("已拦截不安全的地址：${url ?: "(空)"}")
                            }
                        }
                        return true
                    }
                    return false
                }

                override fun onUrlChanged(browser: CefriumBrowser?, url: String?) {
                    updateStateOnMain { state ->
                        state.copy(
                            address = url?.takeIf { it.isNotBlank() } ?: state.address,
                            canGoBack = browser?.canGoBack() ?: state.canGoBack,
                            canGoForward = browser?.canGoForward() ?: state.canGoForward,
                        )
                    }
                }

                override fun onLoadingStateChanged(
                    browser: CefriumBrowser?,
                    isLoading: Boolean,
                    canGoBack: Boolean,
                    canGoForward: Boolean,
                ) {
                    updateStateOnMain { state ->
                        state.copy(
                            isLoading = isLoading,
                            progress = if (!isLoading) 100 else state.progress,
                            canGoBack = canGoBack,
                            canGoForward = canGoForward,
                            address = browser?.url?.takeIf { it.isNotBlank() } ?: state.address,
                            pageError = if (isLoading) null else state.pageError,
                        )
                    }
                }

                override fun onProgressChanged(browser: CefriumBrowser?, progress: Int) {
                    updateStateOnMain { state ->
                        state.copy(progress = progress.coerceIn(0, 100))
                    }
                }

                override fun onLoadError(browser: CefriumBrowser?, error: CefriumLoadError?) {
                    if (error == null) return
                    if (error.errorCode == ERR_ABORTED) return
                    val failedUrl = error.failedUrl
                    val current = browser?.url
                    if (failedUrl.isNotBlank() && current != null && failedUrl != current) {
                        return
                    }
                    val description = error.description.takeIf { it.isNotBlank() } ?: "网络错误"
                    showPageError("加载失败：${error.errorCode} $description（${failedUrl.ifBlank { current.orEmpty() }}）")
                }

                override fun onSslError(
                    browser: CefriumBrowser?,
                    error: CefriumSslError?,
                    callback: CefriumBrowser.SslErrorCallback?,
                ) {
                    callback?.cancel()
                    showPageError(
                        "SSL 证书错误（错误码 ${error?.errorCode ?: -1}，URL: ${error?.url.orEmpty()}）",
                    )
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
                    showPageError("网页要求 HTTP 认证，已取消")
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
                    showPageError("网页要求客户端证书，已取消")
                }

                override fun onRenderProcessTerminated(
                    browser: CefriumBrowser?,
                    status: CefriumRendererTerminationStatus?,
                    errorCode: Int,
                ) {
                    showPageError("渲染进程已终止（$status，错误码 $errorCode），可尝试刷新页面")
                }

                override fun onRenderProcessUnresponsive(browser: CefriumBrowser?) {
                    showPageError("渲染进程无响应，可尝试刷新页面")
                }
            })
            created.setOnTitleChangedListener { title ->
                updateStateOnMain { state -> state.copy(title = title.orEmpty()) }
            }
            created.setOnFullscreenChangedListener { fullscreen ->
                setFullscreen(fullscreen)
            }
            created.loadUrl(initialUrl)
        } catch (t: Throwable) {
            browser = null
            val message = "无法启动 Cefrium 调试浏览器：${t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName}"
            Log.e(TAG, "启动 Surface 调试浏览器失败", t)
            updateStateOnMain { state -> state.copy(initialError = message) }
        }
    }

    private fun blockRequestIfNeeded(url: String?, isMainFrame: Boolean): Boolean {
        val blocked = if (isMainFrame) {
            !isDebugNavigationAllowed(url) && !url.equals("about:blank", ignoreCase = true)
        } else {
            !isDebugSubresourceAllowed(url)
        }
        if (blocked) {
            Log.w(TAG, "已拦截调试浏览器请求：$url (main=$isMainFrame)")
            if (isMainFrame) {
                runOnUiThread { showPageError("已拦截不安全的地址：${url ?: "(空)"}") }
            }
        }
        return blocked
    }

    private fun isDebugNavigationAllowed(url: String?): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (raw.equals("about:blank", ignoreCase = true)) return true
        val scheme = schemeOf(raw) ?: return false
        return when (scheme) {
            "https" -> raw.toHttpUrlOrNull() != null
            "http" -> raw.toHttpUrlOrNull()?.let { EndpointSecurityPolicy.isLocalHost(it.host) } ?: false
            "file" -> true
            else -> false
        }
    }

    private fun isDebugSubresourceAllowed(url: String?): Boolean {
        val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val scheme = schemeOf(raw) ?: return false
        return when (scheme) {
            "https" -> raw.toHttpUrlOrNull() != null
            "http" -> raw.toHttpUrlOrNull()?.let { EndpointSecurityPolicy.isLocalHost(it.host) } ?: false
            "file", "data", "blob", "about" -> true
            "ws" -> isWebSocketAllowed(raw, secure = false)
            "wss" -> isWebSocketAllowed(raw, secure = true)
            else -> false
        }
    }

    private fun isWebSocketAllowed(raw: String, secure: Boolean): Boolean {
        val rest = raw.substringAfter("://", missingDelimiterValue = "")
        if (rest.isEmpty()) return false
        val synthetic = (if (secure) "https://" else "http://") + rest
        val parsed = synthetic.toHttpUrlOrNull() ?: return false
        return secure || EndpointSecurityPolicy.isLocalHost(parsed.host)
    }

    private fun schemeOf(raw: String): String? {
        val index = raw.indexOf(':')
        if (index <= 0) return null
        return raw.substring(0, index).lowercase(Locale.ROOT)
    }

    private fun resolveInitialTarget(intent: Intent?): InitialTarget {
        if (intent == null) return InitialTarget(error = "缺少启动参数")
        intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }?.let { raw ->
            val normalized = normalizeDebugUrl(raw)
                ?: return InitialTarget(error = "地址无效：仅支持 https、本机 http://127.0.0.1、file:// 或 about:blank")
            return InitialTarget(url = normalized)
        }
        val mode = intent.getStringExtra(EXTRA_MODE) ?: return InitialTarget(error = "缺少要打开的地址")
        return when (mode) {
            MODE_FILE_ROOT -> {
                val rootPath = intent.getStringExtra(EXTRA_ROOT_PATH)
                if (rootPath.isNullOrBlank()) return InitialTarget(error = "本地 Web 根目录为空")
                val rootDir = runCatching { File(rootPath).canonicalFile }.getOrNull()
                if (rootDir == null || !rootDir.isDirectory) {
                    return InitialTarget(error = "本地 Web 根目录不存在：$rootPath")
                }
                val hidden = intent.getStringArrayListExtra(EXTRA_HIDDEN_TOP_LEVEL).orEmpty().toSet()
                val fs = try {
                    WorkspaceFs(this, rootDir.absolutePath, null)
                } catch (t: Throwable) {
                    return InitialTarget(error = "无法访问本地 Web 根目录：${t.message ?: "未知错误"}")
                }
                val root = WorkspaceFsWebRoot(fs, prefix = "", hiddenTopLevelNames = hidden)
                val entryPath = intent.getStringExtra(EXTRA_ENTRY_PATH)
                startServerAndBuildUrl(
                    root = root,
                    entryPath = entryPath,
                    persistent = entryPath.isNullOrBlank(),
                )
            }

            MODE_SAF_ROOT -> {
                val treeUri = intent.getStringExtra(EXTRA_TREE_URI)
                if (treeUri.isNullOrBlank()) return InitialTarget(error = "SAF 工作区目录授权为空")
                val prefix = intent.getStringExtra(EXTRA_ROOT_PREFIX).orEmpty()
                val fs = try {
                    WorkspaceFs(this, "", treeUri)
                } catch (t: Throwable) {
                    return InitialTarget(error = "无法访问 SAF 工作区：${t.message ?: "未知错误"}")
                }
                val root = WorkspaceFsWebRoot(fs, prefix = prefix)
                val entryPath = intent.getStringExtra(EXTRA_ENTRY_PATH)
                startServerAndBuildUrl(
                    root = root,
                    entryPath = entryPath,
                    persistent = entryPath.isNullOrBlank(),
                )
            }

            MODE_SINGLE_DOCUMENT -> {
                val uriString = intent.getStringExtra(EXTRA_DOCUMENT_URI)
                if (uriString.isNullOrBlank()) return InitialTarget(error = "未选择本地 HTML 文件")
                val uri = Uri.parse(uriString)
                takeReadPermission(uri)
                val root = SingleDocumentWebRoot(contentResolver, uri)
                startServerAndBuildUrl(root = root, entryPath = "index.html", persistent = false)
            }

            else -> InitialTarget(error = "未知的打开方式：$mode")
        }
    }

    private fun startServerAndBuildUrl(
        root: LocalWebRoot,
        entryPath: String?,
        persistent: Boolean,
    ): InitialTarget {
        val server = try {
            LocalWebServer(
                root = root,
                listenOnLan = StorageManager.isH5WebServerLanEnabled(this),
            ).start()
        } catch (t: Throwable) {
            return InitialTarget(error = "无法启动本地静态服务：${t.message ?: t.javaClass.simpleName}")
        }
        webServer = server
        persistentDirectoryServer = persistent
        val suffix = entryPath?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "/" + encodePathSegments(it) } ?: "/"
        val localUrl = server.baseUrl + suffix
        if (persistent) {
            val lanUrls = server.lanBaseUrls().map { it + suffix }
            WebsiteServerService.startOrUpdate(this, localUrl, lanUrls)
        }
        return InitialTarget(url = localUrl)
    }

    private fun replaceServerAndLoad(
        root: LocalWebRoot,
        entryPath: String,
        persistent: Boolean,
    ) {
        val server = try {
            LocalWebServer(
                root = root,
                listenOnLan = StorageManager.isH5WebServerLanEnabled(this),
            ).start()
        } catch (t: Throwable) {
            runOnUiThread { toast("无法启动本地静态服务：${t.message ?: t.javaClass.simpleName}") }
            return
        }
        val old = webServer
        webServer = server
        persistentDirectoryServer = persistent
        runCatching { old?.close() }
        val suffix = entryPath.trim('/').takeIf { it.isNotEmpty() }?.let { "/" + encodePathSegments(it) } ?: "/"
        val url = server.baseUrl + suffix
        val lanUrls = server.lanBaseUrls()
        if (persistent) {
            WebsiteServerService.startOrUpdate(this, url, lanUrls.map { it + suffix })
        } else {
            WebsiteServerService.stop(this)
        }
        updateStateOnMain { state ->
            state.copy(
                serverBaseUrl = server.baseUrl,
                serverLanUrls = lanUrls,
                serverLanEnabled = server.isLanEnabled,
                address = url,
                pageError = null,
            )
        }
        browser?.let { current ->
            runCatching { current.loadUrl(url) }
                .onFailure { showPageError("加载本地地址失败：${it.message ?: "未知错误"}") }
        }
    }

    internal fun openPickedDocument(uri: Uri) {
        takeReadPermission(uri)
        replaceServerAndLoad(SingleDocumentWebRoot(contentResolver, uri), "index.html", persistent = false)
    }

    internal fun openPickedTree(uri: Uri) {
        takeReadPermission(uri)
        val fs = try {
            WorkspaceFs(this, "", uri.toString())
        } catch (t: Throwable) {
            toast("无法访问所选目录：${t.message ?: "未知错误"}")
            return
        }
        replaceServerAndLoad(WorkspaceFsWebRoot(fs), "/", persistent = true)
    }

    private fun takeReadPermission(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    internal fun navigateToAddress(raw: String) {
        val normalized = normalizeDebugUrl(raw)
        if (normalized == null) {
            toast("地址无效：仅支持 https、本机 http://127.0.0.1、file:// 或 about:blank")
            return
        }
        updateStateOnMain { it.copy(address = normalized, pageError = null) }
        val current = browser ?: run {
            toast("浏览器尚未就绪")
            return
        }
        current.loadUrl(normalized)
    }

    private fun normalizeDebugUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals("about:blank", ignoreCase = true)) return "about:blank"
        var candidate = trimmed
        if (!candidate.contains("://")) {
            candidate = when {
                candidate.startsWith("/") -> Uri.fromFile(File(candidate)).toString()
                candidate.startsWith("localhost", ignoreCase = true) ||
                    candidate.startsWith("127.0.0.1") ||
                    candidate.startsWith("[::1]") -> "http://$candidate"
                else -> "https://$candidate"
            }
        }
        if (!isDebugNavigationAllowed(candidate)) return null
        return candidate
    }

    internal fun goBackInBrowser() {
        val current = browser ?: return
        val state = uiState.value
        if (state.fullscreen) {
            runCatching { current.exitFullscreen() }
            setFullscreen(false)
            return
        }
        if (current.canGoBack()) {
            // Cefrium 0.23.0 的 goBack() 在当前 Surface 页面中无效果，使用 goBackOrForward(-1)。
            runCatching { current.goBackOrForward(-1) }
        } else {
            finish()
        }
    }

    internal fun goForward() {
        val current = browser ?: return
        if (current.canGoForward()) {
            runCatching { current.goBackOrForward(1) }
        }
    }

    internal fun reload() {
        val current = browser ?: return
        updateStateOnMain { it.copy(pageError = null, isLoading = true) }
        runCatching { current.reload() }
            .onFailure { showPageError("刷新失败：${it.message ?: "未知错误"}") }
    }

    internal fun dismissPageError() {
        updateStateOnMain { it.copy(pageError = null) }
    }

    internal fun toggleRemoteDebugging() {
        if (!debuggable) return
        val target = !uiState.value.remoteDebuggingEnabled
        val result = runCatching {
            Cefrium.setRemoteDebuggingEnabled(target)
        }
        result.onSuccess {
            updateStateOnMain { state ->
                state.copy(remoteDebuggingEnabled = target)
            }
            toast(
                if (target) {
                    "远程调试已开启：adb forward tcp:9222 localabstract:${packageName}_devtools_remote"
                } else {
                    "远程调试已关闭"
                },
            )
        }.onFailure { error ->
            toast("切换远程调试失败：${error.message ?: "未知错误"}")
        }
    }

    internal fun surfaceContainer(): android.view.View? = browser?.surfaceContainer

    private fun setFullscreen(enabled: Boolean) {
        runOnUiThread {
            if (uiState.value.fullscreen == enabled) return@runOnUiThread
            updateStateOnMain { it.copy(fullscreen = enabled) }
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (enabled) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun showPageError(message: String) {
        updateStateOnMain { state -> state.copy(pageError = message, isLoading = false) }
    }

    private fun updateStateOnMain(transform: (H5BrowserUiState) -> H5BrowserUiState) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            uiState.value = transform(uiState.value)
        } else {
            runOnUiThread { uiState.value = transform(uiState.value) }
        }
    }

    private fun toast(message: String) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
        } else {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        // 不调用 CefriumBrowser.onResume()：其内部 resumeMedia() 会经
        // MediaSession.fromWebContents 触发 BrowserMediaRouter/CAF 类加载，
        // 在缺少 GMS Cast 类的设备上会抛出 NoClassDefFoundError 并导致进程崩溃。
        // 这里只同步页面可见性与音频静音状态，不触碰 MediaSession/MediaRouter。
        runCatching {
            browser?.setAudioMuted(false)
            browser?.setPageVisible(true)
        }
    }

    override fun onPause() {
        runCatching {
            browser?.setPageVisible(false)
            browser?.setAudioMuted(true)
        }
        super.onPause()
    }

    override fun onDestroy() {
        val current = browser
        browser = null
        if (current != null) {
            runCatching { current.close() }
            runCatching { CefriumBrowser.reapUnusedRenderers() }
        }
        val server = webServer
        webServer = null
        runCatching { server?.close() }
        if (persistentDirectoryServer) {
            persistentDirectoryServer = false
            WebsiteServerService.stop(this)
        }
        super.onDestroy()
    }

    private data class InitialTarget(
        val url: String? = null,
        val error: String? = null,
    )

    companion object {
        private const val TAG = "H5Browser"
        private const val ERR_ABORTED = -3
        private const val EXTRA_MODE = "h5_mode"
        private const val EXTRA_URL = "h5_url"
        private const val EXTRA_ROOT_PATH = "h5_root_path"
        private const val EXTRA_TREE_URI = "h5_tree_uri"
        private const val EXTRA_ROOT_PREFIX = "h5_root_prefix"
        private const val EXTRA_ENTRY_PATH = "h5_entry_path"
        private const val EXTRA_DOCUMENT_URI = "h5_document_uri"
        private const val EXTRA_HIDDEN_TOP_LEVEL = "h5_hidden_top_level"
        private const val MODE_FILE_ROOT = "file_root"
        private const val MODE_SAF_ROOT = "saf_root"
        private const val MODE_SINGLE_DOCUMENT = "single_document"

        fun urlIntent(context: Context, url: String): Intent =
            Intent(context, H5BrowserActivity::class.java).putExtra(EXTRA_URL, url)

        fun fileRootIntent(
            context: Context,
            rootPath: String,
            entryPath: String? = null,
            hiddenTopLevelNames: List<String> = emptyList(),
        ): Intent = Intent(context, H5BrowserActivity::class.java).apply {
            putExtra(EXTRA_MODE, MODE_FILE_ROOT)
            putExtra(EXTRA_ROOT_PATH, rootPath)
            if (!entryPath.isNullOrBlank()) putExtra(EXTRA_ENTRY_PATH, entryPath)
            if (hiddenTopLevelNames.isNotEmpty()) {
                putStringArrayListExtra(EXTRA_HIDDEN_TOP_LEVEL, ArrayList(hiddenTopLevelNames))
            }
        }

        fun safRootIntent(
            context: Context,
            treeUri: String,
            rootPrefix: String = "",
            entryPath: String? = null,
        ): Intent = Intent(context, H5BrowserActivity::class.java).apply {
            putExtra(EXTRA_MODE, MODE_SAF_ROOT)
            putExtra(EXTRA_TREE_URI, treeUri)
            putExtra(EXTRA_ROOT_PREFIX, rootPrefix)
            if (!entryPath.isNullOrBlank()) putExtra(EXTRA_ENTRY_PATH, entryPath)
        }

        fun singleDocumentIntent(context: Context, uri: Uri): Intent =
            Intent(context, H5BrowserActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_SINGLE_DOCUMENT)
                putExtra(EXTRA_DOCUMENT_URI, uri.toString())
            }

        private fun encodePathSegments(path: String): String =
            path.split('/').joinToString("/") { segment ->
                Uri.encode(segment).replace("+", "%20")
            }
    }
}
