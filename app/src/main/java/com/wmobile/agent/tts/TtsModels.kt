package com.wmobile.agent.tts

enum class TtsEngineKind { LOCAL_MODEL, SYSTEM }

data class TtsPlaybackState(
    val active: Boolean = false,
    val preparing: Boolean = false,
    val ownerKey: String = "",
    val title: String = "",
    val engine: TtsEngineKind = TtsEngineKind.SYSTEM,
    val progress: Float = 0f,
    val currentOffset: Int = 0,
    val rangeStart: Int = 0,
    val rangeEnd: Int = 0,
    val highlightStart: Int = -1,
    val highlightEnd: Int = -1,
)

data class TtsModelState(
    val installed: Boolean = false,
    val downloading: Boolean = false,
    val totalBytes: Long = TtsModelCatalog.totalBytes,
    val currentFile: String? = null,
    val error: String? = null,
    val deleting: Boolean = false,
    val downloadedBytes: Long = 0L,
) {
    val progress: Float
        get() {
            val total = totalBytes.coerceAtLeast(1L)
            val value = if (installed) total else downloadedBytes.coerceIn(0L, total)
            return (value.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
        }
}

object TtsOwnerKeys {
    fun chat(sessionId: String, messageId: Long): String = "chat:$sessionId:$messageId"
    fun chatSessionPrefix(sessionId: String): String = "chat:$sessionId:"
    fun file(fileKey: String): String = "file:$fileKey"
    fun settings(): String = "settings:preview"
}

data class TtsModelFile(
    val name: String,
    val bytes: Long,
)

object TtsModelCatalog {
    const val MODEL_DIR_NAME = "vits-melo-tts-zh_en"
    const val MODEL_REPO = "csukuangfj/vits-melo-tts-zh_en"
    const val HF_MIRROR_BASE = "https://hf-mirror.com/$MODEL_REPO/resolve/main/"
    const val HUGGING_FACE_BASE = "https://huggingface.co/$MODEL_REPO/resolve/main/"

    /**
     * 先下载小文件便于快速验证下载源，最后下载大体积的 model.onnx。
     */
    val files: List<TtsModelFile> = listOf(
        TtsModelFile("tokens.txt", 655L),
        TtsModelFile("date.fst", 59_154L),
        TtsModelFile("number.fst", 64_482L),
        TtsModelFile("phone.fst", 88_630L),
        TtsModelFile("new_heteronym.fst", 21_974L),
        TtsModelFile("lexicon.txt", 6_837_671L),
        TtsModelFile("model.onnx", 170_429_550L),
    )

    val totalBytes: Long = files.sumOf { it.bytes }

    val sourcePrefixes: List<String> = listOf(HF_MIRROR_BASE, HUGGING_FACE_BASE)
}
