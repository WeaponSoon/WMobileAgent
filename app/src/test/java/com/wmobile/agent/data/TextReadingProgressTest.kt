package com.wmobile.agent.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TextReadingProgressTest {

    @Test
    fun encodeDecodeRoundtripPreservesValues() {
        val original = TextReadingProgress(
            charOffset = 128,
            fraction = 0.25f,
            textLength = 4096,
        )
        val decoded = TextReadingProgress.decode(original.encode())
        assertNotNull(decoded)
        assertEquals(128, decoded!!.charOffset)
        assertEquals(4096, decoded.textLength)
        assertEquals(0.25f, decoded.fraction, 0.000001f)
    }

    @Test
    fun encodeDecodeSupportsBoundaryFractions() {
        listOf(0f, 1f).forEach { fraction ->
            val original = TextReadingProgress(
                charOffset = 7,
                fraction = fraction,
                textLength = 100,
            )
            val decoded = TextReadingProgress.decode(original.encode())
            assertNotNull(decoded)
            assertEquals(fraction, decoded!!.fraction, 0.000001f)
        }
    }

    @Test
    fun encodeClampsOutOfRangeValues() {
        val progress = TextReadingProgress(
            charOffset = -5,
            fraction = 1.5f,
            textLength = -10,
        )
        val decoded = TextReadingProgress.decode(progress.encode())
        assertNotNull(decoded)
        assertEquals(0, decoded!!.charOffset)
        assertEquals(0, decoded.textLength)
        assertEquals(1f, decoded.fraction, 0f)
    }

    @Test
    fun decodeRejectsMissingOrMalformedValues() {
        assertNull(TextReadingProgress.decode(null))
        assertNull(TextReadingProgress.decode(""))
        assertNull(TextReadingProgress.decode("   "))
        assertNull(TextReadingProgress.decode("1|2"))
        assertNull(TextReadingProgress.decode("1|2|0.5|extra"))
        assertNull(TextReadingProgress.decode("a|2|0.5"))
        assertNull(TextReadingProgress.decode("1|b|0.5"))
        assertNull(TextReadingProgress.decode("1|2|c"))
    }

    @Test
    fun decodeRejectsNegativeAndOutOfRangeValues() {
        assertNull(TextReadingProgress.decode("-1|2|0.5"))
        assertNull(TextReadingProgress.decode("1|-2|0.5"))
        assertNull(TextReadingProgress.decode("1|2|-0.1"))
        assertNull(TextReadingProgress.decode("1|2|1.01"))
        assertNull(TextReadingProgress.decode("1|2|NaN"))
        assertNull(TextReadingProgress.decode("1|2|Infinity"))
        assertNull(TextReadingProgress.decode("1|2|-Infinity"))
    }
}
