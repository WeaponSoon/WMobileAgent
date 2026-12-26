package com.wmobile.agent.network

import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.EndpointSecurityPolicy
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.remote.ModelRelayConfig
import com.wmobile.agent.remote.ModelRelayE2E
import com.wmobile.agent.remote.ModelRelayException
import com.wmobile.agent.remote.ModelRelaySseParser
import com.wmobile.agent.remote.ModelRelayTransport
import com.wmobile.agent.tools.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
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
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

class ModelGatewayException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DefaultModelGateway(
    private val client: OkHttpClient = defaultClient(),
    private val relayTransport: ModelRelayTransport = ModelRelayTransport(client),
) : ModelGateway {
    private val imageOptimizer = ImagePayloadOptimizer()

    override suspend fun listModels(provider: ProviderConfig): List<DiscoveredModel> {
        if (provider.e2eRelayEnabled) return listModelsViaRelay(provider)
        val url = provider.modelsUrl.ifBlank { provider.baseUrl.trimEnd('/') + "/models" }
        EndpointSecurityPolicy.validateProviderEndpoint(url, provider.allowCleartext)?.let { error ->
            throw ModelGatewayException(error)
        }
        val effectiveClient = clientFor(provider, url)
        val request = try {
            val builder = Request.Builder().url(url).get()
            applyHeaders(builder, provider, sessionId = "")
            builder.build()
        } catch (t: Throwable) {
            throw ModelGatewayException("模型列表地址无效：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}", t)
        }

        val response = try {
            effectiveClient.newCall(request).await()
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
    ): Flow<ChatEvent> {
        if (provider.e2eRelayEnabled) {
            return streamChatViaRelay(provider, model, messages, tools, sessionId, reasoningLevel)
        }
        return callbackFlow {
        EndpointSecurityPolicy.validateProviderEndpoint(provider.baseUrl, provider.allowCleartext)?.let { error ->
            close(ModelGatewayException(error))
            return@callbackFlow
        }
        val effectiveClient = clientFor(provider, provider.baseUrl)
        val request = try {
            buildChatRequest(provider, model, messages, tools, sessionId, reasoningLevel)
        } catch (t: Throwable) {
            close(ModelGatewayException("构建模型请求失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}", t))
            return@callbackFlow
        }

        var finishedEmitted = false
        val anthropicState = AnthropicStreamState()
        val openAiState = if (provider.protocol == ApiProtocol.OPENAI) {
            OpenAiStreamState(provider.id, model.remoteId)
        } else {
            null
        }

        fun emit(event: ChatEvent) {
            if (event is ChatEvent.Finished) finishedEmitted = true
            trySend(event)
        }

        fun emitOpenAiProviderContentOnce() {
            openAiState?.finalizeProviderContent()?.let { emit(ChatEvent.ProviderContent(it)) }
        }

        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) = Unit

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                try {
                    val parsed = parseSseData(provider.protocol, data, provider.apiKey, anthropicState, openAiState)
                    parsed.events.forEach { emit(it) }
                    if (parsed.done) {
                        if (!finishedEmitted) {
                            trySend(ChatEvent.Finished())
                            finishedEmitted = true
                        }
                        close()
                    }
                } catch (t: Throwable) {
                    emitOpenAiProviderContentOnce()
                    val message = when (t) {
                        is ModelGatewayException -> t.message ?: "模型服务返回错误"
                        else -> "解析模型流式响应失败：${sanitize(t.message ?: t.javaClass.simpleName, provider.apiKey)}"
                    }
                    close(ModelGatewayException(message, t))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                if (provider.protocol == ApiProtocol.ANTHROPIC) {
                    anthropicState.finalizeEvents(::parseToolArguments).forEach { emit(it) }
                } else {
                    emitOpenAiProviderContentOnce()
                }
                if (!finishedEmitted) {
                    trySend(ChatEvent.Finished())
                    finishedEmitted = true
                }
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                emitOpenAiProviderContentOnce()
                close(buildStreamFailure(provider, t, response))
            }
        }

        val source = EventSources.createFactory(effectiveClient).newEventSource(request, listener)
        awaitClose { source.cancel() }
    }.buffer(Channel.UNLIMITED)
    }

    private suspend fun listModelsViaRelay(provider: ProviderConfig): List<DiscoveredModel> {
        ModelRelayConfig.validate(provider)?.let { error ->
            throw ModelGatewayException(error)
        }
        val response = try {
            val exchange = relayTransport.open(provider, "GET", "/models")
            try {
                exchange.collectResponse()
            } catch (t: Throwable) {
                exchange.cancel()
                throw t
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val message = if (t is ModelRelayException) {
                sanitizeRelayFailure(t, provider)
            } else {
                "无法连接模型服务获取模型列表：${sanitizeRelayFailure(t, provider)}"
            }
            throw ModelGatewayException(message, t)
        }
        val bodyText = response.bodyText()
        if (response.status !in 200..299) {
            throw ModelGatewayException(
                "获取模型列表失败（HTTP ${response.status}）：${
                    sanitizeForProvider(extractServiceError(bodyText, provider.apiKey), provider)
                }",
            )
        }
        val root = try {
            json.parseToJsonElement(bodyText)
        } catch (t: Throwable) {
            throw ModelGatewayException("解析模型列表失败：${sanitizeRelayFailure(t, provider)}", t)
        }
        return try {
            parseModels(root)
        } catch (t: Throwable) {
            throw ModelGatewayException("解析模型列表失败：${sanitizeRelayFailure(t, provider)}", t)
        }
    }

    private fun streamChatViaRelay(
        provider: ProviderConfig,
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        sessionId: String,
        reasoningLevel: String?,
    ): Flow<ChatEvent> = callbackFlow<ChatEvent> {
        ModelRelayConfig.validate(provider)?.let { error ->
            close(ModelGatewayException(error))
            return@callbackFlow
        }
        val bodyJson = try {
            buildOpenAiBody(provider, model, messages, tools, reasoningLevel)
        } catch (t: Throwable) {
            close(ModelGatewayException("构建模型请求失败：${sanitizeRelayFailure(t, provider)}", t))
            return@callbackFlow
        }
        val exchange = try {
            relayTransport.open(
                provider = provider,
                method = "POST",
                path = "/chat/completions",
                body = bodyJson.toByteArray(StandardCharsets.UTF_8),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val message = if (t is ModelRelayException) {
                sanitizeRelayFailure(t, provider)
            } else {
                "模型流式连接失败：${sanitizeRelayFailure(t, provider)}"
            }
            close(ModelGatewayException(message, t))
            return@callbackFlow
        }

        try {
        var finishedEmitted = false
        var normalDone = false
        var failedBeforeClose = false
        val anthropicState = AnthropicStreamState()
        val openAiState = OpenAiStreamState(provider.id, model.remoteId)

        fun emit(event: ChatEvent) {
            if (event is ChatEvent.Finished) finishedEmitted = true
            trySend(event)
        }

        fun emitOpenAiProviderContentOnce() {
            openAiState.finalizeProviderContent()?.let { emit(ChatEvent.ProviderContent(it)) }
        }

        val streamJob = launch {
            try {
                val head = exchange.awaitResponse()
                if (head.status !in 200..299) {
                    val bodyText = try {
                        String(exchange.collectBody(), StandardCharsets.UTF_8)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        ""
                    }
                    failedBeforeClose = true
                    emitOpenAiProviderContentOnce()
                    close(
                        ModelGatewayException(
                            "模型服务返回错误（HTTP ${head.status}）：${
                                sanitizeForProvider(extractServiceError(bodyText, provider.apiKey), provider)
                            }",
                        ),
                    )
                    return@launch
                }
                val parser = ModelRelaySseParser { data ->
                    if (normalDone || failedBeforeClose) return@ModelRelaySseParser
                    try {
                        val parsed = parseSseData(
                            ApiProtocol.OPENAI,
                            data,
                            provider.apiKey,
                            anthropicState,
                            openAiState,
                        )
                        parsed.events.forEach { emit(it) }
                        if (parsed.done) {
                            if (!finishedEmitted) {
                                trySend(ChatEvent.Finished())
                                finishedEmitted = true
                            }
                            normalDone = true
                        }
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        failedBeforeClose = true
                        emitOpenAiProviderContentOnce()
                        val message = when (t) {
                            is ModelGatewayException -> sanitizeForProvider(t.message ?: "模型服务返回错误", provider)
                            else -> "解析模型流式响应失败：${sanitizeRelayFailure(t, provider)}"
                        }
                        close(ModelGatewayException(message, t))
                    }
                }
                while (!normalDone && !failedBeforeClose) {
                    val chunk = exchange.readBodyChunk() ?: break
                    if (chunk.isNotEmpty()) parser.feed(chunk)
                }
                if (!normalDone && !failedBeforeClose) {
                    parser.finish()
                }
                if (failedBeforeClose) {
                    exchange.cancel()
                    return@launch
                }
                if (normalDone) {
                    exchange.release()
                    close()
                    return@launch
                }
                emitOpenAiProviderContentOnce()
                if (!finishedEmitted) {
                    trySend(ChatEvent.Finished())
                    finishedEmitted = true
                }
                close()
            } catch (e: CancellationException) {
                exchange.cancel()
                throw e
            } catch (t: Throwable) {
                emitOpenAiProviderContentOnce()
                val message = when (t) {
                    is ModelGatewayException -> sanitizeForProvider(t.message ?: "模型服务返回错误", provider)
                    is ModelRelayException -> sanitizeRelayFailure(t, provider)
                    else -> "模型流式连接失败：${sanitizeRelayFailure(t, provider)}"
                }
                failedBeforeClose = true
                close(ModelGatewayException(message, t))
                exchange.cancel()
            }
        }
        awaitClose {
            streamJob.cancel()
            exchange.cancel()
        }
        } catch (e: CancellationException) {
            exchange.cancel()
            throw e
        }
    }.buffer(Channel.UNLIMITED)

    private fun sanitizeForProvider(text: String, provider: ProviderConfig): String {
        var value = sanitize(text, provider.apiKey)
        val rawKey = provider.e2eRelayKey.trim()
        if (rawKey.isNotEmpty()) value = value.replace(rawKey, "***")
        val normalizedKey = ModelRelayE2E.normalizeKey(provider.e2eRelayKey)
        if (normalizedKey.isNotEmpty()) value = value.replace(normalizedKey, "***")
        return value
    }

    private fun sanitizeRelayFailure(t: Throwable, provider: ProviderConfig): String =
        sanitizeForProvider(t.message ?: t.javaClass.simpleName, provider).take(500)

    private fun clientFor(provider: ProviderConfig, url: String): OkHttpClient {
        val restrictDns = url.trim().startsWith("http://", ignoreCase = true)
        return client.withProviderEndpointPolicy(
            allowCleartext = provider.allowCleartext,
            restrictDns = restrictDns,
        )
    }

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
            ApiProtocol.OPENAI -> buildOpenAiBody(provider, model, messages, tools, reasoningLevel)
            ApiProtocol.ANTHROPIC -> buildAnthropicBody(model, messages, tools, reasoningLevel)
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
        provider: ProviderConfig,
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        reasoningLevel: String?,
    ): String {
        val sanitized = sanitizeToolSequence(messages)
        val preparedUserContent = prepareUserMessages(sanitized, model.supportsImages)
        val injectReasoningContent = ReasoningReplayPolicy.shouldReplayReasoningContent(
            provider = provider,
            model = model,
            toolsPresent = tools.isNotEmpty(),
        )
        return buildJsonObject {
            put("model", model.remoteId)
            put("stream", true)
            put("stream_options", buildJsonObject {
                put("include_usage", true)
            })
            put("max_tokens", model.maxOutputTokens.coerceAtLeast(1))
            put("messages", buildJsonArray {
                sanitized.forEachIndexed { index, message ->
                    when (message.role) {
                        MessageRole.SYSTEM -> add(buildJsonObject {
                            put("role", "system")
                            put("content", message.content)
                        })
                        MessageRole.SUMMARY, MessageRole.REMINDER -> add(buildJsonObject {
                            put("role", "user")
                            put("content", wrapSystemReminder(message.content))
                        })
                        MessageRole.USER -> add(
                            buildOpenAiUserMessage(preparedUserContent.getValue(index)),
                        )
                        MessageRole.ASSISTANT -> add(
                            buildOpenAiAssistantMessage(
                                message = message,
                                includeReasoningContent = injectReasoningContent,
                                rawFields = ReasoningReplayPolicy.replayableOpenAiFields(
                                    message.providerContentJson,
                                    provider,
                                    model,
                                ),
                            ),
                        )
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

    private fun buildOpenAiUserMessage(prepared: PreparedUserContent): JsonObject {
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

    private fun buildOpenAiAssistantMessage(
        message: ApiMessage,
        includeReasoningContent: Boolean,
        rawFields: JsonObject?,
    ): JsonObject = buildJsonObject {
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
        rawFields?.forEach { (key, value) ->
            if (ReasoningReplayPolicy.isSupportedOpenAiField(key)) {
                put(key, value)
            }
        }
        if (includeReasoningContent) {
            put("reasoning_content", message.reasoning)
        }
    }

    private fun wrapSystemReminder(content: String): String {
        val trimmed = content.trim()
        if (trimmed.startsWith("<system-reminder>") && trimmed.endsWith("</system-reminder>")) {
            return content
        }
        return "<system-reminder>$content</system-reminder>"
    }

    private fun buildAnthropicBody(
        model: ModelConfig,
        messages: List<ApiMessage>,
        tools: List<ToolDefinition>,
        reasoningLevel: String?,
    ): String {
        val sanitized = sanitizeToolSequence(messages)
        val preparedUserContent = prepareUserMessages(sanitized, model.supportsImages)
        val systemTexts = mutableListOf<String>()
        val apiMessages = buildJsonArray {
            sanitized.forEachIndexed { index, message ->
                when (message.role) {
                    MessageRole.SYSTEM -> {
                        if (message.content.isNotBlank()) systemTexts.add(message.content)
                    }
                    MessageRole.SUMMARY, MessageRole.REMINDER -> add(buildAnthropicDynamicContextMessage(message))
                    MessageRole.USER -> add(
                        buildAnthropicUserMessage(preparedUserContent.getValue(index)),
                    )
                    MessageRole.ASSISTANT -> add(buildAnthropicAssistantMessage(message))
                    MessageRole.TOOL -> add(buildAnthropicToolResultMessage(message))
                }
            }
        }
        val thinkingConfig = anthropicThinkingConfig(model, reasoningLevel)
        return buildJsonObject {
            put("model", model.remoteId)
            put("max_tokens", model.maxOutputTokens.coerceAtLeast(1))
            put("stream", true)
            put("cache_control", buildJsonObject {
                put("type", "ephemeral")
            })
            if (thinkingConfig != null) {
                put("thinking", thinkingConfig.thinking)
                thinkingConfig.effort?.let { effort ->
                    put("output_config", buildJsonObject {
                        put("effort", effort)
                    })
                }
            }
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

    private data class AnthropicThinkingConfig(
        val thinking: JsonObject,
        val effort: String? = null,
    )

    private fun anthropicThinkingConfig(model: ModelConfig, reasoningLevel: String?): AnthropicThinkingConfig? {
        val level = reasoningLevel?.trim()?.lowercase().orEmpty()
        if (level.isEmpty() || level in ANTHROPIC_DEFAULT_REASONING_LEVELS) return null
        val version = parseClaudeVersion(model.remoteId)
        val supportsAdaptive = version != null &&
            (version.first > 4 || (version.first == 4 && version.second >= 6))
        if (supportsAdaptive) {
            return AnthropicThinkingConfig(
                thinking = buildJsonObject {
                    put("type", "adaptive")
                },
                effort = anthropicEffort(level),
            )
        }
        val budget = anthropicThinkingBudget(model, level) ?: return null
        return AnthropicThinkingConfig(
            thinking = buildJsonObject {
                put("type", "enabled")
                put("budget_tokens", budget)
            },
        )
    }

    private fun anthropicEffort(level: String): String = when (level) {
        "minimal", "min", "low", "light" -> "low"
        "medium", "mid", "moderate" -> "medium"
        "high" -> "high"
        "xhigh", "extra-high", "extra_high", "very-high" -> "xhigh"
        "max", "maximum", "highest" -> "max"
        else -> if (level in ANTHROPIC_EFFORT_LEVELS) level else "medium"
    }

    private fun parseClaudeVersion(remoteId: String): Pair<Int, Int>? {
        val lower = remoteId.trim().lowercase()
        val claudeIndex = lower.lastIndexOf("claude")
        if (claudeIndex < 0) return null
        val normalized = lower.substring(claudeIndex)
            .replace('.', '-')
            .replace('_', '-')
            .replace(' ', '-')
        val modern = Regex("claude-(?:opus|sonnet|haiku|fable|mythos)-([0-9]{1,2})(?:-([0-9]{1,2}))?(?![0-9])")
            .find(normalized)
        if (modern != null) {
            val major = modern.groupValues[1].toIntOrNull() ?: return null
            val minor = modern.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            return major to minor
        }
        val legacy = Regex("claude-([0-9]{1,2})(?:-([0-9]{1,2}))?(?![0-9])")
            .find(normalized)
        if (legacy != null) {
            val major = legacy.groupValues[1].toIntOrNull() ?: return null
            val minor = legacy.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            return major to minor
        }
        return null
    }

    private fun anthropicThinkingBudget(model: ModelConfig, reasoningLevel: String?): Int? {
        val level = reasoningLevel?.trim()?.lowercase().orEmpty()
        if (level.isEmpty() || level in ANTHROPIC_DEFAULT_REASONING_LEVELS) return null
        val requested = when (level) {
            "minimal", "min", "low", "light" -> ANTHROPIC_MIN_THINKING_BUDGET
            "medium", "mid", "moderate" -> ANTHROPIC_MIN_THINKING_BUDGET * 4
            "high" -> ANTHROPIC_MIN_THINKING_BUDGET * 8
            "max", "maximum", "highest", "xhigh" -> Int.MAX_VALUE
            else -> ANTHROPIC_MIN_THINKING_BUDGET * 4
        }
        val upperBound = model.maxOutputTokens.coerceAtLeast(1) - 1
        if (upperBound < ANTHROPIC_MIN_THINKING_BUDGET) return null
        return requested.coerceIn(ANTHROPIC_MIN_THINKING_BUDGET, upperBound)
    }

    private fun buildAnthropicUserMessage(prepared: PreparedUserContent): JsonObject {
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

    private fun buildAnthropicDynamicContextMessage(message: ApiMessage): JsonObject = buildJsonObject {
        put("role", "user")
        put("content", wrapSystemReminder(message.content))
    }

    private fun buildAnthropicAssistantMessage(message: ApiMessage): JsonObject = buildJsonObject {
        put("role", "assistant")
        val providerContent = parseProviderContentArray(message.providerContentJson)
        when {
            providerContent != null -> put("content", providerContent)
            message.toolCalls.isEmpty() -> put("content", message.content)
            else -> put("content", buildJsonArray {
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

    private fun parseProviderContentArray(raw: String?): JsonArray? {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty()) return null
        return try {
            json.parseToJsonElement(trimmed) as? JsonArray
        } catch (t: Throwable) {
            null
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

    /**
     * 从最新消息向旧消息预占图片预算：优先发送最新图片，超出累计预算的旧图片退化为路径文本。
     */
    private fun prepareUserMessages(
        messages: List<ApiMessage>,
        supportsImages: Boolean,
    ): Map<Int, PreparedUserContent> {
        val budget = RequestImageBudget()
        val prepared = HashMap<Int, PreparedUserContent>()
        for (index in messages.indices.reversed()) {
            val message = messages[index]
            if (message.role != MessageRole.USER) continue
            prepared[index] = prepareUserContent(message, supportsImages, budget)
        }
        return prepared
    }

    private fun prepareUserContent(
        message: ApiMessage,
        supportsImages: Boolean,
        budget: RequestImageBudget? = null,
    ): PreparedUserContent {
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
                        val budgetExhausted = budget != null && budget.remaining <= 0
                        val image = if (budgetExhausted) null else readImage(attachment)
                        if (!budgetExhausted && image != null &&
                            (budget == null || budget.tryReserve(image.base64.length))
                        ) {
                            images.add(image)
                        } else {
                            val reason = if (budgetExhausted || image != null) {
                                "图片因单次请求大小限制未发送"
                            } else {
                                "图片无法读取或编码"
                            }
                            appendText("[$reason：${attachment.path.ifBlank { attachment.displayName }}]")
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
        val image = imageOptimizer.prepare(attachment) ?: return null
        return PreparedImage(image.mediaType, image.base64)
    }

    private fun sanitizeToolSequence(messages: List<ApiMessage>): List<ApiMessage> {
        val toolIndicesByCallId = HashMap<String, ArrayDeque<Int>>()
        messages.forEachIndexed { index, message ->
            if (message.role == MessageRole.TOOL) {
                val callId = message.toolCallId
                if (!callId.isNullOrBlank()) {
                    toolIndicesByCallId.getOrPut(callId) { ArrayDeque() }.addLast(index)
                }
            }
        }

        val assignedToolOwner = HashMap<Int, Int>()
        val matchedToolsByAssistant = HashMap<Int, List<ApiMessage>>()
        messages.forEachIndexed { index, message ->
            if (message.role != MessageRole.ASSISTANT || message.toolCalls.isEmpty()) return@forEachIndexed
            val matched = mutableListOf<Pair<Int, ApiMessage>>()
            message.toolCalls.forEach { call ->
                val toolIndex = toolIndicesByCallId[call.id]?.removeFirstOrNull() ?: return@forEach
                if (assignedToolOwner.put(toolIndex, index) == null) {
                    matched.add(toolIndex to messages[toolIndex])
                }
            }
            matchedToolsByAssistant[index] = matched.sortedBy { it.first }.map { it.second }
        }

        val result = mutableListOf<ApiMessage>()
        messages.forEachIndexed { index, message ->
            when {
                message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty() -> {
                    result.add(message)
                    val matched = matchedToolsByAssistant[index].orEmpty()
                    matched.forEach { result.add(it) }
                    val matchedIds = matched.mapNotNull { it.toolCallId }.toSet()
                    val emittedMissingIds = mutableSetOf<String>()
                    message.toolCalls.forEach { call ->
                        if (call.id !in matchedIds && emittedMissingIds.add(call.id)) {
                            result.add(
                                ApiMessage(
                                    role = MessageRole.TOOL,
                                    content = MISSING_TOOL_RESULT_TEXT,
                                    toolCallId = call.id,
                                    toolName = call.name,
                                ),
                            )
                        }
                    }
                }
                message.role == MessageRole.TOOL -> {
                    if (index !in assignedToolOwner) {
                        result.add(orphanToolAsUserMessage(message))
                    }
                }
                else -> result.add(message)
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

    private data class AnthropicBlockState(
        val type: String,
        val fields: LinkedHashMap<String, JsonElement>,
        val toolArguments: StringBuilder = StringBuilder(),
        val toolInitialInput: JsonObject? = null,
    )

    private inner class AnthropicStreamState {
        private val blocks = sortedMapOf<Int, AnthropicBlockState>()
        private var inputTokens = 0L
        private var outputTokens = 0L
        private var cacheHitTokens = 0L
        private var cacheWriteTokens = 0L
        private var usageSeen = false
        private var stopReason: String? = null
        private var finalized = false

        fun startBlock(index: Int, block: JsonObject) {
            val fields = LinkedHashMap<String, JsonElement>()
            block.entries.forEach { (key, value) -> fields[key] = value }
            val type = block.str("type") ?: "text"
            if (type == "tool_use") {
                val initialInput = block["input"] as? JsonObject
                fields["input"] = initialInput ?: JsonObject(emptyMap())
                blocks[index] = AnthropicBlockState(type, fields, toolInitialInput = initialInput)
            } else {
                blocks[index] = AnthropicBlockState(type, fields)
            }
        }

        fun applyDelta(index: Int, delta: JsonObject) {
            val block = blocks[index] ?: return
            when (delta.str("type")) {
                "text_delta" -> appendString(block, "text", delta.str("text").orEmpty())
                "thinking_delta" -> appendString(block, "thinking", delta.str("thinking").orEmpty())
                "signature_delta" -> appendString(block, "signature", delta.str("signature").orEmpty())
                "input_json_delta" -> block.toolArguments.append(delta.str("partial_json").orEmpty())
                else -> delta.str("text")?.let { appendString(block, "text", it) }
            }
        }

        private fun appendString(block: AnthropicBlockState, key: String, addition: String) {
            if (addition.isEmpty()) return
            val existing = (block.fields[key] as? JsonPrimitive)
                ?.takeUnless { it is JsonNull }
                ?.content
                .orEmpty()
            block.fields[key] = JsonPrimitive(existing + addition)
        }

        fun updateUsage(usage: JsonObject) {
            usageSeen = true
            usage.longField("input_tokens")?.let { inputTokens = it }
            usage.longField("output_tokens")?.let { outputTokens = it }
            usage.longField("cache_read_input_tokens")?.let { cacheHitTokens = it }
            usage.longField("cache_creation_input_tokens")?.let { cacheWriteTokens = it }
        }

        fun setStopReason(reason: String?) {
            if (!reason.isNullOrBlank()) stopReason = reason
        }

        fun finalizeEvents(parseArguments: (String) -> JsonObject): List<ChatEvent> {
            if (finalized) return emptyList()
            finalized = true
            val events = mutableListOf<ChatEvent>()
            if (usageSeen) {
                events.add(
                    ChatEvent.Usage(
                        TokenUsage(
                            inputTokens = inputTokens,
                            outputTokens = outputTokens,
                            cacheHitTokens = cacheHitTokens,
                            cacheWriteTokens = cacheWriteTokens,
                        ),
                    ),
                )
            }
            events.add(ChatEvent.ProviderContent(buildContentArray(parseArguments).toString()))
            events.add(ChatEvent.Finished(stopReason))
            return events
        }

        private fun buildContentArray(parseArguments: (String) -> JsonObject): JsonArray = buildJsonArray {
            blocks.forEach { (_, block) ->
                if (block.type == "tool_use") {
                    val accumulated = block.toolArguments.toString()
                    val input = if (accumulated.isNotBlank()) {
                        parseArguments(accumulated)
                    } else {
                        block.toolInitialInput ?: JsonObject(emptyMap())
                    }
                    block.fields["input"] = input
                }
                add(JsonObject(block.fields))
            }
        }

        private fun JsonObject.longField(key: String): Long? {
            val primitive = this[key] as? JsonPrimitive ?: return null
            if (primitive is JsonNull) return null
            val content = primitive.content.trim()
            return content.toLongOrNull() ?: content.toDoubleOrNull()?.toLong()
        }
    }

    private class OpenAiDetailEntry(val fields: LinkedHashMap<String, JsonElement>)

    private inner class OpenAiStreamState(
        private val providerId: String,
        private val modelId: String,
    ) {
        private val details = mutableListOf<OpenAiDetailEntry>()
        private val detailsById = HashMap<String, OpenAiDetailEntry>()
        private val detailsByIndex = HashMap<Int, OpenAiDetailEntry>()
        private val scalarFields = LinkedHashMap<String, JsonElement>()
        private var finalized = false

        fun consume(delta: JsonObject) {
            synchronized(this) {
                if (finalized) return
                delta["reasoning_details"]?.let { ingestReasoningDetails(it) }
                SCALAR_OPENAI_RAW_FIELDS.forEach { key ->
                    val element = delta[key] ?: return@forEach
                    if (element is JsonNull) return@forEach
                    val existing = scalarFields[key]
                    scalarFields[key] = when {
                        element is JsonPrimitive && existing is JsonPrimitive && existing !is JsonNull -> {
                            val merged = ReasoningReplayPolicy.mergeStreamString(existing.content, element.content)
                            JsonPrimitive(merged)
                        }
                        element is JsonArray && existing is JsonArray -> {
                            if (element == existing) existing else JsonArray(existing + element)
                        }
                        else -> element
                    }
                }
            }
        }

        private fun ingestReasoningDetails(element: JsonElement) {
            val items = when (element) {
                is JsonArray -> element
                is JsonObject -> listOf(element)
                else -> return
            }
            items.forEach { item ->
                val obj = item as? JsonObject ?: return@forEach
                val id = obj.str("id")?.trim()?.takeIf { it.isNotEmpty() }
                val index = obj.int("index")
                val type = obj.str("type")
                var entry: OpenAiDetailEntry? = id?.let { detailsById[it] }
                if (entry == null && index != null) entry = detailsByIndex[index]
                if (entry == null && id == null && index == null) {
                    entry = details.lastOrNull()?.takeIf { detail ->
                        if (type == null) {
                            true
                        } else {
                            val detailType = detail.fields["type"] as? JsonPrimitive
                            detailType != null && detailType !is JsonNull && detailType.content == type
                        }
                    }
                }
                if (entry == null) {
                    entry = OpenAiDetailEntry(LinkedHashMap())
                    details.add(entry)
                }
                if (id != null) detailsById[id] = entry
                if (index != null) detailsByIndex[index] = entry
                mergeDetail(entry, obj)
            }
        }

        private fun mergeDetail(entry: OpenAiDetailEntry, incoming: JsonObject) {
            incoming.forEach { (key, value) ->
                if (value is JsonNull) return@forEach
                val existing = entry.fields[key]
                when {
                    existing == null -> entry.fields[key] = value
                    key in NON_APPENDABLE_DETAIL_FIELDS -> {
                        if (existing is JsonPrimitive && existing !is JsonNull && existing.content.isEmpty()) {
                            entry.fields[key] = value
                        }
                    }
                    value is JsonPrimitive && existing is JsonPrimitive &&
                        existing !is JsonNull && value.isString && existing.isString -> {
                        val merged = ReasoningReplayPolicy.mergeStreamString(existing.content, value.content)
                        if (merged != existing.content) entry.fields[key] = JsonPrimitive(merged)
                    }
                    else -> entry.fields[key] = value
                }
            }
        }

        @Synchronized
        fun finalizeProviderContent(): String? {
            if (finalized) return null
            finalized = true
            val fields = LinkedHashMap<String, JsonElement>()
            if (details.isNotEmpty()) {
                fields["reasoning_details"] = JsonArray(details.map { JsonObject(it.fields) })
            }
            scalarFields.forEach { (key, value) ->
                fields[key] = value
            }
            if (fields.isEmpty()) return null
            return ReasoningReplayPolicy.encodeOpenAiRawPayload(
                providerId = providerId,
                model = modelId,
                fields = JsonObject(fields),
            )
        }
    }

    private fun parseSseData(
        protocol: ApiProtocol,
        data: String,
        apiKey: String,
        anthropicState: AnthropicStreamState,
        openAiState: OpenAiStreamState?,
    ): ParsedSse {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return ParsedSse(emptyList(), false)
        if (trimmed == "[DONE]") {
            val events = mutableListOf<ChatEvent>()
            if (protocol == ApiProtocol.ANTHROPIC) {
                events.addAll(anthropicState.finalizeEvents(::parseToolArguments))
            } else {
                openAiState?.finalizeProviderContent()?.let { events.add(ChatEvent.ProviderContent(it)) }
            }
            return ParsedSse(events, true)
        }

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
            ApiProtocol.OPENAI -> parseOpenAiChunk(obj, apiKey, openAiState)
            ApiProtocol.ANTHROPIC -> parseAnthropicEvent(obj, apiKey, anthropicState)
        }
    }

    private fun parseOpenAiChunk(
        obj: JsonObject,
        apiKey: String,
        openAiState: OpenAiStreamState?,
    ): ParsedSse {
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
                    openAiState?.consume(delta)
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
                    openAiState?.finalizeProviderContent()?.let {
                        events.add(ChatEvent.ProviderContent(it))
                    }
                    events.add(ChatEvent.Finished(finishReason))
                }
            }
        }
        val usage = obj["usage"] as? JsonObject
        if (usage != null) {
            parseOpenAiUsage(usage)?.let { events.add(ChatEvent.Usage(it)) }
        }
        return ParsedSse(events, false)
    }

    private fun parseOpenAiUsage(usage: JsonObject): TokenUsage? {
        if (usage.isEmpty()) return null
        val details = (usage["input_tokens_details"] as? JsonObject)
            ?: (usage["prompt_tokens_details"] as? JsonObject)
        val inputTokens = usage.number("prompt_tokens")
            ?: usage.number("input_tokens")
            ?: 0L
        val outputTokens = usage.number("completion_tokens")
            ?: usage.number("output_tokens")
            ?: 0L
        val cacheHitTokens = usage.number("prompt_cache_hit_tokens")
            ?: details?.number("cached_tokens")
            ?: details?.number("cache_read_tokens")
            ?: 0L
        val cacheMissTokens = usage.number("prompt_cache_miss_tokens")
            ?: details?.number("cache_miss_tokens")
            ?: 0L
        val cacheWriteTokens = details?.number("cache_write_tokens")
            ?: usage.number("prompt_cache_write_tokens")
            ?: 0L
        return TokenUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cacheHitTokens = cacheHitTokens,
            cacheMissTokens = cacheMissTokens,
            cacheWriteTokens = cacheWriteTokens,
        )
    }

    private fun parseAnthropicEvent(
        obj: JsonObject,
        apiKey: String,
        state: AnthropicStreamState,
    ): ParsedSse {
        val type = obj.str("type")
        val events = mutableListOf<ChatEvent>()
        var done = false
        when (type) {
            "error" -> throw ModelGatewayException("模型服务返回错误：${extractErrorElement(obj["error"], apiKey)}")
            "message_start" -> {
                val usage = (obj["message"] as? JsonObject)?.get("usage") as? JsonObject
                    ?: obj["usage"] as? JsonObject
                if (usage != null) state.updateUsage(usage)
            }
            "message_usage" -> {
                val usage = obj["usage"] as? JsonObject
                    ?: (obj["message"] as? JsonObject)?.get("usage") as? JsonObject
                if (usage != null) state.updateUsage(usage)
            }
            "content_block_start" -> {
                val index = obj.int("index") ?: 0
                val block = obj["content_block"] as? JsonObject
                if (block != null) {
                    state.startBlock(index, block)
                    if (block.str("type") == "tool_use") {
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
            }
            "content_block_delta" -> {
                val index = obj.int("index") ?: 0
                val delta = obj["delta"] as? JsonObject
                if (delta != null) state.applyDelta(index, delta)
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
                    "signature_delta" -> Unit
                    else -> {
                        delta?.str("text")?.takeIf { it.isNotEmpty() }?.let {
                            events.add(ChatEvent.TextDelta(it))
                        }
                    }
                }
            }
            "message_delta" -> {
                val delta = obj["delta"] as? JsonObject
                state.setStopReason(delta?.str("stop_reason"))
                (obj["usage"] as? JsonObject)?.let { state.updateUsage(it) }
            }
            "message_stop" -> {
                events.addAll(state.finalizeEvents(::parseToolArguments))
                done = true
            }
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

    private fun JsonObject.number(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        val content = primitive.content.trim()
        return content.toLongOrNull() ?: content.toDoubleOrNull()?.toLong()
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
        private const val ANTHROPIC_MIN_THINKING_BUDGET = 1024
        private const val MISSING_TOOL_RESULT_TEXT =
            "（工具调用没有返回结果：可能由应用停止、进程终止或外部中断导致，不是工具自身业务失败；无法判断工具状态与是否已执行，可重试）"
        private val ANTHROPIC_DEFAULT_REASONING_LEVELS =
            setOf("default", "auto", "none", "off", "disabled")
        private val ANTHROPIC_EFFORT_LEVELS = setOf("low", "medium", "high", "xhigh", "max")
        private val SCALAR_OPENAI_RAW_FIELDS = listOf(
            "encrypted_content",
            "thought_signature",
            "thoughtSignature",
        )
        private val NON_APPENDABLE_DETAIL_FIELDS = setOf(
            "index",
            "id",
            "type",
            "format",
            "model",
            "role",
        )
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
