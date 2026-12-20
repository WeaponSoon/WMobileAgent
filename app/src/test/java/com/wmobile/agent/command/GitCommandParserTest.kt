package com.wmobile.agent.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GitCommandParserTest {
    @Test
    fun stripsOptionalGitPrefix() {
        assertEquals(listOf("status", "--short"), GitCommandParser.parse("git status --short"))
        assertEquals(listOf("status", "--short"), GitCommandParser.parse("status --short"))
        assertEquals(listOf("log", "--oneline", "-n", "5"), GitCommandParser.parse("  git   log --oneline -n 5  "))
    }

    @Test
    fun supportsQuotesAndEscapes() {
        assertEquals(
            listOf("commit", "-m", "hello world"),
            GitCommandParser.parse("commit -m \"hello world\""),
        )
        assertEquals(
            listOf("commit", "-m", "it's ok"),
            GitCommandParser.parse("commit -m 'it'\\''s ok'"),
        )
        assertEquals(
            listOf("commit", "-m", "say \"hi\""),
            GitCommandParser.parse("commit -m \"say \\\"hi\\\"\""),
        )
    }

    @Test
    fun rejectsEmptyAndUnclosedQuotes() {
        listOf("", "   ", "git", "git   ", "commit -m \"unclosed", "commit -m 'unclosed").forEach { input ->
            assertThrows(IllegalArgumentException::class.java) {
                GitCommandParser.parse(input)
            }
        }
    }

    @Test
    fun doesNotInvokeShellOperators() {
        assertEquals(
            listOf("status", "&&", "echo", "hi"),
            GitCommandParser.parse("git status && echo hi"),
        )
    }
}
