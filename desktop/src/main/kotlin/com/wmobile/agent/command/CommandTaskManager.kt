package com.wmobile.agent.command

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

enum class TaskTimeoutBehavior {
    TERMINATE,
    BACKGROUND;

    companion object {
        fun parse(raw: String?): TaskTimeoutBehavior = when (raw?.trim()?.lowercase()) {
            null, "", "terminate", "kill", "终止" -> TERMINATE
            "background", "bg", "后台" -> BACKGROUND
            else -> throw IllegalArgumentException("onTimeout 仅支持 terminate 或 background")
        }
    }
}

enum class BackgroundTaskStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    KILLED,
}

data class BackgroundTaskInfo(
    val id: String,
    val sessionId: String,
    val toolName: String,
    val description: String,
    val status: BackgroundTaskStatus,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val exitCode: Int? = null,
    val outputLimitExceeded: Boolean = false,
)

data class BackgroundTaskCompletion(
    val info: BackgroundTaskInfo,
    val output: String,
)

data class BackgroundTaskOutput(
    val info: BackgroundTaskInfo,
    val output: String,
    val truncated: Boolean,
    val totalChars: Int,
)

data class BackgroundTaskWaitResult(
    val info: BackgroundTaskInfo,
    val output: String,
    val truncated: Boolean,
    val totalChars: Int,
    val finished: Boolean,
)

data class CommandTaskSpec(
    val sessionId: String,
    val toolName: String,
    val description: String,
    val executable: File,
    val args: List<String>,
    val environment: Map<String, String>,
    val workingDir: File,
    val stdin: ByteArray? = null,
    val timeoutMs: Long,
    val timeoutBehavior: TaskTimeoutBehavior = TaskTimeoutBehavior.TERMINATE,
    val outputLimitBytes: Int,
    val outputFormatter: (NativeProcessResult) -> String = ::formatCommandResultOutput,
    val onFinished: (() -> Unit)? = null,
)

sealed interface CommandTaskOutcome {
    data class Completed(val result: NativeProcessResult) : CommandTaskOutcome
    data class Backgrounded(
        val task: BackgroundTaskInfo,
        val partialOutput: String,
    ) : CommandTaskOutcome
    data class Failed(val message: String) : CommandTaskOutcome
}

/**
 * 桌面命令任务管理器：
 * - 并发池限制同时执行的前台命令数量；
 * - 支持超时终止或转入后台继续运行；
 * - 后台任务输出实时可查、可等待、可终止，完成后回调通知会话层。
 */
class CommandTaskManager(
    private val scope: CoroutineScope,
) {
    private val semaphore = Semaphore(MAX_CONCURRENT_TASKS)
    private val lock = Any()
    private val records = LinkedHashMap<String, BackgroundRecord>()
    private val _backgroundTasks = MutableStateFlow<List<BackgroundTaskInfo>>(emptyList())
    val backgroundTasks: StateFlow<List<BackgroundTaskInfo>> = _backgroundTasks.asStateFlow()
    private val _runningTaskCount = MutableStateFlow(0)
    val runningTaskCount: StateFlow<Int> = _runningTaskCount.asStateFlow()

    @Volatile
    var onBackgroundTaskFinished: ((BackgroundTaskCompletion) -> Unit)? = null

    private data class BackgroundRecord(
        val spec: CommandTaskSpec,
        val task: JvmCommandTask,
        @Volatile var info: BackgroundTaskInfo,
        val completion: CompletableDeferred<BackgroundTaskCompletion> = CompletableDeferred(),
        @Volatile var userKilled: Boolean = false,
        @Volatile var finishedOutput: String? = null,
        @Volatile var lastResult: NativeProcessResult? = null,
    )

    suspend fun execute(spec: CommandTaskSpec): CommandTaskOutcome {
        val timeoutMs = spec.timeoutMs.coerceAtLeast(1L)
        val permit = withTimeoutOrNull(timeoutMs) { semaphore.acquire() }
            ?: return CommandTaskOutcome.Failed("命令并发池等待超时（上限 $MAX_CONCURRENT_TASKS 个任务）")
        var permitTransferredToBackground = false
        var task: JvmCommandTask? = null
        try {
            val request = NativeProcessRequest(
                executable = spec.executable,
                args = spec.args,
                environment = spec.environment,
                workingDir = spec.workingDir,
                stdin = spec.stdin,
                outputLimitBytes = spec.outputLimitBytes,
            )
            val newTask = JvmCommandTask(request)
            task = newTask
            val launchError = withContext(Dispatchers.IO) { newTask.start() }
            if (launchError != null) {
                notifyFinished(spec)
                return CommandTaskOutcome.Failed(launchError)
            }
            val completed = withTimeoutOrNull(timeoutMs) { newTask.result.await() }
            if (completed != null) {
                notifyFinished(spec)
                return CommandTaskOutcome.Completed(completed)
            }
            if (newTask.isCompleted) {
                val raced = withTimeoutOrNull(100L) { newTask.result.await() }
                if (raced != null) {
                    notifyFinished(spec)
                    return CommandTaskOutcome.Completed(raced)
                }
            }
            when (spec.timeoutBehavior) {
                TaskTimeoutBehavior.TERMINATE -> {
                    newTask.kill()
                    val killed = withTimeoutOrNull(KILL_WAIT_MS) { newTask.result.await() }
                        ?: NativeProcessResult(
                            exitCode = -1,
                            stdout = newTask.snapshotStdout(),
                            stderr = newTask.snapshotStderr(),
                            timedOut = true,
                            outputLimitExceeded = newTask.outputLimitHit,
                            elapsedMs = newTask.elapsedMs,
                        )
                    notifyFinished(spec)
                    return CommandTaskOutcome.Completed(killed.copy(timedOut = true))
                }
                TaskTimeoutBehavior.BACKGROUND -> {
                    val partial = newTask.snapshotLiveOutput()
                    val record = registerBackgroundTask(spec, newTask)
                    permitTransferredToBackground = true
                    return CommandTaskOutcome.Backgrounded(record.info, partial)
                }
            }
        } catch (e: CancellationException) {
            val active = task
            if (active != null) {
                active.kill()
                withTimeoutOrNull(KILL_WAIT_MS) { active.result.await() }
            }
            notifyFinished(spec)
            throw e
        } catch (t: Throwable) {
            val active = task
            if (active != null) {
                active.kill()
                withTimeoutOrNull(KILL_WAIT_MS) { active.result.await() }
            }
            notifyFinished(spec)
            return CommandTaskOutcome.Failed("执行命令任务失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            if (!permitTransferredToBackground) {
                semaphore.release()
            }
        }
    }

    /**
     * 直接以后台任务方式启动命令（用于 execute_command 的 background=true）：
     * 立即返回任务信息，进程在后台持续运行并实时收集输出。
     */
    suspend fun startBackground(spec: CommandTaskSpec): CommandTaskOutcome {
        val permit = withTimeoutOrNull(spec.timeoutMs.coerceAtLeast(1L)) { semaphore.acquire() }
            ?: return CommandTaskOutcome.Failed("命令并发池等待超时（上限 $MAX_CONCURRENT_TASKS 个任务）")
        var task: JvmCommandTask? = null
        try {
            val request = NativeProcessRequest(
                executable = spec.executable,
                args = spec.args,
                environment = spec.environment,
                workingDir = spec.workingDir,
                stdin = spec.stdin,
                outputLimitBytes = spec.outputLimitBytes,
            )
            val newTask = JvmCommandTask(request)
            task = newTask
            val launchError = withContext(Dispatchers.IO) { newTask.start() }
            if (launchError != null) {
                notifyFinished(spec)
                semaphore.release()
                return CommandTaskOutcome.Failed(launchError)
            }
            val record = registerBackgroundTask(spec, newTask)
            return CommandTaskOutcome.Backgrounded(record.info, newTask.snapshotLiveOutput())
        } catch (e: CancellationException) {
            task?.kill()
            notifyFinished(spec)
            semaphore.release()
            throw e
        } catch (t: Throwable) {
            task?.kill()
            notifyFinished(spec)
            semaphore.release()
            return CommandTaskOutcome.Failed("启动后台命令失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun registerBackgroundTask(spec: CommandTaskSpec, task: JvmCommandTask): BackgroundRecord {
        val id = "bg-" + UUID.randomUUID().toString().replace("-", "").take(8)
        val info = BackgroundTaskInfo(
            id = id,
            sessionId = spec.sessionId,
            toolName = spec.toolName,
            description = spec.description,
            status = BackgroundTaskStatus.RUNNING,
            startedAt = task.startedAt,
        )
        val record = BackgroundRecord(spec = spec, task = task, info = info)
        synchronized(lock) {
            records[id] = record
            evictOldFinishedLocked()
            publishLocked()
        }
        scope.launch(Dispatchers.IO) { monitorBackgroundTask(record) }
        return record
    }

    private suspend fun monitorBackgroundTask(record: BackgroundRecord) {
        var result: NativeProcessResult? = null
        try {
            result = try {
                record.task.result.await()
            } catch (e: CancellationException) {
                record.task.kill()
                throw e
            } catch (t: Throwable) {
                NativeProcessResult(
                    exitCode = -1,
                    stdout = record.task.snapshotStdout(),
                    stderr = record.task.snapshotStderr(),
                    timedOut = false,
                    outputLimitExceeded = record.task.outputLimitHit,
                    elapsedMs = record.task.elapsedMs,
                    failureMessage = t.message ?: t.javaClass.simpleName,
                )
            }
            val finalResult = result ?: NativeProcessResult(
                exitCode = -1,
                stdout = record.task.snapshotStdout(),
                stderr = record.task.snapshotStderr(),
                timedOut = false,
                outputLimitExceeded = record.task.outputLimitHit,
                elapsedMs = record.task.elapsedMs,
                failureMessage = "后台任务未返回结果",
            )
            val output = runCatching { record.spec.outputFormatter(finalResult) }
                .getOrElse { formatCommandResultOutput(finalResult) }
            val status = when {
                finalResult.outputLimitExceeded -> BackgroundTaskStatus.FAILED
                record.userKilled -> BackgroundTaskStatus.KILLED
                finalResult.failureMessage != null -> BackgroundTaskStatus.FAILED
                finalResult.exitCode == 0 -> BackgroundTaskStatus.COMPLETED
                else -> BackgroundTaskStatus.FAILED
            }
            val updated = record.info.copy(
                status = status,
                finishedAt = System.currentTimeMillis(),
                exitCode = finalResult.exitCode,
                outputLimitExceeded = finalResult.outputLimitExceeded,
            )
            val completion = BackgroundTaskCompletion(updated, output)
            synchronized(lock) {
                record.info = updated
                record.finishedOutput = output
                record.lastResult = finalResult
                publishLocked()
            }
            record.completion.complete(completion)
            runCatching { onBackgroundTaskFinished?.invoke(completion) }
        } finally {
            notifyFinished(record.spec)
            semaphore.release()
        }
    }

    private fun notifyFinished(spec: CommandTaskSpec) {
        runCatching { spec.onFinished?.invoke() }
    }

    fun getTaskInfo(taskId: String): BackgroundTaskInfo? = synchronized(lock) {
        records[taskId]?.info
    }

    fun getTaskOutput(taskId: String, maxChars: Int = DEFAULT_DISPLAY_CHARS): BackgroundTaskOutput? {
        val record = synchronized(lock) { records[taskId] } ?: return null
        val info = synchronized(lock) { record.info }
        val fullText = record.finishedOutput ?: record.task.snapshotLiveOutput()
        return buildOutput(info, fullText, maxChars)
    }

    suspend fun waitForTask(
        taskId: String,
        timeoutMs: Long,
        maxChars: Int = DEFAULT_DISPLAY_CHARS,
    ): BackgroundTaskWaitResult? {
        val record = synchronized(lock) { records[taskId] } ?: return null
        val finished = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            record.completion.await()
            true
        } ?: false
        val info = synchronized(lock) { records[taskId]?.info ?: record.info }
        val fullText = record.finishedOutput ?: record.task.snapshotLiveOutput()
        val out = buildOutput(info, fullText, maxChars)
        return BackgroundTaskWaitResult(
            info = out.info,
            output = out.output,
            truncated = out.truncated,
            totalChars = out.totalChars,
            finished = finished || info.status != BackgroundTaskStatus.RUNNING,
        )
    }

    suspend fun killTask(taskId: String): BackgroundTaskInfo? {
        val record = synchronized(lock) { records[taskId] } ?: return null
        if (record.info.status != BackgroundTaskStatus.RUNNING) return record.info
        record.userKilled = true
        record.task.kill()
        val completed = withTimeoutOrNull(KILL_WAIT_MS) { record.completion.await() }
        return completed?.info ?: synchronized(lock) { records[taskId]?.info ?: record.info }
    }

    fun removeFinishedTask(taskId: String): Boolean = synchronized(lock) {
        val record = records[taskId] ?: return false
        if (record.info.status == BackgroundTaskStatus.RUNNING) return false
        records.remove(taskId)
        publishLocked()
        true
    }

    fun clearFinishedTasks() = synchronized(lock) {
        val ids = records.values
            .filter { it.info.status != BackgroundTaskStatus.RUNNING }
            .map { it.info.id }
        ids.forEach { records.remove(it) }
        publishLocked()
    }

    fun shutdown() {
        val running = synchronized(lock) { records.values.filter { it.info.status == BackgroundTaskStatus.RUNNING } }
        running.forEach { record ->
            record.userKilled = true
            record.task.kill()
        }
    }

    private fun buildOutput(
        info: BackgroundTaskInfo,
        fullText: String,
        maxChars: Int,
    ): BackgroundTaskOutput {
        val limit = maxChars.coerceAtLeast(1)
        val total = fullText.length
        val truncated = total > limit
        val shown = if (truncated) fullText.take(limit) else fullText
        return BackgroundTaskOutput(info = info, output = shown, truncated = truncated, totalChars = total)
    }

    private fun publishLocked() {
        val list = records.values.map { it.info }.sortedByDescending { it.startedAt }
        _backgroundTasks.value = list
        _runningTaskCount.value = list.count { it.status == BackgroundTaskStatus.RUNNING }
    }

    private fun evictOldFinishedLocked() {
        if (records.size <= MAX_RETAINED_TASKS) return
        val finished = records.values
            .filter { it.info.status != BackgroundTaskStatus.RUNNING }
            .sortedBy { it.info.finishedAt ?: it.info.startedAt }
        var toRemove = records.size - MAX_RETAINED_TASKS
        for (record in finished) {
            if (toRemove <= 0) break
            records.remove(record.info.id)
            toRemove--
        }
    }

    companion object {
        const val MAX_CONCURRENT_TASKS = 4
        const val KILL_WAIT_MS = 3_000L
        const val MAX_RETAINED_TASKS = 50
        const val DEFAULT_DISPLAY_CHARS = 20_000
        const val MAX_DISPLAY_CHARS = 200_000
    }
}
