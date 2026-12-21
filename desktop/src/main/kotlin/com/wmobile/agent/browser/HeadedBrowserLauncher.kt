package com.wmobile.agent.browser

import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.WaitUntilState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

/**
 * 手动 H5 调试窗口：使用 Playwright Chromium 的有界面模式 + 持久 Profile，
 * 自动打开开发者工具，支持真实 GPU/WebGL/WebGPU、音频、全屏、触摸板缩放等桌面浏览器能力。
 */
class HeadedBrowserLauncher(
    private val profileDir: Path,
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wmobile-headed-browser").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    // 只在 dispatcher 线程访问
    private var playwright: Playwright? = null
    private var context: BrowserContext? = null
    private var page: Page? = null

    @Volatile
    private var openFlag: Boolean = false

    val isOpen: Boolean get() = openFlag

    suspend fun open(url: String): Result<Unit> = withContext(dispatcher) {
        openOnThread(url)
    }

    /** 复用已打开的调试窗口导航到新 URL（窗口已被手动关闭时会重新打开）。 */
    suspend fun navigate(url: String): Result<Unit> = withContext(dispatcher) {
        val ctx = context
        val existing = page
        if (ctx != null && existing != null && !existing.isClosed() && openFlag) {
            try {
                existing.navigate(
                    url,
                    Page.NavigateOptions().setWaitUntil(WaitUntilState.LOAD).setTimeout(30_000.0),
                )
                return@withContext Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 窗口状态异常时重新启动
            }
        }
        openFlag = false
        openOnThread(url)
    }

    private fun openOnThread(url: String): Result<Unit> {
        return try {
            closeOnThread()
            val pw = playwright ?: Playwright.create(
                Playwright.CreateOptions().setEnv(mapOf("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" to "1")),
            ).also { playwright = it }
            Files.createDirectories(profileDir)
            val options = BrowserType.LaunchPersistentContextOptions()
                .setHeadless(false)
                .setArgs(listOf("--auto-open-devtools-for-tabs"))
                .setLocale("zh-CN")
                .setIgnoreHTTPSErrors(false)
            val ctx = try {
                pw.chromium().launchPersistentContext(profileDir, options)
            } catch (t: Throwable) {
                val message = t.message.orEmpty()
                if (message.contains("Executable doesn't exist", ignoreCase = true) ||
                    message.contains("executable", ignoreCase = true)
                ) {
                    return Result.failure(
                        IllegalStateException(
                            "未找到可用的 Chromium 浏览器，请先在“设置 → 网页与浏览器”安装 Chromium。\n" +
                                message.lineSequence().firstOrNull().orEmpty(),
                        ),
                    )
                }
                throw t
            }
            try {
                val target = ctx.pages().firstOrNull() ?: ctx.newPage()
                target.navigate(
                    url,
                    Page.NavigateOptions()
                        .setWaitUntil(WaitUntilState.LOAD)
                        .setTimeout(30_000.0),
                )
                context = ctx
                page = target
                openFlag = true
                // 多标签页打开时保持检查；窗口全部关闭时 Playwright 会断开该 context
                ctx.onClose { openFlag = false }
                Result.success(Unit)
            } catch (t: Throwable) {
                runCatching { ctx.close() }
                Result.failure(
                    IllegalStateException(
                        "打开调试浏览器失败：${t.message?.lineSequence()?.firstOrNull() ?: t.javaClass.simpleName}",
                        t,
                    ),
                )
            }
        } catch (t: Throwable) {
            return Result.failure(
                IllegalStateException(
                    "启动调试浏览器失败：${t.message?.lineSequence()?.firstOrNull() ?: t.javaClass.simpleName}",
                    t,
                ),
            )
        }
    }

    suspend fun closeWindow(): Unit = withContext(dispatcher) {
        closeOnThread()
    }

    private fun closeOnThread() {
        val ctx = context
        context = null
        page = null
        openFlag = false
        if (ctx != null) runCatching { ctx.close() }
    }

    override fun close() {
        try {
            executor.execute { closeOnThread() }
        } catch (_: Throwable) {
        }
        runCatching { executor.shutdown() }
    }

    suspend fun shutdown() = withContext(dispatcher) {
        closeOnThread()
        runCatching { playwright?.close() }
        playwright = null
    }
}
