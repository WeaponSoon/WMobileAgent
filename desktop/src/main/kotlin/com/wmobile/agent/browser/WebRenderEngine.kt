package com.wmobile.agent.browser

enum class WebRenderMode { TEXT, HTML, SCREENSHOT }

data class WebRenderRequest(
    val url: String,
    val mode: WebRenderMode,
    val waitMillis: Int = 500,
    val fullPage: Boolean = false,
    /** 仅当允许打开当前工作区内的 file:// 文件时设置，值为工作区根目录的规范绝对路径。 */
    val allowedFileRoot: String? = null,
    val waitForSelector: String? = null,
    /** 可选 CSS 选择器：文本/HTML 只提取该元素，截图只截取该元素。 */
    val selector: String? = null,
    val viewportWidth: Int = 1280,
    val viewportHeight: Int = 800,
    val deviceScaleFactor: Double = 1.0,
    val timeoutMillis: Long = 30_000,
    val userAgent: String? = null,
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

interface WebRenderEngine {
    suspend fun render(request: WebRenderRequest): WebRenderResult
}

data class BrowserEngineStatus(
    val available: Boolean,
    val executablePath: String? = null,
    val version: String? = null,
    val message: String? = null,
)

interface BrowserDiagnostics {
    suspend fun status(): BrowserEngineStatus
    /** 返回 Playwright 期望的浏览器可执行文件路径（可能尚未安装）。 */
    suspend fun expectedExecutablePath(): String?
    suspend fun closeAllSessions()
}
