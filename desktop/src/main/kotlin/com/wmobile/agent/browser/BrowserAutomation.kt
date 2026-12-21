package com.wmobile.agent.browser

sealed interface BrowserAction {
    data class Open(
        val url: String,
        val waitUntil: String? = null,
        val waitForSelector: String? = null,
        val waitMillis: Int = 500,
        val viewportWidth: Int? = null,
        val viewportHeight: Int? = null,
        val deviceScaleFactor: Double? = null,
        val userAgent: String? = null,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Snapshot(
        val includeText: Boolean = true,
        val includeInteractive: Boolean = true,
        val includeAria: Boolean = false,
        val maxChars: Int = 20_000,
        val selector: String? = null,
    ) : BrowserAction

    data class Screenshot(
        val fullPage: Boolean = false,
        val selector: String? = null,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Pdf(
        val printBackground: Boolean = true,
        val format: String? = null,
        val landscape: Boolean = false,
    ) : BrowserAction

    data class Eval(
        val expression: String,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Click(
        val selector: String,
        val button: String? = null,
        val clickCount: Int = 1,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Fill(
        val selector: String,
        val value: String,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class TypeText(
        val selector: String?,
        val text: String,
        val delayMillis: Int = 0,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Press(
        val selector: String?,
        val key: String,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class SelectOption(
        val selector: String,
        val values: List<String>,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Hover(
        val selector: String,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data class Scroll(
        val selector: String?,
        val deltaX: Double = 0.0,
        val deltaY: Double = 0.0,
    ) : BrowserAction

    data class Wait(
        val selector: String?,
        val millis: Int? = null,
        val state: String? = null,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data object Back : BrowserAction
    data object Forward : BrowserAction
    data object Reload : BrowserAction

    data class Cookies(val urls: List<String> = emptyList()) : BrowserAction

    data class Storage(val kind: String) : BrowserAction

    data class ConsoleLogs(val clear: Boolean = false) : BrowserAction

    data class NetworkLogs(val clear: Boolean = false) : BrowserAction

    data class SetViewport(val width: Int, val height: Int) : BrowserAction

    data class Upload(
        val selector: String,
        val paths: List<String>,
        val timeoutMillis: Long = 30_000,
    ) : BrowserAction

    data object Close : BrowserAction
}

data class BrowserActionRequest(
    val sessionId: String,
    val workspaceRoot: String,
    val action: BrowserAction,
)

sealed interface BrowserActionOutcome {
    data class Text(val content: String) : BrowserActionOutcome

    data class Screenshot(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val finalUrl: String,
        val fullPageTruncated: Boolean,
        val requestedHeight: Int,
        val maxAllowedHeight: Int,
    ) : BrowserActionOutcome

    data class Pdf(
        val bytes: ByteArray,
        val finalUrl: String,
    ) : BrowserActionOutcome

    data class Failure(val message: String) : BrowserActionOutcome
}

interface BrowserAutomation {
    suspend fun execute(request: BrowserActionRequest): BrowserActionOutcome

    suspend fun closeSession(sessionId: String)

    suspend fun shutdown()
}

data class BrowserDefaults(
    val width: Int = 1280,
    val height: Int = 800,
    val deviceScaleFactor: Double = 1.0,
)

class BrowserUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)
