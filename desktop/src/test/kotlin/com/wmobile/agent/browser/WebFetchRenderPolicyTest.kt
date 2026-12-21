package com.wmobile.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.File
import java.nio.file.Files

class WebFetchRenderPolicyTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @Test
    fun allowsHttpsAndLoopbackHttpOnly() {
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("https://example.com/page"))
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("http://127.0.0.1:8080/index.html"))
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("http://localhost:5173/"))
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("http://[::1]:8080/test"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("http://example.com/"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("http://10.0.2.2:8080/"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("http://192.168.1.10/"))
    }

    @Test
    fun rejectsCredentialsAndNonHttpSchemes() {
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("https://user:pass@example.com/"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("file:///etc/hosts"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("javascript:alert(1)"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("data:text/html,hello"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed(null))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("not a url"))
    }

    @Test
    fun subresourcesAllowSafeSchemesAndBlockUnscopedLocalFiles() {
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("https://cdn.example.com/app.js"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("http://127.0.0.1:8080/texture.png"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("data:image/png;base64,AAAA"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("blob:https://example.com/id"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("about:blank"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("http://10.0.2.2:8080/blocked.png"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("http://example.com/a.js"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("file:///etc/hosts"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("content://provider/file"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("javascript:alert(1)"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("ws://127.0.0.1:8080/socket"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed(null))
    }

    @Test
    fun parsesFileUrlsAndRejectsOtherHostsAndRelativePaths() {
        assertEquals(
            File("/tmp/a b.html").canonicalFile,
            WebFetchRenderPolicy.resolveFileUrl("file:///tmp/a%20b.html"),
        )
        assertEquals(
            File("/tmp/本地 页面.html").canonicalFile,
            WebFetchRenderPolicy.resolveFileUrl("file:///tmp/本地 页面.html"),
        )
        assertEquals(
            File("/tmp/local.html").canonicalFile,
            WebFetchRenderPolicy.resolveFileUrl("file://localhost/tmp/local.html"),
        )
        assertEquals(
            File("/tmp/only.html").canonicalFile,
            WebFetchRenderPolicy.resolveFileUrl("file:/tmp/only.html?x=1#frag"),
        )
        assertNull(WebFetchRenderPolicy.resolveFileUrl("file://remote-host/tmp/a.html"))
        assertNull(WebFetchRenderPolicy.resolveFileUrl("file:relative.html"))
        assertNull(WebFetchRenderPolicy.resolveFileUrl("file:///tmp/%zz.html"))
        assertNull(WebFetchRenderPolicy.resolveFileUrl("file:///tmp/a%00b.html"))
        assertNull(WebFetchRenderPolicy.resolveFileUrl("https://example.com/index.html"))
    }

    @Test
    fun allowsFileUrlsOnlyInsideAllowedWorkspaceRoot() {
        val root = Files.createTempDirectory("wmobile-webfetch-root").toFile()
        val sub = File(root, "sub").apply { assertTrue(mkdirs()) }
        val index = File(sub, "index.html").apply { writeText("<h1>ok</h1>") }
        val spaced = File(sub, "a b.html").apply { writeText("<h1>space</h1>") }
        val outsideDir = Files.createTempDirectory("wmobile-webfetch-outside").toFile()
        val outside = File(outsideDir, "outside.html").apply { writeText("outside") }
        try {
            val rootPath = root.canonicalPath
            assertTrue(WebFetchRenderPolicy.isWorkspaceFileAllowed(index.toURI().toString(), rootPath))
            assertTrue(WebFetchRenderPolicy.isWorkspaceFileAllowed(spaced.toURI().toString(), rootPath))
            assertTrue(WebFetchRenderPolicy.isWorkspaceFileAllowed("file://${spaced.canonicalPath}", rootPath))
            assertTrue(WebFetchRenderPolicy.isSubresourceAllowed(index.toURI().toString(), rootPath))
            assertTrue(WebFetchRenderPolicy.isSubresourceAllowed(spaced.toURI().toString(), rootPath))

            assertFalse(WebFetchRenderPolicy.isWorkspaceFileAllowed(outside.toURI().toString(), rootPath))
            assertFalse(WebFetchRenderPolicy.isWorkspaceFileAllowed("file://${sub.canonicalPath}/../index.html", rootPath))
            assertFalse(WebFetchRenderPolicy.isSubresourceAllowed(outside.toURI().toString(), rootPath))
            assertFalse(WebFetchRenderPolicy.isWorkspaceFileAllowed(root.toURI().toString(), rootPath))
            assertFalse(WebFetchRenderPolicy.isWorkspaceFileAllowed("file:///etc/hosts", rootPath))
            assertFalse(WebFetchRenderPolicy.isWorkspaceFileAllowed(index.toURI().toString(), null))
            assertFalse(WebFetchRenderPolicy.isWorkspaceFileAllowed("file:///tmp/not-there.html", rootPath))
            assertNotNull(WebFetchRenderPolicy.resolveFileUrl(index.toURI().toString()))
        } finally {
            root.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun validatesNavigationUrlsAndWebSockets() {
        assertNull(WebFetchRenderPolicy.validateNavigationUrl("https://example.com/", null))
        assertNull(WebFetchRenderPolicy.validateNavigationUrl("http://127.0.0.1:8080/", null))
        assertTrue(WebFetchRenderPolicy.validateNavigationUrl("http://example.com/", null)!!.contains("仅支持 https"))
        assertTrue(WebFetchRenderPolicy.validateNavigationUrl("https://u:p@example.com/", null)!!.contains("用户名或密码"))
        assertTrue(WebFetchRenderPolicy.validateNavigationUrl("file:///etc/hosts", null)!!.contains("不允许"))
        assertTrue(WebFetchRenderPolicy.validateNavigationUrl("javascript:alert(1)", null)!!.contains("不支持的协议"))

        assertTrue(WebFetchRenderPolicy.isWebSocketUrlAllowed("wss://example.com/socket"))
        assertTrue(WebFetchRenderPolicy.isWebSocketUrlAllowed("ws://127.0.0.1:8080/socket"))
        assertTrue(WebFetchRenderPolicy.isWebSocketUrlAllowed("ws://localhost:3000/"))
        assertFalse(WebFetchRenderPolicy.isWebSocketUrlAllowed("ws://example.com/socket"))
        assertFalse(WebFetchRenderPolicy.isWebSocketUrlAllowed("wss://u:p@example.com/socket"))
        assertFalse(WebFetchRenderPolicy.isWebSocketUrlAllowed("http://example.com/"))

        assertNull(WebFetchRenderPolicy.validateRequest("about:blank", null, isMainFrame = false))
        assertNull(WebFetchRenderPolicy.validateRequest("data:image/png;base64,AAAA", null, isMainFrame = false))
        assertTrue(WebFetchRenderPolicy.validateRequest("data:text/html,x", null, isMainFrame = true) != null)
        assertTrue(WebFetchRenderPolicy.validateRequest("http://example.com/x.js", null, isMainFrame = false) != null)
    }
}
