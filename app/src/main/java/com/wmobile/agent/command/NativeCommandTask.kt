package com.wmobile.agent.command

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
 * 一个原生命令进程（由 native_launcher 监管）：
 * - 持续收集 stdout/stderr 并执行输出上限；
 * - 可在前台等待，也可超时后交给后台继续运行；
 * - kill() 会杀掉整个进程组。
 */
class NativeCommandTask(
    private val runtime: NativeRuntime,
    private val request: NativeProcessRequest,
) {
    val startedAt: Long = System.currentTimeMillis()
    private val startedNs = System.nanoTime()
    private val completion = CompletableDeferred<NativeProcessResult>()
    private val stdoutBuffer = ByteArrayOutputStream()
    private val stderrBuffer = ByteArrayOutputStream()
    private val totalBytes = AtomicInteger(0)
    private val outputLimitExceeded = AtomicBoolean(false)
    @Volatile
    private var killRequested = false
    @Volatile
    private var process: Process? = null
    @Volatile
    private var groupPid: Int? = null
    private var stdoutThread: Thread? = null
    private var stderrThread: Thread? = null
    private var stdinThread: Thread? = null
    private var watchThread: Thread? = null

    val result: Deferred<NativeProcessResult>
        get() = completion
    val isCompleted: Boolean
        get() = completion.isCompleted
    val killWasRequested: Boolean
        get() = killRequested
    val outputLimitHit: Boolean
        get() = outputLimitExceeded.get()
    val currentPid: Int?
        get() = groupPid
    val elapsedMs: Long
        get() = (System.nanoTime() - startedNs) / 1_000_000L

    fun start(): String? {
        val launcher = runtime.launcher
        if (!launcher.isFile) return "原生进程启动器不存在：${launcher.absolutePath}"
        if (!request.executable.exists()) return "原生工具不存在：${request.executable.absolutePath}"
        if (!request.workingDir.isDirectory) return "工作目录不存在：${request.workingDir.absolutePath}"

        val pidDir = File(runtime.rootDir, "tmp").apply { mkdirs() }
        val pidFile = File(pidDir, "pid-${UUID.randomUUID()}")
        val command = ArrayList<String>(request.args.size + 2)
        command.add(launcher.absolutePath)
        command.add(request.executable.absolutePath)
        command.addAll(request.args)

        val builder = ProcessBuilder(command)
        builder.directory(request.workingDir)
        builder.redirectErrorStream(false)
        builder.environment().clear()
        builder.environment().putAll(request.environment)
        builder.environment()["NATIVE_LAUNCHER_PID_FILE"] = pidFile.absolutePath

        val started = try {
            builder.start()
        } catch (t: Throwable) {
            return "启动原生进程失败：${t.message ?: t.javaClass.simpleName}"
        }
        process = started
        groupPid = readLauncherPid(pidFile, started) ?: pidOfProcess(started)

        val limitBytes = request.outputLimitBytes.coerceAtLeast(1)
        val onLimit: () -> Unit = { kill() }
        stdoutThread = startCaptureThread(
            name = "native-stdout",
            input = started.inputStream,
            buffer = stdoutBuffer,
            totalBytes = totalBytes,
            limitBytes = limitBytes,
            onLimit = onLimit,
        )
        stderrThread = startCaptureThread(
            name = "native-stderr",
            input = started.errorStream,
            buffer = stderrBuffer,
            totalBytes = totalBytes,
            limitBytes = limitBytes,
            onLimit = onLimit,
        )
        stdinThread = startStdinWriter("native-stdin", started.outputStream, request.stdin)

        watchThread = Thread({ watchProcess(started, pidFile) }, "native-watch").apply {
            isDaemon = true
            start()
        }
        return null
    }

    fun kill() {
        if (completion.isCompleted) return
        killRequested = true
        killProcessGroup(groupPid, process)
    }

    fun snapshotStdout(): String = synchronized(stdoutBuffer) {
        String(stdoutBuffer.toByteArray(), Charsets.UTF_8)
    }

    fun snapshotStderr(): String = synchronized(stderrBuffer) {
        String(stderrBuffer.toByteArray(), Charsets.UTF_8)
    }

    fun snapshotLiveOutput(): String = formatLiveCommandOutput(snapshotStdout(), snapshotStderr())

    private fun watchProcess(process: Process, pidFile: File) {
        var exitCode = -1
        try {
            exitCode = process.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            kill()
        }
        stdoutThread?.join(2000)
        stderrThread?.join(2000)
        stdinThread?.join(500)
        if (stdoutThread?.isAlive == true || stderrThread?.isAlive == true) {
            killProcessGroup(groupPid, process)
            stdoutThread?.join(500)
            stderrThread?.join(500)
        }
        val actualExit = when {
            process.isAlive -> -1
            else -> runCatching { process.exitValue() }.getOrDefault(exitCode)
        }
        val result = NativeProcessResult(
            exitCode = actualExit,
            stdout = snapshotStdout(),
            stderr = snapshotStderr(),
            timedOut = false,
            outputLimitExceeded = outputLimitExceeded.get(),
            elapsedMs = elapsedMs,
            failureMessage = null,
        )
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
        runCatching { pidFile.delete() }
        completion.complete(result)
    }

    private fun startCaptureThread(
        name: String,
        input: InputStream,
        buffer: ByteArrayOutputStream,
        totalBytes: AtomicInteger,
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
                    val previous = totalBytes.getAndAdd(read)
                    val allowed = (limitBytes - previous).coerceAtLeast(0)
                    if (allowed > 0) {
                        synchronized(buffer) {
                            buffer.write(chunk, 0, minOf(read, allowed))
                        }
                    }
                    if (previous + read > limitBytes && outputLimitExceeded.compareAndSet(false, true)) {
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
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun readLauncherPid(pidFile: File, process: Process): Int? {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < deadline) {
            if (pidFile.isFile && pidFile.length() > 0) {
                val pid = runCatching { pidFile.readText().trim().toIntOrNull() }.getOrNull()
                if (pid != null && pid > 0) return pid
            }
            if (!process.isAlive) {
                val pid = runCatching { pidFile.readText().trim().toIntOrNull() }.getOrNull()
                return pid?.takeIf { it > 0 }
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

    private fun pidOfProcess(process: Process): Int? = try {
        val method = process.javaClass.getMethod("pid")
        (method.invoke(process) as? Number)?.toInt()
    } catch (_: Throwable) {
        null
    }

    private fun killProcessGroup(groupPid: Int?, process: Process?) {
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
        if (process != null) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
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
