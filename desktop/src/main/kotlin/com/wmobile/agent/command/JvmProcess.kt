package com.wmobile.agent.command

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class NativeProcessRequest(
    val executable: File,
    val args: List<String>,
    val environment: Map<String, String>,
    val workingDir: File,
    val stdin: ByteArray? = null,
    val outputLimitBytes: Int,
)

data class NativeProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val outputLimitExceeded: Boolean,
    val elapsedMs: Long,
    val failureMessage: String? = null,
) {
    val succeeded: Boolean
        get() = failureMessage == null && !timedOut && !outputLimitExceeded && exitCode == 0
}

/**
 * 桌面端子进程任务：包装 ProcessBuilder，持续收集 stdout/stderr、执行输出上限、
 * 超时/终止时强制结束进程树。
 */
class JvmCommandTask(
    private val request: NativeProcessRequest,
) {
    val startedAt: Long = System.currentTimeMillis()
    private val startedNs = System.nanoTime()
    private val completion = CompletableDeferred<NativeProcessResult>()
    private val stdoutBuffer = ByteArrayOutputStream()
    private val stderrBuffer = ByteArrayOutputStream()
    private val totalBytes = AtomicLong(0)
    private val outputLimitExceeded = AtomicBoolean(false)
    private val killRequested = AtomicBoolean(false)
    @Volatile
    private var process: Process? = null
    private var stdoutThread: Thread? = null
    private var stderrThread: Thread? = null
    private var stdinThread: Thread? = null
    private var watchThread: Thread? = null

    val result: Deferred<NativeProcessResult> get() = completion
    val isCompleted: Boolean get() = completion.isCompleted
    val killWasRequested: Boolean get() = killRequested.get()
    val outputLimitHit: Boolean get() = outputLimitExceeded.get()
    val currentPid: Int? get() = runCatching { process?.pid()?.toInt() }.getOrNull()
    val elapsedMs: Long get() = (System.nanoTime() - startedNs) / 1_000_000L

    fun start(): String? {
        if (!request.executable.isFile) return "可执行文件不存在：${request.executable.absolutePath}"
        if (!request.workingDir.isDirectory) return "工作目录不存在：${request.workingDir.absolutePath}"
        val command = ArrayList<String>(request.args.size + 1)
        command.add(request.executable.absolutePath)
        command.addAll(request.args)
        val builder = ProcessBuilder(command)
        builder.directory(request.workingDir)
        builder.redirectErrorStream(false)
        val env = builder.environment()
        env.clear()
        env.putAll(request.environment)
        val started = try {
            builder.start()
        } catch (t: Throwable) {
            return "启动进程失败：${t.message ?: t.javaClass.simpleName}"
        }
        process = started

        val limitBytes = request.outputLimitBytes.coerceAtLeast(1)
        val onLimit: () -> Unit = {
            if (outputLimitExceeded.compareAndSet(false, true)) kill()
        }
        stdoutThread = startCaptureThread("cmd-stdout", started.inputStream, stdoutBuffer, limitBytes, onLimit)
        stderrThread = startCaptureThread("cmd-stderr", started.errorStream, stderrBuffer, limitBytes, onLimit)
        stdinThread = startStdinWriter(started.outputStream, request.stdin)
        watchThread = Thread({ watchProcess(started) }, "cmd-watch").apply {
            isDaemon = true
            start()
        }
        return null
    }

    fun kill() {
        if (completion.isCompleted) return
        killRequested.set(true)
        killProcessTree(process)
    }

    fun snapshotStdout(): String = synchronized(stdoutBuffer) {
        String(stdoutBuffer.toByteArray(), Charsets.UTF_8)
    }

    fun snapshotStderr(): String = synchronized(stderrBuffer) {
        String(stderrBuffer.toByteArray(), Charsets.UTF_8)
    }

    fun snapshotLiveOutput(): String = formatLiveCommandOutput(snapshotStdout(), snapshotStderr())

    private fun watchProcess(started: Process) {
        var exitCode = -1
        try {
            exitCode = started.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            kill()
        }
        stdoutThread?.join(2000)
        stderrThread?.join(2000)
        stdinThread?.join(300)
        if (stdoutThread?.isAlive == true || stderrThread?.isAlive == true) {
            // 子进程仍持有管道（例如 shell 启动了后台守护进程）时清理进程树
            killProcessTree(started)
            stdoutThread?.join(500)
            stderrThread?.join(500)
        }
        val actualExit = if (started.isAlive) -1 else runCatching { started.exitValue() }.getOrDefault(exitCode)
        val result = NativeProcessResult(
            exitCode = actualExit,
            stdout = snapshotStdout(),
            stderr = snapshotStderr(),
            timedOut = false,
            outputLimitExceeded = outputLimitExceeded.get(),
            elapsedMs = elapsedMs,
            failureMessage = null,
        )
        runCatching { started.inputStream.close() }
        runCatching { started.errorStream.close() }
        runCatching { started.outputStream.close() }
        completion.complete(result)
    }

    private fun startCaptureThread(
        name: String,
        input: InputStream,
        buffer: ByteArrayOutputStream,
        limitBytes: Int,
        onLimit: () -> Unit,
    ): Thread = Thread({
        val chunk = ByteArray(8192)
        try {
            input.use { stream ->
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    if (read == 0) continue
                    val previous = totalBytes.getAndAdd(read.toLong())
                    val allowed = (limitBytes - previous).coerceAtLeast(0L).toInt()
                    if (allowed > 0) {
                        synchronized(buffer) {
                            buffer.write(chunk, 0, minOf(read, allowed))
                        }
                    }
                    if (previous + read > limitBytes) {
                        onLimit()
                    }
                }
            }
        } catch (_: IOException) {
        } catch (_: Throwable) {
        }
    }, name).apply {
        isDaemon = true
        start()
    }

    private fun startStdinWriter(output: OutputStream, stdin: ByteArray?): Thread =
        Thread({
            try {
                output.use { stream ->
                    if (stdin != null && stdin.isNotEmpty()) {
                        stream.write(stdin)
                        stream.flush()
                    }
                }
            } catch (_: IOException) {
            }
        }, "cmd-stdin").apply {
            isDaemon = true
            start()
        }

    private fun killProcessTree(proc: Process?) {
        if (proc == null) return
        runCatching {
            val descendants = proc.toHandle().descendants().toList()
            descendants.sortedByDescending { it.pid() }.forEach { handle ->
                runCatching { handle.destroyForcibly() }
            }
        }
        runCatching { proc.destroyForcibly() }
    }
}

fun formatLiveCommandOutput(stdout: String, stderr: String): String {
    val out = stdout.trim()
    val err = stderr.trim()
    return when {
        out.isEmpty() -> err
        err.isEmpty() -> out
        else -> "stdout:\n$out\nstderr:\n$err"
    }
}

fun formatCommandResultOutput(result: NativeProcessResult): String {
    val combined = formatLiveCommandOutput(result.stdout, result.stderr)
    return combined.ifEmpty { "（无输出）" }
}
