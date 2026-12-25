package com.wmobile.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalWebServerParsingTest {
    @Test
    fun bindsLoopbackByDefaultAndAcceptsLanMode() {
        val loopback = LocalWebServer(LocalWebRoot { null }).start()
        try {
            assertTrue(loopback.port > 0)
            assertTrue(loopback.baseUrl.startsWith("http://127.0.0.1:"))
            assertFalse(loopback.isLanEnabled)
            assertTrue(loopback.lanBaseUrls().isEmpty())
        } finally {
            loopback.close()
        }

        val lan = LocalWebServer(LocalWebRoot { null }, listenOnLan = true).start()
        try {
            assertTrue(lan.port > 0)
            assertTrue(lan.baseUrl.startsWith("http://127.0.0.1:"))
            assertTrue(lan.isLanEnabled)
            assertTrue(lan.lanBaseUrls().all { it.startsWith("http://") && it.endsWith(":${lan.port}") })
        } finally {
            lan.close()
        }
    }

    private fun okPath(target: String): ParsedRequestPath {
        val result = parseRequestPath(target)
        assertTrue("expected Ok for $target, got $result", result is PathParseResult.Ok)
        return (result as PathParseResult.Ok).path
    }

    @Test
    fun parsesNormalAndEncodedPaths() {
        val index = okPath("/index.html?cache=1")
        assertEquals("index.html", index.normalized)
        assertEquals(false, index.directoryHint)

        val dir = okPath("/game/")
        assertEquals("game", dir.normalized)
        assertEquals(true, dir.directoryHint)

        val spaced = okPath("/assets/a%20b/main.js")
        assertEquals("assets/a b/main.js", spaced.normalized)

        val plus = okPath("/a+b.txt")
        assertEquals("a+b.txt", plus.normalized)

        val root = okPath("/")
        assertEquals("", root.normalized)
        assertEquals(true, root.directoryHint)
    }

    @Test
    fun rejectsTraversalAndMalformedPaths() {
        assertTrue(parseRequestPath("/../secret") is PathParseResult.Forbidden)
        assertTrue(parseRequestPath("/a/%2e%2e/secret") is PathParseResult.Forbidden)
        assertTrue(parseRequestPath("/a/%2E%2E%2Fsecret") is PathParseResult.Forbidden)
        assertTrue(parseRequestPath("/a%5c..%5csecret") is PathParseResult.BadRequest)
        assertTrue(parseRequestPath("/a%00b") is PathParseResult.BadRequest)
        assertTrue(parseRequestPath("relative/path") is PathParseResult.BadRequest)
        assertTrue(parseRequestPath("/bad%zz") is PathParseResult.BadRequest)
    }

    @Test
    fun parsesByteRanges() {
        assertEquals(RangeResult.None, parseRangeHeader(null, 100))
        assertEquals(RangeResult.None, parseRangeHeader("", 100))
        assertEquals(RangeResult.Partial(0, 9), parseRangeHeader("bytes=0-9", 100))
        assertEquals(RangeResult.Partial(5, 99), parseRangeHeader("bytes=5-", 100))
        assertEquals(RangeResult.Partial(95, 99), parseRangeHeader("bytes=-5", 100))
        assertEquals(RangeResult.Partial(90, 99), parseRangeHeader("bytes=90-200", 100))
        assertEquals(RangeResult.Unsatisfiable, parseRangeHeader("bytes=100-", 100))
        assertEquals(RangeResult.Unsatisfiable, parseRangeHeader("bytes=20-10", 100))
        assertEquals(RangeResult.Unsatisfiable, parseRangeHeader("bytes=0-1", 0))
        assertEquals(RangeResult.None, parseRangeHeader("bytes=0-1,5-6", 100))
        assertEquals(RangeResult.None, parseRangeHeader("items=0-1", 100))
        assertEquals(RangeResult.None, parseRangeHeader("bytes=abc-def", 100))
    }

    @Test
    fun mapsCommonWebMimeTypes() {
        assertEquals("text/html; charset=utf-8", mimeTypeForName("index.html"))
        assertEquals("text/javascript; charset=utf-8", mimeTypeForName("main.mjs"))
        assertEquals("application/wasm", mimeTypeForName("game.wasm"))
        assertEquals("model/gltf-binary", mimeTypeForName("model.GLB"))
        assertEquals("model/gltf+json", mimeTypeForName("scene.gltf"))
        assertEquals("audio/mpeg", mimeTypeForName("bgm.mp3"))
        assertEquals("image/webp", mimeTypeForName("texture.webp"))
        assertEquals("application/octet-stream", mimeTypeForName("unknown"))
    }
}
