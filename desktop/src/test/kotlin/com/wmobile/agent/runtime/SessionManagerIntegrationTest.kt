package com.wmobile.agent.runtime

import com.sun.net.httpserver.HttpServer
import com.wmobile.agent.browser.BrowserActionOutcome
import com.wmobile.agent.browser.BrowserActionRequest
import com.wmobile.agent.browser.BrowserAutomation
import com.wmobile.agent.browser.WebRenderRequest
import com.wmobile.agent.browser.WebRenderResult
import com.wmobile.agent.browser.WebRenderEngine
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.data.AesGcmSecretCipher
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.data.JsonAgentRepository
import com.wmobile.agent.data.JsonWebFetchConfigStore
import com.wmobile.agent.data.JsonWebSearchConfigStore
import com.wmobile.agent.data.LocalKeyFileProvider
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.cacheHitRate
import com.wmobile.agent.domain.totalInputTokens
import com.wmobile.agent.network.DefaultModelGateway
import com.wmobile.agent.network.WebFetchCallResult
import com.wmobile.agent.network.WebFetchService
import com.wmobile.agent.network.WebSearchCallResult
import com.wmobile.agent.network.WebSearchService
import com.wmobile.agent.tools.DefaultToolExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SessionManagerIntegrationTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private data class RecordedRequest(
        val sessionHeader: String?,
        val body: JsonObject,
    )

    private class MockOpenAiServer {
        val requests = Collections.synchronizedList(ArrayList<RecordedRequest>())
        private val chatCallCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        private val executor = Executors.newCachedThreadPool()
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            server.executor = executor
            server.createContext("/v1/chat/completions") { exchange ->
                try {
                    val bodyText = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                    val body = Json.parseToJsonElement(bodyText).jsonObject
                    val sessionHeader = exchange.requestHeaders.getFirst("X-Test-Session")
                    requests.add(RecordedRequest(sessionHeader, body))
                    val response = buildResponse(body, sessionHeader.orEmpty())
                    exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    exchange.responseHeaders.add("Cache-Control", "no-cache")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { out ->
                        out.write(response.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                } catch (t: Throwable) {
                    runCatching {
                        exchange.sendResponseHeaders(500, -1)
                    }
                    exchange.close()
                }
            }
            server.start()
        }

        val port: Int get() = server.address.port

        fun close() {
            runCatching { server.stop(0) }
            runCatching { executor.shutdownNow() }
        }

        private fun buildResponse(body: JsonObject, sessionId: String): String {
            val messages = body["messages"]?.jsonArray ?: JsonArray(emptyList())
            val tools = body["tools"] as? JsonArray
            val systemText = messages.firstOrNull()?.jsonObject?.get("content")?.let { element ->
                if (element is JsonPrimitive) element.content else element.toString()
            }.orEmpty()
            val toolNames = tools?.mapNotNull { tool ->
                (tool as? JsonObject)?.get("function")?.jsonObject?.get("name")?.jsonPrimitive?.content
            }.orEmpty()

            if (toolNames.isEmpty()) {
                return when {
                    systemText.contains("生成简短标题") -> sseText("自动生成标题")
                    systemText.contains("压缩对话上下文") -> sseText("摘要内容：pwd 输出已保留")
                    else -> sseText("ok")
                }
            }

            val nextCall = chatCallCounts.computeIfAbsent(sessionId) { AtomicInteger(0) }.incrementAndGet()
            val lastMessage = messages.lastOrNull()?.jsonObject
            val lastRole = lastMessage?.get("role")?.jsonPrimitive?.content
            val lastContent = lastMessage?.get("content")?.let { element ->
                if (element is JsonPrimitive) element.content else element.toString()
            }.orEmpty()

            return when (sessionId) {
                "session-bg" -> when (nextCall) {
                    1 -> sseToolCall(
                        contentPrefix = "正在启动后台任务。",
                        callId = "call_bg_1",
                        toolName = "execute_command",
                        arguments = """{"command":"echo bg-start; sleep 0.25; echo bg-done","background":true}""",
                    )
                    2 -> sseText("后台任务已启动，稍等通知。", withUsage = false)
                    else -> sseText("后台任务完成，已收到结果。", withUsage = false)
                }
                else -> when {
                    lastRole == "tool" && nextCall >= 2 -> sseText("完成：pwd 已执行。", withUsage = true)
                    nextCall == 1 -> sseToolCall(
                        contentPrefix = "我来执行命令。",
                        callId = "call_pwd_1",
                        toolName = "execute_command",
                        arguments = """{"command":"pwd -P"}""",
                    )
                    else -> sseText("完成。", withUsage = true)
                }
            }
        }

        private fun sseText(content: String, withUsage: Boolean = false): String = buildString {
            append("data: ")
            append(
                buildJsonObject {
                    put("id", "chatcmpl-test")
                    put("object", "chat.completion.chunk")
                    putJsonArray("choices") {
                        add(
                            buildJsonObject {
                                put("index", 0)
                                putJsonObject("delta") {
                                    put("role", "assistant")
                                    put("content", content)
                                }
                                put("finish_reason", JsonNull)
                            },
                        )
                    }
                }.toString(),
            )
            append("\n\n")
            append("data: ")
            append(
                buildJsonObject {
                    put("id", "chatcmpl-test")
                    put("object", "chat.completion.chunk")
                    putJsonArray("choices") {
                        add(
                            buildJsonObject {
                                put("index", 0)
                                putJsonObject("delta") { }
                                put("finish_reason", "stop")
                            },
                        )
                    }
                }.toString(),
            )
            append("\n\n")
            if (withUsage) {
                append("data: ")
                append(
                    buildJsonObject {
                        put("id", "chatcmpl-test")
                        put("object", "chat.completion.chunk")
                        putJsonArray("choices") { }
                        putJsonObject("usage") {
                            put("prompt_tokens", 120)
                            put("completion_tokens", 7)
                            put("prompt_cache_hit_tokens", 20)
                            put("prompt_cache_miss_tokens", 100)
                        }
                    }.toString(),
                )
                append("\n\n")
            }
            append("data: [DONE]\n\n")
        }

        private fun sseToolCall(
            contentPrefix: String,
            callId: String,
            toolName: String,
            arguments: String,
        ): String = buildString {
            if (contentPrefix.isNotEmpty()) {
                append("data: ")
                append(
                    buildJsonObject {
                        put("id", "chatcmpl-test")
                        put("object", "chat.completion.chunk")
                        putJsonArray("choices") {
                            add(
                                buildJsonObject {
                                    put("index", 0)
                                    putJsonObject("delta") {
                                        put("role", "assistant")
                                        put("content", contentPrefix)
                                    }
                                    put("finish_reason", JsonNull)
                                },
                            )
                        }
                    }.toString(),
                )
                append("\n\n")
            }
            append("data: ")
            append(
                buildJsonObject {
                    put("id", "chatcmpl-test")
                    put("object", "chat.completion.chunk")
                    putJsonArray("choices") {
                        add(
                            buildJsonObject {
                                put("index", 0)
                                putJsonObject("delta") {
                                    putJsonArray("tool_calls") {
                                        add(
                                            buildJsonObject {
                                                put("index", 0)
                                                put("id", callId)
                                                put("type", "function")
                                                putJsonObject("function") {
                                                    put("name", toolName)
                                                    put("arguments", arguments)
                                                }
                                            },
                                        )
                                    }
                                }
                                put("finish_reason", JsonNull)
                            },
                        )
                    }
                }.toString(),
            )
            append("\n\n")
            append("data: ")
            append(
                buildJsonObject {
                    put("id", "chatcmpl-test")
                    put("object", "chat.completion.chunk")
                    putJsonArray("choices") {
                        add(
                            buildJsonObject {
                                put("index", 0)
                                putJsonObject("delta") { }
                                put("finish_reason", "tool_calls")
                            },
                        )
                    }
                }.toString(),
            )
            append("\n\n")
            append("data: [DONE]\n\n")
        }
    }

    @Test(timeout = 60_000)
    fun fullConversationToolBackgroundCompressAndTitleFlow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mock = MockOpenAiServer()
        try {
            val paths = AppPaths(temp.newFolder("data").toPath())
            val cipher = AesGcmSecretCipher(LocalKeyFileProvider(paths.masterKeyFile))
            val repository = JsonAgentRepository(paths, cipher)
            val workspaceDir = temp.newFolder("workspace")
            java.io.File(workspaceDir, "AGENTS.md").writeText("请始终使用中文回答，并在修改前检查工作区文件。")
            java.io.File(paths.dataDir.toFile(), "AGENTS.md").writeText("全局规则：优先使用 execute_command 执行本机命令。")
            val workspace = Workspace("w1", "集成测试工作区", workspaceDir.canonicalPath, createdAt = 1L)
            repository.saveWorkspace(workspace)
            val provider = ProviderConfig(
                id = "mock",
                name = "Mock",
                protocol = ApiProtocol.OPENAI,
                baseUrl = "http://127.0.0.1:${mock.port}/v1",
                modelsUrl = "http://127.0.0.1:${mock.port}/v1/models",
                apiKey = "mock-key",
                headers = mapOf("X-Test-Session" to "{{session_id}}"),
                allowCleartext = true,
            )
            repository.saveProvider(provider)
            val model = ModelConfig(
                id = "m1",
                providerId = "mock",
                remoteId = "mock-model",
                displayName = "Mock Model",
                contextWindow = 32768,
                maxOutputTokens = 1024,
                supportsImages = true,
            )
            repository.saveModel(model)

            val taskManager = CommandTaskManager(scope)
            val searchStore = JsonWebSearchConfigStore(paths, cipher)
            val fetchStore = JsonWebFetchConfigStore(paths, cipher)
            val searchStub = object : WebSearchService {
                override suspend fun search(
                    baseUrl: String,
                    apiKey: String,
                    query: String,
                    count: Int,
                    includeContent: Boolean,
                    timeoutSeconds: Int,
                ) = WebSearchCallResult.Failure("unused")
            }
            val fetchStub = object : WebFetchService {
                override suspend fun fetch(baseUrl: String, apiKey: String, url: String, timeoutSeconds: Int) =
                    WebFetchCallResult.Failure("unused")
            }
            val renderStub = object : WebRenderEngine {
                override suspend fun render(request: WebRenderRequest) = WebRenderResult.Failure("unused")
            }
            val automationStub = object : BrowserAutomation {
                override suspend fun execute(request: BrowserActionRequest) = BrowserActionOutcome.Failure("unused")
                override suspend fun closeSession(sessionId: String) = Unit
                override suspend fun shutdown() = Unit
            }
            val toolExecutor = DefaultToolExecutor(
                paths = paths,
                commandTaskManager = taskManager,
                searchConfigStore = searchStore,
                webSearchService = searchStub,
                renderEngine = renderStub,
                browserAutomation = automationStub,
                fetchConfigStore = fetchStore,
                webFetchService = fetchStub,
            )
            val sessionManager = DefaultSessionManager(
                repository = repository,
                gateway = DefaultModelGateway(),
                toolExecutor = toolExecutor,
                scope = scope,
                globalDirectory = paths.dataDir.toFile(),
                maxToolSteps = MutableStateFlow(ToolStepLimit.DEFAULT),
                customInstructions = { "全局自定义指令：回答简洁。" },
            )
            taskManager.onBackgroundTaskFinished = { completion ->
                sessionManager.onBackgroundTaskFinished(completion)
            }

            val now = System.currentTimeMillis()
            val mainSession = Session(
                id = "session-main",
                title = "主会话",
                workspaceId = "w1",
                modelId = "m1",
                autoGenerateTitle = true,
                createdAt = now,
                updatedAt = now,
            )
            repository.saveSession(mainSession)

            val sendJob = sessionManager.sendMessage(
                "session-main",
                UserMessageDraft("请运行 pwd 确认当前目录"),
            )
            withTimeout(15_000) { sendJob.join() }

            val messages = repository.getMessages("session-main")
            assertTrue(messages.any { it.role == MessageRole.REMINDER && it.content.contains("请始终使用中文回答") && it.content.contains("优先使用 execute_command") })
            val user = messages.single { it.role == MessageRole.USER }
            assertEquals("请运行 pwd 确认当前目录", user.content)
            val assistantTool = messages.first { it.role == MessageRole.ASSISTANT && it.toolCalls.isNotEmpty() }
            assertEquals("我来执行命令。", assistantTool.content)
            assertEquals("execute_command", assistantTool.toolCalls.single().name)
            assertEquals(MessageStatus.COMPLETE, assistantTool.status)
            val toolMessage = messages.single { it.role == MessageRole.TOOL }
            assertEquals("execute_command", toolMessage.toolName)
            assertEquals("call_pwd_1", toolMessage.toolCallId)
            assertTrue(toolMessage.content, toolMessage.content.contains("退出码：0"))
            assertTrue(toolMessage.content, toolMessage.content.contains(workspaceDir.canonicalPath))
            val finalAssistant = messages.last { it.role == MessageRole.ASSISTANT }
            assertEquals("完成：pwd 已执行。", finalAssistant.content)
            assertNotNull(finalAssistant.tokenUsage)
            val usage = finalAssistant.tokenUsage!!
            assertEquals(120L, usage.totalInputTokens)
            assertEquals(7L, usage.outputTokens)
            assertEquals(20.0 / 120.0, usage.cacheHitRate!!, 0.001)
            assertNotNull(usage.requestFingerprint)

            // 检查发送给模型的系统提示与工具定义
            val chatRequests = mock.requests.filter { (it.body["tools"] as? JsonArray)?.isNotEmpty() == true }
            assertTrue(mock.requests.isNotEmpty())
            val firstMainRequest = chatRequests.first { it.sessionHeader == "session-main" }
            val toolNames = (firstMainRequest.body["tools"] as JsonArray).map {
                it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
            }
            assertTrue(toolNames.contains("execute_command"))
            assertTrue(toolNames.contains("browser"))
            assertFalse(toolNames.contains("python_exec"))
            assertFalse(toolNames.contains("git"))
            assertEquals(15, toolNames.size)
            val requestJson = firstMainRequest.body.toString()
            assertTrue(requestJson.contains("macOS 桌面"))
            assertTrue(requestJson.contains("不再有单独的 Python 或 Git 工具"))
            assertTrue(requestJson.contains("全局自定义指令：回答简洁"))
            assertTrue(requestJson.contains("请始终使用中文回答"))
            assertTrue(requestJson.contains("优先使用 execute_command"))
            assertTrue(requestJson.contains("工作区根目录：${workspaceDir.canonicalPath}"))

            // 自动标题生成（异步）
            withTimeout(5_000) {
                while (repository.getSession("session-main")?.title != "自动生成标题") delay(50)
            }
            val titled = repository.getSession("session-main")!!
            assertTrue(titled.titleLocked)
            assertTrue(titled.autoTitleUsed)

            // 上下文用量（基于 provider 返回的实际 usage 令牌统计）
            val contextUsage = sessionManager.getContextUsage("session-main")
            assertNotNull(contextUsage)
            assertEquals(32768, contextUsage!!.contextWindowTokens)
            assertTrue(contextUsage.inputTokens >= 120L)
            assertFalse(contextUsage.estimated)
            assertEquals(20.0 / 120.0, contextUsage.cacheHitRate!!, 0.001)

            // 手动压缩上下文
            val compressJob = sessionManager.compress("session-main")
            withTimeout(10_000) { compressJob.join() }
            val afterCompress = repository.getMessages("session-main")
            val summary = afterCompress.single { it.role == MessageRole.SUMMARY }
            assertEquals("摘要内容：pwd 输出已保留", summary.content)
            assertEquals(summary.id, repository.getSession("session-main")!!.contextStartMessageId)
            val afterCompressUsage = sessionManager.getContextUsage("session-main")
            assertNotNull(afterCompressUsage)
            assertTrue(afterCompressUsage!!.estimated)

            // 后台任务完成自动通知会话并触发新一轮模型调用
            val bgSession = Session(
                id = "session-bg",
                title = "后台会话",
                workspaceId = "w1",
                modelId = "m1",
                autoGenerateTitle = false,
                createdAt = now + 1,
                updatedAt = now + 1,
            )
            repository.saveSession(bgSession)
            val bgJob = sessionManager.sendMessage(
                "session-bg",
                UserMessageDraft("在后台运行一个稍后完成的命令"),
            )
            withTimeout(15_000) { bgJob.join() }
            val bgStarted = repository.getMessages("session-bg")
            assertTrue(bgStarted.any { it.role == MessageRole.TOOL && it.content.contains("后台任务ID") })
            assertTrue(bgStarted.any { it.role == MessageRole.ASSISTANT && it.content.contains("后台任务已启动") })

            withTimeout(10_000) {
                while (repository.getMessages("session-bg").none {
                        it.role == MessageRole.ASSISTANT && it.content.contains("后台任务完成，已收到结果")
                    }
                ) {
                    delay(80)
                }
            }
            val bgMessages = repository.getMessages("session-bg")
            val notification = bgMessages.firstOrNull { message ->
                message.role == MessageRole.USER && message.content.contains("【后台任务通知】")
            }
            assertNotNull(bgMessages.toString(), notification)
            assertTrue(notification!!.content.contains("bg-start"))
            assertTrue(notification.content.contains("bg-done"))
            assertTrue(notification.content.contains("已完成"))
            val bgTitle = repository.getSession("session-bg")!!.title
            assertEquals("后台会话", bgTitle)
            // 后台通知轮次的请求包含工具结果与通知文本
            val bgRequests = mock.requests.filter { it.sessionHeader == "session-bg" && (it.body["tools"] as? JsonArray)?.isNotEmpty() == true }
            assertTrue(bgRequests.size >= 3)
            assertTrue(bgRequests.last().body.toString().contains("【后台任务通知】"))
        } finally {
            mock.close()
            scope.cancel()
        }
    }
}
