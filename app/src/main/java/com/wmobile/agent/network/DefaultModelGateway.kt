package com.wmobile.agent.network

import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.tools.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

class ModelGatewayException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DefaultModelGateway(
    private val client: OkHttpClient = defaultClient(),
) : ModelGateway {

    override suspend fun listModels(provider: ProviderConfig): List<DiscoveredModel> {
        val url = provider.modelsUrl.ifBlank { provider.baseUrl.trimEnd('/') + "/models" }
        val request = try {
            val builder = Request.Builder().url(url).get()
            applyHeaders(builder, provider, sessionId = "")
            builder.build()
        } catch (t: Throwable) {
            throw ModelGatewayException("模型列表地址无效：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}", t)
        }

        val response = try {
            client.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw ModelGatewayException(
                "无法连接模型服务获取模型列表：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}",
                t,
            )
        }

        val code = response.code
        val bodyText = try {
            withContext(Dispatchers.IO) { response.body?.string().orEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw ModelGatewayException(
                "读取模型列表响应失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}",
                t,
            )
        } finally {
            response.close()
        }

        if (code !in 200..299) {
            throw ModelGatewayException("获取模型列表失败（HTTP $code）：${extractServiceError(bodyText, provider.apiKey)}")
        }

        val root = try {
            json.parseToJsonElement(bodyText)
        } catch (t: Throwable) {
            throw ModelGatewayException(
                "解析模型列表失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}",
                t,
            )
        }
        return try {
            parseModels(root)
        } catch (t: Throwable) {
            throw ModelGatewayException(
                "解析模型列表失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}",
                t,
            )
        }
    }

    override fun streamChat(
        provider: ProviderConfig,
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        sessionId: String,
        reasoningLevel: String?,
    ): Flow<ChatEvent> = callbackFlow {
        val request = try {
            buildChatRequest(provider, model, messages, tools, sessionId, reasoningLevel)
        } catch (t: Throwable) {
            close(ModelGatewayException("构建模型请求失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}", t))
            return@callbackFlow
        }

        var finishedEmitted = false

        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) = Unit

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                try {
                    val parsed = parseSseData(provider.protocol, data, provider.apiKey)
                    parsed.events.forEach { event ->
                        if (event is ChatEvent.Finished) finishedEmitted = true
                        trySend(event)
                    }
                    if (parsed.done) {
                        if (!finishedEmitted) {
                            trySend(ChatEvent.Finished())
                            finishedEmitted = true
                        }
                        close()
                    }
                } catch (t: Throwable) {
                    val message = when (t) {
                        is ModelGatewayException -> t.message ?: "模型服务返回错误"
                        else -> "解析模型流式响应失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}"
                    }
                    close(ModelGatewayException(message, t))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                if (!finishedEmitted) {
                    trySend(ChatEvent.Finished())
                    finishedEmitted = true
                }
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                close(buildStreamFailure(provider, t, response))
            }
        }

        val source = EventSources.createFactory(client).newEventSource(request, listener)
        awaitClose { source.cancel() }
    }.buffer(Channel.UNLIMITED)

    private fun buildChatRequest(
        provider: ProviderConfig,
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        sessionId: String,
        reasoningLevel: String?,
    ): Request {
        val baseUrl = provider.baseUrl.trimEnd('/')
        val path = when (provider.protocol) {
            ApiProtocol.OPENAI -> "/chat/completions"
            ApiProtocol.ANTHROPIC -> "/messages"
        }
        val bodyJson = when (provider.protocol) {
            ApiProtocol.OPENAI -> buildOpenAiBody(model, messages, tools, reasoningLevel)
            ApiProtocol.ANTHROPIC -> buildAnthropicBody(model, messages, tools)
        }
        val requestBuilder = Request.Builder()
            .url(baseUrl + path)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
        applyHeaders(requestBuilder, provider, sessionId)
        return requestBuilder.build()
    }

    private fun applyHeaders(builder: Request.Builder, provider: ProviderConfig, sessionId: String) {
        builder.header("User-Agent", provider.userAgent.ifBlank { "WMobileAgent/1.0" })
        if (provider.protocol == ApiProtocol.ANTHROPIC) {
            if (provider.apiKey.isNotBlank()) {
                builder.header("x-api-key", provider.apiKey)
            }
            builder.header("anthropic-version", "2023-06-01")
        } else {
            if (provider.apiKey.isNotBlank()) {
                builder.header("Authorization", "Bearer ${provider.apiKey}")
            }
        }
        provider.headers.forEach { (rawName, rawValue) ->
            val name = replaceSessionPlaceholders(rawName, sessionId).trim()
            val value = replaceSessionPlaceholders(rawValue, sessionId)
            if (name.isNotEmpty() && value.isNotEmpty()) {
                builder.header(name, value)
            }
        }
    }

    private fun replaceSessionPlaceholders(value: String, sessionId: String): String =
        value
            .replace(ProviderTemplates.SESSION_ID_PLACEHOLDER, sessionId)
            .replace("\${session_id}", sessionId)

    private fun buildOpenAiBody(
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        reasoningLevel: String?,
    ): String {
        val sanitized = sanitizeToolSequence(messages)
        return buildJsonObject {
            put("model", model.remoteId)
            put("stream", true)
            put("max_tokens", model.maxOutputTokens.coerceAtLeast(1))
            put("messages", buildJsonArray {
                sanitized.forEach { message ->
                    when (message.role) {
                        MessageRole.SYSTEM, MessageRole.SUMMARY -> add(buildJsonObject {
                            put("role", "system")
                            put("content", message.content)
                        })
                        MessageRole.USER -> add(buildOpenAiUserMessage(message, model.supportsImages))
                        MessageRole.ASSISTANT -> add(buildOpenAiAssistantMessage(message))
                        MessageRole.TOOL -> add(buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", message.toolCallId.orEmpty())
                            put("content", message.content)
                        })
                    }
                }
            })
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parameters)
                            })
                        })
                    }
                })
            }
            if (!reasoningLevel.isNullOrBlank()) {
                put("reasoning_effort", reasoningLevel)
            }
        }.toString()
    }

    private fun buildOpenAiUserMessage(message: ApiMessage, supportsImages: Boolean): JsonObject {
        val prepared = prepareUserContent(message, supportsImages)
        return buildJsonObject {
            put("role", "user")
            if (prepared.images.isEmpty()) {
                put("content", prepared.text)
            } else {
                put("content", buildJsonArray {
                    if (prepared.text.isNotEmpty()) {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", prepared.text)
                        })
                    }
                    prepared.images.forEach { image ->
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject {
                                put("url", "data:${image.mediaType};base64,${image.base64}")
                            })
                        })
                    }
                })
            }
        }
    }

    private fun buildOpenAiAssistantMessage(message: ApiMessage): JsonObject = buildJsonObject {
        put("role", "assistant")
        if (message.toolCalls.isEmpty()) {
            put("content", message.content)
        } else {
            if (message.content.isNotEmpty()) {
                put("content", message.content)
            } else {
                put("content", JsonNull)
            }
            put("tool_calls", buildJsonArray {
                message.toolCalls.forEach { call ->
                    add(buildJsonObject {
                        put("id", call.id)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", call.name)
                            put("arguments", call.argumentsJson)
                        })
                    })
                }
            })
        }
    }

    private fun buildAnthropicBody(
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
    ): String {
        val sanitized = sanitizeToolSequence(messages)
        val systemTexts = mutableListOf<String>()
        val apiMessages = buildJsonArray {
            sanitized.forEach { message ->
                when (message.role) {
                    MessageRole.SYSTEM, MessageRole.SUMMARY -> {
                        if (message.content.isNotBlank()) systemTexts.add(message.content)
                    }
                    MessageRole.USER -> add(buildAnthropicUserMessage(message, model.supportsImages))
                    MessageRole.ASSISTANT -> add(buildAnthropicAssistantMessage(message))
                    MessageRole.TOOL -> add(buildAnthropicToolResultMessage(message))
                }
            }
        }
        return buildJsonObject {
            put("model", model.remoteId)
            put("max_tokens", model.maxOutputTokens.coerceAtLeast(1))
            put("stream", true)
            if (systemTexts.isNotEmpty()) {
                put("system", systemTexts.joinToString("\n\n"))
            }
            put("messages", apiMessages)
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.parameters)
                        })
                    }
                })
            }
        }.toString()
    }

    private fun buildAnthropicUserMessage(message: ApiMessage, supportsImages: Boolean): JsonObject {
        val prepared = prepareUserContent(message, supportsImages)
        return buildJsonObject {
            put("role", "user")
            if (prepared.images.isEmpty()) {
                put("content", prepared.text)
            } else {
                put("content", buildJsonArray {
                    if (prepared.text.isNotEmpty()) {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", prepared.text)
                        })
                    }
                    prepared.images.forEach { image ->
                        add(buildJsonObject {
                            put("type", "image")
                            put("source", buildJsonObject {
                                put("type", "base64")
                                put("media_type", image.mediaType)
                                put("data", image.base64)
                            })
                        })
                    }
                })
            }
        }
    }

    private fun buildAnthropicAssistantMessage(message: ApiMessage): JsonObject = buildJsonObject {
        put("role", "assistant")
        if (message.toolCalls.isEmpty()) {
            put("content", message.content)
        } else {
            put("content", buildJsonArray {
                if (message.content.isNotEmpty()) {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", message.content)
                    })
                }
                message.toolCalls.forEach { call ->
                    add(buildJsonObject {
                        put("type", "tool_use")
                        put("id", call.id)
                        put("name", call.name)
                        put("input", parseToolArguments(call.argumentsJson))
                    })
                }
            })
        }
    }

    private fun buildAnthropicToolResultMessage(message: ApiMessage): JsonObject = buildJsonObject {
        put("role", "user")
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", message.toolCallId.orEmpty())
                put("content", message.content)
            })
        })
    }

    private fun parseToolArguments(argumentsJson: String): JsonObject {
        val trimmed = argumentsJson.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return try {
            json.parseToJsonElement(trimmed) as? JsonObject ?: JsonObject(emptyMap())
        } catch (t: Throwable) {
            JsonObject(emptyMap())
        }
    }

    private data class PreparedImage(val mediaType: String, val base64: String)

    private data class PreparedUserContent(val text: String, val images: List<PreparedImage>)

    private fun prepareUserContent(message: ApiMessage, supportsImages: Boolean): PreparedUserContent {
        val text = StringBuilder(message.content)
        val images = mutableListOf<PreparedImage>()

        fun appendText(part: String) {
            if (part.isBlank()) return
            if (text.isNotEmpty()) text.append('\n')
            text.append(part)
        }

        message.attachments.forEach { attachment ->
            when (attachment.kind) {
                AttachmentKind.IMAGE -> {
                    if (supportsImages) {
                        val image = readImage(attachment)
                        if (image != null) {
                            images.add(image)
                        } else {
                            appendText(attachment.path.ifBlank { attachment.displayName })
                        }
                    } else {
                        appendText(attachment.path.ifBlank { attachment.displayName })
                    }
                }
                AttachmentKind.TEXT_CONTENT -> {
                    val content = attachment.textContent
                    if (!content.isNullOrEmpty()) {
                        appendText(content)
                    } else {
                        appendText(attachment.path.ifBlank { attachment.displayName })
                    }
                }
                AttachmentKind.TEXT_PATH, AttachmentKind.OTHER_PATH -> {
                    appendText(attachment.path.ifBlank { attachment.displayName })
                }
            }
        }
        return PreparedUserContent(text.toString(), images)
    }

    private fun readImage(attachment: Attachment): PreparedImage? {
        val path = attachment.path
        if (path.isBlank()) return null
        return try {
            val file = File(path)
            if (!file.isFile || !file.canRead()) return null
            val bytes = file.readBytes()
            if (bytes.isEmpty()) return null
            val mime = attachment.mimeType.ifBlank { guessImageMime(file.name) }
            PreparedImage(mime, Base64.getEncoder().encodeToString(bytes))
        } catch (t: Throwable) {
            null
        }
    }

    private fun guessImageMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        else -> "image/png"
    }

    private fun sanitizeToolSequence(messages: List<ApiMessage>): List<ApiMessage> {
        val result = mutableListOf<ApiMessage>()
        var i = 0
        while (i < messages.size) {
            val message = messages[i]
            if (message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
                result.add(message)
                i++
                val expectedIds = message.toolCalls.map { it.id }.toSet()
                val seen = mutableSetOf<String>()
                while (i < messages.size && messages[i].role == MessageRole.TOOL) {
                    val toolMessage = messages[i]
                    val callId = toolMessage.toolCallId
                    if (callId != null && callId in expectedIds && seen.add(callId)) {
                        result.add(toolMessage)
                    } else {
                        result.add(orphanToolAsUserMessage(toolMessage))
                    }
                    i++
                }
                message.toolCalls.forEach { call ->
                    if (call.id !in seen) {
                        result.add(
                            ApiMessage(
                                role = MessageRole.TOOL,
                                content = "（工具调用尚未执行或已中断）",
                                toolCallId = call.id,
                                toolName = call.name,
                            ),
                        )
                    }
                }
            } else if (message.role == MessageRole.TOOL) {
                result.add(orphanToolAsUserMessage(message))
                i++
            } else {
                result.add(message)
                i++
            }
        }
        return result
    }

    private fun orphanToolAsUserMessage(message: ApiMessage): ApiMessage {
        val header = buildString {
            append("工具执行结果")
            message.toolName?.takeIf { it.isNotBlank() }?.let { append("（$it）") }
            message.toolCallId?.takeIf { it.isNotBlank() }?.let { append(" [$it]") }
            append("：\n")
        }
        return ApiMessage(
            role = MessageRole.USER,
            content = header + message.content,
        )
    }

    private data class ParsedSse(val events: List<ChatEvent>, val done: Boolean)

    private fun parseSseData(protocol: ApiProtocol, data: String, apiKey: String): ParsedSse {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return ParsedSse(emptyList(), false)
        if (trimmed == "[DONE]") return ParsedSse(emptyList(), true)

        val root = try {
            json.parseToJsonElement(trimmed)
        } catch (t: Throwable) {
            throw ModelGatewayException(
                "解析模型流式响应失败：${sanitize(t.message ?: t.javaClass.simpleName, apiKey)}",
                t,
            )
        }
        val obj = root as? JsonObject
            ?: return ParsedSse(emptyList(), false)

        return when (protocol) {
            ApiProtocol.OPENAI -> parseOpenAiChunk(obj, apiKey)
            ApiProtocol.ANTHROPIC -> parseAnthropicEvent(obj, apiKey)
        }
    }

    private fun parseOpenAiChunk(obj: JsonObject, apiKey: String): ParsedSse {
        obj["error"]?.let { error ->
            throw ModelGatewayException("模型服务返回错误：${extractErrorElement(error, apiKey)}")
        }
        val events = mutableListOf<ChatEvent>()
        val choices = obj["choices"] as? JsonArray
        if (choices != null) {
            choices.forEach { choiceEl ->
                val choice = choiceEl as? JsonObject ?: return@forEach
                val delta = choice["delta"] as? JsonObject ?: choice["message"] as? JsonObject
                if (delta != null) {
                    delta.str("content")?.takeIf { it.isNotEmpty() }?.let {
                        events.add(ChatEvent.TextDelta(it))
                    }
                    (delta.str("reasoning_content") ?: delta.str("reasoning"))
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { events.add(ChatEvent.ReasoningDelta(it)) }

                    val toolCalls = delta["tool_calls"] as? JsonArray
                    if (toolCalls != null) {
                        toolCalls.forEachIndexed { position, toolEl ->
                            val tool = toolEl as? JsonObject ?: return@forEachIndexed
                            val index = tool.int("index") ?: position
                            val function = tool["function"] as? JsonObject
                            events.add(
                                ChatEvent.ToolCallDelta(
                                    index = index,
                                    id = tool.str("id"),
                                    name = function?.str("name") ?: tool.str("name"),
                                    argumentsDelta = function?.str("arguments") ?: tool.str("arguments").orEmpty(),
                                ),
                            )
                        }
                    }
                }
                val finishReason = choice.str("finish_reason")
                if (!finishReason.isNullOrBlank()) {
                    events.add(ChatEvent.Finished(finishReason))
                }
            }
        }
        return ParsedSse(events, false)
    }

    private fun parseAnthropicEvent(obj: JsonObject, apiKey: String): ParsedSse {
        val type = obj.str("type")
        val events = mutableListOf<ChatEvent>()
        var done = false
        when (type) {
            "error" -> throw ModelGatewayException("模型服务返回错误：${extractErrorElement(obj["error"], apiKey)}")
            "content_block_start" -> {
                val index = obj.int("index") ?: 0
                val block = obj["content_block"] as? JsonObject
                if (block?.str("type") == "tool_use") {
                    val initialInput = block["input"] as? JsonObject
                    val initialArguments = initialInput?.takeIf { it.isNotEmpty() }?.toString().orEmpty()
                    events.add(
                        ChatEvent.ToolCallDelta(
                            index = index,
                            id = block.str("id"),
                            name = block.str("name"),
                            argumentsDelta = initialArguments,
                        ),
                    )
                }
            }
            "content_block_delta" -> {
                val index = obj.int("index") ?: 0
                val delta = obj["delta"] as? JsonObject
                when (delta?.str("type")) {
                    "text_delta" -> delta.str("text")?.takeIf { it.isNotEmpty() }?.let {
                        events.add(ChatEvent.TextDelta(it))
                    }
                    "thinking_delta" -> delta.str("thinking")?.takeIf { it.isNotEmpty() }?.let {
                        events.add(ChatEvent.ReasoningDelta(it))
                    }
                    "input_json_delta" -> {
                        val partial = delta.str("partial_json").orEmpty()
                        events.add(
                            ChatEvent.ToolCallDelta(
                                index = index,
                                argumentsDelta = partial,
                            ),
                        )
                    }
                    else -> {
                        delta?.str("text")?.takeIf { it.isNotEmpty() }?.let {
                            events.add(ChatEvent.TextDelta(it))
                        }
                    }
                }
            }
            "message_delta" -> {
                val stopReason = (obj["delta"] as? JsonObject)?.str("stop_reason")
                if (!stopReason.isNullOrBlank()) {
                    events.add(ChatEvent.Finished(stopReason))
                }
            }
            "message_stop" -> done = true
            else -> Unit
        }
        return ParsedSse(events, done)
    }

    private fun buildStreamFailure(provider: ProviderConfig, t: Throwable?, response: Response?): ModelGatewayException {
        if (response != null) {
            val code = response.code
            val body = runCatching { response.body?.string() }.getOrNull() ?: ""
            if (code !in 200..299) {
                return ModelGatewayException(
                    "模型服务返回错误（HTTP $code）：${extractServiceError(body, provider.apiKey)}",
                )
            }
            if (t != null) {
                return ModelGatewayException(
                    "模型流式响应中断：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}",
                    t,
                )
            }
            return ModelGatewayException("模型流式响应异常中断（HTTP $code）")
        }
        if (t != null) {
            return ModelGatewayException(
                "模型流式连接失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}",
                t,
            )
        }
        return ModelGatewayException("模型流式连接意外结束")
    }

    private fun extractServiceError(body: String, apiKey: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return "服务未返回错误详情"
        val extracted = try {
            val root = json.parseToJsonElement(trimmed)
            val obj = root as? JsonObject
            when (root) {
                is JsonObject -> {
                    val error = root["error"]
                    when (error) {
                        is JsonObject -> error.str("message") ?: error.str("type")
                        is JsonPrimitive -> if (error is JsonNull) null else error.content
                        else -> null
                    } ?: root.str("message")
                    ?: root.str("detail")
                    ?: root.str("error_description")
                    ?: root.str("error")
                    ?: obj?.toString()
                }
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
        val text = extracted?.takeIf { it.isNotBlank() } ?: trimmed
        return sanitize(text, apiKey).take(500)
    }

    private fun extractErrorElement(error: JsonElement?, apiKey: String): String {
        val text = when (error) {
            null -> "未知服务错误"
            is JsonObject -> error.str("message") ?: error.str("type") ?: error.toString()
            is JsonPrimitive -> if (error is JsonNull) "未知服务错误" else error.content
            else -> error.toString()
        }
        return sanitize(text, apiKey).take(500)
    }

    private fun sanitize(text: String, apiKey: String): String {
        if (apiKey.isBlank()) return text
        return text.replace(apiKey, "***")
    }

    private fun parseModels(root: JsonElement): List<DiscoveredModel> {
        val items: List<JsonElement> = when (root) {
            is JsonArray -> root.toList()
            is JsonObject -> {
                val container = root["data"] ?: root["models"] ?: root["result"]
                when (container) {
                    is JsonArray -> container.toList()
                    is JsonObject -> listOf(container)
                    else -> {
                        if (root.containsKey("id") || root.containsKey("name") || root.containsKey("model")) {
                            listOf(root)
                        } else {
                            root.entries.mapNotNull { (key, value) ->
                                val obj = value as? JsonObject ?: return@mapNotNull null
                                if (obj.containsKey("id") || obj.containsKey("name")) obj
                                else JsonObject(obj + ("id" to JsonPrimitive(key)))
                            }
                        }
                    }
                }
            }
            else -> emptyList()
        }
        return items.mapNotNull { parseModel(it) }
    }

    private fun parseModel(element: JsonElement): DiscoveredModel? {
        val obj = element as? JsonObject ?: return null
        val id = obj.str("id")
            ?: obj.str("model")
            ?: obj.str("slug")
            ?: obj.str("name")
            ?: return null
        val displayName = obj.str("display_name")
            ?: obj.str("displayName")
            ?: obj.str("name")
            ?: obj.str("title")
            ?: id
        val limit = obj["limit"] as? JsonObject
        val contextWindow = obj.int("context_window")
            ?: obj.int("contextWindow")
            ?: obj.int("context_length")
            ?: obj.int("max_context_length")
            ?: limit?.int("context")
            ?: 128000
        val maxOutput = obj.int("max_output")
            ?: obj.int("maxOutput")
            ?: obj.int("max_output_tokens")
            ?: obj.int("maxOutputTokens")
            ?: limit?.int("output")
            ?: 8192
        return DiscoveredModel(
            remoteId = id,
            displayName = displayName,
            contextWindow = contextWindow.coerceAtLeast(1),
            maxOutputTokens = maxOutput.coerceAtLeast(1),
            supportsImages = detectSupportsImages(obj),
            reasoningLevels = detectReasoningLevels(obj),
        )
    }

    private fun detectSupportsImages(obj: JsonObject): Boolean {
        if (containsImageModality(obj["modalities"])) return true
        if (containsImageModality(obj["input_modalities"])) return true
        if (containsImageModality(obj["inputModalities"])) return true
        for (key in listOf("supports_images", "supportsImages", "vision", "supports_vision", "supportsVision", "image_input")) {
            val primitive = obj[key] as? JsonPrimitive ?: continue
            if (primitive !is JsonNull && primitive.content.equals("true", ignoreCase = true)) return true
        }
        val capabilities = obj["capabilities"] as? JsonObject
        if (capabilities != null) {
            for (key in listOf("vision", "images", "image", "image_input", "supports_images")) {
                val primitive = capabilities[key] as? JsonPrimitive ?: continue
                if (primitive !is JsonNull && primitive.content.equals("true", ignoreCase = true)) return true
            }
        }
        val architecture = obj["architecture"] as? JsonObject
        if (architecture != null && containsImageModality(architecture["input_modalities"])) return true
        return false
    }

    private fun containsImageModality(element: JsonElement?): Boolean = when (element) {
        null -> false
        is JsonArray -> element.any { item ->
            val primitive = item as? JsonPrimitive
            primitive != null && primitive !is JsonNull &&
                (primitive.content.lowercase().contains("image") || primitive.content.lowercase().contains("vision"))
        }
        is JsonObject -> {
            val input = element["input"] ?: element["inputs"]
            if (input != null && input !is JsonPrimitive) {
                containsImageModality(input)
            } else {
                element.values.any { value ->
                    when (value) {
                        is JsonPrimitive -> value !is JsonNull &&
                            (value.content.equals("true", ignoreCase = true) ||
                                value.content.lowercase().contains("image") ||
                                value.content.lowercase().contains("vision"))
                        else -> containsImageModality(value)
                    }
                }
            }
        }
        is JsonPrimitive -> element !is JsonNull && element.content.lowercase().let {
            it.contains("image") || it.contains("vision") || it.equals("true", ignoreCase = true)
        }
    }

    private fun detectReasoningLevels(obj: JsonObject): List<String> {
        fun parseLevels(element: JsonElement?): List<String> = when (element) {
            is JsonArray -> element.mapNotNull { item ->
                val primitive = item as? JsonPrimitive
                if (primitive == null || primitive is JsonNull) null
                else primitive.content.trim().takeIf { it.isNotEmpty() }
            }
            is JsonPrimitive -> if (element is JsonNull) emptyList()
            else element.content.trim().takeIf { it.isNotEmpty() }?.let { listOf(it) } ?: emptyList()
            is JsonObject -> parseLevels(element["levels"] ?: element["efforts"] ?: element["values"])
            else -> emptyList()
        }

        val direct = parseLevels(
            obj["reasoning_levels"]
                ?: obj["reasoningLevels"]
                ?: obj["reasoning_efforts"]
                ?: obj["reasoningEfforts"]
                ?: obj["reasoning_effort"],
        )
        if (direct.isNotEmpty()) return direct.distinct()

        val capabilitiesReasoning = (obj["capabilities"] as? JsonObject)?.get("reasoning")
        return when (val reasoning = obj["reasoning"] ?: capabilitiesReasoning) {
            null -> emptyList()
            is JsonObject -> {
                val levels = parseLevels(
                    reasoning["levels"] ?: reasoning["effort"] ?: reasoning["efforts"] ?: reasoning["values"],
                )
                if (levels.isNotEmpty()) {
                    levels.distinct()
                } else {
                    val enabled = (reasoning["enabled"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                    val supported = (reasoning["supported"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                    if (enabled.equals("true", ignoreCase = true) || supported.equals("true", ignoreCase = true)) {
                        DEFAULT_REASONING_LEVELS
                    } else {
                        emptyList()
                    }
                }
            }
            is JsonPrimitive -> {
                if (reasoning is JsonNull) {
                    emptyList()
                } else {
                    val content = reasoning.content.trim()
                    when {
                        content.equals("true", ignoreCase = true) -> DEFAULT_REASONING_LEVELS
                        content.equals("false", ignoreCase = true) || content.isEmpty() -> emptyList()
                        else -> listOf(content)
                    }
                }
            }
            is JsonArray -> parseLevels(reasoning).distinct()
            else -> emptyList()
        }
    }

    private fun JsonObject.str(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.content
    }

    private fun JsonObject.int(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        val content = primitive.content.trim()
        return content.toIntOrNull() ?: content.toDoubleOrNull()?.let { ceil(it).toInt() }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) {
                    continuation.resume(response)
                } else {
                    response.close()
                }
            }
        })
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val DEFAULT_REASONING_LEVELS = listOf("low", "medium", "high")
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .build()
    }
}
