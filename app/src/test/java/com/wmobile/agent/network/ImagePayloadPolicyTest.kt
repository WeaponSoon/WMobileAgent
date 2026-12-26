package com.wmobile.agent.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagePayloadPolicyTest {
    @Test
    fun smallImagesKeepOriginalDimensions() {
        val target = ImagePayloadPolicy.targetSize(640, 480)
        assertEquals(ImagePayloadPolicy.Size(640, 480), target)
        assertTrue(ImagePayloadPolicy.fitsLimits(640, 480))
        assertFalse(ImagePayloadPolicy.fitsLimits(1569, 100))
        assertFalse(ImagePayloadPolicy.fitsLimits(2000, 2000))
        assertFalse(ImagePayloadPolicy.fitsLimits(0, 100))
    }

    @Test
    fun longScreenshotsAreBoundedByMaxDimension() {
        val target = ImagePayloadPolicy.targetSize(1080, 2400)
        assertEquals(1568, target.height)
        assertEquals(705, target.width)
        assertTrue(ImagePayloadPolicy.fitsLimits(target.width, target.height))

        val fullPage = ImagePayloadPolicy.targetSize(16384, 1000)
        assertEquals(1568, fullPage.width)
        assertTrue(fullPage.height in 90..100)
        assertTrue(ImagePayloadPolicy.fitsLimits(fullPage.width, fullPage.height))
    }

    @Test
    fun largeSquareImagesAreBoundedByMaxPixels() {
        val target = ImagePayloadPolicy.targetSize(4000, 4000)
        assertEquals(1414, target.width)
        assertEquals(1414, target.height)
        assertTrue(target.width.toLong() * target.height.toLong() <= ImagePayloadPolicy.MAX_PIXELS)
        assertTrue(ImagePayloadPolicy.fitsLimits(target.width, target.height))
    }

    @Test
    fun inSampleSizeAvoidsDecodingFullHugeImage() {
        assertEquals(1, ImagePayloadPolicy.computeInSampleSize(640, 480))
        assertEquals(2, ImagePayloadPolicy.computeInSampleSize(4000, 4000))
        assertEquals(16, ImagePayloadPolicy.computeInSampleSize(16384, 16384))
    }

    @Test
    fun requestImageBudgetReservesWithinLimitAndRejectsOverflow() {
        val budget = RequestImageBudget(maxChars = 1_000)
        assertEquals(1_000, budget.remaining)
        assertTrue(budget.tryReserve(400))
        assertEquals(600, budget.remaining)
        assertTrue(budget.tryReserve(600))
        assertEquals(0, budget.remaining)
        assertFalse(budget.tryReserve(1))
        assertEquals(1_000, budget.used)
        assertTrue(budget.tryReserve(0))

        val small = RequestImageBudget(maxChars = 100)
        assertFalse(small.tryReserve(101))
        assertEquals(0, small.used)
        assertTrue(small.tryReserve(100))
    }
}
