package com.wmobile.agent.command

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeRuntimeLinksTest {
    private val expected = "/data/app/~~new-hash/com.wmobile.agent/lib/arm64/libnative_pyext_001.so"

    @Test
    fun intactLinkToCurrentNativeDirNeedsNoRepair() {
        assertFalse(NativeRuntimeLinks.needsRelink(expected, expected, targetExists = true))
    }

    @Test
    fun linkPointingToOldInstallDirNeedsRelink() {
        val old = "/data/app/~~old-hash/com.wmobile.agent/lib/arm64/libnative_pyext_001.so"
        assertTrue(NativeRuntimeLinks.needsRelink(old, expected, targetExists = true))
    }

    @Test
    fun danglingLinkNeedsRelinkEvenIfPathMatches() {
        assertTrue(NativeRuntimeLinks.needsRelink(expected, expected, targetExists = false))
    }

    @Test
    fun missingOrNonSymlinkPathNeedsRelink() {
        assertTrue(NativeRuntimeLinks.needsRelink(null, expected, targetExists = true))
        assertTrue(NativeRuntimeLinks.needsRelink(null, expected, targetExists = false))
    }
}
