package com.wmobile.agent.tools

import com.wmobile.agent.browser.PlaywrightBrowserEngine
import com.wmobile.agent.data.AesGcmSecretCipher
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.data.JsonWebFetchConfigStore
import com.wmobile.agent.data.LocalKeyFileProvider
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.network.DeepSeekWebFetchService
import com.wmobile.agent.network.WebFetchCallResult
import com.wmobile.agent.network.WebFetchService
import com.wmobile.agent.web.DirectoryWebRoot
import com.wmobile.agent.web.LocalWebServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO

class WebFetchToolTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private fun obj(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(build)

    private class Fixture : AutoCloseable {
        val paths = AppPaths(Files.createTempDirectory("wmobile-web-tool-data"))
        val cipher = AesGcmSecretCipher(LocalKeyFileProvider(paths.masterKeyFile))
        val configStore = JsonWebFetchConfigStore(paths, cipher)
        val engine = PlaywrightBrowserEngine()
        var fetchService: WebFetchService = DeepSeekWebFetchService()
        val tool by lazy { WebFetchTool(engine, configStore, fetchService) }
        fun reloadTool(service: WebFetchService) {
            fetchService = service
        }

        override fun close() {
            kotlinx.coroutines.runBlocking { runCatching { engine.shutdown() } }
        }
    }

    private suspend fun WebFetchTool.call(args: JsonObject, context: ToolContext): ToolResult =
        execute(args, context)

    @Test(timeout = 60_000)
    fun rendersLocalFileWithSelectorsWaitAndScreenshot() = kotlinx.coroutines.runBlocking {
        val fixture = Fixture()
        try {
            val wsDir = temp.newFolder("ws-render")
            val workspace = Workspace("w1", "render", wsDir.canonicalPath, createdAt = 1L)
            val context = ToolContext(workspace, "s1", fixture.paths)
            File(wsDir, "ok.png").let { f ->
                ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB), "png", f)
            }
            val page = File(wsDir, "页面 1.html")
            page.writeText(
                """
                <!doctype html><html><head><title>本地</title><style>#box{width:210px;height:130px;background:#2a7}</style></head>
                <body><h1 id="title">初始</h1><p class="other">其他内容</p>
                <div id="box"></div><img id="pic" src="ok.png">
                <div id="later" style="display:none">延迟元素</div>
                <script>
                  document.getElementById('title').textContent = '渲染结果 ' + (6*7);
                  document.getElementById('pic').addEventListener('load', () => {
                    setTimeout(() => { document.getElementById('later').style.display = 'block'; document.getElementById('later').textContent = '已显示'; }, 50);
                  });
                </script></body></html>
                """.trimIndent(),
            )
            val fileUrl = page.toPath().toUri().toString()

            val textResult = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "render")
                put("waitMillis", 100)
            }, context)
            assertFalse(textResult.content, textResult.isError)
            assertTrue(textResult.content, textResult.content.contains("渲染结果 42"))
            assertTrue(textResult.content, textResult.content.contains("其他内容"))
            assertTrue(textResult.content, textResult.content.contains("模式: render"))

            val selectorResult = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "render")
                put("selector", "#title")
                put("waitForSelector", "#title")
                put("waitMillis", 0)
            }, context)
            assertFalse(selectorResult.content, selectorResult.isError)
            assertTrue(selectorResult.content, selectorResult.content.contains("渲染结果 42"))
            assertFalse(selectorResult.content, selectorResult.content.contains("其他内容"))

            val htmlResult = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "render")
                put("content", "html")
                put("selector", "#title")
            }, context)
            assertFalse(htmlResult.content, htmlResult.isError)
            assertTrue(htmlResult.content, htmlResult.content.contains("<h1 id=\"title\">渲染结果 42</h1>"))
            assertFalse(htmlResult.content, htmlResult.content.contains("<body"))

            val waitResult = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "render")
                put("waitForSelector", "#later")
                put("waitMillis", 0)
            }, context)
            assertFalse(waitResult.content, waitResult.isError)
            assertTrue(waitResult.content, waitResult.content.contains("已显示"))

            val shot = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "screenshot")
                put("selector", "#box")
                put("waitMillis", 50)
            }, context)
            assertFalse(shot.content, shot.isError)
            assertTrue(shot.content, shot.content.contains("模式: screenshot"))
            assertTrue(shot.content, shot.content.contains("fullPage: false"))
            val attachment = shot.attachments.single()
            assertEquals(AttachmentKind.IMAGE, attachment.kind)
            assertEquals("image/png", attachment.mimeType)
            val image = ImageIO.read(File(attachment.path))
            assertNotNull(image)
            assertEquals(210, image.width)
            assertTrue(image.height in 130..132)

            val saved = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "render")
                put("output", "file")
                put("path", "notes/rendered.txt")
            }, context)
            assertFalse(saved.content, saved.isError)
            val savedFile = File(wsDir, "notes/rendered.txt")
            assertTrue(savedFile.isFile)
            assertTrue(savedFile.readText().contains("渲染结果 42"))
            assertTrue(saved.content, saved.content.contains("路径: notes/rendered.txt"))

            val savedShot = fixture.tool.call(obj {
                put("url", fileUrl)
                put("mode", "screenshot")
                put("output", "file")
                put("path", "shots/box.png")
                put("selector", "#box")
            }, context)
            assertFalse(savedShot.content, savedShot.isError)
            val shotFile = File(wsDir, "shots/box.png")
            assertTrue(shotFile.isFile)
            assertNotNull(ImageIO.read(shotFile))
            assertTrue(savedShot.attachments.single().path == shotFile.canonicalPath)
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 90_000)
    fun fullPageScreenshotTruncatesAtLimitsAndReportsMetadata() = kotlinx.coroutines.runBlocking {
        val fixture = Fixture()
        try {
            val wsDir = temp.newFolder("ws-tall")
            val workspace = Workspace("w1", "tall", wsDir.canonicalPath, createdAt = 1L)
            val context = ToolContext(workspace, "s1", fixture.paths)
            val tall = File(wsDir, "tall.html")
            tall.writeText("<!doctype html><html><body style=\"margin:0\"><div style=\"height:40000px;width:320px;background:linear-gradient(#f00,#00f)\"></div></body></html>")
            val result = fixture.tool.call(buildJsonObject {
                put("url", tall.toPath().toUri().toString())
                put("mode", "screenshot")
                put("fullPage", true)
                put("viewportWidth", 320)
                put("viewportHeight", 600)
                put("waitMillis", 0)
                put("timeoutSeconds", 40)
                put("output", "file")
                put("path", "tall.png")
            }, context)
            assertFalse(result.content, result.isError)
            assertTrue(result.content, result.content.contains("已截断"))
            assertTrue(result.content, result.content.contains("32768"))
            val out = File(wsDir, "tall.png")
            assertTrue(out.isFile)
            val image = ImageIO.read(out)
            assertNotNull(image)
            assertEquals(320, image.width)
            assertTrue("height=${image.height}", image.height <= 32768)
            assertEquals(32768, image.height)
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 90_000)
    fun supportsLocalStaticHttpAndEnforcesPolicies() = kotlinx.coroutines.runBlocking {
        val fixture = Fixture()
        val serverRoot = temp.newFolder("server-root")
        File(serverRoot, "index.html").writeText(
            """
            <!doctype html><html><head><title>静态标题</title></head>
            <body><script>document.write('不应执行')</script>
            <h1>静态正文</h1><a href="/next.html">下一页</a>${"字".repeat(1500)}</body></html>
            """.trimIndent(),
        )
        File(serverRoot, "next.html").writeText("<h1>Next</h1>")
        val server = LocalWebServer(DirectoryWebRoot(serverRoot)).start()
        try {
            val wsDir = temp.newFolder("ws-policy")
            val workspace = Workspace("w1", "policy", wsDir.canonicalPath, createdAt = 1L)
            val context = ToolContext(workspace, "s1", fixture.paths)
            File(wsDir, "inside.html").writeText("<h1>inside</h1>")
            val outside = temp.newFolder("outside")
            val outsideHtml = File(outside, "outside.html").apply { writeText("<h1>outside</h1>") }

            val staticText = fixture.tool.call(obj {
                put("url", "${server.baseUrl}/index.html")
                put("mode", "static")
            }, context)
            assertFalse(staticText.content, staticText.isError)
            assertTrue(staticText.content, staticText.content.contains("静态正文"))
            assertTrue(staticText.content, staticText.content.contains("链接"))
            assertTrue(staticText.content, staticText.content.contains("${server.baseUrl}/next.html"))
            assertFalse(staticText.content, staticText.content.contains("不应执行"))
            assertTrue(staticText.content, staticText.content.contains("模式: static"))

            val truncated = fixture.tool.call(obj {
                put("url", "${server.baseUrl}/index.html")
                put("mode", "static")
                put("maxChars", 1000)
            }, context)
            assertFalse(truncated.content, truncated.isError)
            assertTrue(truncated.content, truncated.content.contains("已截断"))

            val staticHtml = fixture.tool.call(obj {
                put("url", "${server.baseUrl}/index.html")
                put("mode", "static")
                put("content", "html")
            }, context)
            assertFalse(staticHtml.content, staticHtml.isError)
            assertTrue(staticHtml.content, staticHtml.content.contains("<h1>静态正文</h1>"))
            assertTrue(staticHtml.content, staticHtml.content.contains("不应执行"))

            // 工作区外 file:// 拒绝
            val outsideResult = fixture.tool.call(obj {
                put("url", outsideHtml.toPath().toUri().toString())
                put("mode", "render")
            }, context)
            assertTrue(outsideResult.isError)
            assertTrue(outsideResult.content, outsideResult.content.contains("超出当前工作区范围"))

            // static 不支持 file://
            val fileStatic = fixture.tool.call(obj {
                put("url", File(wsDir, "inside.html").toPath().toUri().toString())
                put("mode", "static")
            }, context)
            assertTrue(fileStatic.isError)
            assertTrue(fileStatic.content, fileStatic.content.contains("file://"))

            // 公网 HTTP 明文被拒绝
            val publicHttp = fixture.tool.call(obj {
                put("url", "http://example.com/page")
                put("mode", "static")
            }, context)
            assertTrue(publicHttp.isError)
            assertTrue(publicHttp.content, publicHttp.content.contains("仅支持 https"))

            // selector 与 static 冲突
            val conflict = fixture.tool.call(obj {
                put("url", "${server.baseUrl}/index.html")
                put("mode", "static")
                put("selector", "h1")
            }, context)
            assertTrue(conflict.isError)
            assertTrue(conflict.content, conflict.content.contains("参数冲突"))

            // deepseek 不支持 render
            val deepseekRender = fixture.tool.call(obj {
                put("url", "https://example.com")
                put("provider", "deepseek")
                put("mode", "render")
            }, context)
            assertTrue(deepseekRender.isError)
            assertTrue(deepseekRender.content, deepseekRender.content.contains("仅支持 mode=static"))

            // 参数范围校验
            val badDsf = fixture.tool.call(obj {
                put("url", "${server.baseUrl}/index.html")
                put("mode", "screenshot")
                put("deviceScaleFactor", 9)
            }, context)
            assertTrue(badDsf.isError)
            assertTrue(badDsf.content, badDsf.content.contains("0.5～4.0"))

            // 带空格的本地文件路径
            val spaced = File(wsDir, "带 空格.html").apply { writeText("<h1>空格文件</h1>") }
            val spacedResult = fixture.tool.call(obj {
                put("url", "file://${spaced.canonicalPath}")
                put("mode", "render")
            }, context)
            assertFalse(spacedResult.content, spacedResult.isError)
            assertTrue(spacedResult.content, spacedResult.content.contains("空格文件"))
        } finally {
            server.close()
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun deepSeekProviderRequiresConfigAndSavesMarkdown() = kotlinx.coroutines.runBlocking {
        val fixture = Fixture()
        try {
            val wsDir = temp.newFolder("ws-deepseek")
            val workspace = Workspace("w1", "ds", wsDir.canonicalPath, createdAt = 1L)
            val context = ToolContext(workspace, "s1", fixture.paths)

            val notConfigured = fixture.tool.call(obj {
                put("url", "https://example.com/page")
                put("provider", "deepseek")
            }, context)
            assertTrue(notConfigured.isError)
            assertTrue(notConfigured.content, notConfigured.content.contains("尚未配置"))

            fixture.configStore.saveConfig("https://api.example.com/fetch", "secret-key", true)
            val stub = object : WebFetchService {
                var calledUrl: String? = null
                var calledKey: String? = null
                override suspend fun fetch(baseUrl: String, apiKey: String, url: String, timeoutSeconds: Int): WebFetchCallResult {
                    calledUrl = url
                    calledKey = apiKey
                    return WebFetchCallResult.Success(title = "示例标题", content = "# Markdown 正文\n\n内容")
                }
            }
            val tool = WebFetchTool(fixture.engine, fixture.configStore, stub)
            val result = tool.call(obj {
                put("url", "https://example.com/page")
                put("provider", "deepseek")
            }, context)
            assertFalse(result.content, result.isError)
            assertTrue(result.content, result.content.contains("Provider: deepseek"))
            assertTrue(result.content, result.content.contains("标题: 示例标题"))
            assertTrue(result.content, result.content.contains("# Markdown 正文"))
            assertEquals("https://example.com/page", stub.calledUrl)
            assertEquals("secret-key", stub.calledKey)

            val saved = tool.call(obj {
                put("url", "https://example.com/page2")
                put("provider", "deepseek")
                put("output", "file")
            }, context)
            assertFalse(saved.content, saved.isError)
            val mdFiles = File(wsDir, ".agent/web").listFiles()?.filter { it.extension == "md" }.orEmpty()
            assertEquals(1, mdFiles.size)
            assertTrue(mdFiles.single().readText().contains("# Markdown 正文"))

            fixture.configStore.saveConfig("https://api.example.com/fetch", "secret-key", false)
            val disabled = tool.call(obj {
                put("url", "https://example.com/page")
                put("provider", "deepseek")
            }, context)
            assertTrue(disabled.isError)
            assertTrue(disabled.content, disabled.content.contains("已禁用"))
        } finally {
            fixture.close()
        }
    }
}
