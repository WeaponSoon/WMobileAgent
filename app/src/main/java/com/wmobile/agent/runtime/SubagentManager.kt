package com.wmobile.agent.runtime

import android.content.Context
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.SubagentPreset
import com.wmobile.agent.domain.SubagentPresetRules
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.ToolStepLimit
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.network.ApiMessage
import com.wmobile.agent.network.ChatEvent
import com.wmobile.agent.network.ModelGateway
import com.wmobile.agent.tools.ToolContext
import com.wmobile.agent.tools.ToolDefinition
import com.wmobile.agent.tools.ToolExecutor
import com.wmobile.agent.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

enum class SubagentStatus { RUNNING, COMPLETED, FAILED, CANCELLED }

enum class SubagentTimeoutAction(val wireValue: String) {
    CANCEL("cancel"),
    BACKGROUND("background"),
    ;

    companion object {
        fun parse(raw: String?): SubagentTimeoutAction = when (raw?.trim()?.lowercase()) {
            null, "", "cancel", "terminate", "kill", "取消" -> CANCEL
            "background", "bg", "后台" -> BACKGROUND
            else -> throw IllegalArgumentException("onTimeout 仅支持 cancel 或 background")
        }
    }
}

data class SubagentTaskInfo(
    val id: String,
    val parentSessionId: String,
    val presetId: String,
    val presetName: String,
    val task: String,
    val modelId: String,
    val modelName: String,
    val reasoningLevel: String? = null,
    val status: SubagentStatus = SubagentStatus.RUNNING,
    val backgrounded: Boolean = false,
    val progress: String? = null,
    val timeoutMs: Long = SubagentTimeouts.DEFAULT_LAUNCH_TIMEOUT_MS,
    val timeoutAction: SubagentTimeoutAction = SubagentTimeoutAction.CANCEL,
    val startedAt: Long,
    val finishedAt: Long? = null,
)

data class SubagentSnapshot(
    val info: SubagentTaskInfo,
    val result: String? = null,
    val error: String? = null,
) {
    val finished: Boolean get() = info.status != SubagentStatus.RUNNING
}

data class SubagentLaunchRequest(
    val presetName: String?,
    val task: String,
    val parentSessionId: String,
    val workspace: Workspace,
    val timeoutMs: Long,
    val timeoutAction: SubagentTimeoutAction,
)

object SubagentTimeouts {
    const val DEFAULT_LAUNCH_TIMEOUT_MS = 300_000L
    const val MIN_LAUNCH_TIMEOUT_MS = 1_000L
    const val MAX_LAUNCH_TIMEOUT_MS = 3_600_000L
    const val DEFAULT_WAIT_TIMEOUT_MS = 30_000L
    const val MIN_WAIT_TIMEOUT_MS = 1_000L
    const val MAX_WAIT_TIMEOUT_MS = 600_000L
    const val CANCEL_WAIT_MS = 3_000L
}

interface SubagentManager {
    val runningCount: StateFlow<Int>
    suspend fun start(request: SubagentLaunchRequest): SubagentSnapshot
    fun get(taskId: String): SubagentSnapshot?
    fun list(): List<SubagentSnapshot>
    suspend fun waitFor(taskId: String, timeoutMs: Long): SubagentSnapshot?
    fun markBackgrounded(taskId: String): SubagentSnapshot?
    suspend fun cancel(taskId: String): SubagentSnapshot?
}

class DefaultSubagentManager(
    private val repository: AgentRepository,
    private val gateway: ModelGateway,
    private val toolExecutor: ToolExecutor,
    private val scope: CoroutineScope,
    private val maxToolSteps: StateFlow<Int> = MutableStateFlow(ToolStepLimit.DEFAULT),
    private val appContext: Context? = null,
) : SubagentManager {

    private val lock = Any()
    private val records = LinkedHashMap<String, Record>()
    private val _runningCount = MutableStateFlow(0)
    override val runningCount: StateFlow<Int> = _runningCount.asStateFlow()

    override suspend fun start(request: SubagentLaunchRequest): SubagentSnapshot {
        val task = request.task.trim()
        if (task.isEmpty()) throw IllegalArgumentException("任务内容不能为空")

        val presetName = request.presetName?.trim()?.takeIf { it.isNotEmpty() }
            ?: SubagentPresetRules.DEFAULT_NAME
        val presets = repository.getSubagentPresets()
        val preset = resolvePreset(presetName, presets)

        val parentSession = repository.getSession(request.parentSessionId)
            ?: throw IllegalArgumentException("父会话不存在：${request.parentSessionId}")

        val presetModelId = preset.modelId?.trim()?.takeIf { it.isNotEmpty() }
        val model = if (presetModelId == null) {
            repository.getModel(parentSession.modelId)
                ?: throw IllegalArgumentException("父会话使用的模型不存在：${parentSession.modelId}")
        } else {
            repository.getModel(presetModelId)
                ?: throw IllegalArgumentException("预设“${preset.name}”配置的模型不存在：$presetModelId")
        }
        val provider = repository.getProvider(model.providerId)
            ?: throw IllegalArgumentException("未找到模型对应的供应商配置：${model.providerId}")

        val explicitReasoning = preset.reasoningLevel?.trim()?.takeIf { it.isNotEmpty() }
        val rawReasoning = explicitReasoning ?: parentSession.reasoningLevel
        val reasoning = rawReasoning?.trim()?.takeIf { it.isNotEmpty() && it in model.reasoningLevels }

        val info = SubagentTaskInfo(
            id = "sa-" + UUID.randomUUID().toString().replace("-", "").take(8),
            parentSessionId = parentSession.id,
            presetId = preset.id,
            presetName = preset.name,
            task = task,
            modelId = model.id,
            modelName = model.displayName,
            reasoningLevel = reasoning,
            status = SubagentStatus.RUNNING,
            backgrounded = false,
            progress = null,
            timeoutMs = request.timeoutMs,
            timeoutAction = request.timeoutAction,
            startedAt = System.currentTimeMillis(),
            finishedAt = null,
        )
        val record = Record(info)
        synchronized(lock) {
            records[info.id] = record
            pruneLocked()
            updateRunningCountLocked()
            record.job = scope.launch(Dispatchers.IO) {
                runTask(
                    record = record,
                    preset = preset,
                    model = model,
                    provider = provider,
                    parentSessionId = parentSession.id,
                    task = task,
                    workspace = request.workspace,
                    reasoningLevel = reasoning,
                )
            }
        }
        return SubagentSnapshot(info = info)
    }

    override fun get(taskId: String): SubagentSnapshot? = synchronized(lock) {
        records[taskId]?.snapshot()
    }

    override fun list(): List<SubagentSnapshot> = synchronized(lock) {
        records.values
            .reversed()
            .map { it.snapshot() }
            .sortedByDescending { it.info.startedAt }
    }

    override suspend fun waitFor(taskId: String, timeoutMs: Long): SubagentSnapshot? {
        val record = synchronized(lock) { records[taskId] } ?: return null
        val stillRunning = synchronized(lock) { record.info.status == SubagentStatus.RUNNING }
        if (stillRunning) {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                record.completion.await()
            }
        }
        return synchronized(lock) { record.snapshot() }
    }

    override fun markBackgrounded(taskId: String): SubagentSnapshot? = synchronized(lock) {
        val record = records[taskId] ?: return null
        if (record.info.status == SubagentStatus.RUNNING && !record.info.backgrounded) {
            record.info = record.info.copy(backgrounded = true)
        }
        record.snapshot()
    }

    override suspend fun cancel(taskId: String): SubagentSnapshot? {
        val record = synchronized(lock) { records[taskId] } ?: return null
        val running = synchronized(lock) { record.info.status == SubagentStatus.RUNNING }
        if (!running) return synchronized(lock) { record.snapshot() }
        record.job?.cancel()
        withTimeoutOrNull(SubagentTimeouts.CANCEL_WAIT_MS) {
            record.completion.await()
        }
        if (synchronized(lock) { record.info.status == SubagentStatus.RUNNING }) {
            finish(record, SubagentStatus.CANCELLED, result = null, error = "已取消")
        }
        return synchronized(lock) { record.snapshot() }
    }

    private fun resolvePreset(presetName: String, presets: List<SubagentPreset>): SubagentPreset {
        if (presetName.equals(SubagentPresetRules.DEFAULT_NAME, ignoreCase = true)) {
            return presets.firstOrNull { it.id == SubagentPresetRules.DEFAULT_ID }
                ?: SubagentPresetRules.defaultPreset()
        }
        presets.firstOrNull { it.name.trim().equals(presetName, ignoreCase = true) }?.let { return it }
        val available = presets
            .map { it.name.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (available.none { it.equals(SubagentPresetRules.DEFAULT_NAME, ignoreCase = true) }) {
            available.add(0, SubagentPresetRules.DEFAULT_NAME)
        }
        throw IllegalArgumentException(
            "未找到 subagent 预设“$presetName”。可用预设：${available.joinToString("、")}",
        )
    }

    private suspend fun runTask(
        record: Record,
        preset: SubagentPreset,
        model: ModelConfig,
        provider: ProviderConfig,
        parentSessionId: String,
        task: String,
        workspace: Workspace,
        reasoningLevel: String?,
    ) {
        try {
            val result = executeSubagentLoop(
                record = record,
                preset = preset,
                model = model,
                provider = provider,
                parentSessionId = parentSessionId,
                task = task,
                workspace = workspace,
                reasoningLevel = reasoningLevel,
            )
            finish(record, SubagentStatus.COMPLETED, result = result, error = null)
        } catch (e: CancellationException) {
            finish(record, SubagentStatus.CANCELLED, result = null, error = "已取消")
            throw e
        } catch (t: Throwable) {
            finish(record, SubagentStatus.FAILED, result = null, error = friendlyError(t))
        }
    }

    private suspend fun executeSubagentLoop(
        record: Record,
        preset: SubagentPreset,
        model: ModelConfig,
        provider: ProviderConfig,
        parentSessionId: String,
        task: String,
        workspace: Workspace,
        reasoningLevel: String?,
    ): String {
        val tools = toolExecutor.definitions()
        val systemPrompt = buildSubagentSystemPrompt(preset, workspace, tools)
        val messages = mutableListOf(
            ApiMessage(role = MessageRole.SYSTEM, content = systemPrompt),
            ApiMessage(role = MessageRole.USER, content = task),
        )
        val toolContext = ToolContext(
            workspace = workspace,
            sessionId = parentSessionId,
            appContext = appContext,
        )
        val stepLimit = ToolStepLimit.clamp(maxToolSteps.value)
        var step = 0
        while (step < stepLimit) {
            step++
            currentCoroutineContext().ensureActive()
            updateProgress(record, "第 $step 步：请求模型 ${model.displayName}")
            val text = StringBuilder()
            val reasoning = StringBuilder()
            val accumulators = LinkedHashMap<Int, ToolCallAccumulator>()
            var providerContentJson: String? = null
            try {
                gateway.streamChat(
                    provider = provider,
                    model = model,
                    messages = messages.toList(),
                    tools = tools,
                    sessionId = parentSessionId,
                    reasoningLevel = reasoningLevel,
                ).collect { event ->
                    when (event) {
                        is ChatEvent.TextDelta -> text.append(event.text)
                        is ChatEvent.ReasoningDelta -> reasoning.append(event.text)
                        is ChatEvent.ToolCallDelta -> applyToolCall(
                            accumulators = accumulators,
                            index = event.index,
                            id = event.id,
                            name = event.name,
                            argumentsDelta = event.argumentsDelta,
                        )

                        is ChatEvent.ProviderContent -> {
                            if (event.contentJson.isNotEmpty()) {
                                providerContentJson = event.contentJson
                            }
                        }

                        is ChatEvent.Usage -> Unit
                        is ChatEvent.Finished -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val detail = t.message?.trim().orEmpty().ifEmpty { t.javaClass.simpleName }
                throw RuntimeException("子代理请求模型失败：$detail", t)
            }

            val toolCalls = accumulators.entries
                .sortedBy { it.key }
                .map { (index, accumulator) ->
                    ToolCall(
                        id = accumulator.id.ifBlank { "call_$index" },
                        name = accumulator.name,
                        argumentsJson = accumulator.arguments.toString(),
                    )
                }
            messages.add(
                ApiMessage(
                    role = MessageRole.ASSISTANT,
                    content = text.toString(),
                    reasoning = reasoning.toString(),
                    providerContentJson = providerContentJson,
                    toolCalls = toolCalls,
                ),
            )
            if (toolCalls.isEmpty()) {
                return text.toString().trim().ifEmpty { "（子代理未返回文本内容）" }
            }

            val attachments = mutableListOf<Pair<String, Attachment>>()
            for (call in toolCalls) {
                currentCoroutineContext().ensureActive()
                updateProgress(record, "第 $step 步：调用工具 ${call.name}")
                val result = try {
                    toolExecutor.execute(call, toolContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    ToolResult(
                        content = "工具执行失败：${t.message ?: t.javaClass.simpleName}",
                        isError = true,
                    )
                }
                messages.add(
                    ApiMessage(
                        role = MessageRole.TOOL,
                        content = result.content,
                        toolCallId = call.id,
                        toolName = call.name,
                    ),
                )
                if (!result.isError && result.attachments.isNotEmpty()) {
                    result.attachments.forEach { attachment ->
                        attachments.add(call.id to attachment)
                    }
                }
            }
            if (attachments.isNotEmpty()) {
                val reminderContent = buildString {
                    appendLine("<system-reminder>")
                    appendLine("以下图片由对应工具调用读取，已作为附件附在本消息中：")
                    attachments.forEach { (callId, attachment) ->
                        appendLine("- callId: $callId, path: ${attachment.path}")
                    }
                    append("</system-reminder>")
                }
                messages.add(
                    ApiMessage(
                        role = MessageRole.USER,
                        content = reminderContent,
                        attachments = attachments.map { it.second },
                    ),
                )
            }
        }
        throw IllegalStateException("子代理达到工具步骤上限（$stepLimit 步）仍未完成")
    }

    private fun buildSubagentSystemPrompt(
        preset: SubagentPreset,
        workspace: Workspace,
        tools: List<ToolDefinition>,
    ): String {
        val builder = StringBuilder()
        builder.append("你是主会话通过 subagent 工具启动的独立子代理，负责自主完成分配的子任务并直接返回最终结果。\n")
        builder.append("当前工作区：${workspace.name}\n")
        val hasSafTree = !workspace.treeUri.isNullOrBlank()
        val rootPath = when {
            workspace.rootPath.isNotBlank() -> workspace.rootPath
            hasSafTree -> "（SAF 授权目录）"
            else -> "（空）"
        }
        builder.append("工作区根目录：$rootPath\n")
        if (hasSafTree) {
            builder.append("当前工作区通过 SAF 目录授权访问（treeUri=${workspace.treeUri}）。\n")
            builder.append(
                "可以正常使用 list_files、read_text、write_text、append_text、replace_text、delete_file、read_image " +
                    "以及 web_fetch（output=file 可写入 SAF 工作区）访问文件（支持相对路径及可映射到工作区的绝对路径），" +
                    "支持中文文件名、嵌套目录和递归列表；" +
                    "目录为空与读取/授权失败会分别返回明确结果，授权失败时不要当作空目录。\n",
            )
            builder.append(
                "注意：python_exec 和 git 依赖直接文件系统路径；若应用未获得“所有文件访问权限”（MANAGE_EXTERNAL_STORAGE），" +
                    "它们无法直接访问 SAF 工作区中的文件，调用会返回权限限制错误。请优先使用上述 SAF 文件工具，" +
                    "或请用户授予“所有文件访问权限”后再使用 python_exec/git。\n",
            )
        } else if (workspace.rootPath.isBlank()) {
            builder.append("注意：当前工作目录为空/目录不存在，无法通过工作区相对路径访问文件，请不要假设该目录可读写。\n")
            builder.append("仍可使用绝对路径读写文件，或请用户修复工作区目录设置。\n")
        }
        builder.append("请在当前工作区内完成任务，修改文件前先查看现有内容，不要臆造工具执行结果。\n")
        if (preset.systemPrompt.isNotBlank()) {
            builder.append("\n## 预设指令（${preset.name}）\n")
            builder.append(preset.systemPrompt)
            if (!preset.systemPrompt.endsWith("\n")) builder.append("\n")
        }
        if (tools.isNotEmpty()) {
            builder.append("\n可用工具：\n")
            tools.forEach { tool ->
                builder.append("- ${tool.name}：${tool.description}\n")
            }
            builder.append("需要读取、搜索、修改文件或执行命令时，请调用对应工具。\n")
        } else {
            builder.append("\n当前没有可用工具，请直接完成子任务并返回结果。\n")
        }
        builder.append(
            "你无法向用户追问、请求确认或补充信息，请基于当前信息自行决策完成任务；" +
                "禁止调用 subagent 等子代理派生工具，完成后直接返回最终结果。\n",
        )
        return builder.toString()
    }

    private fun updateProgress(record: Record, progress: String) {
        synchronized(lock) {
            if (record.info.status == SubagentStatus.RUNNING) {
                record.info = record.info.copy(progress = progress)
            }
        }
    }

    private fun finish(
        record: Record,
        status: SubagentStatus,
        result: String?,
        error: String?,
    ) {
        synchronized(lock) {
            if (record.info.status != SubagentStatus.RUNNING) return
            record.info = record.info.copy(
                status = status,
                progress = null,
                finishedAt = System.currentTimeMillis(),
            )
            record.result = result
            record.error = error
            pruneLocked(protectedId = record.info.id)
            updateRunningCountLocked()
        }
        record.completion.complete(Unit)
    }

    private fun pruneLocked(protectedId: String? = null) {
        if (records.size <= MAX_RETAINED_RECORDS) return
        val iterator = records.entries.iterator()
        while (records.size > MAX_RETAINED_RECORDS && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key == protectedId) continue
            if (entry.value.info.status != SubagentStatus.RUNNING) {
                iterator.remove()
            }
        }
    }

    private fun updateRunningCountLocked() {
        val running = records.values.count { it.info.status == SubagentStatus.RUNNING }
        if (_runningCount.value != running) {
            _runningCount.value = running
        }
    }

    private fun friendlyError(t: Throwable): String {
        val raw = t.message?.trim().orEmpty()
        return when {
            raw.isEmpty() -> "子代理执行失败：${t.javaClass.simpleName}"
            raw.any { it.code in 0x4E00..0x9FFF } -> raw
            else -> "子代理执行失败：$raw"
        }
    }

    private fun applyToolCall(
        accumulators: MutableMap<Int, ToolCallAccumulator>,
        index: Int,
        id: String?,
        name: String?,
        argumentsDelta: String,
    ) {
        val accumulator = accumulators.getOrPut(index) { ToolCallAccumulator() }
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

    private class ToolCallAccumulator {
        var id: String = ""
        var name: String = ""
        val arguments: StringBuilder = StringBuilder()
    }

    private class Record(
        @Volatile var info: SubagentTaskInfo,
        @Volatile var result: String? = null,
        @Volatile var error: String? = null,
        val completion: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        @Volatile
        var job: Job? = null

        fun snapshot(): SubagentSnapshot = SubagentSnapshot(info = info, result = result, error = error)
    }

    companion object {
        private const val MAX_RETAINED_RECORDS = 50
    }
}
