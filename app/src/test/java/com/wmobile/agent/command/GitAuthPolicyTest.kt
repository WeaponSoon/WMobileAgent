package com.wmobile.agent.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitAuthPolicyTest {
    @Test
    fun rejectsEmbeddedCredentialsInUrls() {
        val error = GitAuthPolicy.validateArgs(
            listOf("clone", "https://user:token@github.com/acme/private.git"),
        )
        assertNotNull(error)
        assertTrue(error!!.contains("内嵌"))
    }

    @Test
    fun allowsNormalRemoteCommands() {
        assertNull(
            GitAuthPolicy.validateArgs(
                listOf("clone", "https://github.com/acme/private.git"),
            ),
        )
        assertNull(
            GitAuthPolicy.validateArgs(
                listOf("-c", "user.name=Test", "commit", "-m", "msg"),
            ),
        )
    }

    @Test
    fun rejectsCredentialHelperAndExtraHeaderOverrides() {
        listOf(
            listOf("-c", "credential.helper=store", "push", "origin"),
            listOf("-c", "http.extraHeader=Authorization: Basic abc", "fetch"),
            listOf("-c", "http.https://github.com/.extraHeader=Authorization: x", "fetch"),
            listOf("--config-env=credential.helper=HELPER", "fetch"),
            listOf("config", "credential.helper", "store"),
        ).forEach { args ->
            val error = GitAuthPolicy.validateArgs(args)
            assertNotNull("expected rejected: $args", error)
            assertTrue(error!!.contains("禁止"))
        }
    }

    @Test
    fun extractsDistinctTargetsFromArgs() {
        val targets = GitAuthPolicy.extractTargets(
            listOf(
                "clone",
                "https://github.com/a/one.git",
                "https://github.com:443/b/two.git",
                "http://10.0.2.2:18080/three.git",
            ),
        )
        assertEquals(2, targets.size)
        assertEquals(setOf("https:github.com:443", "http:10.0.2.2:18080"), targets.map { it.key }.toSet())
    }
}
