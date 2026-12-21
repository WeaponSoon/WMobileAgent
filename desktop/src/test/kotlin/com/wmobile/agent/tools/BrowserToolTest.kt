package com.wmobile.agent.tools

import com.wmobile.agent.browser.BrowserAction
import com.wmobile.agent.browser.BrowserActionOutcome
import com.wmobile.agent.browser.BrowserActionRequest
import com.wmobile.agent.browser.BrowserAutomation
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

class BrowserToolTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private class RecordingAutomation : BrowserAutomation {
        val requests = ArrayList<BrowserActionRequest>()
        var nextOutcome: BrowserActionOutcome? = null

        override suspend fun execute(request: BrowserActionRequest): BrowserActionOutcome {
            requests.add(request)
            return nextOutcome ?: when (request.action) {
                else -> BrowserActionOutcome.Text("ok:${request.action}")
            }
        }

        override suspend fun closeSession(sessionId: String) = Unit
        override suspend fun shutdown() = Unit
    }

    private fun pngBytes(width: Int = 12, height: Int = 8): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", out)
        return out.toByteArray()
    }

    private fun parse(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test(timeout = 20_000)
    fun parsesAllActionsIntoStronglyTypedRequests() = runBlocking {
        val automation = RecordingAutomation()
        val tool = BrowserTool(automation)
        val workspaceDir = temp.newFolder("ws")
        val paths = AppPaths(temp.newFolder("data").toPath())
        val workspace = Workspace("w", "WS", workspaceDir.canonicalPath, createdAt = 1L)
        val context = ToolContext(workspace, "s1", paths)

        suspend fun run(json: String): ToolResult = tool.execute(parse(json), context)
        suspend fun lastAction(): BrowserAction = automation.requests.last().action

        assertFalse(run("""{"action":"open","url":"https://example.com","waitUntil":"networkidle","waitForSelector":"h1","waitMillis":123,"viewportWidth":1000,"viewportHeight":700,"deviceScaleFactor":2,"userAgent":"UA/1" }""").isError)
        val open = lastAction() as BrowserAction.Open
        assertEquals("https://example.com", open.url)
        assertEquals("networkidle", open.waitUntil)
        assertEquals("h1", open.waitForSelector)
        assertEquals(123, open.waitMillis)
        assertEquals(1000, open.viewportWidth)
        assertEquals(700, open.viewportHeight)
        assertEquals(2.0, open.deviceScaleFactor!!, 0.0001)
        assertEquals("UA/1", open.userAgent)
        assertEquals("s1", automation.requests.last().sessionId)
        assertEquals(workspaceDir.canonicalPath, automation.requests.last().workspaceRoot)

        assertFalse(run("""{"action":"snapshot","includeText":false,"includeInteractive":false,"includeAria":true,"maxChars":1234,"selector":"main"}""").isError)
        val snap = lastAction() as BrowserAction.Snapshot
        assertFalse(snap.includeText)
        assertFalse(snap.includeInteractive)
        assertTrue(snap.includeAria)
        assertEquals(1234, snap.maxChars)
        assertEquals("main", snap.selector)

        assertFalse(run("""{"action":"screenshot","selector":"#box","timeoutSeconds":12}""").isError)
        val screenshotAction = lastAction() as BrowserAction.Screenshot
        assertFalse(screenshotAction.fullPage)
        assertEquals("#box", screenshotAction.selector)
        assertEquals(12_000L, screenshotAction.timeoutMillis)
        assertTrue(run("""{"action":"screenshot","fullPage":true,"selector":"#box"}""").isError)

        assertFalse(run("""{"action":"pdf","printBackground":false,"format":"A4","landscape":true}""").isError)
        val pdfAction = lastAction() as BrowserAction.Pdf
        assertFalse(pdfAction.printBackground)
        assertEquals("A4", pdfAction.format)
        assertTrue(pdfAction.landscape)

        assertFalse(run("""{"action":"eval","expression":"() => 1+1","timeoutSeconds":5}""").isError)
        assertEquals("() => 1+1", (lastAction() as BrowserAction.Eval).expression)

        assertFalse(run("""{"action":"click","selector":"#go","button":"right","clickCount":2}""").isError)
        val click = lastAction() as BrowserAction.Click
        assertEquals("right", click.button)
        assertEquals(2, click.clickCount)

        assertFalse(run("""{"action":"fill","selector":"#name","value":""}""").isError)
        assertEquals("", (lastAction() as BrowserAction.Fill).value)

        assertFalse(run("""{"action":"type","text":"hello","delayMs":50}""").isError)
        val type = lastAction() as BrowserAction.TypeText
        assertEquals(null, type.selector)
        assertEquals("hello", type.text)
        assertEquals(50, type.delayMillis)

        assertFalse(run("""{"action":"press","key":"Meta+A"}""").isError)
        assertEquals(null, (lastAction() as BrowserAction.Press).selector)
        assertFalse(run("""{"action":"press","selector":"#name","key":"Enter"}""").isError)
        assertEquals("#name", (lastAction() as BrowserAction.Press).selector)

        assertFalse(run("""{"action":"select","selector":"select","values":["a","b"]}""").isError)
        assertEquals(listOf("a", "b"), (lastAction() as BrowserAction.SelectOption).values)

        assertFalse(run("""{"action":"hover","selector":"a"}""").isError)
        assertEquals("a", (lastAction() as BrowserAction.Hover).selector)

        assertFalse(run("""{"action":"scroll"}""").isError)
        assertEquals(600.0, (lastAction() as BrowserAction.Scroll).deltaY, 0.0001)
        assertFalse(run("""{"action":"scroll","selector":"#foot","deltaY":-120.5}""").isError)
        val scroll = lastAction() as BrowserAction.Scroll
        assertEquals("#foot", scroll.selector)
        assertEquals(-120.5, scroll.deltaY, 0.0001)

        assertFalse(run("""{"action":"wait"}""").isError)
        assertEquals(1000, (lastAction() as BrowserAction.Wait).millis)
        assertFalse(run("""{"action":"wait","selector":"#done","state":"hidden","waitMillis":100}""").isError)
        val wait = lastAction() as BrowserAction.Wait
        assertEquals("#done", wait.selector)
        assertEquals("hidden", wait.state)
        assertEquals(100, wait.millis)

        assertFalse(run("""{"action":"back"}""").isError)
        assertEquals(BrowserAction.Back, lastAction())
        assertFalse(run("""{"action":"forward"}""").isError)
        assertEquals(BrowserAction.Forward, lastAction())
        assertFalse(run("""{"action":"reload"}""").isError)
        assertEquals(BrowserAction.Reload, lastAction())

        assertFalse(run("""{"action":"cookies","urls":["https://example.com"]}""").isError)
        assertEquals(listOf("https://example.com"), (lastAction() as BrowserAction.Cookies).urls)

        assertFalse(run("""{"action":"storage"}""").isError)
        assertEquals("local", (lastAction() as BrowserAction.Storage).kind)
        assertFalse(run("""{"action":"storage","kind":"session"}""").isError)
        assertEquals("session", (lastAction() as BrowserAction.Storage).kind)

        assertFalse(run("""{"action":"console","clear":true}""").isError)
        assertTrue((lastAction() as BrowserAction.ConsoleLogs).clear)
        assertFalse(run("""{"action":"network"}""").isError)
        assertFalse((lastAction() as BrowserAction.NetworkLogs).clear)

        run("""{"action":"setViewport","width":900,"height":600}""").let { assertFalse(it.content, it.isError) }
        val viewport = lastAction() as BrowserAction.SetViewport
        assertEquals(900, viewport.width)
        assertEquals(600, viewport.height)

        assertFalse(run("""{"action":"upload","selector":"#file","paths":["a.txt"]}""").isError)
        assertEquals(listOf("a.txt"), (lastAction() as BrowserAction.Upload).paths)

        assertFalse(run("""{"action":"close"}""").isError)
        assertEquals(BrowserAction.Close, lastAction())
    }

    @Test(timeout = 20_000)
    fun validatesArgumentsAndFormatsScreenshotAndPdfOutputs() = runBlocking {
        val automation = RecordingAutomation()
        val tool = BrowserTool(automation)
        val workspaceDir = temp.newFolder("ws-out")
        val paths = AppPaths(temp.newFolder("data").toPath())
        val workspace = Workspace("w", "WS", workspaceDir.canonicalPath, createdAt = 1L)
        val context = ToolContext(workspace, "screenshot-session", paths)

        suspend fun run(json: String): ToolResult = tool.execute(parse(json), context)

        // 参数校验
        assertTrue(run("""{"action":"unknown"}""").isError)
        assertTrue(run("""{"action":"open"}""").isError)
        assertTrue(run("""{"action":"open","url":"https://x","waitUntil":"bad"}""").isError)
        assertTrue(run("""{"action":"open","url":"https://x","timeoutSeconds":0}""").isError)
        assertTrue(run("""{"action":"open","url":"https://x","viewportWidth":10}""").isError)
        assertTrue(run("""{"action":"click"}""").isError)
        assertTrue(run("""{"action":"click","selector":"#a","button":"side"}""").isError)
        assertTrue(run("""{"action":"fill","selector":"#a"}""").isError)
        assertTrue(run("""{"action":"select","selector":"s"}""").isError)
        assertTrue(run("""{"action":"wait","selector":"#a","state":"weird"}""").isError)
        assertTrue(run("""{"action":"setViewport","width":100,"height":100}""").isError)
        assertTrue(run("""{"action":"upload","selector":"input","paths":[]}""").isError)
        assertTrue(run("""{"action":"snapshot","maxChars":10}""").isError)

        automation.nextOutcome = BrowserActionOutcome.Failure("模拟失败")
        val failed = run("""{"action":"open","url":"https://example.com"}""")
        assertTrue(failed.isError)
        assertEquals("模拟失败", failed.content)

        // 截图内联附件（缓存目录）
        automation.nextOutcome = BrowserActionOutcome.Screenshot(
            bytes = pngBytes(12, 8),
            width = 12,
            height = 8,
            finalUrl = "https://example.com/page",
            fullPageTruncated = false,
            requestedHeight = 8,
            maxAllowedHeight = 8,
        )
        val inlineShot = run("""{"action":"screenshot"}""")
        assertFalse(inlineShot.content, inlineShot.isError)
        assertTrue(inlineShot.content, inlineShot.content.contains("尺寸: 12 x 8"))
        assertTrue(inlineShot.content, inlineShot.content.contains("fullPage: false"))
        val attachment = inlineShot.attachments.single()
        assertEquals(AttachmentKind.IMAGE, attachment.kind)
        assertEquals("image/png", attachment.mimeType)
        assertTrue(File(attachment.path).isFile)
        assertTrue(File(attachment.path).canonicalPath.startsWith(paths.cacheDir.toFile().canonicalPath))

        // 截图保存到工作区
        automation.nextOutcome = BrowserActionOutcome.Screenshot(
            bytes = pngBytes(20, 10),
            width = 20,
            height = 10,
            finalUrl = "https://example.com/page",
            fullPageTruncated = true,
            requestedHeight = 50000,
            maxAllowedHeight = 32768,
        )
        val savedShot = run("""{"action":"screenshot","path":"shots/a.png"}""")
        assertFalse(savedShot.content, savedShot.isError)
        val savedFile = File(workspaceDir, "shots/a.png")
        assertTrue(savedFile.isFile)
        assertEquals(20, ImageIO.read(savedFile).width)
        assertTrue(savedShot.content, savedShot.content.contains("已截断"))
        assertTrue(savedShot.content, savedShot.content.contains("已保存到工作区: shots/a.png"))
        assertEquals(savedFile.canonicalPath, savedShot.attachments.single().path)
        assertEquals("a.png", savedShot.attachments.single().displayName)

        // 截图路径超出工作区被拒绝
        val blockedPath = run("""{"action":"screenshot","path":"../escape.png"}""")
        assertTrue(blockedPath.isError)
        assertFalse(File(temp.root, "escape.png").exists())

        // PDF 保存到默认路径与指定路径
        val pdfBytes = "%PDF-1.7\nfake".toByteArray()
        automation.nextOutcome = BrowserActionOutcome.Pdf(pdfBytes, "https://example.com/doc")
        val pdfDefault = run("""{"action":"pdf"}""")
        assertFalse(pdfDefault.content, pdfDefault.isError)
        assertTrue(pdfDefault.content, pdfDefault.content.contains("PDF 已生成"))
        val defaultPdfs = File(workspaceDir, ".agent/browser").listFiles()?.filter { it.extension == "pdf" }.orEmpty()
        assertEquals(1, defaultPdfs.size)
        assertTrue(defaultPdfs.single().readBytes().contentEquals(pdfBytes))

        val pdfSaved = run("""{"action":"pdf","path":"docs/out.pdf","printBackground":false}""")
        assertFalse(pdfSaved.content, pdfSaved.isError)
        assertTrue(File(workspaceDir, "docs/out.pdf").readBytes().contentEquals(pdfBytes))
        assertTrue(pdfSaved.content, pdfSaved.content.contains("路径: docs/out.pdf"))

        val pdfEscape = run("""{"action":"pdf","path":"../../evil.pdf"}""")
        assertTrue(pdfEscape.isError)
        assertFalse(File(temp.root, "evil.pdf").exists())

        // action=close 不要求页面存在
        automation.nextOutcome = BrowserActionOutcome.Text("已关闭")
        assertFalse(run("""{"action":"close"}""").isError)
    }
}
