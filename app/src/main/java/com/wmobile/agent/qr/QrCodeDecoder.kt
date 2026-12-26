package com.wmobile.agent.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap

private val QR_DECODE_HINTS: Map<DecodeHintType, Any> = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
    put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
    put(DecodeHintType.TRY_HARDER, true)
}

internal fun decodeQrLuminance(
    luminance: ByteArray,
    width: Int,
    height: Int,
    rotationDegrees: Int = 0,
): String? {
    if (width <= 0 || height <= 0 || luminance.size != width * height) return null
    val rotated = rotateLuminance(luminance, width, height, rotationDegrees)
    return decodeSource(
        PlanarYUVLuminanceSource(
            rotated.data,
            rotated.width,
            rotated.height,
            0,
            0,
            rotated.width,
            rotated.height,
            false,
        ),
    )
}

internal fun decodeQrArgb(pixels: IntArray, width: Int, height: Int): String? {
    if (width <= 0 || height <= 0 || pixels.size != width * height) return null
    return decodeSource(RGBLuminanceSource(width, height, pixels))
}

internal data class RotatedLuminance(
    val data: ByteArray,
    val width: Int,
    val height: Int,
)

internal fun rotateLuminance(
    data: ByteArray,
    width: Int,
    height: Int,
    degrees: Int,
): RotatedLuminance {
    val normalized = ((degrees % 360) + 360) % 360
    if (normalized == 0) return RotatedLuminance(data, width, height)
    val out: ByteArray
    val outWidth: Int
    val outHeight: Int
    when (normalized) {
        90 -> {
            outWidth = height
            outHeight = width
            out = ByteArray(outWidth * outHeight)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val destX = height - 1 - y
                    val destY = x
                    out[destY * outWidth + destX] = data[y * width + x]
                }
            }
        }
        180 -> {
            outWidth = width
            outHeight = height
            out = ByteArray(outWidth * outHeight)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val destX = width - 1 - x
                    val destY = height - 1 - y
                    out[destY * outWidth + destX] = data[y * width + x]
                }
            }
        }
        270 -> {
            outWidth = height
            outHeight = width
            out = ByteArray(outWidth * outHeight)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val destX = y
                    val destY = width - 1 - x
                    out[destY * outWidth + destX] = data[y * width + x]
                }
            }
        }
        else -> return RotatedLuminance(data, width, height)
    }
    return RotatedLuminance(out, outWidth, outHeight)
}

private fun decodeSource(source: LuminanceSource): String? {
    val reader = MultiFormatReader()
    return try {
        val result = reader.decode(BinaryBitmap(HybridBinarizer(source)), QR_DECODE_HINTS)
        result.text?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    } finally {
        reader.reset()
    }
}
