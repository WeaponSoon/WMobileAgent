package com.wmobile.agent.network

enum class WebRenderMode { TEXT, HTML, SCREENSHOT }

data class WebRenderRequest(
    val url: String,
    val mode: WebRenderMode,
    val waitMillis: Int,
    val fullPage: Boolean,
    /**
     * 仅当允许打开当前工作区内的 file:// 文件时设置，值为工作区根目录的规范绝对路径。
     * 为 null 时继续禁止所有 file:// 主文档与子资源。
     */
    val allowedFileRoot: String? = null,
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
