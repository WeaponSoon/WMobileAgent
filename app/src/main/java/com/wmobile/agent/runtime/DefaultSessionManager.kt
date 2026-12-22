package com.wmobile.agent.runtime

import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.SessionHistoryPolicy
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.cacheHitRate
import com.wmobile.agent.domain.totalInputTokens
import com.wmobile.agent.network.ApiMessage
import com.wmobile.agent.network.ChatEvent
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.network.ModelGatewayException
import com.wmobile.agent.network.ReasoningReplayPolicy
import com.wmobile.agent.command.BackgroundTaskCompletion
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.tools.ToolContext
import com.wmobile.agent.tools.ToolDefinition
import com.wmobile.agent.tools.ToolExecutor
import com.wmobile.agent.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import kotlin.math.ceil

class DefaultSessionManager(
    private val repository: AgentRepository,
    private val gateway: ModelGateway,
    private val toolExecutor: ToolExecutor,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val globalDirectory: File? = null,
    private val maxToolSteps: StateFlow<Int> = MutableStateFlow(ToolStepLimit.DEFAULT),
) : SessionManager {

    private val stateLock = Any()
    private val sessionMutexes = mutableMapOf<String, Mutex>()
    private val sessionJobs = mutableMapOf<String, MutableList<Job>>()
    private val activeStreams = mutableMapOf<Long, AssistantStream>()
    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val titleLock = Any()
    private val titleInFlight = mutableSetOf<String>()
    private val _titleGenerationSessionIds = MutableStateFlow<Set<String>>(emptySet())
    override val titleGenerationSessionIds: StateFlow<Set<String>> =
        _titleGenerationSessionIds.asStateFlow()
    private val _titleGenerationEvents = MutableSharedFlow<TitleGenerationEvent>(extraBufferCapacity = 16)
    override val titleGenerationEvents: SharedFlow<TitleGenerationEvent> =
        _titleGenerationEvents.asSharedFlow()
    private val _activeSessionIds = MutableStateFlow<Set<String>>(emptySet())
    override val activeSessionIds: StateFlow<Set<String>> = _activeSessionIds.asStateFlow()

    private val activeTurnSessions = mutableSetOf<String>()
    private val scheduledNotificationSessions = mutableSetOf<String>()
    private val pendingBackgroundNotifications = mutableMapOf<String, MutableList<BackgroundTaskCompletion>>()

    override fun sendMessage(sessionId: String, draft: UserMessageDraft): Job =
        launchSessionTask(sessionId) {
            runSendMessage(sessionId, draft)
        }

    override fun editUserMessageAndRegenerate(
        sessionId: String,
        messageId: Long,
        content: String,
    ): Job = launchSessionTask(sessionId) {
        editUserMessageAndRegenerateInternal(sessionId, messageId, content)
    }

    override fun compress(sessionId: String): Job =
        launchSessionTask(sessionId) {
            try {
                val session = repository.getSession(sessionId)
                if (session == null) {
                    appendSystemError(sessionId, "无法压缩上下文：会话不存在")
                    return@launchSessionTask
                }
                if (session.archived) {
                    return@launchSessionTask
                }
                recoverInterruptedToolCalls(sessionId)
                val model = repository.getModel(session.modelId)
                if (model == null) {
                    appendSystemError(sessionId, "无法压缩上下文：未找到模型配置（${session.modelId}）")
                    return@launchSessionTask
                }
                val provider = repository.getProvider(model.providerId)
                if (provider == null) {
                    appendSystemError(sessionId, "无法压缩上下文：未找到供应商配置（${model.providerId}）")
                    return@launchSessionTask
                }
                val active = loadActiveMessages(sessionId, session)
                if (active.isEmpty()) {
                    return@launchSessionTask
                }
                compressInternal(session, model, provider, active)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                appendSystemError(sessionId, "上下文压缩失败：${friendlyError(t)}")
            }
        }

    override suspend fun getContextUsage(sessionId: String): ContextUsageSnapshot? {
        val session = repository.getSession(sessionId) ?: return null
        val model = repository.getModel(session.modelId) ?: return null
        val provider = repository.getProvider(model.providerId) ?: return null
        val active = loadActiveMessages(sessionId, session)
        val latestUsage = active.lastOrNull { message ->
            message.role == MessageRole.ASSISTANT && message.tokenUsage != null
        }?.tokenUsage
        val estimate = estimateContextTokens(session, model, provider, active)
        return ContextUsageSnapshot(
            inputTokens = estimate.tokens,
            contextWindowTokens = if (model.contextWindow > 0) model.contextWindow else 128000,
            cacheHitTokens = latestUsage?.cacheHitTokens,
            cacheHitRate = latestUsage?.cacheHitRate,
            providerBaselineTokens = estimate.baselineUsage?.totalInputTokens,
            estimated = estimate.baselineUsage == null,
        )
    }

    override fun stop(sessionId: String) {
        val jobs: List<Job>
        val streamSnapshots: List<Pair<AssistantStream, Message>>
        synchronized(stateLock) {
            jobs = sessionJobs[sessionId]?.toList().orEmpty()
            streamSnapshots = activeStreams.values
                .filter { it.sessionId == sessionId }
                .map { stream -> stream to stream.markStopped() }
        }
        jobs.forEach { it.cancel() }

        val persistJobs = streamSnapshots.map { (stream, snapshot) ->
            scope.launch {
                withContext(NonCancellable) {
                    runCatching { stream.persistFinal(snapshot) }
                }
            }
        }

        val trackedIds = streamSnapshots.map { it.second.id }.toSet()
        scope.launch {
            withTimeoutOrNull(5_000L) {
                jobs.forEach { job -> runCatching { job.join() } }
                persistJobs.forEach { job -> runCatching { job.join() } }
            }
            withContext(NonCancellable) {
                runCatching {
                    repository.getMessages(sessionId)
                        .filter { it.status == MessageStatus.STREAMING && it.id !in trackedIds }
                        .forEach { message ->
                            repository.updateMessage(message.copy(status = MessageStatus.COMPLETE))
                        }
                }
            }
        }
    }

    private fun launchSessionTask(sessionId: String, block: suspend () -> Unit): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val mutex = synchronized(stateLock) {
                sessionMutexes.getOrPut(sessionId) { Mutex() }
            }
            mutex.withLock {
                block()
            }
        }
        synchronized(stateLock) {
            sessionJobs.getOrPut(sessionId) { mutableListOf() }.add(job)
            _activeSessionIds.value = sessionJobs.keys.toSet()
        }
        job.invokeOnCompletion {
            synchronized(stateLock) {
                val jobs = sessionJobs[sessionId]
                if (jobs != null) {
                    jobs.remove(job)
                    if (jobs.isEmpty()) {
                        sessionJobs.remove(sessionId)
                        sessionMutexes.remove(sessionId)
                    }
                }
                _activeSessionIds.value = sessionJobs.keys.toSet()
            }
        }
        job.start()
        return job
    }

    fun onBackgroundTaskFinished(completion: BackgroundTaskCompletion) {
        val sessionId = completion.info.sessionId
        if (sessionId.isBlank()) return
        synchronized(stateLock) {
            pendingBackgroundNotifications
                .getOrPut(sessionId) { mutableListOf() }
                .add(completion)
        }
        scheduleBackgroundNotificationDelivery(sessionId)
    }

    private fun scheduleBackgroundNotificationDelivery(sessionId: String) {
        val shouldLaunch = synchronized(stateLock) {
            when {
                sessionId in activeTurnSessions -> false
                sessionId in scheduledNotificationSessions -> false
                pendingBackgroundNotifications[sessionId].isNullOrEmpty() -> false
                else -> {
                    scheduledNotificationSessions.add(sessionId)
                    true
                }
            }
        }
        if (!shouldLaunch) return
        val job = launchSessionTask(sessionId) {
            deliverBackgroundNotificationsTurn(sessionId)
        }
        job.invokeOnCompletion {
            val reschedule = synchronized(stateLock) {
                scheduledNotificationSessions.remove(sessionId)
                sessionId !in activeTurnSessions &&
                    !pendingBackgroundNotifications[sessionId].isNullOrEmpty()
            }
            if (reschedule) scheduleBackgroundNotificationDelivery(sessionId)
        }
    }

    private fun markTurnActive(sessionId: String) {
        synchronized(stateLock) { activeTurnSessions.add(sessionId) }
    }

    private fun finishTurn(sessionId: String) {
        val shouldSchedule = synchronized(stateLock) {
            activeTurnSessions.remove(sessionId)
            sessionId !in scheduledNotificationSessions &&
                !pendingBackgroundNotifications[sessionId].isNullOrEmpty()
        }
        if (shouldSchedule) scheduleBackgroundNotificationDelivery(sessionId)
    }

    private suspend fun drainPendingBackgroundNotifications(sessionId: String): Int {
        val completions = synchronized(stateLock) {
            val list = pendingBackgroundNotifications[sessionId].orEmpty().toList()
            pendingBackgroundNotifications.remove(sessionId)
            list
        }
        if (completions.isEmpty()) return 0
        withContext(NonCancellable) {
            completions.forEach { completion ->
                repository.appendMessage(
                    Message(
                        sessionId = sessionId,
                        role = MessageRole.USER,
                        content = buildBackgroundTaskNotificationContent(completion),
                        status = MessageStatus.COMPLETE,
                        createdAt = System.currentTimeMillis(),
                    )
                )
            }
        }
        return completions.size
    }

    private fun dropPendingBackgroundNotifications(sessionId: String) {
        synchronized(stateLock) { pendingBackgroundNotifications.remove(sessionId) }
    }

    private fun buildBackgroundTaskNotificationContent(completion: BackgroundTaskCompletion): String {
        val info = completion.info
        val statusLabel = when (info.status) {
            BackgroundTaskStatus.RUNNING -> "运行中"
            BackgroundTaskStatus.COMPLETED -> "已完成"
            BackgroundTaskStatus.FAILED -> "失败"
            BackgroundTaskStatus.KILLED -> "已终止"
        }
        val output = completion.output.trim()
        val limitedOutput = if (output.length > MAX_BACKGROUND_NOTIFICATION_CHARS) {
            output.take(MAX_BACKGROUND_NOTIFICATION_CHARS) +
                "\n…（输出已截断，共 ${output.length} 字符；可调用 background_task_output 查看完整输出）"
        } else {
            output
        }
        return buildString {
            appendLine("【后台任务通知】（系统自动插入，非用户输入）")
            appendLine("任务ID：${info.id}")
            appendLine("工具：${info.toolName}")
            if (info.description.isNotBlank()) appendLine("任务描述：${info.description}")
            appendLine("状态：$statusLabel")
            info.exitCode?.let { appendLine("退出码：$it") }
            appendLine("结果输出：")
            append(limitedOutput.ifEmpty { "（无输出）" })
            appendLine()
            append("请根据后台任务结果继续处理；如需完整输出可调用 background_task_output。")
        }
    }

    private suspend fun deliverBackgroundNotificationsTurn(sessionId: String) {
        markTurnActive(sessionId)
        try {
            val session = repository.getSession(sessionId)
            if (session == null || session.archived) {
                dropPendingBackgroundNotifications(sessionId)
                return
            }
            recoverInterruptedToolCalls(sessionId)
            val model = repository.getModel(session.modelId)
            if (model == null) {
                dropPendingBackgroundNotifications(sessionId)
                appendSystemError(sessionId, "无法处理后台任务通知：未找到模型配置（${session.modelId}）")
                return
            }
            val provider = repository.getProvider(model.providerId)
            if (provider == null) {
                dropPendingBackgroundNotifications(sessionId)
                appendSystemError(sessionId, "无法处理后台任务通知：未找到供应商配置（${model.providerId}）")
                return
            }
            val workspace = repository.getWorkspace(session.workspaceId)
            if (workspace == null) {
                dropPendingBackgroundNotifications(sessionId)
                appendSystemError(sessionId, "无法处理后台任务通知：未找到工作区（${session.workspaceId}）")
                return
            }
            val effectiveWorkspace = resolveWorkspaceForSession(workspace)
            val tools = toolExecutor.definitions()
            val toolContext = ToolContext(effectiveWorkspace, sessionId)
            val systemPrompt = buildSystemPrompt(workspace, effectiveWorkspace, tools)
            val activeSession = syncInstructionReminders(session, effectiveWorkspace)
            val injected = drainPendingBackgroundNotifications(sessionId)
            if (injected == 0) return
            executeConversationRounds(
                sessionId = sessionId,
                model = model,
                provider = provider,
                effectiveWorkspace = effectiveWorkspace,
                tools = tools,
                toolContext = toolContext,
                systemPrompt = systemPrompt,
                initialSession = activeSession,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            dropPendingBackgroundNotifications(sessionId)
            appendSystemError(sessionId, "处理后台任务通知失败：${friendlyError(t)}")
        } finally {
            finishTurn(sessionId)
        }
    }

    private suspend fun runSendMessage(sessionId: String, draft: UserMessageDraft) {
        markTurnActive(sessionId)
        try {
            runUserTurnInternal(sessionId, draft)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            appendSystemError(sessionId, "处理消息失败：${friendlyError(t)}")
        } finally {
            finishTurn(sessionId)
        }
    }

    private suspend fun runUserTurnInternal(sessionId: String, draft: UserMessageDraft) {
        val session = repository.getSession(sessionId)
        if (session == null) {
            appendSystemError(sessionId, "无法发送消息：会话不存在")
            return
        }
        if (session.archived) {
            return
        }
        recoverInterruptedToolCalls(sessionId)
        val model = repository.getModel(session.modelId)
        if (model == null) {
            appendSystemError(sessionId, "无法发送消息：未找到模型配置（${session.modelId}）")
            return
        }
        val provider = repository.getProvider(model.providerId)
        if (provider == null) {
            appendSystemError(sessionId, "无法发送消息：未找到供应商配置（${model.providerId}）")
            return
        }
        val now = System.currentTimeMillis()
        val workspace = repository.getWorkspace(session.workspaceId)
        if (workspace == null) {
            appendSystemError(sessionId, "无法发送消息：未找到工作区（${session.workspaceId}）")
            return
        }
        val tools = toolExecutor.definitions()
        val effectiveWorkspace = resolveWorkspaceForSession(workspace)
        val toolContext = ToolContext(effectiveWorkspace, sessionId)
        val systemPrompt = buildSystemPrompt(workspace, effectiveWorkspace, tools)

        val activeSession: Session = syncInstructionReminders(session, effectiveWorkspace)
        repository.appendMessage(
            Message(
                sessionId = sessionId,
                role = MessageRole.USER,
                content = draft.text,
                attachments = draft.attachments,
                status = MessageStatus.COMPLETE,
                createdAt = now,
            ),
        )
        executeConversationRounds(
            sessionId = sessionId,
            model = model,
            provider = provider,
            effectiveWorkspace = effectiveWorkspace,
            tools = tools,
            toolContext = toolContext,
            systemPrompt = systemPrompt,
            initialSession = activeSession,
        )
    }

    private suspend fun editUserMessageAndRegenerateInternal(
        sessionId: String,
        messageId: Long,
        content: String,
    ) {
        markTurnActive(sessionId)
        try {
            val session = repository.getSession(sessionId)
            if (session == null) {
                appendSystemError(sessionId, "无法修改消息：会话不存在")
                return
            }
            if (session.archived) {
                return
            }
            val messages = repository.getMessages(sessionId)
            val target = messages.firstOrNull { it.id == messageId }
            if (target == null) {
                appendSystemError(sessionId, "无法修改消息：消息不存在或已被删除")
                return
            }
            if (!SessionHistoryPolicy.isEditableUserMessage(target)) {
                appendSystemError(sessionId, "无法修改消息：只能修改普通用户消息")
                return
            }
            val trimmed = content.trim()
            if (trimmed.isEmpty() && target.attachments.isEmpty()) {
                appendSystemError(sessionId, "无法修改消息：内容不能为空")
                return
            }
            val model = repository.getModel(session.modelId)
            if (model == null) {
                appendSystemError(sessionId, "无法修改消息：未找到模型配置（${session.modelId}）")
                return
            }
            val provider = repository.getProvider(model.providerId)
            if (provider == null) {
                appendSystemError(sessionId, "无法修改消息：未找到供应商配置（${model.providerId}）")
                return
            }
            val workspace = repository.getWorkspace(session.workspaceId)
            if (workspace == null) {
                appendSystemError(sessionId, "无法修改消息：未找到工作区（${session.workspaceId}）")
                return
            }
            val remaining = messages.filter { it.id < messageId }
            val newStart = SessionHistoryPolicy.latestSummaryId(remaining)
            val resetHashes = SessionHistoryPolicy.shouldResetInstructionHashesForEdit(messages, messageId)
            val updatedSession = session.copy(
                contextStartMessageId = newStart,
                instructionHashesJson = if (resetHashes) "{}" else session.instructionHashesJson,
                updatedAt = System.currentTimeMillis(),
            )
            withContext(NonCancellable) {
                repository.deleteMessagesFromAndSaveSession(updatedSession, messageId)
            }
            currentCoroutineContext().ensureActive()
            runUserTurnInternal(
                sessionId = sessionId,
                draft = UserMessageDraft(
                    text = trimmed,
                    attachments = target.attachments,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            appendSystemError(sessionId, "修改消息失败：${friendlyError(t)}")
        } finally {
            finishTurn(sessionId)
        }
    }

    private suspend fun executeConversationRounds(
        sessionId: String,
        model: ModelConfig,
        provider: ProviderConfig,
        effectiveWorkspace: Workspace,
        tools: List<ToolDefinition>,
        toolContext: ToolContext,
        systemPrompt: String,
        initialSession: Session,
    ) {
        var currentStream: AssistantStream? = null
        try {
            var activeSession = initialSession
            while (true) {
                val stepLimit = ToolStepLimit.clamp(maxToolSteps.value)
                var step = 0
                var finalWithoutTools = false
                var endedWithError = false
                while (step < stepLimit) {
                    step++
                    currentCoroutineContext().ensureActive()
                    activeSession = repository.getSession(sessionId) ?: activeSession
                    activeSession = syncInstructionReminders(activeSession, effectiveWorkspace)
                    // 安全边界：每步模型请求前插入后台任务通知，位于上一步工具结果之后
                    drainPendingBackgroundNotifications(sessionId)
                    val activeMessages = loadActiveMessages(sessionId, activeSession)
                    val apiMessages = buildList {
                        add(ApiMessage(role = MessageRole.SYSTEM, content = systemPrompt))
                        addAll(activeMessages.map { it.toApiMessage() })
                    }

                    val assistantCreatedAt = System.currentTimeMillis()
                    val initialMessage = Message(
                        sessionId = sessionId,
                        role = MessageRole.ASSISTANT,
                        status = MessageStatus.STREAMING,
                        createdAt = assistantCreatedAt,
                    )
                    val messageId = repository.appendMessage(initialMessage)
                    val stream = AssistantStream(
                        repository = repository,
                        sessionId = sessionId,
                        initialMessage = initialMessage.copy(id = messageId),
                    )
                    currentStream = stream
                    synchronized(stateLock) { activeStreams[messageId] = stream }

                    var stepSucceeded = false
                    var toolCalls: List<ToolCall> = emptyList()
                    val requestFingerprint = buildRequestFingerprint(
                        provider = provider,
                        model = model,
                        tools = tools,
                        systemPrompt = systemPrompt,
                        reasoningLevel = activeSession.reasoningLevel,
                    )
                    try {
                        gateway.streamChat(
                            provider = provider,
                            model = model,
                            messages = apiMessages,
                            tools = tools,
                            sessionId = sessionId,
                            reasoningLevel = activeSession.reasoningLevel,
                        ).collect { event ->
                            when (event) {
                                is ChatEvent.TextDelta -> {
                                    stream.appendText(event.text)
                                    stream.flushIfDue()
                                }
                                is ChatEvent.ReasoningDelta -> {
                                    stream.appendReasoning(event.text)
                                    stream.flushIfDue()
                                }
                                is ChatEvent.ToolCallDelta -> {
                                    stream.applyToolCall(
                                        index = event.index,
                                        id = event.id,
                                        name = event.name,
                                        argumentsDelta = event.argumentsDelta,
                                    )
                                    stream.flushIfDue()
                                }
                                is ChatEvent.ProviderContent -> {
                                    stream.setProviderContent(event.contentJson)
                                    stream.flushIfDue(force = true)
                                }
                                is ChatEvent.Usage -> {
                                    stream.setUsage(event.usage.copy(requestFingerprint = requestFingerprint))
                                    stream.flushIfDue(force = true)
                                }
                                is ChatEvent.Finished -> Unit
                            }
                        }
                        val snapshot = stream.markCompleted()
                        withContext(NonCancellable) { runCatching { stream.persistFinal(snapshot) } }
                        stepSucceeded = true
                        toolCalls = stream.toolCallsSnapshot()
                    } catch (e: CancellationException) {
                        val snapshot = stream.markStopped()
                        withContext(NonCancellable) { runCatching { stream.persistFinal(snapshot) } }
                        throw e
                    } catch (t: Throwable) {
                        val snapshot = stream.markError(friendlyError(t))
                        withContext(NonCancellable) { runCatching { stream.persistFinal(snapshot) } }
                    } finally {
                        synchronized(stateLock) { activeStreams.remove(messageId) }
                        if (currentStream === stream) currentStream = null
                    }

                    if (!stepSucceeded) {
                        endedWithError = true
                        break
                    }

                    if (toolCalls.isEmpty()) {
                        finalWithoutTools = true
                        break
                    }

                    val toolAttachments = mutableListOf<Pair<String, Attachment>>()
                    for (call in toolCalls) {
                        currentCoroutineContext().ensureActive()
                        val result = try {
                            toolExecutor.execute(call, toolContext)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            ToolResult(
                                content = "工具执行失败：${friendlyError(t)}",
                                isError = true,
                            )
                        }
                        repository.appendMessage(
                            Message(
                                sessionId = sessionId,
                                role = MessageRole.TOOL,
                                content = result.content,
                                toolCallId = call.id,
                                toolName = call.name,
                                toolArguments = call.argumentsJson,
                                status = MessageStatus.COMPLETE,
                                createdAt = System.currentTimeMillis(),
                            ),
                        )
                        if (!result.isError && result.attachments.isNotEmpty()) {
                            result.attachments.forEach { attachment ->
                                toolAttachments.add(call.id to attachment)
                            }
                        }
                    }
                    if (toolAttachments.isNotEmpty()) {
                        val reminderContent = buildString {
                            appendLine("<system-reminder>")
                            appendLine("以下图片由对应工具调用读取，已作为附件附在本消息中：")
                            toolAttachments.forEach { (callId, attachment) ->
                                appendLine("- callId: $callId, path: ${attachment.path}")
                            }
                            append("</system-reminder>")
                        }
                        repository.appendMessage(
                            Message(
                                sessionId = sessionId,
                                role = MessageRole.USER,
                                content = reminderContent,
                                attachments = toolAttachments.map { it.second },
                                status = MessageStatus.COMPLETE,
                                createdAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                    activeSession = maybeAutoCompress(sessionId, activeSession, model, provider)
                }
                val injected = drainPendingBackgroundNotifications(sessionId)
                if (finalWithoutTools && injected > 0 && !endedWithError) {
                    continue
                }
                if (finalWithoutTools) {
                    scheduleAutoTitleGeneration(sessionId)
                    activeSession = maybeAutoCompress(sessionId, activeSession, model, provider)
                }
                break
            }
        } catch (e: CancellationException) {
            currentStream?.let { stream ->
                val snapshot = stream.markStopped()
                withContext(NonCancellable) { runCatching { stream.persistFinal(snapshot) } }
                synchronized(stateLock) { activeStreams.remove(stream.messageId) }
            }
            throw e
        } finally {
            currentStream?.let { stream ->
                synchronized(stateLock) { activeStreams.remove(stream.messageId) }
            }
        }
    }

    override fun generateTitle(sessionId: String): Job = titleScope.launch {
        var claimed = false
        try {
            val initial = repository.getSession(sessionId) ?: return@launch
            if (initial.archived) return@launch
            if (isTitleGenerating(sessionId)) return@launch
            val source = loadTitleSource(sessionId)
            if (source == null) {
                _titleGenerationEvents.tryEmit(TitleGenerationEvent.NoContent(sessionId))
                return@launch
            }
            if (!acquireTitleGeneration(sessionId)) return@launch
            claimed = true
            val session = consumeAutoTitleOpportunity(sessionId, checkAutoEligibility = false)
                ?: return@launch
            val title = requestGeneratedTitle(session, source)
            if (title == null) {
                _titleGenerationEvents.tryEmit(
                    TitleGenerationEvent.Failed(sessionId, "模型未返回有效标题"),
                )
                return@launch
            }
            saveGeneratedTitle(sessionId, title)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            _titleGenerationEvents.tryEmit(
                TitleGenerationEvent.Failed(sessionId, friendlyError(t)),
            )
        } finally {
            if (claimed) releaseTitleGeneration(sessionId)
        }
    }

    private fun scheduleAutoTitleGeneration(sessionId: String) {
        titleScope.launch {
            var claimed = false
            try {
                val initial = repository.getSession(sessionId) ?: return@launch
                if (!canAutoGenerateTitle(initial)) return@launch
                if (!acquireTitleGeneration(sessionId)) return@launch
                claimed = true
                val session = consumeAutoTitleOpportunity(sessionId, checkAutoEligibility = true)
                    ?: return@launch
                val source = loadTitleSource(sessionId) ?: return@launch
                val title = requestGeneratedTitle(session, source) ?: return@launch
                saveGeneratedTitle(sessionId, title)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                if (claimed) releaseTitleGeneration(sessionId)
            }
        }
    }

    private fun canAutoGenerateTitle(session: Session): Boolean =
        !session.archived &&
            session.autoGenerateTitle &&
            !session.autoTitleUsed &&
            !session.titleCustomized &&
            !session.titleLocked

    private fun isTitleGenerating(sessionId: String): Boolean =
        sessionId in _titleGenerationSessionIds.value

    private fun acquireTitleGeneration(sessionId: String): Boolean = synchronized(titleLock) {
        if (!titleInFlight.add(sessionId)) {
            false
        } else {
            _titleGenerationSessionIds.value = titleInFlight.toSet()
            true
        }
    }

    private fun releaseTitleGeneration(sessionId: String) {
        synchronized(titleLock) {
            if (titleInFlight.remove(sessionId)) {
                _titleGenerationSessionIds.value = titleInFlight.toSet()
            }
        }
    }

    private suspend fun consumeAutoTitleOpportunity(
        sessionId: String,
        checkAutoEligibility: Boolean,
    ): Session? = withContext(NonCancellable) {
        val latest = repository.getSession(sessionId) ?: return@withContext null
        if (latest.archived) return@withContext null
        if (checkAutoEligibility && !canAutoGenerateTitle(latest)) return@withContext null
        if (!latest.autoTitleUsed) {
            repository.saveSession(latest.copy(autoTitleUsed = true))
        }
        latest.copy(autoTitleUsed = true)
    }

    private suspend fun saveGeneratedTitle(sessionId: String, title: String): Boolean =
        withContext(NonCancellable) {
            val latest = repository.getSession(sessionId) ?: return@withContext false
            if (latest.archived) return@withContext false
            repository.saveSession(latest.copy(title = title, titleLocked = true))
            true
        }

    private suspend fun requestGeneratedTitle(
        session: Session,
        source: TitleSource,
    ): String? {
        val model = repository.getModel(session.modelId)
            ?: throw IllegalStateException("未找到模型配置（${session.modelId}）")
        val provider = repository.getProvider(model.providerId)
            ?: throw IllegalStateException("未找到供应商配置（${model.providerId}）")
        val request = listOf(
            ApiMessage(role = MessageRole.SYSTEM, content = TITLE_SYSTEM_PROMPT),
            ApiMessage(
                role = MessageRole.USER,
                content = buildString {
                    append("用户：")
                    append(source.userText.ifBlank { "（无文本）" })
                    if (source.assistantText.isNotBlank()) {
                        append("\n\n助手：")
                        append(source.assistantText)
                    }
                    append("\n\n请只输出会话标题。")
                },
            ),
        )
        val titleModel = model.copy(
            maxOutputTokens = model.maxOutputTokens
                .coerceAtMost(TITLE_MAX_OUTPUT_TOKENS)
                .coerceAtLeast(1),
        )
        val titleBuilder = StringBuilder()
        gateway.streamChat(
            provider = provider,
            model = titleModel,
            messages = request,
            tools = emptyList(),
            sessionId = session.id,
            reasoningLevel = null,
        ).collect { event ->
            if (event is ChatEvent.TextDelta) {
                titleBuilder.append(event.text)
            }
        }
        return sanitizeGeneratedTitle(titleBuilder.toString()).ifEmpty { null }
    }

    private suspend fun loadTitleSource(sessionId: String): TitleSource? {
        val messages = repository.getMessages(sessionId)
        val userMessage = messages.firstOrNull { message ->
            message.role == MessageRole.USER &&
                message.status == MessageStatus.COMPLETE &&
                !message.content.trimStart().startsWith("<system-reminder>")
        }
        val assistantMessage = messages.firstOrNull { message ->
            message.role == MessageRole.ASSISTANT &&
                message.status == MessageStatus.COMPLETE &&
                message.content.isNotBlank() &&
                message.toolCalls.isEmpty()
        } ?: messages.firstOrNull { message ->
            message.role == MessageRole.ASSISTANT &&
                message.status == MessageStatus.COMPLETE &&
                message.content.isNotBlank()
        }
        val userText = userMessage?.let { buildTitleUserText(it) }.orEmpty()
        val assistantText = assistantMessage?.content
            ?.trim()
            ?.let { truncateUnicode(it, MAX_TITLE_SOURCE_CHARS) }
            .orEmpty()
        if (userText.isBlank() && assistantText.isBlank()) return null
        return TitleSource(userText = userText, assistantText = assistantText)
    }

    private fun buildTitleUserText(message: Message): String {
        val builder = StringBuilder()
        val content = message.content.trim()
        if (content.isNotEmpty()) {
            builder.append(content)
        }
        message.attachments.forEach { attachment ->
            val text = attachment.textContent?.trim().orEmpty()
            val part = text.ifEmpty {
                val name = attachment.displayName.trim().ifEmpty {
                    attachment.path.substringAfterLast('/').trim()
                }
                if (name.isEmpty()) "" else "附件：$name"
            }
            if (part.isNotEmpty()) {
                if (builder.isNotEmpty()) builder.append('\n')
                builder.append(part)
            }
        }
        return truncateUnicode(builder.toString(), MAX_TITLE_SOURCE_CHARS)
    }

    private fun sanitizeGeneratedTitle(raw: String): String {
        val normalized = raw.replace(Regex("```[A-Za-z0-9_+-]*"), "\n")
        var text = normalized.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return ""
        text = text.replace(Regex("[`*_~]+"), " ")
        text = text.replace(Regex("^\\s*#+\\s*"), "")
        val prefixRegex = Regex("^(会话标题|对话标题|标题|title)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
        var previous: String
        do {
            previous = text
            text = prefixRegex.replace(text, "").trim()
            text = text.trim(
                '"', '\'', '`', '“', '”', '‘', '’', '「', '」', '『', '』', '《', '》', ' ',
            )
            text = text.replace(Regex("^\\s*#+\\s*"), "")
        } while (text != previous && text.isNotEmpty())
        text = text.replace(Regex("\\s+"), " ").trim()
        return truncateUnicode(text, MAX_TITLE_LENGTH).trim()
    }

    private fun truncateUnicode(text: String, maxCodePoints: Int): String {
        if (text.isEmpty() || maxCodePoints <= 0) return ""
        val count = text.codePointCount(0, text.length)
        if (count <= maxCodePoints) return text
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
    }

    private data class TitleSource(
        val userText: String,
        val assistantText: String,
    )

    private suspend fun recoverInterruptedToolCalls(sessionId: String) {
        withContext(NonCancellable) {
            val messages = repository.getMessages(sessionId)
            if (messages.isEmpty()) return@withContext
            messages
                .filter { it.status == MessageStatus.STREAMING }
                .forEach { message ->
                    repository.updateMessage(message.copy(status = MessageStatus.COMPLETE))
                }
            val answeredCallIds = HashSet<String>()
            messages.forEach { message ->
                if (message.role == MessageRole.TOOL) {
                    message.toolCallId?.takeIf { it.isNotBlank() }?.let { answeredCallIds.add(it) }
                }
            }
            val missingCalls = mutableListOf<ToolCall>()
            messages.forEach { message ->
                if (message.role != MessageRole.ASSISTANT) return@forEach
                message.toolCalls.forEach { call ->
                    if (call.id.isNotBlank() && answeredCallIds.add(call.id)) {
                        missingCalls.add(call)
                    }
                }
            }
            missingCalls.forEach { call ->
                repository.appendMessage(
                    Message(
                        sessionId = sessionId,
                        role = MessageRole.TOOL,
                        content = interruptedToolResultContent(call),
                        toolCallId = call.id,
                        toolName = call.name,
                        toolArguments = call.argumentsJson,
                        status = MessageStatus.COMPLETE,
                        createdAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    private fun interruptedToolResultContent(call: ToolCall): String =
        "未收到工具调用 ${call.name}（callId: ${call.id}）的执行结果：" +
            "应用进程被杀、停止会话或外部中断导致未收到结果。" +
            "这不是工具返回的业务失败，无法判断工具本身是否已执行以及状态如何；需要时请重新调用该工具重试。"

    private suspend fun maybeAutoCompress(
        sessionId: String,
        fallbackSession: Session,
        model: ModelConfig,
        provider: ProviderConfig,
    ): Session {
        val session = repository.getSession(sessionId) ?: fallbackSession
        val active = loadActiveMessages(sessionId, session)
        if (active.isEmpty()) return session
        if (active.all { it.role == MessageRole.SUMMARY }) return session
        val contextWindow = if (model.contextWindow > 0) model.contextWindow else 128000
        val threshold = contextWindow.toDouble() * session.compressionThreshold.toDouble()
        if (threshold <= 0.0) return session
        val estimate = estimateContextTokens(session, model, provider, active)
        if (estimate.tokens.toDouble() <= threshold) return session
        return try {
            compressInternal(session, model, provider, active)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            session
        }
    }

    private suspend fun compressInternal(
        session: Session,
        model: ModelConfig,
        provider: ProviderConfig,
        activeMessages: List<Message>,
    ): Session {
        val summaryRequest = buildList {
            add(ApiMessage(role = MessageRole.SYSTEM, content = SUMMARY_SYSTEM_PROMPT))
            addAll(activeMessages.map { it.toApiMessage() })
            add(
                ApiMessage(
                    role = MessageRole.USER,
                    content = "请基于以上全部有效上下文输出完整总结。",
                ),
            )
        }
        val summaryBuilder = StringBuilder()
        gateway.streamChat(
            provider = provider,
            model = model,
            messages = summaryRequest,
            tools = emptyList(),
            sessionId = session.id,
            reasoningLevel = session.reasoningLevel,
        ).collect { event ->
            if (event is ChatEvent.TextDelta) {
                summaryBuilder.append(event.text)
            }
        }
        val summaryText = summaryBuilder.toString().trim()
        if (summaryText.isEmpty()) {
            throw ModelGatewayException("模型未返回总结内容")
        }
        currentCoroutineContext().ensureActive()
        val now = System.currentTimeMillis()
        return withContext(NonCancellable) {
            val summaryMessage = Message(
                sessionId = session.id,
                role = MessageRole.SUMMARY,
                content = summaryText,
                status = MessageStatus.COMPLETE,
                createdAt = now,
            )
            val summaryId = repository.appendMessage(summaryMessage)
            val currentSession = repository.getSession(session.id) ?: session
            val updated = currentSession.copy(
                contextStartMessageId = summaryId,
                updatedAt = now,
            )
            repository.saveSession(updated)
            val workspace = repository.getWorkspace(updated.workspaceId)
            if (workspace == null) {
                return@withContext updated
            }
            val forced = syncInstructionReminders(
                updated.copy(instructionHashesJson = "{}"),
                resolveWorkspaceForSession(workspace),
            )
            if (forced.instructionHashesJson == "{}") updated else forced
        }
    }

    private fun resolveWorkspaceForSession(workspace: Workspace): Workspace {
        if (!workspace.treeUri.isNullOrBlank()) return workspace
        val usable = workspace.rootPath.isNotBlank() &&
            runCatching { File(workspace.rootPath).isDirectory }.getOrDefault(false)
        return if (usable) workspace else workspace.copy(rootPath = "")
    }

    private fun buildSystemPrompt(
        workspace: Workspace,
        effectiveWorkspace: Workspace,
        tools: List<ToolDefinition>,
    ): String {
        val builder = StringBuilder()
        builder.append("你是运行在移动设备上的编程助手 WMobileAgent。\n")
        builder.append("当前工作区：${workspace.name}\n")
        val hasSafTree = !workspace.treeUri.isNullOrBlank()
        val rootPath = when {
            effectiveWorkspace.rootPath.isNotBlank() -> effectiveWorkspace.rootPath
            hasSafTree -> "（SAF 授权目录）"
            workspace.rootPath.isNotBlank() -> "${workspace.rootPath}（不存在）"
            else -> "（空）"
        }
        builder.append("工作区根目录：$rootPath\n")
        if (hasSafTree) {
            builder.append("当前工作区通过 SAF 目录授权访问（treeUri=${workspace.treeUri}）。\n")
            builder.append(
                "可以正常使用 list_files、read_text、write_text、append_text、replace_text、delete_file、read_image " +
                    "以及 web_fetch（output=file 可写入 SAF 工作区）访问文件（支持相对路径及可映射到工作区的绝对路径），" +
                    "支持中文文件名、嵌套目录和递归列表；" +
                    "目录为空与读取/授权失败会分别返回明确结果，授权失败时不要当作空目录。\n"
            )
            builder.append(
                "注意：python_exec 和 git 依赖直接文件系统路径；若应用未获得“所有文件访问权限”（MANAGE_EXTERNAL_STORAGE），" +
                    "它们无法直接访问 SAF 工作区中的文件，调用会返回权限限制错误。请优先使用上述 SAF 文件工具，" +
                    "或请用户授予“所有文件访问权限”后再使用 python_exec/git。\n"
            )
        } else if (effectiveWorkspace.rootPath.isBlank()) {
            builder.append("注意：当前工作目录为空/目录不存在，无法通过工作区相对路径访问文件，请不要假设该目录可读写。\n")
            builder.append("仍可使用绝对路径读写文件，或请用户修复工作区目录设置。\n")
        }
        builder.append("请在当前工作区内完成用户任务，修改文件前先查看现有内容，不要臆造工具执行结果。\n")
        builder.append(
            "向用户列出文件或目录时，使用 Markdown 链接逐项展示，链接目标使用工具返回的绝对路径，" +
                "例如 [文件名](/绝对/路径/文件名)；不要只列纯文本路径或放进代码块。\n" +
                "提及网页时也使用可点击的 Markdown 链接和完整 http(s) 地址，例如 [网页标题](https://example.com)。\n",
        )
        if (tools.isNotEmpty()) {
            builder.append("\n可用工具：\n")
            tools.forEach { tool ->
                builder.append("- ${tool.name}：${tool.description}\n")
            }
            builder.append("需要读取、搜索、修改文件或执行命令时，请调用对应工具。\n")
        } else {
            builder.append("\n当前没有可用工具，请直接回答用户的编程问题。\n")
        }
        return builder.toString()
    }

    private suspend fun loadActiveMessages(sessionId: String, session: Session): List<Message> {
        val all = repository.getMessages(sessionId)
        if (all.isEmpty()) return emptyList()
        val startId = session.contextStartMessageId
        val startIndex = if (startId == null) {
            0
        } else {
            val exact = all.indexOfFirst { it.id == startId }
            if (exact >= 0) {
                exact
            } else {
                val after = all.indexOfFirst { it.id > startId }
                if (after >= 0) after else all.size
            }
        }
        if (startIndex >= all.size) return emptyList()
        val active = mutableListOf<Message>()
        all.subList(startIndex, all.size).forEach { message ->
            when {
                message.status == MessageStatus.STREAMING -> Unit
                message.status == MessageStatus.ERROR -> {
                    if (message.role == MessageRole.ASSISTANT &&
                        !message.errorText.isNullOrBlank() &&
                        hasGeneratedContent(message)
                    ) {
                        active.add(message)
                        active.add(buildInterruptedReminder(message))
                    }
                }
                message.role == MessageRole.ASSISTANT && !hasGeneratedContent(message) -> Unit
                else -> active.add(message)
            }
        }
        return active
    }

    private fun hasGeneratedContent(message: Message): Boolean =
        message.content.isNotBlank() ||
            message.reasoning.isNotBlank() ||
            !message.providerContentJson.isNullOrBlank() ||
            message.toolCalls.isNotEmpty()

    private fun buildInterruptedReminder(message: Message): Message {
        val error = message.errorText?.trim().orEmpty()
        val content = buildString {
            appendLine("<system-reminder>")
            appendLine("上一条 assistant 回复在流式生成过程中异常中断，错误信息：$error")
            appendLine("以上 assistant 内容不是完整回复，请继续未完成的工作，避免重复已完成的操作；不要把这次中断当作模型主动停止。")
            append("</system-reminder>")
        }
        return Message(
            sessionId = message.sessionId,
            role = MessageRole.REMINDER,
            content = content,
            status = MessageStatus.COMPLETE,
            createdAt = message.createdAt,
        )
    }

    private fun Message.toApiMessage(): ApiMessage = ApiMessage(
        role = role,
        content = content,
        reasoning = reasoning,
        providerContentJson = providerContentJson,
        attachments = attachments,
        toolCalls = toolCalls,
        toolCallId = toolCallId,
        toolName = toolName,
    )

    private suspend fun syncInstructionReminders(session: Session, workspace: Workspace): Session {
        val oldHashes = decodeInstructionHashes(session.instructionHashesJson)
        val snapshot = loadInstructionSnapshot(workspace)
        val newHashes = LinkedHashMap<String, String>()
        val reminderSections = mutableListOf<String>()

        snapshot.files.values.forEach { entry ->
            val oldHash = oldHashes[entry.path]
            when {
                oldHash == null -> {
                    newHashes[entry.path] = entry.hash
                    reminderSections.add(
                        buildString {
                            appendLine("工作区指令文件：${entry.path}")
                            appendLine("SHA256：${entry.hash}")
                            appendLine("以下为该文件的完整内容，请始终遵守：")
                            appendLine("<<<")
                            appendLine(entry.content)
                            append(">>>")
                        },
                    )
                }

                oldHash != entry.hash -> {
                    newHashes[entry.path] = entry.hash
                    reminderSections.add(
                        buildString {
                            appendLine("工作区指令文件已更新：${entry.path}")
                            appendLine("SHA256：${entry.hash}")
                            appendLine("注意：以下新规则替代同路径旧规则，请以本提醒为准。")
                            appendLine("以下为该文件的完整内容：")
                            appendLine("<<<")
                            appendLine(entry.content)
                            append(">>>")
                        },
                    )
                }

                else -> {
                    newHashes[entry.path] = entry.hash
                }
            }
        }

        oldHashes.forEach { (path, oldHash) ->
            if (path in newHashes) return@forEach
            val stillExists = path in snapshot.failedPaths ||
                runCatching { File(path).exists() }.getOrDefault(false)
            if (stillExists) {
                newHashes[path] = oldHash
            } else {
                reminderSections.add(
                    buildString {
                        appendLine("工作区指令文件已删除：$path")
                        appendLine("注意：该路径的旧规则已失效，请不要再遵循旧规则。")
                        append("旧 SHA256：$oldHash")
                    },
                )
            }
        }

        if (reminderSections.isNotEmpty()) {
            val content = buildString {
                appendLine("<system-reminder>")
                reminderSections.forEach { section ->
                    appendLine(section)
                    appendLine()
                }
                append("</system-reminder>")
            }
            repository.appendMessage(
                Message(
                    sessionId = session.id,
                    role = MessageRole.REMINDER,
                    content = content,
                    status = MessageStatus.COMPLETE,
                    createdAt = System.currentTimeMillis(),
                ),
            )
        }

        val encoded = encodeInstructionHashes(newHashes)
        if (encoded != session.instructionHashesJson) {
            val updated = session.copy(
                instructionHashesJson = encoded,
                updatedAt = System.currentTimeMillis(),
            )
            repository.saveSession(updated)
            return updated
        }
        return session
    }

    private fun loadInstructionSnapshot(workspace: Workspace): InstructionSnapshot {
        val candidates = buildList {
            globalDirectory?.let { add(File(it, INSTRUCTION_FILE_NAME)) }
            if (workspace.rootPath.isNotBlank()) {
                val rootDir = runCatching { File(workspace.rootPath).canonicalFile }.getOrNull()
                if (rootDir != null && runCatching { rootDir.isDirectory }.getOrDefault(false)) {
                    add(File(rootDir, INSTRUCTION_FILE_NAME))
                }
            }
        }
        val files = LinkedHashMap<String, InstructionFile>()
        val failedPaths = LinkedHashSet<String>()
        val seenPaths = HashSet<String>()
        candidates.forEach { file ->
            val path = runCatching { file.absoluteFile.path }.getOrNull() ?: return@forEach
            if (!seenPaths.add(path)) return@forEach
            val exists = runCatching { file.exists() }.getOrDefault(false)
            if (!exists) return@forEach
            try {
                if (!file.isFile) {
                    failedPaths.add(path)
                    return@forEach
                }
                val bytes = file.readBytes()
                files[path] = InstructionFile(
                    path = path,
                    hash = sha256Hex(bytes),
                    content = String(bytes, Charsets.UTF_8),
                )
            } catch (_: Exception) {
                failedPaths.add(path)
            }
        }
        return InstructionSnapshot(files = files, failedPaths = failedPaths)
    }

    private fun decodeInstructionHashes(raw: String): Map<String, String> =
        runCatching { instructionJson.decodeFromString(instructionHashSerializer, raw) }
            .getOrDefault(emptyMap())

    private fun encodeInstructionHashes(hashes: Map<String, String>): String =
        instructionJson.encodeToString(instructionHashSerializer, hashes.toSortedMap())

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val builder = StringBuilder(digest.size * 2)
        digest.forEach { byte ->
            val value = byte.toInt() and 0xFF
            builder.append(HEX_CHARS[value ushr 4])
            builder.append(HEX_CHARS[value and 0x0F])
        }
        return builder.toString()
    }

    private data class EstimatedContext(
        val tokens: Long,
        val baselineUsage: TokenUsage?,
    )

    private suspend fun estimateContextTokens(
        session: Session,
        model: ModelConfig,
        provider: ProviderConfig,
        active: List<Message>,
    ): EstimatedContext {
        val tools = toolExecutor.definitions()
        val workspace = repository.getWorkspace(session.workspaceId)
        val systemPrompt = workspace?.let {
            buildSystemPrompt(it, resolveWorkspaceForSession(it), tools)
        }.orEmpty()
        val fingerprint = buildRequestFingerprint(
            provider = provider,
            model = model,
            tools = tools,
            systemPrompt = systemPrompt,
            reasoningLevel = session.reasoningLevel,
        )
        val latestUsage = active.withIndex().lastOrNull { (_, message) ->
            message.role == MessageRole.ASSISTANT && message.tokenUsage != null
        }
        if (latestUsage != null) {
            val usage = latestUsage.value.tokenUsage!!
            if (usage.requestFingerprint == fingerprint) {
                val suffix = estimateTokens(
                    messages = active.subList(latestUsage.index, active.size),
                    provider = provider,
                    model = model,
                    toolsPresent = tools.isNotEmpty(),
                    systemPrompt = "",
                    tools = emptyList(),
                    includeRequestOverhead = false,
                )
                return EstimatedContext(
                    tokens = usage.totalInputTokens + suffix,
                    baselineUsage = usage,
                )
            }
        }
        return EstimatedContext(
            tokens = estimateTokens(
                messages = active,
                provider = provider,
                model = model,
                toolsPresent = tools.isNotEmpty(),
                systemPrompt = systemPrompt,
                tools = tools,
                includeRequestOverhead = true,
            ),
            baselineUsage = null,
        )
    }

    private fun buildRequestFingerprint(
        provider: ProviderConfig,
        model: ModelConfig,
        tools: List<ToolDefinition>,
        systemPrompt: String,
        reasoningLevel: String?,
    ): String {
        val canonical = buildString {
            append(provider.id).append('\u0000')
            append(provider.protocol.name).append('\u0000')
            append(provider.baseUrl).append('\u0000')
            append(model.remoteId).append('\u0000')
            append(model.supportsImages).append('\u0000')
            append(reasoningLevel.orEmpty()).append('\u0000')
            append(systemPrompt).append('\u0000')
            tools.forEach { tool ->
                append(tool.name).append('\u0001')
                append(tool.description).append('\u0001')
                append(tool.parameters.toString()).append('\u0002')
            }
        }
        return sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    private fun estimateTokens(
        messages: List<Message>,
        provider: ProviderConfig,
        model: ModelConfig,
        toolsPresent: Boolean,
        systemPrompt: String,
        tools: List<ToolDefinition>,
        includeRequestOverhead: Boolean,
    ): Long {
        var cjk = 0L
        var other = 0L
        var extra = 0L

        fun count(text: String?) {
            if (text.isNullOrEmpty()) return
            for (ch in text) {
                if (isCjk(ch)) cjk++ else other++
            }
        }

        fun collectRawStrings(element: JsonElement, output: MutableList<String>) {
            when (element) {
                is JsonPrimitive -> if (element.isString) output.add(element.content)
                is JsonArray -> element.forEach { collectRawStrings(it, output) }
                is JsonObject -> element.values.forEach { collectRawStrings(it, output) }
            }
        }

        val replayReasoningContent = ReasoningReplayPolicy.shouldReplayReasoningContent(
            provider = provider,
            model = model,
            toolsPresent = toolsPresent,
        )
        if (includeRequestOverhead) {
            count(systemPrompt)
            tools.forEach { tool ->
                count(tool.name)
                count(tool.description)
                count(tool.parameters.toString())
                extra += 16
            }
            extra += 256
        }
        messages.forEach { message ->
            count(message.content)
            if (message.role == MessageRole.ASSISTANT) {
                when (provider.protocol) {
                    ApiProtocol.ANTHROPIC -> {
                        if (ReasoningReplayPolicy.hasAnthropicContent(message.providerContentJson)) {
                            count(message.reasoning)
                        }
                    }
                    ApiProtocol.OPENAI -> {
                        val rawFields = ReasoningReplayPolicy.replayableOpenAiFields(
                            message.providerContentJson,
                            provider,
                            model,
                        )
                        if (rawFields != null) {
                            val rawStrings = mutableListOf<String>()
                            collectRawStrings(rawFields, rawStrings)
                            rawStrings.forEach { count(it) }
                            val plainReasoning = message.reasoning
                            if (replayReasoningContent &&
                                plainReasoning.isNotEmpty() &&
                                !rawStrings.joinToString("").contains(plainReasoning)
                            ) {
                                count(plainReasoning)
                            }
                        } else if (replayReasoningContent) {
                            count(message.reasoning)
                        }
                    }
                }
            }
            message.toolCalls.forEach { call ->
                count(call.id)
                count(call.name)
                count(call.argumentsJson)
            }
            count(message.toolName)
            count(message.toolArguments)
            message.attachments.forEach { attachment ->
                if (attachment.kind == AttachmentKind.IMAGE) {
                    extra += 1500
                } else {
                    count(attachment.displayName)
                    count(attachment.path)
                    count(attachment.textContent)
                }
            }
            extra += 16
        }
        val estimated = (cjk * 1.8 + other / 2.5 + extra) * 1.1
        return ceil(estimated).toLong().coerceAtLeast(1)
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0x3000..0x303F) ||
            (code in 0xFF00..0xFFEF)
    }

    private suspend fun appendSystemError(sessionId: String, text: String) {
        withContext(NonCancellable) {
            runCatching {
                repository.appendMessage(
                    Message(
                        sessionId = sessionId,
                        role = MessageRole.SYSTEM,
                        content = text,
                        status = MessageStatus.ERROR,
                    ),
                )
            }
        }
    }

    private fun friendlyError(t: Throwable): String {
        val raw = t.message?.trim().orEmpty()
        return when {
            raw.isEmpty() -> "请求模型失败：${t.javaClass.simpleName}"
            raw.any { it.code in 0x4E00..0x9FFF } -> raw
            else -> "请求模型失败：$raw"
        }
    }

    private class AssistantStream(
        private val repository: AgentRepository,
        val sessionId: String,
        private val initialMessage: Message,
    ) {
        val messageId: Long = initialMessage.id
        private val lock = Any()
        private val updateMutex = Mutex()
        private val content = StringBuilder()
        private val reasoning = StringBuilder()
        private val toolCalls = LinkedHashMap<Int, ToolCallAccumulator>()
        private var stopped = false
        private var status = MessageStatus.STREAMING
        private var errorText: String? = initialMessage.errorText
        private var providerContentJson: String? = initialMessage.providerContentJson
        private var tokenUsage: TokenUsage? = initialMessage.tokenUsage
        private var lastSaved: Message = initialMessage
        private var lastFlushAt = System.currentTimeMillis()
        private var lastFlushChars = 0

        private class ToolCallAccumulator {
            var id = ""
            var name = ""
            val arguments = StringBuilder()
        }

        fun appendText(delta: String) {
            if (delta.isEmpty()) return
            synchronized(lock) {
                if (!stopped && status == MessageStatus.STREAMING) {
                    content.append(delta)
                }
            }
        }

        fun appendReasoning(delta: String) {
            if (delta.isEmpty()) return
            synchronized(lock) {
                if (!stopped && status == MessageStatus.STREAMING) {
                    reasoning.append(delta)
                }
            }
        }

        fun applyToolCall(index: Int, id: String?, name: String?, argumentsDelta: String) {
            synchronized(lock) {
                if (stopped || status != MessageStatus.STREAMING) return
                val accumulator = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                if (!id.isNullOrEmpty()) {
                    if (accumulator.id.isEmpty()) accumulator.id = id
                    else if (accumulator.id != id) accumulator.id += id
                }
                if (!name.isNullOrEmpty()) {
                    if (accumulator.name.isEmpty()) accumulator.name = name
                    else if (accumulator.name != name) accumulator.name += name
                }
                if (argumentsDelta.isNotEmpty()) {
                    accumulator.arguments.append(argumentsDelta)
                }
            }
        }

        fun setProviderContent(contentJson: String) {
            if (contentJson.isEmpty()) return
            synchronized(lock) {
                if (!stopped && status == MessageStatus.STREAMING) {
                    providerContentJson = contentJson
                }
            }
        }

        fun setUsage(usage: TokenUsage) {
            synchronized(lock) {
                if (!stopped && status == MessageStatus.STREAMING) {
                    tokenUsage = usage
                }
            }
        }

        fun toolCallsSnapshot(): List<ToolCall> = synchronized(lock) {
            toolCallsSnapshotLocked()
        }

        private fun toolCallsSnapshotLocked(): List<ToolCall> =
            toolCalls.entries
                .sortedBy { it.key }
                .map { (index, accumulator) ->
                    ToolCall(
                        id = accumulator.id.ifBlank { "call_$index" },
                        name = accumulator.name,
                        argumentsJson = accumulator.arguments.toString(),
                    )
                }

        private fun totalCharsLocked(): Int {
            var total = content.length + reasoning.length
            toolCalls.values.forEach { accumulator ->
                total += accumulator.id.length + accumulator.name.length + accumulator.arguments.length
            }
            return total
        }

        private fun buildMessageLocked(): Message = initialMessage.copy(
            content = content.toString(),
            reasoning = reasoning.toString(),
            providerContentJson = providerContentJson,
            tokenUsage = tokenUsage,
            toolCalls = toolCallsSnapshotLocked(),
            status = status,
            errorText = errorText,
        )

        fun markCompleted(): Message = synchronized(lock) {
            if (status == MessageStatus.STREAMING) {
                status = MessageStatus.COMPLETE
            }
            buildMessageLocked()
        }

        fun markError(errorMessage: String): Message = synchronized(lock) {
            if (!stopped) {
                status = MessageStatus.ERROR
                errorText = errorMessage
            }
            buildMessageLocked()
        }

        fun markStopped(): Message = synchronized(lock) {
            stopped = true
            if (status == MessageStatus.STREAMING) {
                status = MessageStatus.COMPLETE
            }
            buildMessageLocked()
        }

        suspend fun flushIfDue(force: Boolean = false) {
            updateMutex.withLock {
                val now = System.currentTimeMillis()
                val snapshot: Message
                var due = false
                synchronized(lock) {
                    val chars = totalCharsLocked()
                    if (force ||
                        now - lastFlushAt >= FLUSH_INTERVAL_MS ||
                        chars - lastFlushChars >= FLUSH_CHAR_THRESHOLD
                    ) {
                        snapshot = buildMessageLocked()
                        due = true
                    } else {
                        snapshot = lastSaved
                    }
                }
                if (!due) return@withLock
                if (snapshot != lastSaved) {
                    repository.updateMessage(snapshot)
                    lastSaved = snapshot
                }
                synchronized(lock) {
                    lastFlushAt = System.currentTimeMillis()
                    lastFlushChars = totalCharsLocked()
                }
            }
        }

        suspend fun persistFinal(message: Message) {
            updateMutex.withLock {
                if (message != lastSaved) {
                    repository.updateMessage(message)
                    lastSaved = message
                }
            }
        }
    }

    private data class InstructionFile(
        val path: String,
        val hash: String,
        val content: String,
    )

    private data class InstructionSnapshot(
        val files: LinkedHashMap<String, InstructionFile>,
        val failedPaths: Set<String>,
    )

    companion object {
        private const val FLUSH_INTERVAL_MS = 50L
        private const val FLUSH_CHAR_THRESHOLD = 256
        private const val INSTRUCTION_FILE_NAME = "AGENTS.md"
        private const val TITLE_MAX_OUTPUT_TOKENS = 1024
        private const val MAX_TITLE_SOURCE_CHARS = 4000
        private const val MAX_TITLE_LENGTH = 40
        private const val MAX_BACKGROUND_NOTIFICATION_CHARS = 12_000
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val instructionJson = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
        private val instructionHashSerializer = MapSerializer(String.serializer(), String.serializer())

        private const val TITLE_SYSTEM_PROMPT =
            "你负责为对话生成简短标题。请根据对话内容提炼主题，输出一个简洁、准确的标题。" +
                "使用与用户消息相同的语言；只输出标题本身，不要包含引号、Markdown、编号、解释或换行，" +
                "最多 40 个字符。"

        private const val SUMMARY_SYSTEM_PROMPT =
            "你负责压缩对话上下文。请基于给出的全部有效上下文生成一份新的工作摘要，必须保留：\n" +
                "1. 用户目标与约束；\n" +
                "2. 已经做出的决策及原因；\n" +
                "3. 已修改或创建的文件路径与改动内容；\n" +
                "4. 当前进度、遇到的问题和未完成事项；\n" +
                "5. 后续待执行步骤。\n" +
                "只输出摘要正文，不要调用任何工具。"
    }
}
