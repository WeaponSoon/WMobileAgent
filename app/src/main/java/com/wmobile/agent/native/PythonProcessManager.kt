package com.wmobile.agent.native

import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

class PythonProcessManager(context: Context) {
    private val runtime = NativeRuntime.get(context)
    private val executor = NativeProcessExecutor(runtime, MAX_CONCURRENT, "python")

    suspend fun execute(
        script: String,
        workspacePath: String,
        timeoutMs: Long,
    ): NativeProcessResult {
        val rt = runtime.pythonRuntime()
        val payload = buildJsonObject {
            put("script", script)
            put("workspace", workspacePath)
        }.toString().toByteArray(Charsets.UTF_8)
        val workingDir = workspacePath
            .takeIf { it.isNotBlank() }
            ?.let { File(it) }
            ?.takeIf { it.isDirectory }
            ?: File("/")
        return executor.execute(
            NativeProcessRequest(
                executable = rt.executable,
                args = listOf(rt.runnerScript.absolutePath),
                environment = rt.environment,
                workingDir = workingDir,
                stdin = payload,
                timeoutMs = timeoutMs,
                outputLimitBytes = OUTPUT_LIMIT_BYTES,
            )
        )
    }

    companion object {
        const val MAX_CONCURRENT = 3
        const val MIN_TIMEOUT_MS = 1_000L
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val MAX_TIMEOUT_MS = 600_000L
        const val OUTPUT_LIMIT_BYTES = 4 * 1024 * 1024
    }
}
