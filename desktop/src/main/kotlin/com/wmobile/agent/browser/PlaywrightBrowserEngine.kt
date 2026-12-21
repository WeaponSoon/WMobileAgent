package com.wmobile.agent.browser

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.CDPSession
import com.microsoft.playwright.ConsoleMessage
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.PlaywrightException
import com.microsoft.playwright.Request
import com.microsoft.playwright.Response
import com.microsoft.playwright.TimeoutError
import com.google.gson.JsonArray as GsonJsonArray
import com.google.gson.JsonObject as GsonJsonObject
import com.microsoft.playwright.options.MouseButton
import com.microsoft.playwright.options.ServiceWorkerPolicy
import com.microsoft.playwright.options.WaitForSelectorState
import com.microsoft.playwright.options.WaitUntilState
import com.wmobile.agent.tools.WorkspaceFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 基于 Playwright（Chromium）的桌面端无头浏览器：
 * - web_fetch 一次一上下文的无头渲染/截图（文本、HTML、视口/整页/元素截图）；
 * - browser 工具使用的带状态会话（点击、填写、键盘、上传、存储/控制台/网络诊断、PDF 等）；
 * - 所有请求经过统一 URL 安全策略（HTTPS/本机 HTTP + 工作区内 file://）；
 * - 浏览器进程懒启动，单线程访问 Playwright，空闲会话与退出时清理。
 */
class PlaywrightBrowserEngine(
    private val defaultDefaults: () -> BrowserDefaults = { BrowserDefaults() },
    private val idleTimeoutMillis: Long = IDLE_TIMEOUT_MS,
) : WebRenderEngine, BrowserAutomation, BrowserDiagnostics {
    private val engineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wmobile-playwright").apply { isDaemon = true }
    }
    private val engineDispatcher = engineExecutor.asCoroutineDispatcher()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val prettyJson = Json { prettyPrint = true }

    // 以下字段只在 engineDispatcher 线程访问
    private var playwright: Playwright? = null
    private var browser: Browser? = null
    private val sessions = LinkedHashMap<String, AutomationSession>()

    private suspend fun <T> withEngine(block: () -> T): T = withContext(engineDispatcher) {
        block()
    }

    override suspend fun render(request: WebRenderRequest): WebRenderResult = withEngine {
        try {
            renderOnThread(request)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            WebRenderResult.Failure(friendlyError(t, "网页渲染"))
        }
    }

    override suspend fun execute(request: BrowserActionRequest): BrowserActionOutcome = withEngine {
        cleanupIdleSessionsOnThread()
        try {
            executeOnThread(request)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            BrowserActionOutcome.Failure(friendlyError(t, actionLabel(request.action)))
        }
    }

    override suspend fun closeSession(sessionId: String) = withEngine {
        sessions.remove(sessionId)?.let { session ->
            runCatching { session.context.close() }
        }
        Unit
    }

    override suspend fun closeAllSessions() = withEngine {
        sessions.values.forEach { runCatching { it.context.close() } }
        sessions.clear()
        Unit
    }

    override suspend fun shutdown() = withEngine {
        sessions.values.forEach { runCatching { it.context.close() } }
        sessions.clear()
        runCatching { browser?.close() }
        browser = null
        runCatching { playwright?.close() }
        playwright = null
    }

    override suspend fun status(): BrowserEngineStatus = withEngine {
        try {
            val pw = playwright ?: newPlaywright().also { playwright = it }
            val expected = runCatching { pw.chromium().executablePath() }.getOrNull()
            val system = findSystemBrowser()
            val expectedExists = expected != null && Files.isExecutable(Paths.get(expected))
            val activeVersion = browser?.takeIf { it.isConnected }?.version()
            when {
                expectedExists -> BrowserEngineStatus(
                    available = true,
                    executablePath = expected,
                    version = activeVersion ?: "Chromium（Playwright 已安装）",
                )
                system != null -> BrowserEngineStatus(
                    available = true,
                    executablePath = system,
                    version = activeVersion ?: "系统 Chromium/Chrome",
                )
                else -> BrowserEngineStatus(
                    available = false,
                    executablePath = expected,
                    version = null,
                    message = "尚未安装无头浏览器。请点击“安装 Chromium”（首次下载约 150 MB），" +
                        "或在系统安装 Chrome/Chromium/Edge/Brave 后重试。",
                )
            }
        } catch (t: Throwable) {
            BrowserEngineStatus(
                available = false,
                message = "检测无头浏览器失败：${t.message?.lineSequence()?.firstOrNull() ?: t.javaClass.simpleName}",
            )
        }
    }

    override suspend fun expectedExecutablePath(): String? = withEngine {
        val pw = playwright ?: runCatching { newPlaywright().also { playwright = it } }.getOrNull()
        runCatching { pw?.chromium()?.executablePath() }.getOrNull()
    }

    // region One-shot rendering

    private fun renderOnThread(request: WebRenderRequest): WebRenderResult {
        val viewportWidth = request.viewportWidth
        val viewportHeight = request.viewportHeight
        val dsf = request.deviceScaleFactor
        if (viewportWidth !in 320..7680 || viewportHeight !in 240..7680) {
            return WebRenderResult.Failure("视口尺寸必须在 320x240～7680x7680 之间（当前 ${viewportWidth}x$viewportHeight）")
        }
        if (dsf !in 0.5..4.0) return WebRenderResult.Failure("deviceScaleFactor 必须在 0.5～4.0 之间")
        val timeout = request.timeoutMillis.coerceIn(500, MAX_ACTION_TIMEOUT_MS)
        val waitMillis = request.waitMillis.coerceIn(0, 60_000)
        WebFetchRenderPolicy.validateNavigationUrl(request.url, request.allowedFileRoot)?.let { error ->
            return WebRenderResult.Failure("无法打开网页：$error")
        }
        val guard = RequestGuard(request.allowedFileRoot)
        val activeBrowser = try {
            ensureBrowserOnThread()
        } catch (t: Throwable) {
            return WebRenderResult.Failure(friendlyError(t, "启动无头浏览器"))
        }
        val context = try {
            newGuardedContext(activeBrowser, viewportWidth, viewportHeight, dsf, request.userAgent, guard)
        } catch (t: Throwable) {
            return WebRenderResult.Failure(friendlyError(t, "创建浏览器上下文"))
        }
        try {
            val page = context.newPage()
            val cdpSession = installFetchGuard(context, page, guard)
            configureOneShotPage(page, context)
            val navError = navigateAndWait(
                page = page,
                guard = guard,
                url = request.url,
                allowedFileRoot = request.allowedFileRoot,
                waitUntil = null,
                waitForSelector = request.waitForSelector?.trim()?.takeIf { it.isNotEmpty() },
                waitMillis = waitMillis,
                timeoutMillis = timeout,
            )
            if (navError != null) return WebRenderResult.Failure(navError)
            val finalUrl = page.url()
            WebFetchRenderPolicy.validateNavigationUrl(finalUrl, request.allowedFileRoot)?.let { error ->
                return WebRenderResult.Failure("导航后的地址被拒绝：$error（$finalUrl）")
            }
            return when (request.mode) {
                WebRenderMode.TEXT -> {
                    val text = extractText(page, request.selector, timeout)
                    if (text.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) {
                        WebRenderResult.Failure("渲染内容超过 ${MAX_CONTENT_BYTES / 1024 / 1024} MB 限制")
                    } else {
                        WebRenderResult.Content(finalUrl, text)
                    }
                }
                WebRenderMode.HTML -> {
                    val html = extractHtml(page, request.selector, timeout)
                    if (html.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) {
                        WebRenderResult.Failure("渲染内容超过 ${MAX_CONTENT_BYTES / 1024 / 1024} MB 限制")
                    } else {
                        WebRenderResult.Content(finalUrl, html)
                    }
                }
                WebRenderMode.SCREENSHOT -> when (
                    val shot = captureScreenshot(page, request.fullPage, request.selector, timeout)
                ) {
                    is CaptureOutcome.Failure -> WebRenderResult.Failure(shot.message)
                    is CaptureOutcome.Success -> WebRenderResult.Screenshot(
                        finalUrl = finalUrl,
                        pngBytes = shot.bytes,
                        width = shot.width,
                        height = shot.height,
                        fullPageTruncated = shot.fullPageTruncated,
                        requestedHeight = shot.requestedHeight,
                        maxAllowedHeight = shot.maxAllowedHeight,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return WebRenderResult.Failure(friendlyError(t, "网页渲染"))
        } finally {
            runCatching { context.close() }
        }
    }

    private fun configureOneShotPage(page: Page, context: BrowserContext) {
        page.onDialog { dialog -> runCatching { dialog.dismiss() } }
        page.onDownload { download -> runCatching { download.cancel() } }
        context.onPage { other ->
            if (other !== page) runCatching { other.close() }
        }
    }

    private fun extractText(page: Page, selectorRaw: String?, timeout: Long): String {
        val selector = selectorRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (selector == null) {
            val value = page.evaluate(
                "() => { const b = document.body; return b ? (b.innerText || b.textContent || '') : ''; }",
            )
            return value as? String ?: ""
        }
        val locator = page.locator(selector).first()
        locator.waitFor(
            Locator.WaitForOptions()
                .setState(WaitForSelectorState.ATTACHED)
                .setTimeout(timeout.toDouble()),
        )
        val value = locator.evaluate("el => (el.innerText || el.textContent || '')")
        return value as? String ?: ""
    }

    private fun extractHtml(page: Page, selectorRaw: String?, timeout: Long): String {
        val selector = selectorRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (selector == null) return page.content()
        val locator = page.locator(selector).first()
        locator.waitFor(
            Locator.WaitForOptions()
                .setState(WaitForSelectorState.ATTACHED)
                .setTimeout(timeout.toDouble()),
        )
        val value = locator.evaluate("el => el.outerHTML")
        return value as? String ?: ""
    }

    // endregion

    // region Browser tool stateful automation

    private fun executeOnThread(request: BrowserActionRequest): BrowserActionOutcome {
        val action = request.action
        if (action is BrowserAction.Close) {
            sessions.remove(request.sessionId)?.let { runCatching { it.context.close() } }
            return BrowserActionOutcome.Text("已关闭浏览器会话：${request.sessionId}")
        }
        val allowedRoot = canonicalRoot(request.workspaceRoot)
        return when (action) {
            is BrowserAction.Open -> openAction(request.sessionId, action, allowedRoot)
            else -> {
                val session = sessions[request.sessionId]
                    ?: return BrowserActionOutcome.Failure(
                        "当前会话尚未打开网页。请先调用 browser(action=\"open\", url=...) 打开页面。",
                    )
                if (session.page.isClosed()) {
                    return BrowserActionOutcome.Failure("网页已关闭。请使用 action=\"open\" 重新打开页面。")
                }
                session.guard.updateRoot(allowedRoot ?: session.guard.allowedRoot)
                session.lastUsedAt = System.currentTimeMillis()
                val outcome = performActionOnSession(session, action)
                session.lastUsedAt = System.currentTimeMillis()
                outcome
            }
        }
    }

    private fun openAction(sessionId: String, action: BrowserAction.Open, allowedRoot: String?): BrowserActionOutcome {
        WebFetchRenderPolicy.validateNavigationUrl(action.url, allowedRoot)?.let { error ->
            return BrowserActionOutcome.Failure("无法打开网页：$error")
        }
        val defaults = defaultDefaults()
        val existing = sessions[sessionId]
        var width = action.viewportWidth ?: existing?.viewportWidth ?: defaults.width
        var height = action.viewportHeight ?: existing?.viewportHeight ?: defaults.height
        var dsf = action.deviceScaleFactor ?: existing?.deviceScaleFactor ?: defaults.deviceScaleFactor
        val ua = action.userAgent ?: existing?.userAgent
        if (width !in 320..7680 || height !in 240..7680) {
            return BrowserActionOutcome.Failure("视口尺寸必须在 320x240～7680x7680 之间")
        }
        if (dsf !in 0.5..4.0) return BrowserActionOutcome.Failure("deviceScaleFactor 必须在 0.5～4.0 之间")

        val needsRecreate = existing != null && (
            action.deviceScaleFactor != null && kotlin.math.abs(action.deviceScaleFactor - existing.deviceScaleFactor) > 0.001 ||
                (action.userAgent != null && action.userAgent != existing.userAgent)
            )
        if (existing != null && (needsRecreate || runCatching { existing.context.pages().isEmpty() }.getOrDefault(true))) {
            sessions.remove(sessionId)
            runCatching { existing.context.close() }
        }

        var session = sessions[sessionId]
        if (session == null) {
            val browser = try {
                ensureBrowserOnThread()
            } catch (t: Throwable) {
                return BrowserActionOutcome.Failure(friendlyError(t, "启动无头浏览器"))
            }
            val guard = RequestGuard(allowedRoot)
            val context = try {
                newGuardedContext(browser, width, height, dsf, ua, guard)
            } catch (t: Throwable) {
                return BrowserActionOutcome.Failure(friendlyError(t, "创建浏览器上下文"))
            }
            try {
                val page = context.newPage()
                session = AutomationSession(
                    context = context,
                    page = page,
                    guard = guard,
                    viewportWidth = width,
                    viewportHeight = height,
                    deviceScaleFactor = dsf,
                    userAgent = ua,
                )
                val cdp = installFetchGuard(context, page, guard)
                session.cdpSessions.add(cdp)
                attachAutomationListeners(session, context, page)
                sessions[sessionId] = session
            } catch (t: Throwable) {
                runCatching { context.close() }
                return BrowserActionOutcome.Failure(friendlyError(t, "初始化浏览器页面"))
            }
        } else {
            session.guard.updateRoot(allowedRoot ?: session.guard.allowedRoot)
            if (action.viewportWidth != null || action.viewportHeight != null) {
                width = action.viewportWidth ?: session.viewportWidth
                height = action.viewportHeight ?: session.viewportHeight
                if (width != session.viewportWidth || height != session.viewportHeight) {
                    runCatching { session.page.setViewportSize(width, height) }
                    session.viewportWidth = width
                    session.viewportHeight = height
                }
            }
            session.lastUsedAt = System.currentTimeMillis()
        }

        val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
        val navError = navigateAndWait(
            page = session.page,
            guard = session.guard,
            url = action.url,
            allowedFileRoot = allowedRoot,
            waitUntil = action.waitUntil,
            waitForSelector = action.waitForSelector?.trim()?.takeIf { it.isNotEmpty() },
            waitMillis = action.waitMillis.coerceIn(0, 60_000),
            timeoutMillis = timeout,
        )
        if (navError != null) return BrowserActionOutcome.Failure(navError)
        session.lastUsedAt = System.currentTimeMillis()
        return BrowserActionOutcome.Text(
            buildString {
                appendLine("已打开网页")
                appendLine("标题：${runCatching { session.page.title() }.getOrDefault("")}")
                appendLine("URL：${session.page.url()}")
                appendLine("视口：${session.viewportWidth}x${session.viewportHeight} @${session.deviceScaleFactor}x")
                append("后续可用 snapshot 查看页面文本与可交互元素，或 screenshot / eval / click / fill 等继续调试。")
            },
        )
    }

    private fun attachAutomationListeners(session: AutomationSession, context: BrowserContext, page: Page) {
        attachAutomationPageListeners(session, page)
        context.onRequest { req -> session.onRequest(req) }
        context.onResponse { resp -> session.onResponse(resp) }
        context.onRequestFailed { req -> session.onRequestFailed(req) }
        context.onRequestFinished { req -> session.onRequestFinished(req) }
        context.onPage { other ->
            if (other !== session.page) runCatching { other.close() }
        }
    }

    private fun attachAutomationPageListeners(session: AutomationSession, page: Page) {
        page.onDialog { dialog -> runCatching { dialog.dismiss() } }
        page.onDownload { download -> runCatching { download.cancel() } }
        page.onConsoleMessage { msg -> session.addConsole(msg.type(), msg.text(), msg.location()) }
        page.onPageError { error -> session.addConsole("pageerror", error, "") }
    }

    private fun performActionOnSession(
        session: AutomationSession,
        action: BrowserAction,
    ): BrowserActionOutcome {
        val page = session.page
        return try {
            when (action) {
                is BrowserAction.Open -> BrowserActionOutcome.Failure("内部错误：open 应单独处理")
                is BrowserAction.Snapshot -> snapshotAction(page, action)
                is BrowserAction.Screenshot -> {
                    val shot = captureScreenshot(
                        page,
                        action.fullPage,
                        action.selector,
                        action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS),
                    )
                    when (shot) {
                        is CaptureOutcome.Failure -> BrowserActionOutcome.Failure(shot.message)
                        is CaptureOutcome.Success -> BrowserActionOutcome.Screenshot(
                            bytes = shot.bytes,
                            width = shot.width,
                            height = shot.height,
                            finalUrl = page.url(),
                            fullPageTruncated = shot.fullPageTruncated,
                            requestedHeight = shot.requestedHeight,
                            maxAllowedHeight = shot.maxAllowedHeight,
                        )
                    }
                }
                is BrowserAction.Pdf -> {
                    val options = Page.PdfOptions().setPrintBackground(action.printBackground)
                    action.format?.trim()?.takeIf { it.isNotEmpty() }?.let { options.setFormat(it) }
                    options.setLandscape(action.landscape)
                    val bytes = page.pdf(options)
                    if (bytes.size > MAX_PDF_BYTES) {
                        BrowserActionOutcome.Failure("PDF 大小超过 ${MAX_PDF_BYTES / 1024 / 1024} MB 限制")
                    } else {
                        BrowserActionOutcome.Pdf(bytes, page.url())
                    }
                }
                is BrowserAction.Eval -> evalAction(page, action)
                is BrowserAction.Click -> {
                    val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
                    val options = Locator.ClickOptions().setTimeout(timeout.toDouble())
                    buttons(action.button)?.let { options.setButton(it) }
                    options.setClickCount(action.clickCount.coerceIn(1, 3))
                    page.locator(action.selector).first().click(options)
                    BrowserActionOutcome.Text(
                        "已点击：${action.selector}\n当前 URL：${page.url()}",
                    )
                }
                is BrowserAction.Fill -> {
                    val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
                    page.locator(action.selector).first().fill(
                        action.value,
                        Locator.FillOptions().setTimeout(timeout.toDouble()),
                    )
                    BrowserActionOutcome.Text("已填写：${action.selector}（${action.value.length} 字符）")
                }
                is BrowserAction.TypeText -> {
                    val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
                    val delay = action.delayMillis.coerceIn(0, 1000).toDouble()
                    if (action.selector.isNullOrBlank()) {
                        page.keyboard().type(action.text, com.microsoft.playwright.Keyboard.TypeOptions().setDelay(delay))
                        BrowserActionOutcome.Text("已在当前焦点输入 ${action.text.length} 字符")
                    } else {
                        val locator = page.locator(action.selector).first()
                        locator.waitFor(
                            Locator.WaitForOptions()
                                .setState(WaitForSelectorState.VISIBLE)
                                .setTimeout(timeout.toDouble()),
                        )
                        locator.pressSequentially(
                            action.text,
                            Locator.PressSequentiallyOptions().setDelay(delay).setTimeout(timeout.toDouble()),
                        )
                        BrowserActionOutcome.Text("已在 ${action.selector} 输入 ${action.text.length} 字符")
                    }
                }
                is BrowserAction.Press -> {
                    val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
                    if (action.selector.isNullOrBlank()) {
                        page.keyboard().press(action.key)
                    } else {
                        page.locator(action.selector).first().press(
                            action.key,
                            Locator.PressOptions().setTimeout(timeout.toDouble()),
                        )
                    }
                    BrowserActionOutcome.Text("已按键：${action.key}")
                }
                is BrowserAction.SelectOption -> {
                    val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
                    if (action.values.isEmpty()) return BrowserActionOutcome.Failure("参数 values 不能为空")
                    val selected = page.locator(action.selector).first().selectOption(
                        action.values.toTypedArray(),
                        Locator.SelectOptionOptions().setTimeout(timeout.toDouble()),
                    )
                    BrowserActionOutcome.Text("已选择 ${action.selector}：${selected.joinToString(", ")}")
                }
                is BrowserAction.Hover -> {
                    val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
                    page.locator(action.selector).first().hover(
                        Locator.HoverOptions().setTimeout(timeout.toDouble()),
                    )
                    BrowserActionOutcome.Text("已悬停：${action.selector}")
                }
                is BrowserAction.Scroll -> {
                    if (!action.selector.isNullOrBlank()) {
                        val locator = page.locator(action.selector).first()
                        locator.scrollIntoViewIfNeeded()
                        if (action.deltaX != 0.0 || action.deltaY != 0.0) {
                            page.mouse().wheel(action.deltaX, action.deltaY)
                        }
                        BrowserActionOutcome.Text("已滚动到元素：${action.selector}")
                    } else {
                        val dx = action.deltaX.coerceIn(-20_000.0, 20_000.0)
                        val dy = action.deltaY.coerceIn(-20_000.0, 20_000.0)
                        page.mouse().wheel(dx, dy)
                        BrowserActionOutcome.Text("已滚动页面：deltaX=$dx, deltaY=$dy")
                    }
                }
                is BrowserAction.Wait -> waitAction(page, action)
                BrowserAction.Back -> historyAction(page, session, forward = false)
                BrowserAction.Forward -> historyAction(page, session, forward = true)
                BrowserAction.Reload -> reloadAction(page, session)
                is BrowserAction.Cookies -> cookiesAction(session, action)
                is BrowserAction.Storage -> storageAction(page, action)
                is BrowserAction.ConsoleLogs -> consoleAction(session, action)
                is BrowserAction.NetworkLogs -> networkAction(session, action)
                is BrowserAction.SetViewport -> {
                    val width = action.width.coerceIn(320, 7680)
                    val height = action.height.coerceIn(240, 7680)
                    page.setViewportSize(width, height)
                    session.viewportWidth = width
                    session.viewportHeight = height
                    BrowserActionOutcome.Text("已设置视口：${width}x${height}")
                }
                is BrowserAction.Upload -> uploadAction(page, session, action)
                BrowserAction.Close -> BrowserActionOutcome.Failure("内部错误：close 应单独处理")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            BrowserActionOutcome.Failure(friendlyError(t, actionLabel(action)))
        }
    }

    private fun snapshotAction(page: Page, action: BrowserAction.Snapshot): BrowserActionOutcome {
        val maxChars = action.maxChars.coerceIn(500, 100_000)
        val builder = StringBuilder()
        builder.appendLine("标题：${runCatching { page.title() }.getOrDefault("")}")
        builder.appendLine("URL：${page.url()}")
        val size = runCatching { page.viewportSize() }.getOrNull()
        if (size != null) builder.appendLine("视口：${size.width}x${size.height}")
        if (action.includeText) {
            val selector = action.selector?.trim()?.takeIf { it.isNotEmpty() }
            val text = if (selector == null) {
                (page.evaluate(
                    "() => { const b = document.body; return b ? (b.innerText || b.textContent || '') : ''; }",
                ) as? String).orEmpty()
            } else {
                (page.locator(selector).first().evaluate("el => (el.innerText || el.textContent || '')") as? String).orEmpty()
            }
            builder.appendLine()
            builder.appendLine("页面文本：")
            builder.appendLine(limitText(text.trim(), maxChars).ifEmpty { "（无文本内容）" })
        }
        if (action.includeAria) {
            val aria = runCatching { page.locator("body").first().ariaSnapshot() }.getOrNull().orEmpty()
            builder.appendLine()
            builder.appendLine("无障碍快照（ARIA）：")
            builder.appendLine(limitText(aria.trim(), 12_000).ifEmpty { "（无）" })
        }
        if (action.includeInteractive) {
            val interactive = runCatching { collectInteractiveElements(page) }.getOrDefault(emptyList())
            builder.appendLine()
            builder.appendLine("可交互元素（${interactive.size} 个）：")
            if (interactive.isEmpty()) {
                builder.appendLine("（未找到可交互元素）")
            } else {
                interactive.forEach { el ->
                    builder.append("- [${el.tag}").append(
                        buildString {
                            if (el.type.isNotBlank()) append(" type=${el.type}")
                        },
                    ).append("]")
                    if (el.text.isNotBlank()) builder.append(" \"${el.text}\"")
                    if (el.id.isNotBlank()) builder.append(" id=${el.id}")
                    if (el.name.isNotBlank()) builder.append(" name=${el.name}")
                    if (el.href.isNotBlank()) builder.append(" href=${el.href}")
                    builder.append(" selector=").append(el.selector)
                    builder.append(" @${el.x},${el.y} ${el.w}x${el.h}")
                    builder.appendLine()
                }
            }
        }
        return BrowserActionOutcome.Text(limitText(builder.toString().trimEnd(), 200_000))
    }

    private data class InteractiveElement(
        val tag: String,
        val type: String,
        val text: String,
        val id: String,
        val name: String,
        val href: String,
        val selector: String,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
    )

    private fun collectInteractiveElements(page: Page): List<InteractiveElement> {
        val raw = page.evaluate(INTERACTIVE_JS) as? String ?: return emptyList()
        val array = json.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            InteractiveElement(
                tag = obj["tag"]?.jsonPrimitive?.content.orEmpty(),
                type = obj["type"]?.jsonPrimitive?.content.orEmpty(),
                text = obj["text"]?.jsonPrimitive?.content.orEmpty(),
                id = obj["id"]?.jsonPrimitive?.content.orEmpty(),
                name = obj["name"]?.jsonPrimitive?.content.orEmpty(),
                href = obj["href"]?.jsonPrimitive?.content.orEmpty(),
                selector = obj["selector"]?.jsonPrimitive?.content.orEmpty(),
                x = obj["x"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                y = obj["y"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                w = obj["w"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                h = obj["h"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            )
        }
    }

    private fun evalAction(page: Page, action: BrowserAction.Eval): BrowserActionOutcome {
        val expression = action.expression.trim()
        if (expression.isEmpty()) return BrowserActionOutcome.Failure("参数 expression 不能为空")
        page.setDefaultTimeout(action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS).toDouble())
        val result = page.evaluate(expression)
        val rendered = formatEvaluateResult(result)
        return BrowserActionOutcome.Text("执行结果：\n${limitText(rendered, 200_000)}")
    }

    private fun formatEvaluateResult(value: Any?): String = when (value) {
        null -> "null"
        is String -> value
        is Number, is Boolean -> value.toString()
        is Map<*, *>, is List<*> -> prettyJson.encodeToString(JsonElement.serializer(), toJsonElement(value))
        else -> value.toString()
    }

    private fun toJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject {
            value.forEach { (k, v) -> put(k?.toString() ?: "null", toJsonElement(v)) }
        }
        is List<*> -> buildJsonArray { value.forEach { add(toJsonElement(it)) } }
        is Array<*> -> buildJsonArray { value.forEach { add(toJsonElement(it)) } }
        else -> JsonPrimitive(value.toString())
    }

    private fun waitAction(page: Page, action: BrowserAction.Wait): BrowserActionOutcome {
        val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
        val millis = action.millis?.coerceIn(0, 60_000)
        val selector = action.selector?.trim()?.takeIf { it.isNotEmpty() }
        if (selector == null) {
            val wait = millis ?: 1000
            page.waitForTimeout(wait.toDouble())
            return BrowserActionOutcome.Text("已等待 $wait 毫秒")
        }
        val state = when (action.state?.trim()?.lowercase()) {
            null, "", "visible" -> WaitForSelectorState.VISIBLE
            "attached" -> WaitForSelectorState.ATTACHED
            "hidden" -> WaitForSelectorState.HIDDEN
            "detached" -> WaitForSelectorState.DETACHED
            else -> return BrowserActionOutcome.Failure("state 仅支持 visible、attached、hidden、detached")
        }
        page.locator(selector).first().waitFor(
            Locator.WaitForOptions().setState(state).setTimeout(timeout.toDouble()),
        )
        if (millis != null && millis > 0) page.waitForTimeout(millis.toDouble())
        return BrowserActionOutcome.Text("元素已满足条件（$selector，状态=${action.state ?: "visible"}）")
    }

    private fun historyAction(page: Page, session: AutomationSession, forward: Boolean): BrowserActionOutcome {
        session.guard.resetBlocked()
        val response = if (forward) {
            page.goForward(Page.GoForwardOptions().setTimeout(30_000.0))
        } else {
            page.goBack(Page.GoBackOptions().setTimeout(30_000.0))
        }
        val blocked = session.guard.lastBlocked()
        val finalUrl = page.url()
        WebFetchRenderPolicy.validateNavigationUrl(finalUrl, session.guard.allowedRoot)?.let { error ->
            return BrowserActionOutcome.Failure(
                if (blocked != null) "导航被拦截：$blocked" else "导航被拒绝：$error",
            )
        }
        return if (response == null) {
            BrowserActionOutcome.Text("没有更多可前进/后退的历史记录。\n当前 URL：$finalUrl")
        } else {
            BrowserActionOutcome.Text(
                "已${if (forward) "前进" else "后退"}。\nHTTP 状态：${response.status()}\nURL：$finalUrl",
            )
        }
    }

    private fun reloadAction(page: Page, session: AutomationSession): BrowserActionOutcome {
        session.guard.resetBlocked()
        val response = page.reload(Page.ReloadOptions().setTimeout(30_000.0))
        val blocked = session.guard.lastBlocked()
        WebFetchRenderPolicy.validateNavigationUrl(page.url(), session.guard.allowedRoot)?.let { error ->
            return BrowserActionOutcome.Failure(
                if (blocked != null) "刷新被拦截：$blocked" else "刷新被拒绝：$error",
            )
        }
        return BrowserActionOutcome.Text("已刷新。\nHTTP 状态：${response?.status() ?: "未知"}\nURL：${page.url()}")
    }

    private fun cookiesAction(session: AutomationSession, action: BrowserAction.Cookies): BrowserActionOutcome {
        val cookies = if (action.urls.isEmpty()) {
            session.context.cookies()
        } else {
            action.urls.forEach { url ->
                WebFetchRenderPolicy.validateNavigationUrl(url, session.guard.allowedRoot)?.let { error ->
                    return BrowserActionOutcome.Failure("cookies 的 url 无效：$error（$url）")
                }
            }
            session.context.cookies(action.urls)
        }
        if (cookies.isEmpty()) return BrowserActionOutcome.Text("当前上下文没有 Cookie。")
        val text = cookies.joinToString("\n") { c ->
            "- ${c.name}=${c.value} | domain=${c.domain} path=${c.path} " +
                "expires=${c.expires?.toString() ?: "session"} httpOnly=${c.httpOnly} " +
                "secure=${c.secure} sameSite=${c.sameSite}"
        }
        return BrowserActionOutcome.Text(limitText(text, 100_000))
    }

    private fun storageAction(page: Page, action: BrowserAction.Storage): BrowserActionOutcome {
        val kind = action.kind.trim().lowercase()
        val target = when (kind) {
            "local", "localstorage", "local_storage" -> "window.localStorage"
            "session", "sessionstorage", "session_storage" -> "window.sessionStorage"
            else -> return BrowserActionOutcome.Failure("kind 仅支持 local 或 session")
        }
        val raw = page.evaluate("() => JSON.stringify(Object.assign({}, $target))") as? String ?: "{}"
        val pretty = runCatching {
            val element = json.parseToJsonElement(raw)
            prettyJson.encodeToString(JsonElement.serializer(), element)
        }.getOrDefault(raw)
        return BrowserActionOutcome.Text("$kind storage：\n${limitText(pretty, 100_000)}")
    }

    private fun consoleAction(session: AutomationSession, action: BrowserAction.ConsoleLogs): BrowserActionOutcome {
        val entries = session.takeConsole(action.clear)
        if (entries.isEmpty()) return BrowserActionOutcome.Text("（暂无控制台输出）")
        val text = entries.joinToString("\n") { entry ->
            val loc = entry.location.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            "[${entry.type}] ${entry.text}$loc"
        }
        return BrowserActionOutcome.Text(limitText(text, 100_000))
    }

    private fun networkAction(session: AutomationSession, action: BrowserAction.NetworkLogs): BrowserActionOutcome {
        val entries = session.takeNetwork(action.clear)
        if (entries.isEmpty()) return BrowserActionOutcome.Text("（暂无网络请求记录）")
        val builder = StringBuilder()
        entries.forEach { entry ->
            builder.append(entry.method).append(' ')
            builder.append(entry.status?.toString() ?: (if (entry.failure != null) "FAILED" else "PENDING"))
            builder.append(' ').append(entry.resourceType)
            builder.append(' ').append(limitText(entry.url, 500))
            entry.failure?.let { builder.append(" (").append(it).append(')') }
            val duration = entry.finishedAt?.let { it - entry.startedAt }
            if (duration != null) builder.append(" ").append(duration).append("ms")
            builder.appendLine()
        }
        return BrowserActionOutcome.Text(limitText(builder.toString().trimEnd(), 150_000))
    }

    private fun uploadAction(
        page: Page,
        session: AutomationSession,
        action: BrowserAction.Upload,
    ): BrowserActionOutcome {
        if (action.paths.isEmpty()) return BrowserActionOutcome.Failure("参数 paths 不能为空")
        val fs = WorkspaceFs(session.guard.allowedRoot.orEmpty())
        val files = ArrayList<Path>()
        action.paths.forEach { raw ->
            val entry = try {
                fs.resolveEntry(raw)
            } catch (e: Exception) {
                return BrowserActionOutcome.Failure("上传文件路径无效：${e.message ?: raw}")
            }
            if (!entry.exists || !entry.isFile) {
                return BrowserActionOutcome.Failure("上传文件不存在或不是普通文件（必须位于工作区内）：$raw")
            }
            val file = entry.file ?: return BrowserActionOutcome.Failure("上传文件不可读：$raw")
            files.add(file.toPath())
        }
        val timeout = action.timeoutMillis.coerceIn(100, MAX_ACTION_TIMEOUT_MS)
        page.locator(action.selector).first().setInputFiles(
            files.toTypedArray(),
            Locator.SetInputFilesOptions().setTimeout(timeout.toDouble()),
        )
        return BrowserActionOutcome.Text(
            "已向 ${action.selector} 上传 ${files.size} 个文件：${files.joinToString(", ") { it.fileName.toString() }}",
        )
    }

    private fun buttons(raw: String?): MouseButton? = when (raw?.trim()?.lowercase()) {
        null, "", "left" -> MouseButton.LEFT
        "right" -> MouseButton.RIGHT
        "middle" -> MouseButton.MIDDLE
        else -> throw IllegalArgumentException("参数 button 仅支持 left、right、middle")
    }

    // endregion

    // region Shared browser helpers

    private class RequestGuard(initialRoot: String?) {
        @Volatile
        var allowedRoot: String? = canonicalRoot(initialRoot)
        private val blocked = ArrayList<String>()

        fun updateRoot(root: String?) {
            if (root != null) allowedRoot = canonicalRoot(root)
        }

        fun resetBlocked() {
            synchronized(blocked) { blocked.clear() }
        }

        fun record(message: String) {
            synchronized(blocked) {
                if (blocked.size < 30) blocked.add(message)
            }
        }

        fun lastBlocked(): String? = synchronized(blocked) { blocked.lastOrNull() }

        fun check(url: String?, isMainFrame: Boolean): String? {
            val error = WebFetchRenderPolicy.validateRequest(url, allowedRoot, isMainFrame)
            if (error != null) record(error)
            return error
        }
    }

    private fun canonicalRoot(raw: String?): String? {
        val value = raw?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { File(value).canonicalPath }.getOrNull() ?: value
    }

    private fun newPlaywright(): Playwright = Playwright.create(
        Playwright.CreateOptions().setEnv(
            mapOf("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" to "1"),
        ),
    )

    private fun ensurePlaywrightOnThread(): Playwright {
        playwright?.let { return it }
        return try {
            newPlaywright().also { playwright = it }
        } catch (t: Throwable) {
            throw BrowserUnavailableException(
                "无法启动 Playwright 驱动：${t.message?.lineSequence()?.firstOrNull() ?: t.javaClass.simpleName}。" +
                    "如果这是打包后的应用，请确认运行时包含 jdk.zipfs 模块，或运行 `WMobileAgent --browser-self-test` 查看诊断信息。",
                t,
            )
        }
    }

    private fun ensureBrowserOnThread(): Browser {
        val current = browser
        if (current != null && current.isConnected) return current
        browser = null
        val pw = ensurePlaywrightOnThread()
        val args = listOf(
            "--enable-unsafe-webgpu",
            "--autoplay-policy=no-user-gesture-required",
        )
        val errors = ArrayList<String>()
        fun attempt(label: String, create: () -> Browser): Browser? = try {
            val launched = create()
            browser = launched
            launched
        } catch (t: Throwable) {
            val message = t.message?.lineSequence()?.take(2)?.joinToString(" ") ?: t.javaClass.simpleName
            errors.add("$label: ${message.take(240)}")
            null
        }

        // 优先使用 Playwright 自带 Chromium 的新无头模式（完整浏览器内核，WebGL/WebGPU/PDF 支持更完整）
        attempt("chromium-new-headless") {
            pw.chromium().launch(
                BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setChannel("chromium")
                    .setArgs(args)
                    .setTimeout(30_000.0),
            )
        }?.let { return it }

        attempt("playwright-default") {
            pw.chromium().launch(
                BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setArgs(args)
                    .setTimeout(30_000.0),
            )
        }?.let { return it }

        findSystemBrowser()?.let { path ->
            attempt("system:$path") {
                pw.chromium().launch(
                    BrowserType.LaunchOptions()
                        .setHeadless(true)
                        .setExecutablePath(Paths.get(path))
                        .setArgs(args)
                        .setTimeout(30_000.0),
                )
            }?.let { return it }
        }

        throw BrowserUnavailableException(
            "未找到可用的 Chromium 无头浏览器。\n" +
                "请在“设置 → 网页与浏览器”点击“安装 Chromium”（首次约 150 MB），" +
                "或在系统安装 Chrome/Chromium/Edge/Brave。\n" +
                "诊断信息：\n" + errors.joinToString("\n").take(1200),
        )
    }

    private fun findSystemBrowser(): String? {
        val candidates = buildList {
            System.getenv("WMOBILE_CHROMIUM_PATH")?.takeIf { it.isNotBlank() }?.let { add(it) }
            add("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
            add("/Applications/Chromium.app/Contents/MacOS/Chromium")
            add("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge")
            add("/Applications/Brave Browser.app/Contents/MacOS/Brave Browser")
            add("/Applications/Google Chrome Canary.app/Contents/MacOS/Google Chrome Canary")
            val home = System.getProperty("user.home").orEmpty()
            if (home.isNotEmpty()) {
                add("$home/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
                add("$home/Applications/Chromium.app/Contents/MacOS/Chromium")
            }
        }
        return candidates.firstOrNull { runCatching { Files.isExecutable(Paths.get(it)) }.getOrDefault(false) }
    }

    private fun newGuardedContext(
        browser: Browser,
        width: Int,
        height: Int,
        deviceScaleFactor: Double,
        userAgent: String?,
        guard: RequestGuard,
    ): BrowserContext {
        val options = Browser.NewContextOptions()
            .setViewportSize(width, height)
            .setDeviceScaleFactor(deviceScaleFactor)
            .setLocale("zh-CN")
            .setIgnoreHTTPSErrors(false)
            .setBypassCSP(false)
            .setServiceWorkers(ServiceWorkerPolicy.BLOCK)
            .setAcceptDownloads(false)
            .setJavaScriptEnabled(true)
        if (!userAgent.isNullOrBlank()) options.setUserAgent(userAgent)
        val context = browser.newContext(options)
        try {
            // 禁止弹窗打开新页面，避免绕过单页 CDP Fetch 拦截
            runCatching {
                context.addInitScript(
                    "try { Object.defineProperty(window, 'open', { value: function () { return null; }, configurable: true }); } catch (e) {}" +
                        "document.addEventListener('click', function (e) {" +
                        "  try { var t = e.target; var a = t && t.closest ? t.closest('a[target]') : null;" +
                        "  if (a) { e.preventDefault(); e.stopPropagation(); } } catch (err) {}" +
                        "}, true);" +
                        "document.addEventListener('submit', function (e) {" +
                        "  try { var f = e.target; if (f && f.target && f.target !== '_self') { e.preventDefault(); e.stopPropagation(); } } catch (err) {}" +
                        "}, true);",
                )
            }
            runCatching {
                context.routeWebSocket("**/*") { ws ->
                    if (WebFetchRenderPolicy.isWebSocketUrlAllowed(ws.url())) {
                        runCatching { ws.connectToServer() }
                    } else {
                        guard.record("已拦截不安全的 WebSocket 连接：${limitText(ws.url(), 200)}")
                        runCatching { ws.close() }
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { context.close() }
            throw t
        }
        return context
    }

    /**
     * 在每个 Page 上启用 CDP Fetch（Request 阶段）拦截：
     * 与 Playwright route 不同，CDP Fetch 会对重定向后的每一跳、iframe、子资源与 file:// 请求再次触发，
     * 因此可以在网络发出前统一校验所有请求，防止 302/307 重定向绕过 URL 安全策略。
     */
    private fun installFetchGuard(context: BrowserContext, page: Page, guard: RequestGuard): CDPSession {
        val cdp = context.newCDPSession(page)
        cdp.on("Fetch.requestPaused") { event ->
            try {
                val requestId = (event.get("requestId") as? com.google.gson.JsonPrimitive)?.asString ?: return@on
                val request = event.getAsJsonObject("request")
                val url = (request?.get("url") as? com.google.gson.JsonPrimitive)?.asString
                val resourceType = (event.get("resourceType") as? com.google.gson.JsonPrimitive)?.asString
                val isMainFrame = resourceType == "Document"
                val error = guard.check(url, isMainFrame)
                val params = GsonJsonObject()
                params.addProperty("requestId", requestId)
                if (error != null) {
                    params.addProperty("errorReason", "BlockedByClient")
                    runCatching { cdp.send("Fetch.failRequest", params) }
                } else {
                    runCatching { cdp.send("Fetch.continueRequest", params) }
                }
            } catch (_: Throwable) {
            }
        }
        val pattern = GsonJsonObject().apply {
            addProperty("urlPattern", "*")
            addProperty("requestStage", "Request")
        }
        val patterns = GsonJsonArray().apply { add(pattern) }
        val enable = GsonJsonObject().apply { add("patterns", patterns) }
        cdp.send("Fetch.enable", enable)
        return cdp
    }

    private fun navigateAndWait(
        page: Page,
        guard: RequestGuard,
        url: String,
        allowedFileRoot: String?,
        waitUntil: String?,
        waitForSelector: String?,
        waitMillis: Int,
        timeoutMillis: Long,
    ): String? {
        guard.resetBlocked()
        val state = when (waitUntil?.trim()?.lowercase()) {
            null, "", "load" -> WaitUntilState.LOAD
            "domcontentloaded" -> WaitUntilState.DOMCONTENTLOADED
            "networkidle" -> WaitUntilState.NETWORKIDLE
            "commit" -> WaitUntilState.COMMIT
            else -> return "waitUntil 仅支持 load、domcontentloaded、networkidle、commit"
        }
        try {
            page.navigate(
                url,
                Page.NavigateOptions()
                    .setWaitUntil(state)
                    .setTimeout(timeoutMillis.toDouble()),
            )
        } catch (t: Throwable) {
            val blocked = guard.lastBlocked()
            if (blocked != null) return "无法打开网页：$blocked"
            return friendlyError(t, "加载网页", timeoutMillis)
        }
        val currentUrl = page.url()
        WebFetchRenderPolicy.validateNavigationUrl(currentUrl, allowedFileRoot)?.let { error ->
            return "导航后的地址被拒绝：$error（$currentUrl）"
        }
        if (!waitForSelector.isNullOrBlank()) {
            try {
                page.locator(waitForSelector).first().waitFor(
                    Locator.WaitForOptions()
                        .setState(WaitForSelectorState.VISIBLE)
                        .setTimeout(timeoutMillis.toDouble()),
                )
            } catch (t: Throwable) {
                return "等待元素超时或未找到：$waitForSelector（${friendlyError(t, "等待元素", timeoutMillis)}）"
            }
        }
        if (waitMillis > 0) {
            runCatching { page.waitForTimeout(waitMillis.toDouble()) }
        }
        return null
    }

    private sealed interface CaptureOutcome {
        data class Success(
            val bytes: ByteArray,
            val width: Int,
            val height: Int,
            val fullPageTruncated: Boolean,
            val requestedHeight: Int,
            val maxAllowedHeight: Int,
        ) : CaptureOutcome

        data class Failure(val message: String) : CaptureOutcome
    }

    private data class PageMetrics(
        val scrollHeight: Double,
        val innerWidth: Double,
        val innerHeight: Double,
        val dpr: Double,
    )

    private fun captureScreenshot(
        page: Page,
        fullPage: Boolean,
        selectorRaw: String?,
        timeoutMillis: Long,
    ): CaptureOutcome {
        val selector = selectorRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (selector != null) {
            return try {
                val locator = page.locator(selector).first()
                locator.waitFor(
                    Locator.WaitForOptions()
                        .setState(WaitForSelectorState.VISIBLE)
                        .setTimeout(timeoutMillis.toDouble()),
                )
                val bytes = locator.screenshot(
                    Locator.ScreenshotOptions().setTimeout(timeoutMillis.toDouble()),
                )
                val dims = pngDimensions(bytes)
                    ?: return CaptureOutcome.Failure("元素截图返回了无法解析的 PNG 数据")
                val pixels = dims.first.toLong() * dims.second.toLong()
                if (pixels > MAX_SCREENSHOT_PIXELS) {
                    return CaptureOutcome.Failure(
                        "元素截图尺寸 ${dims.first}x${dims.second} 超过最大 ${MAX_SCREENSHOT_PIXELS} 像素限制",
                    )
                }
                if (bytes.size > MAX_SCREENSHOT_BYTES) {
                    return CaptureOutcome.Failure(
                        "截图大小 ${formatMegabytes(bytes.size.toLong())} 超过限制 ${formatMegabytes(MAX_SCREENSHOT_BYTES)}",
                    )
                }
                CaptureOutcome.Success(
                    bytes = bytes,
                    width = dims.first,
                    height = dims.second,
                    fullPageTruncated = false,
                    requestedHeight = dims.second,
                    maxAllowedHeight = dims.second,
                )
            } catch (t: Throwable) {
                CaptureOutcome.Failure(friendlyError(t, "元素截图", timeoutMillis))
            }
        }

        return try {
            if (!fullPage) {
                val bytes = page.screenshot(Page.ScreenshotOptions().setTimeout(timeoutMillis.toDouble()))
                val dims = pngDimensions(bytes)
                    ?: return CaptureOutcome.Failure("截图返回了无法解析的 PNG 数据")
                val pixels = dims.first.toLong() * dims.second.toLong()
                if (pixels > MAX_SCREENSHOT_PIXELS) {
                    return CaptureOutcome.Failure(
                        "视口截图尺寸 ${dims.first}x${dims.second} 超过最大 ${MAX_SCREENSHOT_PIXELS} 像素限制",
                    )
                }
                if (bytes.size > MAX_SCREENSHOT_BYTES) {
                    return CaptureOutcome.Failure("截图大小超过 ${formatMegabytes(MAX_SCREENSHOT_BYTES)} 限制")
                }
                CaptureOutcome.Success(
                    bytes = bytes,
                    width = dims.first,
                    height = dims.second,
                    fullPageTruncated = false,
                    requestedHeight = dims.second,
                    maxAllowedHeight = dims.second,
                )
            } else {
                val metrics = measurePage(page, timeoutMillis)
                    ?: return CaptureOutcome.Failure("无法测量页面完整高度")
                val dpr = metrics.dpr.takeIf { it > 0.0 } ?: 1.0
                val cssWidth = max(1.0, metrics.innerWidth)
                val cssHeight = max(1.0, metrics.scrollHeight)
                val widthPx = max(1L, ceil(cssWidth * dpr).toLong())
                val desiredPx = max(1L, ceil(cssHeight * dpr).toLong())
                val maxAllowedPx = max(
                    1L,
                    min(MAX_SCREENSHOT_HEIGHT.toLong(), MAX_SCREENSHOT_PIXELS / widthPx),
                )
                val truncated = desiredPx > maxAllowedPx
                val targetPx = minOf(desiredPx, maxAllowedPx)
                captureFullPageTiled(
                    page = page,
                    cssWidth = cssWidth,
                    dpr = dpr,
                    widthPx = widthPx,
                    targetPx = targetPx,
                    desiredPx = desiredPx,
                    maxAllowedPx = maxAllowedPx,
                    truncated = truncated,
                    timeoutMillis = timeoutMillis,
                )
            }
        } catch (t: Throwable) {
            CaptureOutcome.Failure(friendlyError(t, "网页截图", timeoutMillis))
        }
    }

    /**
     * 分块截取整页并拼接为 PNG：
     * Chromium 单次截图对超大尺寸存在纹理上限，分块（每块最多 4096x4096 设备像素）后拼接
     * 可以稳定支持到 32768px 高度 / 6400 万像素，并自然支持超限时截取顶部。
     */
    private fun captureFullPageTiled(
        page: Page,
        cssWidth: Double,
        dpr: Double,
        widthPx: Long,
        targetPx: Long,
        desiredPx: Long,
        maxAllowedPx: Long,
        truncated: Boolean,
        timeoutMillis: Long,
    ): CaptureOutcome {
        if (targetPx > Int.MAX_VALUE || widthPx > Int.MAX_VALUE) {
            return CaptureOutcome.Failure("截图尺寸过大")
        }
        val totalWidth = widthPx.toInt()
        val totalHeight = targetPx.toInt()
        val image = java.awt.image.BufferedImage(totalWidth, totalHeight, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            val tileMax = 4096
            var deviceY = 0
            while (deviceY < totalHeight) {
                val nextY = min(deviceY + tileMax, totalHeight)
                var deviceX = 0
                while (deviceX < totalWidth) {
                    val nextX = min(deviceX + tileMax, totalWidth)
                    val clipCssX = deviceX.toDouble() / dpr
                    val clipCssY = deviceY.toDouble() / dpr
                    val clipCssW = (nextX - deviceX).toDouble() / dpr
                    val clipCssH = (nextY - deviceY).toDouble() / dpr
                    val bytes = page.screenshot(
                        Page.ScreenshotOptions()
                            .setFullPage(true)
                            .setClip(clipCssX, clipCssY, clipCssW, clipCssH)
                            .setTimeout(timeoutMillis.toDouble()),
                    )
                    val tile = ImageIO.read(ByteArrayInputStream(bytes))
                        ?: return CaptureOutcome.Failure("整页分块截图返回了无法解析的图片数据")
                    graphics.drawImage(tile, deviceX, deviceY, null)
                    deviceX = nextX
                }
                deviceY = nextY
            }
        } finally {
            graphics.dispose()
        }
        val out = java.io.ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        val bytes = out.toByteArray()
        if (bytes.size > MAX_SCREENSHOT_BYTES) {
            return CaptureOutcome.Failure(
                "截图大小 ${formatMegabytes(bytes.size.toLong())} 超过限制 ${formatMegabytes(MAX_SCREENSHOT_BYTES)}",
            )
        }
        return CaptureOutcome.Success(
            bytes = bytes,
            width = image.width,
            height = image.height,
            fullPageTruncated = truncated,
            requestedHeight = desiredPx.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            maxAllowedHeight = maxAllowedPx.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    private fun measurePage(page: Page, timeoutMillis: Long): PageMetrics? {
        val raw = page.evaluate(
            "() => JSON.stringify({" +
                "h: Math.max(document.documentElement ? document.documentElement.scrollHeight : 0," +
                " document.documentElement ? document.documentElement.offsetHeight : 0," +
                " document.body ? document.body.scrollHeight : 0," +
                " document.body ? document.body.offsetHeight : 0)," +
                "w: window.innerWidth || 0," +
                "ih: window.innerHeight || 0," +
                "dpr: window.devicePixelRatio || 1})",
        ) as? String ?: return null
        return try {
            val obj = json.parseToJsonElement(raw) as? JsonObject ?: return null
            PageMetrics(
                scrollHeight = obj["h"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
                innerWidth = obj["w"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
                innerHeight = obj["ih"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
                dpr = obj["dpr"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 1.0,
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun pngDimensions(bytes: ByteArray): Pair<Int, Int>? {
        return try {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input == null) return null
                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.input = input
                    reader.getWidth(0) to reader.getHeight(0)
                } finally {
                    runCatching { reader.dispose() }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatMegabytes(bytes: Long): String =
        String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))

    private fun limitText(text: String, limit: Int): String {
        if (limit <= 0) return ""
        if (text.length <= limit) return text
        val suffix = "\n…（已截断，原始 ${text.length} 字符，仅显示前 $limit 字符）"
        val take = (limit - suffix.length).coerceAtLeast(0)
        var end = take
        if (end > 0 && end < text.length && text[end - 1].isHighSurrogate()) end -= 1
        return text.substring(0, end) + suffix
    }

    private fun friendlyError(t: Throwable, action: String, timeoutMillis: Long? = null): String {
        if (t is BrowserUnavailableException) return t.message ?: "无头浏览器不可用"
        val raw = t.message?.lineSequence()?.take(4)?.joinToString(" ")?.trim().orEmpty()
        return when {
            t is TimeoutError || raw.contains("Timeout", ignoreCase = true) ||
                raw.contains("timed out", ignoreCase = true) ->
                if (timeoutMillis != null) "${action}超时（${timeoutMillis} 毫秒）" else "${action}超时"
            raw.contains("net::ERR_CERT", ignoreCase = true) ||
                raw.contains("SSL", ignoreCase = true) ->
                "${action}失败：HTTPS 证书校验失败"
            raw.contains("ERR_CONNECTION_REFUSED", ignoreCase = true) ->
                "${action}失败：连接被拒绝"
            raw.contains("ERR_NAME_NOT_RESOLVED", ignoreCase = true) ->
                "${action}失败：域名无法解析"
            raw.contains("ERR_INTERNET_DISCONNECTED", ignoreCase = true) ->
                "${action}失败：网络不可用"
            raw.contains("Target page, context or browser has been closed", ignoreCase = true) ||
                raw.contains("Target closed", ignoreCase = true) ->
                "${action}失败：页面或浏览器已关闭"
            raw.contains("strict mode violation", ignoreCase = true) ->
                "${action}失败：选择器匹配到多个元素，请提供更精确的选择器"
            raw.contains("intercepts pointer events", ignoreCase = true) ->
                "${action}失败：元素被其他元素遮挡"
            t is IllegalArgumentException ->
                t.message?.takeIf { it.isNotBlank() } ?: "${action}参数无效"
            else -> "${action}失败：${raw.ifEmpty { t.javaClass.simpleName }}".take(800)
        }
    }

    private fun actionLabel(action: BrowserAction): String = when (action) {
        is BrowserAction.Open -> "打开网页"
        is BrowserAction.Snapshot -> "获取页面快照"
        is BrowserAction.Screenshot -> "网页截图"
        is BrowserAction.Pdf -> "生成 PDF"
        is BrowserAction.Eval -> "执行脚本"
        is BrowserAction.Click -> "点击元素"
        is BrowserAction.Fill -> "填写输入框"
        is BrowserAction.TypeText -> "输入文本"
        is BrowserAction.Press -> "按键"
        is BrowserAction.SelectOption -> "选择下拉项"
        is BrowserAction.Hover -> "悬停元素"
        is BrowserAction.Scroll -> "滚动页面"
        is BrowserAction.Wait -> "等待"
        BrowserAction.Back -> "后退"
        BrowserAction.Forward -> "前进"
        BrowserAction.Reload -> "刷新"
        is BrowserAction.Cookies -> "读取 Cookie"
        is BrowserAction.Storage -> "读取存储"
        is BrowserAction.ConsoleLogs -> "读取控制台"
        is BrowserAction.NetworkLogs -> "读取网络日志"
        is BrowserAction.SetViewport -> "设置视口"
        is BrowserAction.Upload -> "上传文件"
        BrowserAction.Close -> "关闭浏览器会话"
    }

    private fun cleanupIdleSessionsOnThread() {
        val now = System.currentTimeMillis()
        val idle = sessions.entries.filter { now - it.value.lastUsedAt > idleTimeoutMillis }
        idle.forEach { (id, session) ->
            sessions.remove(id)
            runCatching { session.context.close() }
        }
    }

    private class AutomationSession(
        val context: BrowserContext,
        var page: Page,
        val guard: RequestGuard,
        var viewportWidth: Int,
        var viewportHeight: Int,
        val deviceScaleFactor: Double,
        val userAgent: String?,
    ) {
        @Volatile
        var lastUsedAt: Long = System.currentTimeMillis()
        private val logLock = Any()
        private val consoleEntries = ArrayDeque<ConsoleLogEntry>()
        private val networkEntries = ArrayDeque<NetworkLogEntry>()
        private val networkByRequest = IdentityHashMap<Request, NetworkLogEntry>()
        val cdpSessions: MutableList<CDPSession> = ArrayList()

        fun addConsole(type: String, text: String, location: String) {
            synchronized(logLock) {
                if (consoleEntries.size >= MAX_LOG_ENTRIES) consoleEntries.removeFirst()
                consoleEntries.addLast(ConsoleLogEntry(type, limit(text, 4000), location.take(500)))
            }
        }

        fun takeConsole(clear: Boolean): List<ConsoleLogEntry> = synchronized(logLock) {
            val snapshot = consoleEntries.toList()
            if (clear) consoleEntries.clear()
            snapshot
        }

        fun onRequest(request: Request) {
            synchronized(logLock) {
                val entry = NetworkLogEntry(
                    request = request,
                    method = request.method(),
                    url = request.url(),
                    resourceType = request.resourceType(),
                    startedAt = System.currentTimeMillis(),
                )
                networkEntries.addLast(entry)
                networkByRequest[request] = entry
                while (networkEntries.size > MAX_LOG_ENTRIES) {
                    val removed = networkEntries.removeFirst()
                    networkByRequest.remove(removed.request)
                }
            }
        }

        fun onResponse(response: Response) {
            val request = response.request()
            synchronized(logLock) {
                val entry = networkByRequest[request] ?: networkEntries.lastOrNull {
                    it.request === request || (it.url == request.url() && it.status == null && it.failure == null)
                }
                entry?.let {
                    it.status = response.status()
                    it.finishedAt = System.currentTimeMillis()
                }
            }
        }

        fun onRequestFailed(request: Request) {
            synchronized(logLock) {
                val entry = networkByRequest[request] ?: networkEntries.lastOrNull {
                    it.request === request || (it.url == request.url() && it.status == null && it.failure == null)
                }
                entry?.let {
                    it.failure = request.failure() ?: "failed"
                    it.finishedAt = System.currentTimeMillis()
                }
            }
        }

        fun onRequestFinished(request: Request) {
            synchronized(logLock) {
                val entry = networkByRequest.remove(request) ?: return
                if (entry.finishedAt == null) entry.finishedAt = System.currentTimeMillis()
            }
        }

        fun takeNetwork(clear: Boolean): List<NetworkLogEntry> = synchronized(logLock) {
            val snapshot = networkEntries.toList()
            if (clear) {
                networkEntries.clear()
                networkByRequest.clear()
            }
            snapshot
        }

        private fun limit(text: String, max: Int): String =
            if (text.length <= max) text else text.take(max) + "…"
    }

    private data class ConsoleLogEntry(val type: String, val text: String, val location: String)

    private class NetworkLogEntry(
        val request: Request,
        val method: String,
        val url: String,
        val resourceType: String,
        val startedAt: Long,
        var status: Int? = null,
        var failure: String? = null,
        var finishedAt: Long? = null,
    )

    // endregion

    companion object {
        const val MAX_CONTENT_BYTES = 5L * 1024L * 1024L
        const val MAX_SCREENSHOT_HEIGHT = 32_768
        const val MAX_SCREENSHOT_PIXELS = 64_000_000L
        const val MAX_SCREENSHOT_BYTES = 64L * 1024L * 1024L
        const val MAX_PDF_BYTES = 64L * 1024L * 1024L
        const val MAX_ACTION_TIMEOUT_MS = 120_000L
        const val IDLE_TIMEOUT_MS = 15L * 60_000L
        private const val MAX_LOG_ENTRIES = 300

        internal fun canonicalRoot(raw: String?): String? {
            val value = raw?.takeIf { it.isNotBlank() } ?: return null
            return runCatching { File(value).canonicalPath }.getOrNull() ?: value
        }

        private const val INTERACTIVE_JS = """
            () => {
              try {
                const sel = 'a[href],button,input,select,textarea,[role=button],[role=link],[role=checkbox],[role=radio],[role=tab],[role=menuitem],[contenteditable=true],[onclick]';
                const els = Array.from(document.querySelectorAll(sel));
                const out = [];
                function cssPath(el) {
                  if (el.id) {
                    try { return '#' + CSS.escape(el.id); } catch (e) { return '#' + el.id; }
                  }
                  const parts = [];
                  let n = el;
                  while (n && n.nodeType === 1 && n !== document.documentElement) {
                    let part = n.tagName.toLowerCase();
                    const nm = n.getAttribute('name');
                    if (nm) part += '[name="' + String(nm).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]';
                    if (n.parentElement) {
                      const sibs = Array.from(n.parentElement.children).filter(x => x.tagName === n.tagName);
                      if (sibs.length > 1) part += ':nth-of-type(' + (sibs.indexOf(n) + 1) + ')';
                    }
                    parts.unshift(part);
                    if (n === document.body) break;
                    n = n.parentElement;
                  }
                  return parts.join(' > ');
                }
                for (const el of els) {
                  const r = el.getBoundingClientRect();
                  if (r.width <= 0 || r.height <= 0) continue;
                  if (out.length >= 150) break;
                  const rawText = el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('placeholder') || '';
                  out.push({
                    tag: el.tagName.toLowerCase(),
                    type: el.getAttribute('type') || '',
                    text: String(rawText).trim().replace(/\s+/g, ' ').slice(0, 120),
                    id: el.id || '',
                    name: el.getAttribute('name') || '',
                    href: el.tagName === 'A' ? (el.getAttribute('href') || '') : '',
                    selector: cssPath(el),
                    x: Math.round(r.left), y: Math.round(r.top),
                    w: Math.round(r.width), h: Math.round(r.height)
                  });
                }
                return JSON.stringify(out);
              } catch (e) {
                return '[]';
              }
            }
        """
    }
}
