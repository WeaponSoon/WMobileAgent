package com.wmobile.agent.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrCodeDecoderTest {
    private fun qrMatrix(payload: String, size: Int = 240): Array<BooleanArray> {
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        return Array(matrix.height) { y -> BooleanArray(matrix.width) { x -> matrix.get(x, y) } }
    }

    private fun toLuminance(matrix: Array<BooleanArray>): ByteArray {
        val width = matrix.first().size
        val height = matrix.size
        val data = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                data[y * width + x] = if (matrix[y][x]) 0 else 255.toByte()
            }
        }
        return data
    }

    private fun rotateClockwise(matrix: Array<BooleanArray>, degrees: Int): Array<BooleanArray> {
        val h = matrix.size
        val w = matrix.first().size
        return when (degrees) {
            90 -> Array(w) { y -> BooleanArray(h) { x -> matrix[h - 1 - x][y] } }
            180 -> Array(h) { y -> BooleanArray(w) { x -> matrix[h - 1 - y][w - 1 - x] } }
            270 -> Array(w) { y -> BooleanArray(h) { x -> matrix[x][w - 1 - y] } }
            else -> matrix
        }
    }

    @Test
    fun decodesUprightAndRotatedQrLuminance() {
        val payload = "https://example.test/pair?token=abc123&key=xyz"
        val upright = qrMatrix(payload)
        val uprightData = toLuminance(upright)
        val w = upright.first().size
        val h = upright.size
        assertEquals(payload, decodeQrLuminance(uprightData, w, h, 0))

        for (rotation in listOf(90, 180, 270)) {
            val rotated = rotateClockwise(upright, rotation)
            val data = toLuminance(rotated)
            assertEquals(payload, decodeQrLuminance(data, rotated.first().size, rotated.size, 0))
            // 图像需要反向旋转回正
            assertEquals(payload, decodeQrLuminance(data, rotated.first().size, rotated.size, 360 - rotation))
        }
    }

    @Test
    fun decodesArgbPixelsAndRejectsInvalidInput() {
        val payload = "WMobileAgent-QR-TEST-12345"
        val matrix = qrMatrix(payload)
        val pixels = IntArray(matrix.size * matrix.first().size)
        for (y in matrix.indices) {
            for (x in matrix[y].indices) {
                pixels[y * matrix[y].size + x] = if (matrix[y][x]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        assertEquals(payload, decodeQrArgb(pixels, matrix.first().size, matrix.size))
        assertNull(decodeQrArgb(IntArray(0), 0, 0))
        assertNull(decodeQrLuminance(ByteArray(16) { 255.toByte() }, 4, 4, 0))
        assertNull(decodeQrLuminance(ByteArray(3), 4, 4, 0))
    }
}
