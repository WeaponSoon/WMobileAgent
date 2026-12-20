package com.wmobile.agent.native

import android.content.Context
import java.io.File

class GitProcessManager(context: Context) {
    private val runtime = NativeRuntime.get(context)
    private val executor = NativeProcessExecutor(runtime, MAX_CONCURRENT, "git")

    suspend fun execute(
        args: List<String>,
        workingDir: File,
        timeoutMs: Long,
        extraEnvironment: Map<String, String> = emptyMap(),
    ): NativeProcessResult {
        val rt = runtime.gitRuntime()
        val env = HashMap<String, String>(rt.environment)
        env.putAll(extraEnvironment)
        return executor.execute(
            NativeProcessRequest(
                executable = rt.executable,
                args = args,
                environment = env,
                workingDir = workingDir,
                timeoutMs = timeoutMs,
                outputLimitBytes = OUTPUT_LIMIT_BYTES,
            )
        )
    }

    companion object {
        const val MAX_CONCURRENT = 4
        const val MIN_TIMEOUT_MS = 1_000L
        const val DEFAULT_LOCAL_TIMEOUT_MS = 30_000L
        const val DEFAULT_NETWORK_TIMEOUT_MS = 120_000L
        const val MAX_TIMEOUT_MS = 600_000L
        const val OUTPUT_LIMIT_BYTES = 2 * 1024 * 1024
    }
}
