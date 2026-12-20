package com.wmobile.agent.domain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitRemotePolicyTest {
    @Test
    fun localPathsAndFileUrlsAreAllowed() = runBlocking {
        listOf(
            "./repo",
            "../repo",
            "/tmp/repo",
            "repo",
            "file:///tmp/repo",
            "file://localhost/tmp/repo",
        ).forEach { url ->
            assertNull("expected allowed: $url", GitRemotePolicy.validate(url, allowCleartext = false))
        }
    }

    @Test
    fun httpsIsAllowedWithoutCleartextOptIn() = runBlocking {
        assertNull(GitRemotePolicy.validate("https://github.com/user/repo.git", allowCleartext = false))
        assertNotNull(GitRemotePolicy.validate("https:///missing-host", allowCleartext = false))
    }

    @Test
    fun httpRequiresExplicitCleartextOptIn() = runBlocking {
        assertNotNull(GitRemotePolicy.validate("http://192.168.1.10/repo.git", allowCleartext = false))
        assertNull(GitRemotePolicy.validate("http://192.168.1.10/repo.git", allowCleartext = true))
        assertNull(GitRemotePolicy.validate("http://10.0.2.2:18090/demo.git", allowCleartext = true))
        assertNull(GitRemotePolicy.validate("http://127.0.0.1:8000/repo.git", allowCleartext = true))
        assertNull(GitRemotePolicy.validate("http://localhost:8000/repo.git", allowCleartext = true))
    }

    @Test
    fun publicHttpIsRejectedEvenWithCleartextOptIn() = runBlocking {
        listOf(
            "http://8.8.8.8/repo.git",
            "http://[2001:4860:4860::8888]/repo.git",
        ).forEach { url ->
            assertNotNull("expected rejected: $url", GitRemotePolicy.validate(url, allowCleartext = true))
        }
    }

    @Test
    fun unsupportedRemoteProtocolsAreRejected() = runBlocking {
        listOf(
            "ssh://git@example.com/repo.git",
            "git://example.com/repo.git",
            "ftp://example.com/repo.git",
            "git@example.com:user/repo.git",
        ).forEach { url ->
            val error = GitRemotePolicy.validate(url, allowCleartext = true)
            assertNotNull("expected rejected: $url", error)
        }
    }

    @Test
    fun credentialsAreRedactedInMessages() {
        val sanitized = GitRemotePolicy.sanitizeForMessage("https://user:secret@host/repo.git")
        assertTrue(sanitized.contains("<credentials>@"))
        assertTrue(!sanitized.contains("secret"))
    }

    @Test
    fun invalidAndOptionInjectionUrlsAreRejected() = runBlocking {
        listOf(
            "",
            "-oops",
            "https://example.com/repo with space",
            "http://",
        ).forEach { url ->
            assertNotNull("expected rejected: $url", GitRemotePolicy.validate(url, allowCleartext = true))
        }
    }
    @Test
    fun parsesAuthTargetsAndRejectsEmbeddedCredentials() = runBlocking {
        val https = GitRemotePolicy.authTarget("https://GitHub.com:443/org/repo.git")
        assertNotNull(https)
        assertEquals("https", https!!.scheme)
        assertEquals("github.com", https.host)
        assertEquals(443, https.port)
        assertEquals("https://github.com", https.displayOrigin)

        val customPort = GitRemotePolicy.authTarget("http://10.0.2.2:18080/repo.git")
        assertEquals("http://10.0.2.2:18080", customPort!!.displayOrigin)

        val ipv6 = GitRemotePolicy.authTarget("https://[::1]:8443/repo.git")
        assertEquals("::1", ipv6!!.host)
        assertEquals(8443, ipv6.port)

        assertTrue(GitRemotePolicy.hasEmbeddedCredentials("https://user:secret@github.com/org/repo.git"))
        assertFalse(GitRemotePolicy.hasEmbeddedCredentials("https://github.com/org/repo.git"))
        assertEquals(
            "alice",
            GitRemotePolicy.usernameFromUrl("https://alice@github.com/org/repo.git"),
        )
        assertNotNull(
            GitRemotePolicy.validate("https://user:secret@github.com/org/repo.git", allowCleartext = false),
        )
    }

    @Test
    fun sanitizeRemovesQueryAndFragment() {
        val sanitized = GitRemotePolicy.sanitizeForMessage(
            "https://github.com/org/repo.git?token=secret#frag",
        )
        assertEquals("https://github.com/org/repo.git", sanitized)
    }

}
