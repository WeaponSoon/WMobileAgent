package com.wmobile.agent.data

import com.wmobile.agent.domain.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceFileServiceTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private val service = WorkspaceFileService()

    private fun workspace(root: File) = Workspace(
        id = "w1",
        name = "测试工作区",
        rootPath = root.canonicalPath,
        createdAt = 1L,
    )

    @Test
    fun supportsAnyLocalDirectoryWithoutPrivateOrPublicRestriction() {
        val root = temp.newFolder("任意目录")
        val ws = workspace(root)
        val dir = service.createDirectory(ws, "", "assets")
        assertTrue(dir.isDirectory)
        val file = service.createFile(ws, "assets", "notes.md", "hello 世界")
        assertEquals("assets/notes.md", file.relativePath)
        assertEquals("hello 世界", service.readText(ws, "assets/notes.md"))
        service.writeText(ws, "assets/notes.md", "line1\nline2")
        assertEquals("line1\nline2", service.readText(ws, "assets/notes.md"))
        val listed = service.list(ws, "")
        assertEquals(listOf("assets"), listed.map { it.name })
        val children = service.list(ws, "assets")
        assertEquals(listOf("notes.md"), children.map { it.name })
    }

    @Test
    fun createRenameCopyDeleteAndUnicodeNames() {
        val root = temp.newFolder("ops")
        val ws = workspace(root)
        val file = service.createFile(ws, "", "笔记.txt", "abc")
        val renamed = service.rename(ws, file.relativePath, "重命名 笔记.txt")
        assertEquals("重命名 笔记.txt", renamed.name)
        assertFalse(File(root, "笔记.txt").exists())

        service.createDirectory(ws, "", "dest")
        val copied = service.copyWithinWorkspace(ws, renamed.relativePath, "dest")
        assertEquals("dest/重命名 笔记.txt", copied.relativePath)
        assertEquals("abc", service.readText(ws, copied.relativePath))
        val copiedAgain = service.copyWithinWorkspace(ws, renamed.relativePath, "dest")
        assertEquals("重命名 笔记 (2).txt", copiedAgain.name)

        val directory = service.createDirectory(ws, "", "folder")
        service.createFile(ws, "folder", "inner.txt", "inner")
        val copiedDir = service.copyWithinWorkspace(ws, "folder", "dest")
        assertEquals("dest/folder", copiedDir.relativePath)
        assertEquals("inner", service.readText(ws, "dest/folder/inner.txt"))
        try {
            service.copyWithinWorkspace(ws, "folder", "folder")
            fail("copying directory into itself should fail")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("自身"))
        }

        service.delete(ws, "dest/folder")
        assertFalse(File(root, "dest/folder").exists())
        service.delete(ws, "dest/重命名 笔记.txt")
        assertFalse(File(root, "dest/重命名 笔记.txt").exists())
    }

    @Test
    fun blocksTraversalAndOutsideSymlinks() {
        val parent = temp.newFolder("parent")
        val root = File(parent, "ws").apply { mkdirs() }
        val outside = File(parent, "outside").apply { mkdirs() }
        val secret = File(outside, "secret.txt").apply { writeText("secret") }
        val ws = workspace(root)
        service.createFile(ws, "", "inside.txt", "ok")
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "escape.txt").toPath(), secret.toPath())

        val listed = service.list(ws, "").map { it.name }
        assertTrue(listed.contains("inside.txt"))
        assertFalse(listed.contains("escape"))
        assertFalse(listed.contains("escape.txt"))

        for (path in listOf("../outside/secret.txt", "escape/secret.txt", "escape.txt", "/etc/hosts")) {
            try {
                service.readText(ws, path)
                fail("expected rejection for $path")
            } catch (e: Exception) {
                assertTrue(e is SecurityException || e is IllegalArgumentException)
            }
        }
        for (name in listOf("", ".", "..", "a/b", "a\\b", "bad\u0000name")) {
            try {
                service.createFile(ws, "", name, "x")
                fail("expected invalid name rejection for '$name'")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            service.delete(ws, ".")
            fail("deleting root must fail")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("ok", service.readText(ws, "inside.txt"))
    }

    @Test
    fun importsExternalFilesAndDirectoriesIntoWorkspace() {
        val root = temp.newFolder("ws")
        val ws = workspace(root)
        val external = temp.newFolder("external")
        val extFile = File(external, "data.json").apply { writeText("{\"a\":1}") }
        val extDir = File(external, "assets").apply { mkdirs() }
        File(extDir, "a.txt").apply { writeText("A") }
        File(extDir, "nested").apply { mkdirs() }
        File(extDir, "nested/b.txt").apply { writeText("B") }
        val outside = temp.newFolder("outside")
        File(outside, "secret.txt").apply { writeText("SECRET") }
        runCatching { Files.createSymbolicLink(File(extDir, "link-out").toPath(), File(outside, "secret.txt").toPath()) }

        service.createDirectory(ws, "", "dest")
        val imported = service.importExternalFiles(ws, "dest", listOf(extFile, extDir))
        assertEquals(listOf("data.json", "assets"), imported.map { it.name })
        assertEquals("{\"a\":1}", service.readText(ws, "dest/data.json"))
        assertEquals("A", service.readText(ws, "dest/assets/a.txt"))
        assertEquals("B", service.readText(ws, "dest/assets/nested/b.txt"))
        assertFalse(File(root, "dest/assets/link-out").exists())
    }

    @Test
    fun rejectsOversizedTextReadsAndWrites() {
        val root = temp.newFolder("limits")
        val ws = workspace(root)
        File(root, "big.txt").writeText("x".repeat((5 * 1024 * 1024) + 1))
        try {
            service.readText(ws, "big.txt")
            fail("expected size limit")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过"))
        }
        try {
            service.writeText(ws, "x.txt", "y".repeat((5 * 1024 * 1024) + 1))
            fail("expected write size limit")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过"))
        }
    }
}
