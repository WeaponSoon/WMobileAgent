package com.wmobile.agent.web

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration

class LocalWebServerTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private val servers = ArrayList<LocalWebServer>()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        servers.clear()
    }

    private fun start(root: LocalWebRoot): LocalWebServer =
        LocalWebServer(root).start().also { servers.add(it) }

    private fun get(
        server: LocalWebServer,
        path: String,
        method: String = "GET",
        range: String? = null,
    ): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI.create(server.baseUrl + path))
            .timeout(Duration.ofSeconds(5))
            .method(method, if (method == "GET" || method == "HEAD") HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString("x"))
        if (range != null) builder.header("Range", range)
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    @Test
    fun servesDirectoryFilesIndexRangeAndErrors() {
        val root = temp.newFolder("root")
        File(root, "index.html").writeText("<h1>Hello 本地</h1>")
        val bin = ByteArray(100) { (it and 0xFF).toByte() }
        File(root, "data.bin").writeBytes(bin)
        File(root, "sub").mkdirs()
        File(root, "sub/a b.txt").writeText("space")
        File(root, "sub/empty").mkdirs()

        val server = start(DirectoryWebRoot(root))
        assertTrue(server.baseUrl.startsWith("http://127.0.0.1:"))
        assertTrue(server.port > 0)

        val home = get(server, "/")
        assertEquals(200, home.statusCode())
        assertEquals("<h1>Hello 本地</h1>", String(home.body(), Charsets.UTF_8))
        assertEquals("text/html; charset=utf-8", home.headers().firstValue("Content-Type").orElse(""))
        assertEquals("no-store", home.headers().firstValue("Cache-Control").orElse(""))
        assertEquals("nosniff", home.headers().firstValue("X-Content-Type-Options").orElse(""))

        val head = get(server, "/index.html", method = "HEAD")
        assertEquals(200, head.statusCode())
        assertEquals(0, head.body().size)
        assertEquals("no-store", head.headers().firstValue("Cache-Control").orElse(""))

        val range = get(server, "/data.bin", range = "bytes=10-19")
        assertEquals(206, range.statusCode())
        assertEquals("bytes 10-19/100", range.headers().firstValue("Content-Range").orElse(""))
        assertEquals("10", range.headers().firstValue("Content-Length").orElse(""))
        assertTrue(range.body().contentEquals(bin.copyOfRange(10, 20)))

        val suffix = get(server, "/data.bin", range = "bytes=-5")
        assertEquals(206, suffix.statusCode())
        assertTrue(suffix.body().contentEquals(bin.copyOfRange(95, 100)))

        val openEnded = get(server, "/data.bin", range = "bytes=95-")
        assertEquals(206, openEnded.statusCode())
        assertTrue(openEnded.body().contentEquals(bin.copyOfRange(95, 100)))

        val invalidRange = get(server, "/data.bin", range = "bytes=100-")
        assertEquals(416, invalidRange.statusCode())
        assertEquals("bytes */100", invalidRange.headers().firstValue("Content-Range").orElse(""))

        val post = get(server, "/index.html", method = "POST")
        assertEquals(405, post.statusCode())
        assertEquals("GET, HEAD", post.headers().firstValue("Allow").orElse(""))

        assertEquals(403, get(server, "/../secret").statusCode())
        assertEquals(403, get(server, "/sub/%2e%2e/%2e%2e/etc/hosts").statusCode())
        assertEquals(400, get(server, "/a%5c..%5csecret").statusCode())
        val missing = get(server, "/missing.txt")
        assertEquals(404, missing.statusCode())
        assertEquals("Not Found\n", String(missing.body(), Charsets.UTF_8))

        val redirect = get(server, "/sub")
        assertEquals(301, redirect.statusCode())
        assertEquals("/sub/", redirect.headers().firstValue("Location").orElse(""))

        val spaced = get(server, "/sub/a%20b.txt")
        assertEquals(200, spaced.statusCode())
        assertEquals("space", String(spaced.body(), Charsets.UTF_8))

        val listing = get(server, "/sub/")
        assertEquals(200, listing.statusCode())
        val html = String(listing.body(), Charsets.UTF_8)
        assertTrue(html.contains("a b.txt"))
        assertTrue(html.contains("Index of /sub/"))
    }

    @Test
    fun escapesDirectoryListingAndBlocksSymlinkEscape() {
        val parent = temp.newFolder("escape-parent")
        val root = File(parent, "root").apply { mkdirs() }
        val outside = File(parent, "outside.txt").apply { writeText("SECRET") }
        val weird = File(root, "evil<tag>.txt").apply { writeText("x") }
        val symlink = File(root, "link.txt")
        runCatching { Files.createSymbolicLink(symlink.toPath(), outside.toPath()) }
        val server = start(DirectoryWebRoot(root))

        val listing = get(server, "/")
        assertEquals(200, listing.statusCode())
        val html = String(listing.body(), Charsets.UTF_8)
        assertTrue(html.contains("evil&lt;tag&gt;.txt"))
        assertFalse(html.contains("evil<tag>.txt"))

        assertEquals(404, get(server, "/link.txt").statusCode())
        assertEquals(200, get(server, "/evil%3Ctag%3E.txt").statusCode())
        assertTrue(weird.exists())
    }

    @Test
    fun singleFileRootServesHtmlAndSiblingAssets() {
        val dir = temp.newFolder("game")
        val index = File(dir, "index.html").apply { writeText("<canvas id=c></canvas>") }
        File(dir, "main.js").writeText("console.log('ok')")
        File(dir, "textures").mkdirs()
        File(dir, "textures/a.png").writeBytes(ByteArray(4) { 1 })
        val server = start(SingleFileWebRoot(index))

        val root = get(server, "/")
        assertEquals(200, root.statusCode())
        assertEquals("<canvas id=c></canvas>", String(root.body(), Charsets.UTF_8))

        val indexAgain = get(server, "/index.html")
        assertEquals(200, indexAgain.statusCode())
        assertEquals("<canvas id=c></canvas>", String(indexAgain.body(), Charsets.UTF_8))

        val js = get(server, "/main.js")
        assertEquals(200, js.statusCode())
        assertEquals("text/javascript; charset=utf-8", js.headers().firstValue("Content-Type").orElse(""))

        val png = get(server, "/textures/a.png")
        assertEquals(200, png.statusCode())
        assertEquals("image/png", png.headers().firstValue("Content-Type").orElse(""))

        assertEquals(404, get(server, "/missing.js").statusCode())
    }
}
