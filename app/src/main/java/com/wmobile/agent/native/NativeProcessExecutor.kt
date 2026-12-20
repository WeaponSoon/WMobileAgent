package com.wmobile.agent.native

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class NativeProcessRequest(
    val executable: File,
    val args: List<String>,
    val environment: Map<String, String>,
    val workingDir: File,
    val stdin: ByteArray? = null,
    val timeoutMs: Long,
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
 * 统一执行的原生子进程管理器：
 * - 通过 native launcher 创建独立 session/process group，并安装 parent-death 清理；
 * - 超时/取消/输出超限时杀掉整个进程组；
 * - 输出有总字节上限；
 * - 用 Semaphore 限制并发进程数。
 */
class NativeProcessExecutor(
    private val runtime: NativeRuntime,
    private val maxConcurrent: Int,
    private val poolName: String,
) {
    private val semaphore = Semaphore(maxConcurrent)

    suspend fun execute(request: NativeProcessRequest): NativeProcessResult {
        val startedNs = System.nanoTime()
        val permit = withTimeoutOrNull(request.timeoutMs.coerceAtLeast(1)) {
            semaphore.acquire()
        }
        if (permit == null) {
            return NativeProcessResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                timedOut = false,
                outputLimitExceeded = false,
                elapsedMs = elapsedNanosToMillis(System.nanoTime() - startedNs),
                failureMessage = "${poolName}并发池等待超时（上限 $maxConcurrent 个进程）",
            )
        }
        val deadlineNs = startedNs + request.timeoutMs.coerceAtLeast(1) * 1_000_000L
        try {
            return withContext(Dispatchers.IO) {
                runProcess(request, startedNs, deadlineNs)
            }
        } finally {
            semaphore.release()
        }
    }

    private suspend fun runProcess(
        request: NativeProcessRequest,
        startedNs: Long,
        deadlineNs: Long,
    ): NativeProcessResult {
        val launcher = runtime.launcher
        if (!launcher.isFile) {
            return failureResult(startedNs, "原生进程启动器不存在：${launcher.absolutePath}")
        }
        if (!request.executable.exists()) {
            return failureResult(startedNs, "原生工具不存在：${request.executable.absolutePath}")
        }
        if (!request.workingDir.isDirectory) {
            return failureResult(startedNs, "工作目录不存在：${request.workingDir.absolutePath}")
        }

        val pidDir = File(runtime.rootDir, "tmp").apply { mkdirs() }
        val pidFile = File(pidDir, "pid-${UUID.randomUUID()}")
        val command = ArrayList<String>(request.args.size + 2)
        command.add(launcher.absolutePath)
        command.add(request.executable.absolutePath)
        command.addAll(request.args)

        var process: Process? = null
        var groupPid: Int? = null
        var stdoutThread: Thread? = null
        var stderrThread: Thread? = null
        var stdinThread: Thread? = null
        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()
        val totalBytes = AtomicInteger(0)
        val outputLimitExceeded = AtomicBoolean(false)
        val limitBytes = request.outputLimitBytes.coerceAtLeast(1)

        try {
            val builder = ProcessBuilder(command)
            builder.directory(request.workingDir)
            builder.redirectErrorStream(false)
            builder.environment().clear()
            builder.environment().putAll(request.environment)
            builder.environment()["NATIVE_LAUNCHER_PID_FILE"] = pidFile.absolutePath

            val started = try {
                builder.start()
            } catch (t: Throwable) {
                return failureResult(startedNs, "启动原生进程失败：${t.message ?: t.javaClass.simpleName}")
            }
            process = started

            groupPid = readLauncherPid(pidFile, started) ?: pidOfProcess(started)
            val onOutputLimit: () -> Unit = {
                val active = process
                if (active != null) killProcessGroup(groupPid, active)
            }
            stdoutThread = startCaptureThread(
                name = "$poolName-stdout",
                input = started.inputStream,
                buffer = stdoutBuffer,
                totalBytes = totalBytes,
                limitBytes = limitBytes,
                limitExceeded = outputLimitExceeded,
                onLimit = onOutputLimit,
            )
            stderrThread = startCaptureThread(
                name = "$poolName-stderr",
                input = started.errorStream,
                buffer = stderrBuffer,
                totalBytes = totalBytes,
                limitBytes = limitBytes,
                limitExceeded = outputLimitExceeded,
                onLimit = onOutputLimit,
            )
            stdinThread = startStdinWriter("$poolName-stdin", started.outputStream, request.stdin)

            var timedOut = false
            try {
                while (true) {
                    val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L)
                    if (remainingMs <= 0L) {
                        timedOut = true
                        killProcessGroup(groupPid, started)
                        break
                    }
                    val waitMs = minOf(remainingMs, 50L).coerceAtLeast(1L)
                    if (started.waitFor(waitMs, TimeUnit.MILLISECONDS)) {
                        break
                    }
                    currentCoroutineContext().ensureActive()
                }
            } catch (e: InterruptedException) {
                throw CancellationException("原生进程等待被中断", e)
            }

            if (timedOut) {
                try {
                    started.waitFor(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (started.isAlive) {
                killProcessGroup(groupPid, started)
                try {
                    started.waitFor(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }

            stdoutThread?.join(2000)
            stderrThread?.join(2000)
            stdinThread?.join(500)

            val exitCode = try {
                if (started.isAlive) -1 else started.exitValue()
            } catch (_: Throwable) {
                -1
            }

            return NativeProcessResult(
                exitCode = exitCode,
                stdout = stdoutBuffer.toString("UTF-8"),
                stderr = stderrBuffer.toString("UTF-8"),
                timedOut = timedOut,
                outputLimitExceeded = outputLimitExceeded.get(),
                elapsedMs = elapsedNanosToMillis(System.nanoTime() - startedNs),
            )
        } catch (e: CancellationException) {
            val active = process
            if (active != null) {
                killProcessGroup(groupPid, active)
                runCatching { active.waitFor(1, TimeUnit.SECONDS) }
            }
            throw e
        } catch (t: Throwable) {
            return failureResult(
                startedNs,
                "执行原生进程失败：${t.message ?: t.javaClass.simpleName}",
            )
        } finally {
            val active = process
            if (active != null) {
                if (active.isAlive || groupPid != null) {
                    killProcessGroup(groupPid, active)
                }
                runCatching { active.inputStream.close() }
                runCatching { active.errorStream.close() }
                runCatching { active.outputStream.close() }
            }
            stdoutThread?.join(500)
            stderrThread?.join(500)
            stdinThread?.join(200)
            runCatching { pidFile.delete() }
        }
    }

    private fun startCaptureThread(
        name: String,
        input: InputStream,
        buffer: ByteArrayOutputStream,
        totalBytes: AtomicInteger,
        limitBytes: Int,
        limitExceeded: AtomicBoolean,
        onLimit: () -> Unit,
    ): Thread = Thread({
        val chunk = ByteArray(8192)
        try {
            input.use { stream ->
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    if (read == 0) continue
                    val previous = totalBytes.getAndAdd(read)
                    val allowed = (limitBytes - previous).coerceAtLeast(0)
                    if (allowed > 0) {
                        synchronized(buffer) {
                            buffer.write(chunk, 0, minOf(read, allowed))
                        }
                    }
                    if (previous + read > limitBytes && limitExceeded.compareAndSet(false, true)) {
                        onLimit()
                    }
                }
            }
        } catch (_: IOException) {
            // process killed or stream closed
        } catch (_: Throwable) {
            // ignore capture errors; process result still available
        }
    }, name).apply {
        isDaemon = true
        start()
    }

    private fun startStdinWriter(name: String, output: OutputStream, stdin: ByteArray?): Thread =
        Thread({
            try {
                output.use { stream ->
                    if (stdin != null && stdin.isNotEmpty()) {
                        stream.write(stdin)
                        stream.flush()
                    }
                }
            } catch (_: IOException) {
                // child exited before reading stdin
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun readLauncherPid(pidFile: File, process: Process): Int? {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < deadline) {
            if (pidFile.isFile && pidFile.length() > 0) {
                val text = runCatching { pidFile.readText().trim() }.getOrNull()
                val pid = text?.toIntOrNull()
                if (pid != null && pid > 0) return pid
            }
            if (!process.isAlive) {
                val text = runCatching { pidFile.readText().trim() }.getOrNull()
                return text?.toIntOrNull()?.takeIf { it > 0 }
            }
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return null
    }

    private fun pidOfProcess(process: Process): Int? {
        return try {
            val method = process.javaClass.getMethod("pid")
            (method.invoke(process) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        }
    }

    private fun killProcessGroup(groupPid: Int?, process: Process) {
        if (groupPid != null && groupPid > 1) {
            try {
                Os.kill(-groupPid, OsConstants.SIGKILL)
            } catch (_: ErrnoException) {
            } catch (_: Throwable) {
            }
            try {
                Os.kill(groupPid, OsConstants.SIGKILL)
            } catch (_: ErrnoException) {
            } catch (_: Throwable) {
            }
        }
        try {
            process.destroyForcibly()
        } catch (_: Throwable) {
        }
    }

    private fun failureResult(startedNs: Long, message: String) = NativeProcessResult(
        exitCode = -1,
        stdout = "",
        stderr = "",
        timedOut = false,
        outputLimitExceeded = false,
        elapsedMs = elapsedNanosToMillis(System.nanoTime() - startedNs),
        failureMessage = message,
    )

    private fun elapsedNanosToMillis(nanos: Long): Long = nanos / 1_000_000L
}
