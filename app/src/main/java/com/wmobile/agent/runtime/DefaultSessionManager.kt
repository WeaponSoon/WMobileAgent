package com.wmobile.agent.runtime

import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.network.ApiMessage
import com.wmobile.agent.network.ChatEvent
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.network.ModelGatewayException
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.ceil

class DefaultSessionManager(
    private val repository: AgentRepository,
    private val gateway: ModelGateway,
    private val toolExecutor: ToolExecutor,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : SessionManager {

    private val stateLock = Any()
    private val sessionMutexes = mutableMapOf<String, Mutex>()
    private val sessionJobs = mutableMapOf<String, MutableList<Job>>()
    private val activeStreams = mutableMapOf<Long, AssistantStream>()
    private val _activeSessionIds = MutableStateFlow<Set<String>>(emptySet())
    override val activeSessionIds: StateFlow<Set<String>> = _activeSessionIds.asStateFlow()

    override fun sendMessage(sessionId: String, draft: UserMessageDraft): Job =
        launchSessionTask(sessionId) {
            runSendMessage(sessionId, draft)
        }

    override fun compress(sessionId: String): Job =
        launchSessionTask(sessionId) {
            try {
                val session = repository.getSession(sessionId)
                if (session == null) {
                    appendSystemError(sessionId, "无法压缩上下文：会话不存在")
                    return@launchSessionTask
                }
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

    private suspend fun runSendMessage(sessionId: String, draft: UserMessageDraft) {
        var currentStream: AssistantStream? = null
        try {
            val session = repository.getSession(sessionId)
            if (session == null) {
                appendSystemError(sessionId, "无法发送消息：会话不存在")
                return
            }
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
            val toolContext = ToolContext(workspace, sessionId)
            val systemPrompt = buildSystemPrompt(workspace, tools)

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

            var activeSession: Session = session
            var step = 0
            while (step < MAX_TOOL_STEPS) {
                step++
                currentCoroutineContext().ensureActive()
                activeSession = repository.getSession(sessionId) ?: activeSession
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
                try {
                    gateway.streamChat(
                        provider = provider,
                        model = model,
                        messages = apiMessages,
                        tools = tools,
                        sessionId = sessionId,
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
                    break
                }

                activeSession = maybeAutoCompress(sessionId, activeSession, model, provider)
                if (toolCalls.isEmpty()) {
                    break
                }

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
                    activeSession = maybeAutoCompress(sessionId, activeSession, model, provider)
                }
            }
        } catch (e: CancellationException) {
            currentStream?.let { stream ->
                val snapshot = stream.markStopped()
                withContext(NonCancellable) { runCatching { stream.persistFinal(snapshot) } }
                synchronized(stateLock) { activeStreams.remove(stream.messageId) }
            }
            throw e
        } catch (t: Throwable) {
            appendSystemError(sessionId, "处理消息失败：${friendlyError(t)}")
        } finally {
            currentStream?.let { stream ->
                synchronized(stateLock) { activeStreams.remove(stream.messageId) }
            }
        }
    }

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
        val tokens = estimateTokens(active)
        if (tokens.toDouble() <= threshold) return session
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
            updated
        }
    }

    private fun buildSystemPrompt(workspace: Workspace, tools: List<ToolDefinition>): String {
        val builder = StringBuilder()
        builder.append("你是运行在移动设备上的编程助手 WMobileAgent。\n")
        builder.append("当前工作区：${workspace.name}\n")
        builder.append("工作区根目录：${workspace.rootPath}\n")
        builder.append("请在当前工作区内完成用户任务，修改文件前先查看现有内容，不要臆造工具执行结果。\n")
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
        return all.subList(startIndex, all.size).filter { message ->
            if (message.status == MessageStatus.ERROR || message.status == MessageStatus.STREAMING) {
                false
            } else if (message.role == MessageRole.ASSISTANT &&
                message.content.isEmpty() &&
                message.toolCalls.isEmpty()
            ) {
                false
            } else {
                true
            }
        }
    }

    private fun Message.toApiMessage(): ApiMessage = ApiMessage(
        role = role,
        content = content,
        attachments = attachments,
        toolCalls = toolCalls,
        toolCallId = toolCallId,
        toolName = toolName,
    )

    private fun estimateTokens(messages: List<Message>): Long {
        var cjk = 0L
        var other = 0L
        var extra = 0L

        fun count(text: String?) {
            if (text.isNullOrEmpty()) return
            for (ch in text) {
                if (isCjk(ch)) cjk++ else other++
            }
        }

        messages.forEach { message ->
            count(message.content)
            count(message.reasoning)
            message.toolCalls.forEach { call ->
                count(call.id)
                count(call.name)
                count(call.argumentsJson)
            }
            count(message.toolName)
            count(message.toolArguments)
            message.attachments.forEach { attachment ->
                if (attachment.kind == AttachmentKind.IMAGE) {
                    extra += 350
                } else {
                    count(attachment.displayName)
                    count(attachment.path)
                    count(attachment.textContent)
                }
            }
            extra += 8
        }
        val estimated = cjk * 1.6 + other / 3.0 + extra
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
            toolCalls = toolCallsSnapshotLocked(),
            status = status,
        )

        fun markCompleted(): Message = synchronized(lock) {
            if (status == MessageStatus.STREAMING) {
                status = MessageStatus.COMPLETE
            }
            buildMessageLocked()
        }

        fun markError(errorText: String): Message = synchronized(lock) {
            if (!stopped) {
                status = MessageStatus.ERROR
                if (content.isEmpty()) {
                    content.append(errorText)
                } else {
                    content.append("\n\n").append(errorText)
                }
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

        suspend fun flushIfDue() {
            updateMutex.withLock {
                val now = System.currentTimeMillis()
                val snapshot: Message
                var due = false
                synchronized(lock) {
                    val chars = totalCharsLocked()
                    if (now - lastFlushAt >= FLUSH_INTERVAL_MS ||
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

    companion object {
        private const val MAX_TOOL_STEPS = 32
        private const val FLUSH_INTERVAL_MS = 50L
        private const val FLUSH_CHAR_THRESHOLD = 256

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
