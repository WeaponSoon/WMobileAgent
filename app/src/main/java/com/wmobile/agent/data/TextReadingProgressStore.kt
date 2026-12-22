package com.wmobile.agent.data

import android.content.Context
import java.util.Locale

data class TextReadingProgress(
    val charOffset: Int = 0,
    val fraction: Float = 0f,
    val textLength: Int = 0,
) {
    fun encode(): String {
        val safeCharOffset = charOffset.coerceAtLeast(0)
        val safeTextLength = textLength.coerceAtLeast(0)
        val safeFraction = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        return "$safeCharOffset|$safeTextLength|" +
            String.format(Locale.US, "%.6f", safeFraction)
    }

    companion object {
        fun decode(raw: String?): TextReadingProgress? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|')
            if (parts.size != 3) return null
            val charOffset = parts[0].trim().toIntOrNull() ?: return null
            val textLength = parts[1].trim().toIntOrNull() ?: return null
            val fraction = parts[2].trim().toFloatOrNull() ?: return null
            if (charOffset < 0 || textLength < 0) return null
            if (!fraction.isFinite() || fraction < 0f || fraction > 1f) return null
            return TextReadingProgress(
                charOffset = charOffset,
                fraction = fraction,
                textLength = textLength,
            )
        }
    }
}

class TextReadingProgressStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    fun load(fileKey: String): TextReadingProgress? {
        if (fileKey.isBlank()) return null
        return runCatching {
            val raw = prefs.getString(KEY_PREFIX + fileKey, null)
            TextReadingProgress.decode(raw)
        }.getOrNull()
    }

    fun save(fileKey: String, progress: TextReadingProgress) {
        if (fileKey.isBlank()) return
        try {
            prefs.edit()
                .putString(KEY_PREFIX + fileKey, progress.encode())
                .apply()
        } catch (_: Exception) {
            // 忽略损坏或不可用的偏好存储，避免影响编辑流程。
        }
    }

    private companion object {
        const val PREFS_NAME = "text_reading_progress"
        const val KEY_PREFIX = "progress:"
    }
}
