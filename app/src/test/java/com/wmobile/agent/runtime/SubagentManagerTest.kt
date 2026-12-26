package com.wmobile.agent.runtime

import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.SubagentPreset
import com.wmobile.agent.domain.SubagentPresetRules
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.network.ApiMessage
import com.wmobile.agent.network.ChatEvent
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.tools.SubagentCancelTool
import com.wmobile.agent.tools.SubagentStatusTool
import com.wmobile.agent.tools.SubagentTool
import com.wmobile.agent.tools.SubagentWaitTool
import com.wmobile.agent.tools.ToolContext
import com.wmobile.agent.tools.ToolDefinition
import com.wmobile.agent.tools.ToolExecutor
import com.wmobile.agent.tools.ToolResult
import com.wmobile.agent.tools.subagentTools
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

class SubagentManagerTest {
    private val workspace = Workspace(
        id = "ws1",
        name = "测试工作区",
        rootPath = "/tmp/ws1",
        isPublic = false,
        createdAt = 1L,
    )
    private val parentSession = Session(
        id = "parent-session",
        title = "父会话",
        workspaceId = workspace.id,
        modelId = "model-parent",
        reasoningLevel = "high",
        createdAt = 1L,
        updatedAt = 1L,
    )
    private val parentModel = ModelConfig(
        id = "model-parent",
        providerId = "provider-parent",
        remoteId = "remote-parent",
        displayName = "父模型",
        reasoningLevels = listOf("low", "high"),
    )
    private val parentProvider = ProviderConfig(
        id = "provider-parent",
        name = "父供应商",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://example.test/v1",
        modelsUrl = "",
    )
    private val alternateModel = ModelConfig(
        id = "model-alt",
        providerId = "provider-alt",
        remoteId = "remote-alt",
        displayName = "审查模型",
        reasoningLevels = listOf("medium", "high"),
    )
    private val alternateProvider = ProviderConfig(
        id = "provider-alt",
        name = "审查供应商",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://alt.example.test/v1",
        modelsUrl = "",
    )
    private val reviewerPreset = SubagentPreset(
        id = "preset-reviewer",
        name = "Reviewer",
        description = "代码审查",
        modelId = alternateModel.id,
        reasoningLevel = "medium",
        systemPrompt = "只检查代码问题",
        createdAt = 1L,
        updatedAt = 1L,
    )
    private val defaultPreset = SubagentPresetRules.defaultPreset(now = 1L)
    private val defaultPresets = listOf(defaultPreset, reviewerPreset)

    private fun repository(
        presets: List<SubagentPreset> = defaultPresets,
        sessions: Map<String, Session> = mapOf(parentSession.id to parentSession),
        models: Map<String, ModelConfig> = mapOf(
            parentModel.id to parentModel,
            alternateModel.id to alternateModel,
        ),
        providers: Map<String, ProviderConfig> = mapOf(
            parentProvider.id to parentProvider,
            alternateProvider.id to alternateProvider,
        ),
    ): FakeAgentRepository = FakeAgentRepository(
        presets = presets,
        sessions = sessions,
        models = models,
        providers = providers,
    )

    private fun toolContext() = ToolContext(
        workspace = workspace,
        sessionId = parentSession.id,
    )

    @Test
    fun startUsesDefaultPresetAndInheritsParentModelAndReasoning() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gateway = RecordingGateway { call ->
                emit(ChatEvent.TextDelta("模型答案"))
                emit(ChatEvent.Finished())
            }
            val executor = FakeToolExecutor()
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = executor,
                scope = scope,
            )

            val started = manager.start(
                SubagentLaunchRequest(
                    presetName = null,
                    task = "  分析项目结构  ",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = 5_000L,
                    timeoutAction = SubagentTimeoutAction.CANCEL,
                ),
            )
            assertEquals("Default", started.info.presetName)
            assertEquals("model-parent", started.info.modelId)
            assertEquals("high", started.info.reasoningLevel)
            assertEquals("分析项目结构", started.info.task)
            assertEquals(1, manager.runningCount.value)

            val snapshot = withTimeout(5_000L) { manager.waitFor(started.info.id, 5_000L) }
            assertNotNull(snapshot)
            assertEquals(SubagentStatus.COMPLETED, snapshot!!.info.status)
            assertEquals("模型答案", snapshot.result)
            assertNull(snapshot.error)
            assertEquals(0, manager.runningCount.value)

            assertEquals(1, gateway.calls.size)
            val call = gateway.calls.single()
            assertEquals("model-parent", call.model.id)
            assertEquals("provider-parent", call.provider.id)
            assertEquals("high", call.reasoningLevel)
            assertEquals(parentSession.id, call.sessionId)
            assertEquals(MessageRole.SYSTEM, call.messages.first().role)
            assertTrue(call.messages.first().content.contains("独立子代理"))
            assertTrue(call.messages.first().content.contains("测试工作区"))
            assertFalse(call.messages.first().content.contains("预设指令"))
            assertEquals(MessageRole.USER, call.messages.last().role)
            assertEquals("分析项目结构", call.messages.last().content)
            assertEquals(listOf("echo"), call.tools.map { it.name })
            assertEquals(listOf("echo"), executor.definitions().map { it.name })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startUsesNamedPresetOverrideModelReasoningAndPrompt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gateway = RecordingGateway { call ->
                emit(ChatEvent.TextDelta("审查完成"))
                emit(ChatEvent.Finished())
            }
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            // 父会话 high 不适用的模型场景：预设模型 m2 支持 medium/high，但预设指定 medium。
            val started = manager.start(
                SubagentLaunchRequest(
                    presetName = " reviewer ",
                    task = "审查代码",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = 5_000L,
                    timeoutAction = SubagentTimeoutAction.CANCEL,
                ),
            )
            val snapshot = withTimeout(5_000L) { manager.waitFor(started.info.id, 5_000L) }!!
            assertEquals(SubagentStatus.COMPLETED, snapshot.info.status)
            assertEquals("Reviewer", snapshot.info.presetName)
            assertEquals("model-alt", snapshot.info.modelId)
            assertEquals("medium", snapshot.info.reasoningLevel)

            val call = gateway.calls.single()
            assertEquals("model-alt", call.model.id)
            assertEquals("provider-alt", call.provider.id)
            assertEquals("medium", call.reasoningLevel)
            assertTrue(call.messages.first().content.contains("## 预设指令（Reviewer）"))
            assertTrue(call.messages.first().content.contains("只检查代码问题"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun presetModelOverrideInheritsParentReasoningWhenSupportedElseNull() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gateway = RecordingGateway { call ->
                emit(ChatEvent.TextDelta("ok"))
                emit(ChatEvent.Finished())
            }
            val repository = repository()
            val manager = DefaultSubagentManager(
                repository = repository,
                gateway = gateway,
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            val withSupported = SubagentPreset(
                id = "p-inherit-ok",
                name = "InheritOk",
                modelId = alternateModel.id,
                reasoningLevel = null,
                createdAt = 1L,
                updatedAt = 1L,
            )
            repository.presets = defaultPresets + withSupported
            var started = manager.start(
                SubagentLaunchRequest(
                    presetName = "InheritOk",
                    task = "任务1",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = 5_000L,
                    timeoutAction = SubagentTimeoutAction.CANCEL,
                ),
            )
            withTimeout(5_000L) { manager.waitFor(started.info.id, 5_000L) }
            // alternateModel 支持 high，所以继承父会话 high
            assertEquals("high", started.info.reasoningLevel)
            assertEquals("high", gateway.calls.last().reasoningLevel)

            val modelWithoutHigh = alternateModel.copy(
                id = "model-nohigh",
                reasoningLevels = listOf("low"),
            )
            repository.models = repository.models + (modelWithoutHigh.id to modelWithoutHigh.copy(providerId = alternateProvider.id))
            repository.presets = repository.presets.map { preset ->
                if (preset.id == "p-inherit-ok") preset.copy(modelId = modelWithoutHigh.id) else preset
            }
            started = manager.start(
                SubagentLaunchRequest(
                    presetName = "InheritOk",
                    task = "任务2",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = 5_000L,
                    timeoutAction = SubagentTimeoutAction.CANCEL,
                ),
            )
            withTimeout(5_000L) { manager.waitFor(started.info.id, 5_000L) }
            assertNull(started.info.reasoningLevel)
            assertNull(gateway.calls.last().reasoningLevel)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startRejectsUnknownPresetWithAvailableNames() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = RecordingGateway { },
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            val error = runCatching {
                manager.start(
                    SubagentLaunchRequest(
                        presetName = "Missing",
                        task = "任务",
                        parentSessionId = parentSession.id,
                        workspace = workspace,
                        timeoutMs = 5_000L,
                        timeoutAction = SubagentTimeoutAction.CANCEL,
                    ),
                )
            }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertTrue(error!!.message!!.contains("Missing"))
            assertTrue(error.message!!.contains("Default"))
            assertTrue(error.message!!.contains("Reviewer"))
            assertTrue(manager.list().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun toolLoopExecutesToolAndFeedsResultBack() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gateway = RecordingGateway { call ->
                val hasToolResult = call.messages.any { it.role == MessageRole.TOOL }
                if (!hasToolResult) {
                    emit(
                        ChatEvent.ToolCallDelta(
                            index = 0,
                            id = "call_1",
                            name = "echo",
                            argumentsDelta = "{\"text\":\"hi\"}",
                        ),
                    )
                } else {
                    emit(ChatEvent.TextDelta("最终结果"))
                }
                emit(ChatEvent.Finished())
            }
            val executor = FakeToolExecutor(
                handler = { call, context ->
                    assertEquals("echo", call.name)
                    assertEquals(parentSession.id, context.sessionId)
                    assertEquals(workspace, context.workspace)
                    assertEquals("{\"text\":\"hi\"}", call.argumentsJson)
                    ToolResult("工具输出")
                },
            )
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = executor,
                scope = scope,
            )
            val started = manager.start(
                SubagentLaunchRequest(
                    presetName = null,
                    task = "调用工具",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = 5_000L,
                    timeoutAction = SubagentTimeoutAction.CANCEL,
                ),
            )
            val snapshot = withTimeout(5_000L) { manager.waitFor(started.info.id, 5_000L) }!!
            assertEquals(SubagentStatus.COMPLETED, snapshot.info.status)
            assertEquals("最终结果", snapshot.result)
            assertEquals(1, executor.calls.size)
            assertEquals(2, gateway.calls.size)
            val secondMessages = gateway.calls[1].messages
            val assistant = secondMessages.single { it.role == MessageRole.ASSISTANT }
            assertEquals("call_1", assistant.toolCalls.single().id)
            assertEquals("echo", assistant.toolCalls.single().name)
            val tool = secondMessages.single { it.role == MessageRole.TOOL }
            assertEquals("call_1", tool.toolCallId)
            assertEquals("echo", tool.toolName)
            assertEquals("工具输出", tool.content)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun toolStepLimitFailsSubagent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gateway = RecordingGateway {
                emit(
                    ChatEvent.ToolCallDelta(
                        index = 0,
                        id = "call_1",
                        name = "echo",
                        argumentsDelta = "{}",
                    ),
                )
            }
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = FakeToolExecutor(),
                scope = scope,
                maxToolSteps = MutableStateFlow(16),
            )
            val started = manager.start(
                SubagentLaunchRequest(
                    presetName = null,
                    task = "无限工具",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = 5_000L,
                    timeoutAction = SubagentTimeoutAction.CANCEL,
                ),
            )
            val snapshot = withTimeout(5_000L) { manager.waitFor(started.info.id, 5_000L) }!!
            assertEquals(SubagentStatus.FAILED, snapshot.info.status)
            assertTrue("error=${snapshot.error}", snapshot.error!!.contains("工具步骤上限（16 步）"))
            assertEquals(16, gateway.calls.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun subagentToolTimeoutCancelTerminatesSubagent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = CompletableDeferred<Unit>()
            val cancelled = AtomicBoolean(false)
            val gateway = RecordingGateway {
                started.complete(Unit)
                try {
                    delay(60_000L)
                } catch (e: CancellationException) {
                    cancelled.set(true)
                    throw e
                }
            }
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            val result = withTimeout(10_000L) {
                SubagentTool(manager).execute(
                    buildJsonObject {
                        put("task", "慢任务")
                        put("timeoutMs", 1_000)
                        put("onTimeout", "cancel")
                    },
                    toolContext(),
                )
            }
            assertTrue(result.isError)
            assertTrue(result.content.contains("已按 onTimeout=cancel 取消"))
            val snapshots = manager.list()
            assertEquals(1, snapshots.size)
            assertEquals(SubagentStatus.CANCELLED, snapshots.single().info.status)
            assertTrue(cancelled.get())
            assertEquals(0, manager.runningCount.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun timeoutBackgroundStatusWaitAndCancelFlow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val gateway = RecordingGateway {
                started.complete(Unit)
                gate.await()
                emit(ChatEvent.TextDelta("后台结果"))
                emit(ChatEvent.Finished())
            }
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            val startResult = withTimeout(10_000L) {
                SubagentTool(manager).execute(
                    buildJsonObject {
                        put("task", "后台任务")
                        put("timeoutMs", 1_000)
                        put("onTimeout", "background")
                    },
                    toolContext(),
                )
            }
            assertFalse(startResult.isError)
            assertTrue(startResult.content.contains("已按 onTimeout=background 转入后台"))
            val taskId = Regex("子代理ID：(sa-[0-9a-f]{8})").find(startResult.content)?.groupValues?.get(1)
            assertNotNull(taskId)
            withTimeout(2_000L) { started.await() }
            assertEquals(SubagentStatus.RUNNING, manager.get(taskId!!)!!.info.status)
            assertTrue(manager.get(taskId)!!.info.backgrounded)

            val statusResult = SubagentStatusTool(manager).execute(
                buildJsonObject { put("taskId", taskId) },
                toolContext(),
            )
            assertFalse(statusResult.isError)
            assertTrue(statusResult.content.contains("运行中"))
            assertTrue(statusResult.content.contains("后台"))

            val waitStillRunning = withTimeout(10_000L) {
                SubagentWaitTool(manager).execute(
                    buildJsonObject {
                        put("taskId", taskId)
                        put("timeoutMs", 1_000)
                    },
                    toolContext(),
                )
            }
            assertFalse(waitStillRunning.isError)
            assertTrue(waitStillRunning.content.contains("仍在运行"))
            assertEquals(SubagentStatus.RUNNING, manager.get(taskId)!!.info.status)

            gate.complete(Unit)
            val waitFinished = withTimeout(5_000L) {
                SubagentWaitTool(manager).execute(
                    buildJsonObject {
                        put("taskId", taskId)
                        put("timeoutMs", 3_000)
                    },
                    toolContext(),
                )
            }
            assertFalse(waitFinished.isError)
            assertTrue(waitFinished.content.contains("已完成"))
            assertTrue(waitFinished.content.contains("后台结果"))

            val listResult = SubagentStatusTool(manager).execute(buildJsonObject { }, toolContext())
            assertFalse(listResult.isError)
            assertTrue(listResult.content.contains(taskId))
            assertTrue(listResult.content.contains("已完成"))

            val cancelFinished = SubagentCancelTool(manager).execute(
                buildJsonObject { put("taskId", taskId) },
                toolContext(),
            )
            assertFalse(cancelFinished.isError)
            assertTrue(cancelFinished.content.contains("无需取消"))
            assertEquals(0, manager.runningCount.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelToolCancelsRunningBackgroundTask() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val cancelled = AtomicBoolean(false)
            val gateway = RecordingGateway {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (e: CancellationException) {
                    cancelled.set(true)
                    throw e
                }
                emit(ChatEvent.TextDelta("不应返回"))
            }
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = gateway,
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            val startedSnapshot = manager.start(
                SubagentLaunchRequest(
                    presetName = "Reviewer",
                    task = "可取消任务",
                    parentSessionId = parentSession.id,
                    workspace = workspace,
                    timeoutMs = SubagentTimeouts.DEFAULT_LAUNCH_TIMEOUT_MS,
                    timeoutAction = SubagentTimeoutAction.BACKGROUND,
                ),
            )
            withTimeout(2_000L) { started.await() }
            val info = startedSnapshot.info
            assertEquals("Reviewer", info.presetName)
            assertEquals(SubagentStatus.RUNNING, manager.get(info.id)!!.info.status)
            assertEquals(1, manager.runningCount.value)

            val cancelResult = withTimeout(10_000L) {
                SubagentCancelTool(manager).execute(
                    buildJsonObject { put("taskId", info.id) },
                    toolContext(),
                )
            }
            assertFalse(cancelResult.isError)
            assertTrue(cancelResult.content.contains("已取消"))
            assertEquals(SubagentStatus.CANCELLED, manager.get(info.id)!!.info.status)
            assertTrue(cancelled.get())
            assertEquals(0, manager.runningCount.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun toolDefinitionsAndArgumentValidation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = DefaultSubagentManager(
                repository = repository(),
                gateway = RecordingGateway { },
                toolExecutor = FakeToolExecutor(),
                scope = scope,
            )
            val tools = subagentTools(manager)
            assertEquals(
                listOf("subagent", "subagent_status", "subagent_wait", "subagent_cancel"),
                tools.map { it.definition.name },
            )
            val subagentProperties = tools.first().definition.parameters["properties"]!!.jsonObject
            assertTrue(subagentProperties.containsKey("task"))
            assertTrue(subagentProperties.containsKey("preset"))
            assertTrue(subagentProperties.containsKey("timeoutMs"))
            assertTrue(subagentProperties.containsKey("onTimeout"))
            assertFalse(tools[1].definition.parameters.containsKey("required"))
            assertTrue(tools[2].definition.parameters["required"].toString().contains("taskId"))

            val invalidTimeout = SubagentTool(manager).execute(
                buildJsonObject {
                    put("task", "x")
                    put("timeoutMs", 10)
                },
                toolContext(),
            )
            assertTrue(invalidTimeout.isError)
            assertTrue(invalidTimeout.content.contains("timeoutMs"))

            val missingTask = SubagentTool(manager).execute(buildJsonObject { }, toolContext())
            assertTrue(missingTask.isError)

            val unknownTask = SubagentStatusTool(manager).execute(
                buildJsonObject { put("taskId", "sa-missing") },
                toolContext(),
            )
            assertTrue(unknownTask.isError)
            assertTrue(unknownTask.content.contains("子代理不存在"))

            val emptyList = SubagentStatusTool(manager).execute(buildJsonObject { }, toolContext())
            assertFalse(emptyList.isError)
            assertTrue(emptyList.content.contains("暂无子代理任务"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun timeoutActionParsing() {
        assertEquals(SubagentTimeoutAction.CANCEL, SubagentTimeoutAction.parse(null))
        assertEquals(SubagentTimeoutAction.CANCEL, SubagentTimeoutAction.parse("cancel"))
        assertEquals(SubagentTimeoutAction.CANCEL, SubagentTimeoutAction.parse("terminate"))
        assertEquals(SubagentTimeoutAction.CANCEL, SubagentTimeoutAction.parse("取消"))
        assertEquals(SubagentTimeoutAction.BACKGROUND, SubagentTimeoutAction.parse("background"))
        assertEquals(SubagentTimeoutAction.BACKGROUND, SubagentTimeoutAction.parse("后台"))
        val error = runCatching { SubagentTimeoutAction.parse("other") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    private data class RecordedCall(
        val provider: ProviderConfig,
        val model: ModelConfig,
        val messages: List<ApiMessage>,
        val tools: List<ToolDefinition>,
        val sessionId: String,
        val reasoningLevel: String?,
    )

    private class RecordingGateway(
        private val handler: suspend FlowCollector<ChatEvent>.(RecordedCall) -> Unit,
    ) : ModelGateway {
        private val recorded = mutableListOf<RecordedCall>()
        val calls: List<RecordedCall> get() = synchronized(recorded) { recorded.toList() }

        override suspend fun listModels(provider: ProviderConfig): List<DiscoveredModel> = emptyList()

        override fun streamChat(
            provider: ProviderConfig,
            model: ModelConfig,
            messages: List<ApiMessage>,
            tools: List<ToolDefinition>,
            sessionId: String,
            reasoningLevel: String?,
        ): Flow<ChatEvent> = flow {
            val call = RecordedCall(provider, model, messages, tools, sessionId, reasoningLevel)
            synchronized(recorded) { recorded.add(call) }
            handler(call)
        }
    }

    private class FakeToolExecutor(
        private val defs: List<ToolDefinition> = listOf(
            ToolDefinition(
                name = "echo",
                description = "回显工具",
                parameters = buildJsonObject { put("type", "object") },
            ),
        ),
        private val handler: suspend (ToolCall, ToolContext) -> ToolResult = { _, _ -> ToolResult("ok") },
    ) : ToolExecutor {
        val calls = mutableListOf<ToolCall>()

        override fun definitions(): List<ToolDefinition> = defs

        override suspend fun execute(call: ToolCall, context: ToolContext): ToolResult {
            synchronized(calls) { calls.add(call) }
            return handler(call, context)
        }
    }

    private class FakeAgentRepository(
        var presets: List<SubagentPreset> = emptyList(),
        var sessions: Map<String, Session> = emptyMap(),
        var models: Map<String, ModelConfig> = emptyMap(),
        var providers: Map<String, ProviderConfig> = emptyMap(),
    ) : AgentRepository {
        override fun observeWorkspaces(): Flow<List<Workspace>> = flowOf(emptyList())
        override fun observeSessions(): Flow<List<Session>> = flowOf(sessions.values.toList())
        override fun observeMessages(sessionId: String): Flow<List<Message>> = flowOf(emptyList())
        override fun observeProviders(): Flow<List<ProviderConfig>> = flowOf(providers.values.toList())
        override fun observeModels(): Flow<List<ModelConfig>> = flowOf(models.values.toList())

        override suspend fun ensureDefaults() = Unit
        override suspend fun getWorkspace(id: String): Workspace? = null
        override suspend fun getSession(id: String): Session? = sessions[id]
        override suspend fun getProvider(id: String): ProviderConfig? = providers[id]
        override suspend fun getModel(id: String): ModelConfig? = models[id]
        override suspend fun getMessages(sessionId: String): List<Message> = emptyList()

        override suspend fun saveWorkspace(workspace: Workspace) = Unit
        override suspend fun deleteWorkspace(id: String) = Unit
        override suspend fun saveSession(session: Session) = Unit
        override suspend fun deleteSession(id: String) = Unit
        override suspend fun saveProvider(provider: ProviderConfig) = Unit
        override suspend fun deleteProvider(id: String) = Unit
        override suspend fun saveModel(model: ModelConfig) = Unit
        override suspend fun deleteModel(id: String) = Unit

        override suspend fun appendMessage(message: Message): Long = 0L
        override suspend fun updateMessage(message: Message) = Unit
        override suspend fun deleteMessagesFromAndSaveSession(session: Session, fromMessageId: Long) = Unit
        override suspend fun saveBranchSessionWithMessages(
            session: Session,
            messages: List<Message>,
        ): Session = session

        override fun observeSubagentPresets(): Flow<List<SubagentPreset>> = flowOf(presets)
        override suspend fun getSubagentPresets(): List<SubagentPreset> = presets
        override suspend fun getSubagentPreset(id: String): SubagentPreset? =
            presets.firstOrNull { it.id == id }

        override suspend fun getSubagentPresetByName(name: String): SubagentPreset? =
            presets.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

        override suspend fun saveSubagentPreset(preset: SubagentPreset) {
            presets = presets.filterNot { it.id == preset.id } + preset
        }

        override suspend fun deleteSubagentPreset(id: String) {
            presets = presets.filterNot { it.id == id }
        }
    }
}
