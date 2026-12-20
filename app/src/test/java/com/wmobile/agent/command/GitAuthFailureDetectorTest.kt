package com.wmobile.agent.command

import com.wmobile.agent.domain.GitAuthTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitAuthFailureDetectorTest {
    @Test
    fun detectsTerminalPromptDisabledAsMissingCredentials() {
        val output = "fatal: could not read Username for 'https://github.com/acme/private.git': terminal prompts disabled"
        val detection = GitAuthFailureDetector.analyze(output)
        assertTrue(detection.isAuthFailure)
        assertTrue(detection.required)
        assertFalse(detection.rejected)
        assertEquals("github.com", detection.target?.host)
        assertEquals(443, detection.target?.port)
        assertNotNull(detection.failureSummary)
    }

    @Test
    fun detectsRejectedCredentialAndGithubHint() {
        val output = "remote: Invalid username or password.\n" +
            "fatal: Authentication failed for 'https://github.com/acme/private.git/'"
        val detection = GitAuthFailureDetector.analyze(output)
        assertTrue(detection.isAuthFailure)
        assertTrue(detection.rejected)
        assertFalse(detection.required)
        assertEquals("github.com", detection.target?.host)
        assertTrue(GitAuthFailureDetector.providerHint(detection.target)!!.contains("Personal Access Token"))
        assertTrue(GitAuthFailureDetector.failureHint(detection.target, detection, false)!!.contains("Personal Access Token"))
    }

    @Test
    fun detectsPermissionDenied403() {
        val output = "fatal: unable to access 'https://github.com/acme/private.git/': " +
            "The requested URL returned error: 403"
        val detection = GitAuthFailureDetector.analyze(output)
        assertTrue(detection.isAuthFailure)
        assertTrue(detection.permissionDenied)
        val hint = GitAuthFailureDetector.failureHint(detection.target, detection, false)
        assertTrue(hint!!.contains("403"))
        assertTrue(hint.contains("SAML"))
    }

    @Test
    fun usesKnownTargetWhenOutputDoesNotContainUrl() {
        val target = GitAuthTarget("https", "github.com", 443)
        val detection = GitAuthFailureDetector.analyze(
            "fatal: Authentication failed",
            listOf(target),
        )
        assertEquals(target, detection.target)
    }

    @Test
    fun ignoresNonAuthFailure() {
        val detection = GitAuthFailureDetector.analyze("fatal: not a git repository")
        assertFalse(detection.isAuthFailure)
        assertFalse(detection.required)
        assertFalse(detection.rejected)
    }

    @Test
    fun redactsSecretsAndAuthorizationHeaders() {
        val redacted = GitAuthFailureDetector.redactSecrets(
            "token=ghp_secret Authorization: Basic abc123",
            listOf("ghp_secret"),
        )
        assertFalse(redacted.contains("ghp_secret"))
        assertFalse(redacted.contains("abc123"))
        assertTrue(redacted.contains("***"))
    }
}
