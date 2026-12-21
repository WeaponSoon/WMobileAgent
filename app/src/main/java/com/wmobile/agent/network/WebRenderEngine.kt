package com.wmobile.agent.network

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

interface WebRenderEngine {
    suspend fun render(request: WebRenderRequest): WebRenderResult
}
