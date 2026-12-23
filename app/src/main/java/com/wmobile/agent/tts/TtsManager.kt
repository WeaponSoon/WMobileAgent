package com.wmobile.agent.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

class TtsManager(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val modelRootDir = File(appContext.filesDir, "tts")
    private val modelDir = File(modelRootDir, TtsModelCatalog.MODEL_DIR_NAME)
    private val partDir = File(modelRootDir, "${TtsModelCatalog.MODEL_DIR_NAME}.part")

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val modelExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wma-sherpa-tts").apply { isDaemon = true }
    }
    private val modelDispatcher: CoroutineDispatcher = modelExecutor.asCoroutineDispatcher()

    // 仅在 modelDispatcher 线程上访问 localTts
    private var localTts: OfflineTts? = null

    @Volatile
    private var localLoadFailed = false

    @Volatile
    private var localFallbackNotified = false

    private val _autoReadAnswers = MutableStateFlow(prefs.getBoolean(KEY_AUTO_READ_ANSWERS, false))
    val autoReadAnswers: StateFlow<Boolean> = _autoReadAnswers.asStateFlow()

    private val _playbackState = MutableStateFlow(TtsPlaybackState())
    val playbackState: StateFlow<TtsPlaybackState> = _playbackState.asStateFlow()

    private val _modelState = MutableStateFlow(inspectModelState())
    val modelState: StateFlow<TtsModelState> = _modelState.asStateFlow()

    private val downloadEpoch = AtomicLong(0L)
    private val downloadLock = Any()
    private var downloadJob: Job? = null
    private var pendingDownloadCleanup: Job? = null

    @Volatile
    private var activeDownloadCall: Call? = null

    @Volatile
    private var lastDownloadEmitAt = 0L

    private val playbackLock = Any()
    private var playbackJob: Job? = null
    private var playbackRequestId = 0L

    @Volatile
    private var currentAudioTrack: AudioTrack? = null

    @Volatile
    private var activeSystemTts: TextToSpeech? = null

    // region 设置

    fun setAutoReadAnswers(enabled: Boolean) {
        _autoReadAnswers.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_READ_ANSWERS, enabled).apply()
    }

    // endregion

    // region 模型下载 / 删除

    fun downloadModel() {
        val current = _modelState.value
        if (current.downloading || current.deleting) return
        if (isModelDirComplete()) {
            _modelState.value = TtsModelState(
                installed = true,
                downloading = false,
                downloadedBytes = TtsModelCatalog.totalBytes,
                totalBytes = TtsModelCatalog.totalBytes,
            )
            return
        }
        val epoch = downloadEpoch.incrementAndGet()
        localLoadFailed = false
        localFallbackNotified = false
        lastDownloadEmitAt = 0L
        _modelState.value = TtsModelState(
            installed = false,
            downloading = true,
            downloadedBytes = computePartBytes(),
            totalBytes = TtsModelCatalog.totalBytes,
            currentFile = null,
            error = null,
        )
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val cleanup = synchronized(downloadLock) { pendingDownloadCleanup }
                if (cleanup != null) {
                    runCatching { cleanup.join() }
                }
                ensureDownloadActive(epoch)
                if (modelDir.exists()) {
                    modelDir.deleteRecursively()
                }
                if (!partDir.exists() && !partDir.mkdirs()) {
                    throw IOException("无法创建模型下载目录")
                }
                var completedBytes = 0L
                for (spec in TtsModelCatalog.files) {
                    ensureDownloadActive(epoch)
                    val target = File(partDir, spec.name)
                    if (target.exists()) {
                        val existingLength = target.length()
                        if (existingLength == spec.bytes) {
                            completedBytes += spec.bytes
                            emitDownloadProgress(epoch, completedBytes, spec.name, force = true)
                            continue
                        }
                        if (existingLength > spec.bytes) {
                            target.delete()
                        }
                    }
                    val partialLength = if (target.isFile) target.length().coerceIn(0L, spec.bytes) else 0L
                    emitDownloadProgress(epoch, completedBytes + partialLength, spec.name, force = true)
                    downloadFileWithFallback(spec, target, completedBytes, epoch)
                    ensureDownloadActive(epoch)
                    val actualLength = target.length()
                    if (actualLength != spec.bytes) {
                        throw IOException(
                            "${spec.name} 大小校验失败（期望 ${spec.bytes}，实际 $actualLength）",
                        )
                    }
                    completedBytes += spec.bytes
                    emitDownloadProgress(epoch, completedBytes, spec.name, force = true)
                }
                ensureDownloadActive(epoch)
                if (modelDir.exists()) {
                    modelDir.deleteRecursively()
                }
                if (!partDir.exists() || !partDir.renameTo(modelDir)) {
                    throw IOException("模型文件安装失败（重命名失败）")
                }
                localLoadFailed = false
                localFallbackNotified = false
                if (epoch == downloadEpoch.get()) {
                    _modelState.value = TtsModelState(
                        installed = true,
                        downloading = false,
                        downloadedBytes = TtsModelCatalog.totalBytes,
                        totalBytes = TtsModelCatalog.totalBytes,
                    )
                    toast("语音模型下载完成")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (epoch == downloadEpoch.get()) {
                    val message = t.message?.takeIf { it.isNotBlank() } ?: "下载失败"
                    val latest = _modelState.value
                    _modelState.value = latest.copy(
                        downloading = false,
                        currentFile = null,
                        error = message,
                    )
                    toast("模型下载失败：$message")
                }
            }
        }
        synchronized(downloadLock) {
            downloadJob = job
        }
        job.invokeOnCompletion {
            synchronized(downloadLock) {
                if (downloadJob === job) downloadJob = null
            }
        }
        job.start()
    }

    fun cancelModelDownload() {
        val job: Job?
        synchronized(downloadLock) {
            job = downloadJob
            downloadJob = null
        }
        downloadEpoch.incrementAndGet()
        runCatching { activeDownloadCall?.cancel() }
        activeDownloadCall = null
        job?.cancel()
        _modelState.value = TtsModelState(
            installed = isModelDirComplete(),
            downloading = false,
            downloadedBytes = 0L,
            totalBytes = TtsModelCatalog.totalBytes,
            currentFile = null,
            error = null,
        )
        val cleanup = scope.launch(Dispatchers.IO) {
            runCatching { job?.join() }
            runCatching { partDir.deleteRecursively() }
        }
        synchronized(downloadLock) {
            pendingDownloadCleanup = cleanup
        }
        cleanup.invokeOnCompletion {
            synchronized(downloadLock) {
                if (pendingDownloadCleanup === cleanup) pendingDownloadCleanup = null
            }
        }
    }

    fun deleteModel() {
        if (_modelState.value.deleting) return
        val oldDownloadJob: Job?
        val oldCleanupJob: Job?
        synchronized(downloadLock) {
            oldDownloadJob = downloadJob
            downloadJob = null
            oldCleanupJob = pendingDownloadCleanup
        }
        downloadEpoch.incrementAndGet()
        runCatching { activeDownloadCall?.cancel() }
        activeDownloadCall = null
        oldDownloadJob?.cancel()
        stop()
        val epoch = downloadEpoch.get()
        localLoadFailed = false
        localFallbackNotified = false
        _modelState.value = _modelState.value.copy(
            downloading = false,
            currentFile = null,
            error = null,
            deleting = true,
        )
        scope.launch {
            try {
                if (oldDownloadJob != null || oldCleanupJob != null) {
                    withContext(NonCancellable) {
                        if (oldDownloadJob != null) runCatching { oldDownloadJob.join() }
                        if (oldCleanupJob != null) runCatching { oldCleanupJob.join() }
                    }
                }
                // 在专用单线程调度器上释放，等待任何仍在执行的 generate 返回
                withContext(modelDispatcher) {
                    runCatching { localTts?.release() }
                    localTts = null
                }
                withContext(Dispatchers.IO) {
                    runCatching { partDir.deleteRecursively() }
                    runCatching { modelDir.deleteRecursively() }
                }
                if (epoch == downloadEpoch.get()) {
                    _modelState.value = TtsModelState(
                        installed = false,
                        downloading = false,
                        downloadedBytes = 0L,
                        totalBytes = TtsModelCatalog.totalBytes,
                        currentFile = null,
                        error = null,
                        deleting = false,
                    )
                    toast("语音模型已删除")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (epoch == downloadEpoch.get()) {
                    val message = t.message ?: "未知错误"
                    _modelState.value = TtsModelState(
                        installed = isModelDirComplete(),
                        downloading = false,
                        downloadedBytes = computePartBytes(),
                        totalBytes = TtsModelCatalog.totalBytes,
                        currentFile = null,
                        error = "删除失败：$message",
                        deleting = false,
                    )
                    toast("删除语音模型失败：$message")
                }
            }
        }
    }

    private fun inspectModelState(): TtsModelState {
        val total = TtsModelCatalog.totalBytes
        if (isModelDirComplete()) {
            return TtsModelState(
                installed = true,
                downloading = false,
                downloadedBytes = total,
                totalBytes = total,
            )
        }
        return TtsModelState(
            installed = false,
            downloading = false,
            downloadedBytes = computePartBytes(),
            totalBytes = total,
        )
    }

    private fun isModelDirComplete(): Boolean =
        TtsModelCatalog.files.all { spec ->
            val file = File(modelDir, spec.name)
            file.isFile && file.length() == spec.bytes
        }

    private fun computePartBytes(): Long =
        TtsModelCatalog.files.sumOf { spec ->
            val file = File(partDir, spec.name)
            if (!file.isFile) {
                0L
            } else {
                val length = file.length()
                if (length in 0..spec.bytes) length else 0L
            }
        }

    private suspend fun ensureDownloadActive(epoch: Long) {
        if (epoch != downloadEpoch.get()) throw CancellationException("下载已取消或已过期")
        currentCoroutineContext().ensureActive()
    }

    private fun emitDownloadProgress(
        epoch: Long,
        downloadedBytes: Long,
        currentFile: String?,
        force: Boolean,
    ) {
        if (epoch != downloadEpoch.get()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastDownloadEmitAt < 100L) return
        lastDownloadEmitAt = now
        val current = _modelState.value
        if (!current.downloading) return
        _modelState.value = current.copy(
            downloadedBytes = downloadedBytes.coerceIn(0L, current.totalBytes),
            currentFile = currentFile ?: current.currentFile,
            error = null,
        )
    }

    private suspend fun downloadFileWithFallback(
        spec: TtsModelFile,
        target: File,
        baseDownloadedBytes: Long,
        epoch: Long,
    ) {
        var lastError: Throwable? = null
        for (prefix in TtsModelCatalog.sourcePrefixes) {
            ensureDownloadActive(epoch)
            try {
                downloadFileFromUrl(
                    url = prefix + spec.name,
                    spec = spec,
                    target = target,
                    baseDownloadedBytes = baseDownloadedBytes,
                    epoch = epoch,
                )
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (epoch != downloadEpoch.get()) throw CancellationException()
                lastError = t
            }
        }
        throw IOException(
            "下载 ${spec.name} 失败：${lastError?.message ?: "未知错误"}",
            lastError,
        )
    }

    private suspend fun downloadFileFromUrl(
        url: String,
        spec: TtsModelFile,
        target: File,
        baseDownloadedBytes: Long,
        epoch: Long,
    ) {
        var existingLength = if (target.isFile) target.length() else 0L
        if (existingLength == spec.bytes) return
        if (existingLength > spec.bytes) {
            target.delete()
            existingLength = 0L
        }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "WMobileAgent/1.0")
            .header("Accept-Encoding", "identity")
        if (existingLength > 0) {
            builder.header("Range", "bytes=$existingLength-")
        }
        val call = httpClient.newCall(builder.build())
        activeDownloadCall = call
        val job = currentCoroutineContext()[Job]
        val cancellationHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { call.cancel() }
            }
        }
        try {
            val response = call.execute()
            response.use { resp ->
                val code = resp.code
                val append: Boolean
                when (code) {
                    200 -> append = false
                    206 -> append = existingLength > 0
                    416 -> {
                        if (existingLength == spec.bytes) return
                        target.delete()
                        throw IOException("Range 请求无效（HTTP 416）")
                    }
                    else -> throw IOException("HTTP $code")
                }
                val body = resp.body ?: throw IOException("下载响应为空")
                var currentSize = if (append) existingLength else 0L
                FileOutputStream(target, append).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureDownloadActive(epoch)
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            currentSize += read
                            if (currentSize > spec.bytes) {
                                throw IOException("${spec.name} 大小超出预期")
                            }
                            emitDownloadProgress(
                                epoch = epoch,
                                downloadedBytes = baseDownloadedBytes + currentSize,
                                currentFile = spec.name,
                                force = false,
                            )
                        }
                        output.flush()
                    }
                }
                val finalSize = target.length()
                if (finalSize != spec.bytes) {
                    throw IOException("${spec.name} 大小不匹配（期望 ${spec.bytes}，实际 $finalSize）")
                }
                emitDownloadProgress(
                    epoch = epoch,
                    downloadedBytes = baseDownloadedBytes + spec.bytes,
                    currentFile = spec.name,
                    force = true,
                )
            }
        } finally {
            cancellationHandle?.dispose()
            if (activeDownloadCall === call) activeDownloadCall = null
        }
    }

    // endregion

    // region 朗读控制

    fun speak(
        ownerKey: String,
        title: String,
        text: String,
        startOffset: Int = 0,
        endOffset: Int = text.length,
        markdown: Boolean = false,
    ) {
        val spokenText: String
        val rangeStart: Int
        val rangeEnd: Int
        if (markdown) {
            spokenText = TtsTextFormatter.markdownToSpeech(text)
            val total = spokenText.length
            rangeStart = startOffset.coerceIn(0, total)
            rangeEnd = if (startOffset == 0 && endOffset >= text.length) {
                total
            } else {
                endOffset.coerceIn(rangeStart, total)
            }
        } else {
            spokenText = text
            val total = text.length
            rangeStart = startOffset.coerceIn(0, total)
            rangeEnd = endOffset.coerceIn(rangeStart, total)
        }
        var hasSpokenText = false
        for (index in rangeStart until rangeEnd) {
            if (!spokenText[index].isWhitespace()) {
                hasSpokenText = true
                break
            }
        }
        if (rangeStart >= rangeEnd || !hasSpokenText) {
            toast("没有可朗读的内容")
            return
        }

        stop()
        val requestId = synchronized(playbackLock) {
            playbackRequestId += 1
            playbackRequestId
        }
        val useLocal = !localLoadFailed && isModelDirComplete()
        _playbackState.value = TtsPlaybackState(
            active = true,
            preparing = true,
            ownerKey = ownerKey,
            title = title,
            engine = if (useLocal) TtsEngineKind.LOCAL_MODEL else TtsEngineKind.SYSTEM,
            progress = 0f,
            currentOffset = rangeStart,
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
        )
        val job = scope.launch(Dispatchers.IO) {
            try {
                if (useLocal) {
                    try {
                        runLocalPlayback(requestId, spokenText, rangeStart, rangeEnd)
                        finishPlayback(requestId)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (!isCurrentRequest(requestId)) throw CancellationException()
                        notifyLocalFallbackOnce()
                        localLoadFailed = true
                        withContext(NonCancellable + modelDispatcher) {
                            runCatching { localTts?.release() }
                            localTts = null
                        }
                        val fallbackStart = _playbackState.value.currentOffset
                            .coerceIn(rangeStart, rangeEnd)
                        updatePlaybackState(requestId) {
                            it.copy(
                                engine = TtsEngineKind.SYSTEM,
                                preparing = true,
                                currentOffset = fallbackStart,
                                progress = computeProgress(fallbackStart, rangeStart, rangeEnd),
                                highlightStart = -1,
                                highlightEnd = -1,
                            )
                        }
                        if (fallbackStart < rangeEnd) {
                            runSystemPlayback(
                                requestId = requestId,
                                text = spokenText,
                                rangeStart = rangeStart,
                                rangeEnd = rangeEnd,
                                startOffset = fallbackStart,
                            )
                        }
                        finishPlayback(requestId)
                    }
                } else {
                    try {
                        runSystemPlayback(
                            requestId = requestId,
                            text = spokenText,
                            rangeStart = rangeStart,
                            rangeEnd = rangeEnd,
                            startOffset = rangeStart,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (isCurrentRequest(requestId)) {
                            toast("系统语音朗读不可用：${t.message ?: "未知错误"}")
                        }
                    }
                    finishPlayback(requestId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isCurrentRequest(requestId)) {
                    toast("朗读失败：${t.message ?: "未知错误"}")
                    finishPlayback(requestId)
                }
            }
        }
        synchronized(playbackLock) {
            if (requestId == playbackRequestId) {
                playbackJob = job
            }
        }
        job.invokeOnCompletion {
            synchronized(playbackLock) {
                if (playbackJob === job) playbackJob = null
            }
        }
    }

    fun stop() {
        val jobToCancel: Job?
        synchronized(playbackLock) {
            playbackRequestId += 1
            jobToCancel = playbackJob
            playbackJob = null
        }
        _playbackState.value = TtsPlaybackState()
        jobToCancel?.cancel()
        releaseAudioTrack()
        runCatching { activeSystemTts?.stop() }
    }

    fun stopForOwnerPrefix(prefix: String) {
        val state = _playbackState.value
        if (!state.active) return
        if (state.ownerKey == prefix || state.ownerKey.startsWith(prefix)) {
            stop()
        }
    }

    // endregion

    // region 本地模型朗读

    private suspend fun runLocalPlayback(
        requestId: Long,
        text: String,
        rangeStart: Int,
        rangeEnd: Int,
    ) {
        val chunks = TtsTextChunker.splitSentences(text, rangeStart, rangeEnd, LOCAL_CHUNK_CHARS)
        if (chunks.isEmpty()) return
        val channel = Channel<LocalPipelineEvent>(capacity = 2)
        coroutineScope {
            val producer = launch(Dispatchers.Default) {
                try {
                    for (chunk in chunks) {
                        if (!isCurrentRequest(requestId)) throw CancellationException()
                        ensureActive()
                        val generated = withContext(modelDispatcher) {
                            if (!isCurrentRequest(requestId)) throw CancellationException()
                            val tts = try {
                                ensureLocalTtsLoaded()
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                throw LocalModelException(t)
                            }
                            try {
                                tts.generateWithConfig(chunk.text, GenerationConfig(speed = 1.0f))
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                runCatching { tts.release() }
                                if (localTts === tts) localTts = null
                                throw LocalModelException(t)
                            }
                        }
                        if (!isCurrentRequest(requestId)) throw CancellationException()
                        updatePlaybackState(requestId) {
                            it.copy(
                                preparing = false,
                                engine = TtsEngineKind.LOCAL_MODEL,
                            )
                        }
                        channel.send(
                            LocalPipelineEvent.Audio(
                                chunk = chunk,
                                samples = generated.samples,
                                sampleRate = generated.sampleRate,
                            ),
                        )
                    }
                    channel.close()
                } catch (ce: CancellationException) {
                    channel.close()
                    throw ce
                } catch (t: Throwable) {
                    try {
                        channel.send(LocalPipelineEvent.Failure(t))
                    } catch (ce: CancellationException) {
                        channel.close()
                        throw ce
                    }
                    channel.close()
                }
            }
            var audioSink: PcmAudioSink? = null
            try {
                for (event in channel) {
                    if (!isCurrentRequest(requestId)) throw CancellationException()
                    when (event) {
                        is LocalPipelineEvent.Failure -> throw event.error
                        is LocalPipelineEvent.Audio -> {
                            val chunk = event.chunk
                            val sampleRate = event.sampleRate.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
                            updatePlaybackState(requestId) {
                                it.copy(
                                    preparing = false,
                                    engine = TtsEngineKind.LOCAL_MODEL,
                                    currentOffset = chunk.start,
                                    progress = computeProgress(chunk.start, rangeStart, rangeEnd),
                                    highlightStart = chunk.sentenceStart,
                                    highlightEnd = chunk.sentenceEnd,
                                )
                            }
                            if (event.samples.isNotEmpty()) {
                                val sink = audioSink ?: PcmAudioSink(sampleRate).also { audioSink = it }
                                sink.write(event.samples, requestId) { fraction ->
                                    val span = chunk.end - chunk.start
                                    val offset = chunk.start + (span * fraction).toInt().coerceIn(0, span)
                                    updatePlaybackState(requestId) {
                                        it.copy(
                                            currentOffset = offset,
                                            progress = computeProgress(offset, rangeStart, rangeEnd),
                                        )
                                    }
                                }
                            }
                            updatePlaybackState(requestId) {
                                it.copy(
                                    currentOffset = chunk.end,
                                    progress = computeProgress(chunk.end, rangeStart, rangeEnd),
                                )
                            }
                        }
                    }
                }
                // 等待最后一个缓冲块真正播放完，避免每段结尾被截断。
                audioSink?.drain(requestId)
            } finally {
                audioSink?.release()
                producer.cancel()
            }
        }
    }

    private fun ensureLocalTtsLoaded(): OfflineTts {
        localTts?.let { return it }
        if (!isModelDirComplete()) throw IOException("本地语音模型未下载或不完整")
        val dir = modelDir.absolutePath
        val vits = OfflineTtsVitsModelConfig(
            model = "$dir/model.onnx",
            lexicon = "$dir/lexicon.txt",
            tokens = "$dir/tokens.txt",
        )
        val modelConfig = OfflineTtsModelConfig(
            vits = vits,
            numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
            debug = false,
            provider = "cpu",
        )
        val config = OfflineTtsConfig(
            model = modelConfig,
            ruleFsts = "$dir/date.fst,$dir/number.fst",
            maxNumSentences = 1,
            silenceScale = 0.2f,
        )
        val tts = OfflineTts(assetManager = null, config = config)
        localTts = tts
        return tts
    }

    private inner class PcmAudioSink(sampleRate: Int) {
        val track: AudioTrack
        private var framesWritten = 0L

        init {
            val rate = sampleRate.coerceAtLeast(8_000)
            val minBuffer = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            )
            val bufferSize = if (minBuffer > 0) maxOf(minBuffer, 8192) else 8192
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            currentAudioTrack = track
            track.play()
        }

        suspend fun write(
            samples: FloatArray,
            requestId: Long,
            onProgress: (Float) -> Unit,
        ) {
            val blockSize = 2048
            var index = 0
            var lastEmitAt = 0L
            var lastFraction = 0f
            while (index < samples.size) {
                if (!isCurrentRequest(requestId) || !currentCoroutineContext().isActive) {
                    throw CancellationException()
                }
                val count = min(blockSize, samples.size - index)
                val written = track.write(samples, index, count, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) {
                    throw IOException("音频输出失败（$written）")
                }
                index += written
                framesWritten += written.toLong()
                val fraction = index.toFloat() / samples.size.toFloat()
                val now = SystemClock.elapsedRealtime()
                if (index >= samples.size || now - lastEmitAt >= 100L || fraction - lastFraction >= 0.02f) {
                    onProgress(fraction)
                    lastEmitAt = now
                    lastFraction = fraction
                }
            }
        }

        suspend fun drain(requestId: Long) {
            if (framesWritten <= 0L) return
            val durationMs = framesWritten * 1000L / track.sampleRate.coerceAtLeast(1)
            val deadline = SystemClock.elapsedRealtime() + durationMs + 2_000L
            while (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                val head = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
                if (head >= framesWritten) break
                if (SystemClock.elapsedRealtime() > deadline) break
                if (!isCurrentRequest(requestId) || !currentCoroutineContext().isActive) {
                    throw CancellationException()
                }
                delay(20)
            }
        }

        fun release() {
            if (currentAudioTrack === track) currentAudioTrack = null
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun releaseAudioTrack() {
        val track = currentAudioTrack
        currentAudioTrack = null
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    // endregion

    // region 系统 TTS 回退

    private suspend fun createTextToSpeech(): TextToSpeech? =
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { cont ->
                var tts: TextToSpeech? = null
                tts = TextToSpeech(appContext) { status ->
                    val created = tts
                    if (status == TextToSpeech.SUCCESS && created != null) {
                        if (cont.isActive) {
                            cont.resume(created)
                        } else {
                            runCatching { created.shutdown() }
                        }
                    } else {
                        runCatching { created?.shutdown() }
                        if (cont.isActive) cont.resume(null)
                    }
                }
                cont.invokeOnCancellation {
                    val created = tts
                    if (created != null) {
                        scope.launch(Dispatchers.Main.immediate) {
                            runCatching { created.shutdown() }
                        }
                    }
                }
            }
        }

    private suspend fun runSystemPlayback(
        requestId: Long,
        text: String,
        rangeStart: Int,
        rangeEnd: Int,
        startOffset: Int,
    ) {
        val chunks = TtsTextChunker.splitSentences(text, startOffset, rangeEnd, SYSTEM_CHUNK_CHARS)
        if (chunks.isEmpty()) return
        val tts = createTextToSpeech() ?: throw IOException("无法初始化系统 TTS")
        if (!isCurrentRequest(requestId)) {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { tts.shutdown() }
            }
            throw CancellationException()
        }
        activeSystemTts = tts
        val completions = Channel<String>(capacity = 8)
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId != null) completions.trySend("START:$utteranceId")
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) completions.trySend("DONE:$utteranceId")
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != null) completions.trySend("ERROR:$utteranceId")
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != null) completions.trySend("ERROR:$utteranceId")
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != null) completions.trySend("STOP:$utteranceId")
            }
        }
        val pending = HashMap<String, TtsChunk>()
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        try {
            val ready = withContext(Dispatchers.Main.immediate) {
                tts.setOnUtteranceProgressListener(listener)
                runCatching {
                    tts.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                }
                tts.setSpeechRate(1.0f)
                var languageResult = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
                if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                    languageResult = tts.setLanguage(Locale.getDefault())
                }
                if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                    languageResult = tts.setLanguage(Locale.US)
                }
                languageResult >= TextToSpeech.LANG_AVAILABLE
            }
            if (!ready) throw IOException("系统 TTS 不支持当前语言")
            updatePlaybackState(requestId) { it.copy(engine = TtsEngineKind.SYSTEM) }
            var nextIndex = 0
            var inFlight = 0
            var completed = 0
            val total = chunks.size
            while (completed < total) {
                if (!isCurrentRequest(requestId) || !currentCoroutineContext().isActive) {
                    throw CancellationException()
                }
                while (inFlight < SYSTEM_MAX_QUEUED && nextIndex < total) {
                    val chunk = chunks[nextIndex]
                    val utteranceId = "wma-$requestId-$nextIndex-${chunk.start}"
                    val result = withContext(Dispatchers.Main.immediate) {
                        tts.speak(chunk.text, TextToSpeech.QUEUE_ADD, params, utteranceId)
                    }
                    if (result != TextToSpeech.SUCCESS) {
                        throw IOException("系统 TTS 无法播放")
                    }
                    pending[utteranceId] = chunk
                    inFlight += 1
                    nextIndex += 1
                    if (completed == 0 && inFlight == 1) {
                        updatePlaybackState(requestId) {
                            it.copy(
                                preparing = false,
                                engine = TtsEngineKind.SYSTEM,
                                currentOffset = chunk.start,
                                progress = computeProgress(chunk.start, rangeStart, rangeEnd),
                                highlightStart = chunk.sentenceStart,
                                highlightEnd = chunk.sentenceEnd,
                            )
                        }
                    }
                }
                val event = completions.receive()
                if (!isCurrentRequest(requestId)) throw CancellationException()
                val separator = event.indexOf(':')
                if (separator <= 0) continue
                val type = event.substring(0, separator)
                val utteranceId = event.substring(separator + 1)
                val chunk = pending[utteranceId] ?: continue
                when (type) {
                    "START" -> {
                        updatePlaybackState(requestId) {
                            it.copy(
                                preparing = false,
                                engine = TtsEngineKind.SYSTEM,
                                currentOffset = chunk.start,
                                progress = computeProgress(chunk.start, rangeStart, rangeEnd),
                                highlightStart = chunk.sentenceStart,
                                highlightEnd = chunk.sentenceEnd,
                            )
                        }
                    }

                    "DONE" -> {
                        pending.remove(utteranceId)
                        inFlight = (inFlight - 1).coerceAtLeast(0)
                        completed += 1
                        updatePlaybackState(requestId) {
                            it.copy(
                                preparing = false,
                                engine = TtsEngineKind.SYSTEM,
                                currentOffset = chunk.end,
                                progress = computeProgress(chunk.end, rangeStart, rangeEnd),
                            )
                        }
                    }

                    else -> throw IOException("系统 TTS 播放失败（可能缺少中文语音包或系统语音服务不可用）")
                }
            }
        } finally {
            if (activeSystemTts === tts) activeSystemTts = null
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { tts.stop() }
                runCatching { tts.shutdown() }
            }
        }
    }

    // endregion

    // region 内部工具

    private fun isCurrentRequest(requestId: Long): Boolean =
        synchronized(playbackLock) { playbackRequestId == requestId }

    private fun updatePlaybackState(
        requestId: Long,
        transform: (TtsPlaybackState) -> TtsPlaybackState,
    ) {
        synchronized(playbackLock) {
            if (playbackRequestId != requestId) return
            val current = _playbackState.value
            if (!current.active) return
            _playbackState.value = transform(current)
        }
    }

    private fun finishPlayback(requestId: Long) {
        synchronized(playbackLock) {
            if (playbackRequestId != requestId) return
            if (_playbackState.value.active) {
                _playbackState.value = TtsPlaybackState()
            }
        }
    }

    private fun computeProgress(offset: Int, rangeStart: Int, rangeEnd: Int): Float {
        val span = (rangeEnd - rangeStart).coerceAtLeast(1)
        return ((offset - rangeStart).toFloat() / span.toFloat()).coerceIn(0f, 1f)
    }

    private fun notifyLocalFallbackOnce() {
        if (localFallbackNotified) return
        localFallbackNotified = true
        toast("本地语音模型加载失败，已回退到系统 TTS")
    }

    private fun toast(message: String) {
        scope.launch(Dispatchers.Main.immediate) {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private sealed interface LocalPipelineEvent {
        data class Audio(
            val chunk: TtsChunk,
            val samples: FloatArray,
            val sampleRate: Int,
        ) : LocalPipelineEvent

        data class Failure(val error: Throwable) : LocalPipelineEvent
    }

    private class LocalModelException(cause: Throwable) :
        IOException(cause.message ?: "本地语音模型错误", cause)

    // endregion

    private companion object {
        const val PREFS_NAME = "tts_prefs"
        const val KEY_AUTO_READ_ANSWERS = "auto_read_answers"
        const val LOCAL_CHUNK_CHARS = 120
        const val SYSTEM_CHUNK_CHARS = 300
        const val SYSTEM_MAX_QUEUED = 2
        const val DEFAULT_SAMPLE_RATE = 22_050
    }
}
