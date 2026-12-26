package com.wmobile.agent.network

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import com.wmobile.agent.domain.Attachment
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlin.math.min
import kotlin.math.sqrt

data class PreparedModelImage(
    val mediaType: String,
    val base64: String,
)

/**
 * 图片发送给模型前的尺寸/体积策略（纯 Kotlin，便于单测）。
 *
 * 原始图片直接按文件 Base64 编码会显著放大内存占用；这里限制单张图片尺寸与字节数，
 * 并由 [RequestImageBudget] 限制单次请求的累计 Base64 字符数，避免组装请求时 OOM。
 */
object ImagePayloadPolicy {
    const val MAX_DIMENSION = 1568
    const val MAX_PIXELS = 2_000_000L
    const val RAW_PASSTHROUGH_BYTES = 1_500_000L
    const val MAX_ENCODED_BYTES = 1_500_000
    const val MAX_TOTAL_BASE64_CHARS = 4_000_000
    const val FALLBACK_RAW_MAX_BYTES = 4_000_000L
    const val MAX_CACHE_BASE64_CHARS = 2_000_000

    data class Size(val width: Int, val height: Int)

    fun fitsLimits(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_DIMENSION,
        maxPixels: Long = MAX_PIXELS,
    ): Boolean {
        if (width <= 0 || height <= 0 || maxDimension <= 0 || maxPixels <= 0L) return false
        return width <= maxDimension &&
            height <= maxDimension &&
            width.toLong() * height.toLong() <= maxPixels
    }

    fun targetSize(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_DIMENSION,
        maxPixels: Long = MAX_PIXELS,
    ): Size {
        require(width > 0 && height > 0 && maxDimension > 0 && maxPixels > 0L) {
            "图片尺寸参数无效：${width}x${height}，maxDimension=$maxDimension，maxPixels=$maxPixels"
        }
        if (fitsLimits(width, height, maxDimension, maxPixels)) return Size(width, height)
        val scaleByDimension = min(
            maxDimension.toDouble() / width.toDouble(),
            maxDimension.toDouble() / height.toDouble(),
        )
        val scaleByPixels = sqrt(maxPixels.toDouble() / (width.toDouble() * height.toDouble()))
        val scale = min(1.0, min(scaleByDimension, scaleByPixels))
        val targetWidth = (width.toDouble() * scale).toInt().coerceAtLeast(1).coerceAtMost(maxDimension)
        val targetHeight = (height.toDouble() * scale).toInt().coerceAtLeast(1).coerceAtMost(maxDimension)
        return Size(targetWidth, targetHeight)
    }

    fun computeInSampleSize(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_DIMENSION,
        maxPixels: Long = MAX_PIXELS,
    ): Int {
        if (width <= 0 || height <= 0 || maxDimension <= 0 || maxPixels <= 0L) return 1
        val maxDecodedDimension = maxDimension.toLong() * 2L
        val maxDecodedPixels = maxPixels * 2L
        var sample = 1
        while (sample < 64) {
            val sampledWidth = (width / sample).coerceAtLeast(1)
            val sampledHeight = (height / sample).coerceAtLeast(1)
            if (sampledWidth <= maxDecodedDimension &&
                sampledHeight <= maxDecodedDimension &&
                sampledWidth.toLong() * sampledHeight.toLong() <= maxDecodedPixels
            ) {
                return sample
            }
            sample *= 2
        }
        return sample
    }
}

/**
 * 单次模型请求累计图片 Base64 字符预算。调用方按从新到旧的顺序预占，
 * 超出预算的旧图片退化为路径文本，保证最新图片仍可发送且请求体不会无限膨胀。
 */
class RequestImageBudget(
    private val maxChars: Int = ImagePayloadPolicy.MAX_TOTAL_BASE64_CHARS,
) {
    private var usedChars: Int = 0

    val used: Int get() = usedChars

    val remaining: Int get() = (maxChars - usedChars).coerceAtLeast(0)

    fun tryReserve(chars: Int): Boolean {
        if (chars <= 0) return true
        if (chars > remaining) return false
        usedChars += chars
        return true
    }
}

internal class ImagePayloadOptimizer {
    private data class CacheEntry(val payload: PreparedModelImage)

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {}
    private var cachedChars = 0

    fun prepare(attachment: Attachment): PreparedModelImage? {
        val path = attachment.path.trim()
        if (path.isEmpty()) return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        val length = file.length()
        if (length <= 0L) return null
        val key = "$path|$length|${file.lastModified()}|${attachment.mimeType}"
        synchronized(lock) {
            cache[key]?.let { return it.payload }
        }
        val payload = try {
            buildPayload(file, attachment)
        } catch (_: Throwable) {
            null
        } ?: return null
        if (payload.base64.length <= ImagePayloadPolicy.MAX_CACHE_BASE64_CHARS) {
            synchronized(lock) {
                cache[key]?.let { return it.payload }
                cache[key] = CacheEntry(payload)
                cachedChars += payload.base64.length
                val iterator = cache.entries.iterator()
                while (cachedChars > ImagePayloadPolicy.MAX_CACHE_BASE64_CHARS && iterator.hasNext()) {
                    val entry = iterator.next()
                    cachedChars -= entry.value.payload.base64.length
                    iterator.remove()
                }
            }
        }
        return payload
    }

    private fun buildPayload(file: File, attachment: Attachment): PreparedModelImage? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: Throwable) {
        }
        val width = options.outWidth
        val height = options.outHeight
        val declaredMime = attachment.mimeType.trim().lowercase()
            .takeIf { it.startsWith("image/") && !it.contains('*') }
            .orEmpty()
        val detectedMime = options.outMimeType?.trim()?.lowercase().orEmpty()
            .takeIf { it.startsWith("image/") && !it.contains('*') }
            .orEmpty()
        val sourceMime = when {
            declaredMime.isNotEmpty() -> declaredMime
            detectedMime.isNotEmpty() -> detectedMime
            else -> guessImageMime(file.name)
        }
        val validBounds = width > 0 && height > 0
        if (validBounds &&
            ImagePayloadPolicy.fitsLimits(width, height) &&
            file.length() <= ImagePayloadPolicy.RAW_PASSTHROUGH_BYTES
        ) {
            val bytes = file.readBytes()
            if (bytes.isEmpty()) return null
            return PreparedModelImage(
                mediaType = sourceMime,
                base64 = Base64.getEncoder().encodeToString(bytes),
            )
        }
        if (!validBounds) {
            if (file.length() > ImagePayloadPolicy.FALLBACK_RAW_MAX_BYTES) return null
            val bytes = file.readBytes()
            if (bytes.isEmpty()) return null
            return PreparedModelImage(
                mediaType = sourceMime,
                base64 = Base64.getEncoder().encodeToString(bytes),
            )
        }
        return encodeDownscaled(file, width, height)
    }

    private fun encodeDownscaled(file: File, sourceWidth: Int, sourceHeight: Int): PreparedModelImage? {
        var maxDimension = ImagePayloadPolicy.MAX_DIMENSION
        var allowPng = true
        for (attempt in 0 until 3) {
            val target = ImagePayloadPolicy.targetSize(
                sourceWidth,
                sourceHeight,
                maxDimension = maxDimension,
                maxPixels = ImagePayloadPolicy.MAX_PIXELS,
            )
            val decoded = decodeScaledBitmap(file, sourceWidth, sourceHeight, target) ?: return null
            var oriented = decoded
            var flattened: Bitmap? = null
            try {
                val rotated = applyExifOrientation(file, decoded)
                if (rotated !== decoded) {
                    decoded.recycle()
                }
                oriented = rotated
                val transparent = allowPng && hasTransparentPixels(oriented)
                val toEncode = if (!transparent && oriented.hasAlpha()) {
                    flattenOnWhite(oriented).also { flattened = it }
                } else {
                    oriented
                }
                val format = if (transparent) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val quality = if (transparent) {
                    100
                } else {
                    when (attempt) {
                        0 -> 85
                        1 -> 75
                        else -> 65
                    }
                }
                val output = ByteArrayOutputStream()
                if (!toEncode.compress(format, quality, output)) return null
                val bytes = output.toByteArray()
                if (bytes.isNotEmpty() && bytes.size <= ImagePayloadPolicy.MAX_ENCODED_BYTES) {
                    return PreparedModelImage(
                        mediaType = if (transparent) "image/png" else "image/jpeg",
                        base64 = Base64.getEncoder().encodeToString(bytes),
                    )
                }
                if (transparent) allowPng = false
            } finally {
                flattened?.let { bitmap ->
                    if (bitmap !== oriented && !bitmap.isRecycled) bitmap.recycle()
                }
                if (!oriented.isRecycled) oriented.recycle()
            }
            maxDimension = (maxDimension * 3 / 4).coerceAtLeast(MIN_ENCODED_DIMENSION)
        }
        return null
    }

    private fun decodeScaledBitmap(
        file: File,
        sourceWidth: Int,
        sourceHeight: Int,
        target: ImagePayloadPolicy.Size,
    ): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inSampleSize = ImagePayloadPolicy.computeInSampleSize(sourceWidth, sourceHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        if (decoded.width == target.width && decoded.height == target.height) return decoded
        return try {
            val scaled = Bitmap.createScaledBitmap(decoded, target.width, target.height, true)
            if (scaled !== decoded) decoded.recycle()
            scaled
        } catch (_: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            null
        }
    }

    private fun applyExifOrientation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        if (matrix.isIdentity) return bitmap
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun hasTransparentPixels(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return false
        val row = IntArray(width)
        for (y in 0 until height) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            for (pixel in row) {
                if ((pixel ushr 24) != 0xFF) return true
            }
        }
        return false
    }

    private fun flattenOnWhite(bitmap: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return result
    }

    private fun guessImageMime(fileName: String): String =
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heic"
            "avif" -> "image/avif"
            else -> "image/png"
        }

    private companion object {
        const val MIN_ENCODED_DIMENSION = 512
    }
}
