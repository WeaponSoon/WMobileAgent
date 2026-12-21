package com.wmobile.agent.browser

import com.wmobile.agent.tools.WorkspaceFs
import com.wmobile.agent.web.DirectoryWebRoot
import com.wmobile.agent.web.LocalWebServer
import com.wmobile.agent.web.SingleFileWebRoot
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread
import java.util.concurrent.Executors
import javax.imageio.ImageIO

class BrowserEngineTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private fun writePng(file: File, w: Int = 16, h: Int = 16) {
        file.parentFile?.mkdirs()
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        ImageIO.write(image, "png", file)
    }

    @Test
    fun renderTextHtmlAndScreenshotHttp() = runBlocking {
        val root = temp.newFolder("web")
        File(root, "index.html").writeText(
            """
            <!doctype html><html><head><title>测试页</title>
            <style>#box{width:200px;height:120px;background:#356}</style></head>
            <body><h1 id="title">Hello</h1><div id="box"></div>
            <script>document.getElementById('title').textContent = '渲染完成 ' + (2 + 3);</script>
            </body></html>
            """.trimIndent(),
        )
        val server = LocalWebServer(DirectoryWebRoot(root)).start()
        val engine = PlaywrightBrowserEngine()
        try {
            val url = server.baseUrl + "/index.html"
            val textResult = engine.render(WebRenderRequest(url, WebRenderMode.TEXT, waitMillis = 100))
            val text = (textResult as? WebRenderResult.Content)?.text
            assertNotNull(textResult.toString(), text)
            assertTrue(text!!.contains("渲染完成 5"))

            val htmlResult = engine.render(WebRenderRequest(url, WebRenderMode.HTML, waitMillis = 100))
            val html = (htmlResult as? WebRenderResult.Content)?.text
            assertNotNull(html)
            assertTrue(html!!.contains("渲染完成 5"))

            val shot = engine.render(WebRenderRequest(url, WebRenderMode.SCREENSHOT, waitMillis = 100))
            assertTrue(shot.toString(), shot is WebRenderResult.Screenshot)
            shot as WebRenderResult.Screenshot
            assertEquals(1280, shot.width)
            assertEquals(800, shot.height)
            val decoded = ImageIO.read(ByteArrayInputStream(shot.pngBytes))
            assertNotNull(decoded)
            assertEquals(1280, decoded.width)

            val full = engine.render(
                WebRenderRequest(
                    url,
                    WebRenderMode.SCREENSHOT,
                    waitMillis = 100,
                    fullPage = true,
                    selector = "#box",
                ),
            )
            assertTrue(full is WebRenderResult.Screenshot)
            full as WebRenderResult.Screenshot
            assertEquals(200, full.width)
            assertTrue("element height=${full.height}", full.height in 120..122)
        } finally {
            server.close()
            engine.shutdown()
        }
    }

    @Test
    fun renderFileWorkspaceAndBlockOutsideSubresource() = runBlocking {
        val workspace = temp.newFolder("ws")
        temp.newFolder("outside")
        writePng(File(workspace, "ok.png"))
        writePng(File(temp.root, "outside/secret.png"))
        File(workspace, "index.html").writeText(
            """
            <!doctype html><html><body>
            <h1 id="t">本地工作区</h1>
            <img id="ok" src="ok.png">
            <img id="bad" src="../outside/secret.png">
            <script>document.getElementById('t').dataset.ok = String(document.getElementById('ok').complete ? 1 : 0);</script>
            </body></html>
            """.trimIndent(),
        )
        val engine = PlaywrightBrowserEngine()
        try {
            val url = File(workspace, "index.html").toPath().toUri().toString()
            val result = engine.render(
                WebRenderRequest(
                    url = url,
                    mode = WebRenderMode.TEXT,
                    waitMillis = 300,
                    allowedFileRoot = workspace.absolutePath,
                ),
            )
            val text = (result as? WebRenderResult.Content)?.text
            assertNotNull(result.toString(), text)
            assertTrue(text!!.contains("本地工作区"))
            // 工作区外的图片请求必须被拦截
            val blocked = engine.execute(
                BrowserActionRequest(
                    "t1",
                    workspace.absolutePath,
                    BrowserAction.Open(
                        url = url,
                        waitMillis = 200,
                        timeoutMillis = 15_000,
                    ),
                ),
            )
            assertTrue(blocked is BrowserActionOutcome.Text)
            val imageState = engine.execute(
                BrowserActionRequest(
                    "t1",
                    workspace.absolutePath,
                    BrowserAction.Eval(
                        "(() => JSON.stringify({ok: document.getElementById('ok').naturalWidth, bad: document.getElementById('bad').naturalWidth, badComplete: document.getElementById('bad').complete}))()",
                    ),
                ),
            ) as BrowserActionOutcome.Text
            assertTrue(imageState.content, imageState.content.contains("\"ok\":16"))
            assertTrue(imageState.content, imageState.content.contains("\"bad\":0"))
            val net = engine.execute(
                BrowserActionRequest(
                    "t1",
                    workspace.absolutePath,
                    BrowserAction.NetworkLogs(clear = false),
                ),
            ) as BrowserActionOutcome.Text
            assertTrue(net.content.contains("secret.png"))

            // 工作区外直接 file:// 导航必须失败
            val outsideNav = engine.execute(
                BrowserActionRequest(
                    "t1",
                    workspace.absolutePath,
                    BrowserAction.Open("file:///etc/hosts"),
                ),
            )
            assertTrue(outsideNav is BrowserActionOutcome.Failure)
            assertTrue((outsideNav as BrowserActionOutcome.Failure).message.contains("工作区"))

            // 上传工作区外文件必须被拒绝
            val badUpload = engine.execute(
                BrowserActionRequest(
                    "t1",
                    workspace.absolutePath,
                    BrowserAction.Upload("#file", listOf("../outside/secret.png")),
                ),
            )
            assertTrue(badUpload is BrowserActionOutcome.Failure)
            engine.closeSession("t1")
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun automationActionsAndPolicy() = runBlocking {
        val workspace = temp.newFolder("auto")
        File(workspace, "upload.txt").writeText("hello upload")
        File(workspace, "app.html").writeText(
            """
            <!doctype html><html><head><title>自动化</title></head><body>
            <input id="name" placeholder="name">
            <button id="go" onclick="document.getElementById('out').textContent=document.getElementById('name').value + ':clicked'; console.log('clicked!'); fetch('data.json')">Go</button>
            <div id="out"></div>
            <input id="file" type="file">
            <script>localStorage.setItem('token', 'abc');</script>
            </body></html>
            """.trimIndent(),
        )
        File(workspace, "data.json").writeText("{\"ok\":true}")
        val server = LocalWebServer(DirectoryWebRoot(workspace)).start()
        val engine = PlaywrightBrowserEngine()
        try {
            val url = server.baseUrl + "/app.html"
            suspend fun act(action: BrowserAction): BrowserActionOutcome =
                engine.execute(BrowserActionRequest("s1", workspace.absolutePath, action))

            assertTrue(act(BrowserAction.Open(url, waitMillis = 100, timeoutMillis = 15_000)) is BrowserActionOutcome.Text)
            val snap = act(BrowserAction.Snapshot()) as BrowserActionOutcome.Text
            assertTrue(snap.content.contains("自动化"))
            assertTrue(snap.content.contains("#name"))
            assertTrue(act(BrowserAction.Fill("#name", "小明")) is BrowserActionOutcome.Text)
            assertTrue(act(BrowserAction.Click("#go")) is BrowserActionOutcome.Text)
            val eval = act(BrowserAction.Eval("() => document.getElementById('out').textContent")) as BrowserActionOutcome.Text
            assertTrue(eval.content.contains("小明:clicked"))
            val storage = act(BrowserAction.Storage("local")) as BrowserActionOutcome.Text
            assertTrue(storage.content.contains("token"))
            assertTrue(storage.content.contains("abc"))
            val console = act(BrowserAction.ConsoleLogs(clear = false)) as BrowserActionOutcome.Text
            assertTrue(console.content.contains("clicked!"))
            val network = act(BrowserAction.NetworkLogs(clear = false)) as BrowserActionOutcome.Text
            assertTrue(network.content.contains("data.json"))
            val upload = act(BrowserAction.Upload("#file", listOf("upload.txt"))) as BrowserActionOutcome.Text
            assertTrue(upload.content.contains("upload.txt"))

            val shot = act(BrowserAction.Screenshot(fullPage = false)) as BrowserActionOutcome.Screenshot
            assertEquals(1280, shot.width)
            assertEquals(800, shot.height)
            val pdf = act(BrowserAction.Pdf()) as BrowserActionOutcome.Pdf
            assertTrue(pdf.bytes.size > 500)
            assertTrue(String(pdf.bytes, 0, 4, Charsets.ISO_8859_1) == "%PDF")

            val closed = act(BrowserAction.Close) as BrowserActionOutcome.Text
            assertTrue(closed.content.contains("已关闭"))

            // 非 https/本机 http 地址必须被拒绝
            val bad = act(BrowserAction.Open("http://example.com/")) as BrowserActionOutcome.Failure
            assertTrue(bad.message.contains("仅支持 https") || bad.message.contains("无法打开"))
            // 工作区外 file:// 必须被拒绝
            val badFile = act(BrowserAction.Open("file:///etc/hosts")) as BrowserActionOutcome.Failure
            assertTrue(badFile.message.contains("工作区"))
        } finally {
            server.close()
            engine.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun fullPageTiledCapturePreservesTopMiddleAndBottomPixels() = kotlinx.coroutines.runBlocking {
        val workspace = temp.newFolder("tiled")
        val html = File(workspace, "tall.html")
        html.writeText(
            """
            <!doctype html><html><body style="margin:0">
            <div style="width:320px;height:9000px;background:linear-gradient(to bottom, #ff0000 0%, #ff0000 10%, #0000ff 90%, #0000ff 100%)"></div>
            </body></html>
            """.trimIndent(),
        )
        val engine = PlaywrightBrowserEngine()
        try {
            val result = engine.render(
                WebRenderRequest(
                    url = html.toPath().toUri().toString(),
                    mode = WebRenderMode.SCREENSHOT,
                    waitMillis = 50,
                    fullPage = true,
                    allowedFileRoot = workspace.absolutePath,
                    viewportWidth = 320,
                    viewportHeight = 400,
                ),
            )
            assertTrue(result.toString(), result is WebRenderResult.Screenshot)
            result as WebRenderResult.Screenshot
            assertEquals(320, result.width)
            assertEquals(9000, result.height)
            assertEquals(false, result.fullPageTruncated)
            assertEquals(9000, result.requestedHeight)
            assertTrue(result.pngBytes.size > 1000)
            val image = ImageIO.read(ByteArrayInputStream(result.pngBytes))
            assertNotNull(image)
            val top = java.awt.Color(image.getRGB(160, 20))
            val nearTileBoundary = java.awt.Color(image.getRGB(160, 4095))
            val bottom = java.awt.Color(image.getRGB(160, 8970))
            assertTrue("top=$top", top.red > 200 && top.blue < 60)
            assertTrue("boundary=$nearTileBoundary", nearTileBoundary.red > 70)
            assertTrue("bottom=$bottom", bottom.blue > 200 && bottom.red < 60)
        } finally {
            engine.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun autoDismissesDialogsAndBlocksRedirectsToDisallowedTargets() = kotlinx.coroutines.runBlocking {
        val workspace = temp.newFolder("redirect-ws")
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = Executors.newCachedThreadPool()
        http.createContext("/page") { exchange ->
            val body = """
                <!doctype html><html><body>
                <script>
                  window.__confirm = confirm('sure?') ? 'accepted' : 'dismissed';
                  alert('hello');
                  window.__afterAlert = 'continued';
                </script>
                <button id="b">ok</button>
                </body></html>
            """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "http://192.0.2.1/blocked")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        http.start()
        val engine = PlaywrightBrowserEngine()
        try {
            val base = "http://127.0.0.1:${http.address.port}"
            val opened = engine.execute(
                BrowserActionRequest("dlg", workspace.absolutePath, BrowserAction.Open("$base/page", waitMillis = 50, timeoutMillis = 15_000)),
            )
            assertTrue(opened.toString(), opened is BrowserActionOutcome.Text)
            val eval = engine.execute(
                BrowserActionRequest("dlg", workspace.absolutePath, BrowserAction.Eval("window.__confirm + '|' + window.__afterAlert")),
            ) as BrowserActionOutcome.Text
            assertTrue(eval.content, eval.content.contains("dismissed|continued"))
            val redirected = engine.execute(
                BrowserActionRequest("dlg", workspace.absolutePath, BrowserAction.Open("$base/redirect", waitMillis = 50, timeoutMillis = 5_000)),
            )
            assertTrue(redirected.toString(), redirected is BrowserActionOutcome.Failure)
            val message = (redirected as BrowserActionOutcome.Failure).message
            assertTrue(message, message.contains("被拒绝") || message.contains("被拦截") || message.contains("已拦截") || message.contains("仅支持") || message.contains("仅允许"))
        } finally {
            engine.shutdown()
            http.stop(0)
        }
    }

    @Test(timeout = 60_000)
    fun reportsWebGlAndWebGpuAvailabilityInHeadlessChromium() = kotlinx.coroutines.runBlocking {
        val workspace = temp.newFolder("graphics")
        val html = File(workspace, "gl.html")
        html.writeText(
            """
            <!doctype html><html><body>
            <canvas id="c" width="64" height="64"></canvas>
            <script>
              const c = document.getElementById('c');
              const gl = c.getContext('webgl2') || c.getContext('webgl');
              window.__webgl = gl ? gl.getParameter(gl.VERSION) : 'none';
              window.__webgpu = typeof navigator.gpu !== 'undefined';
            </script>
            </body></html>
            """.trimIndent(),
        )
        val engine = PlaywrightBrowserEngine()
        try {
            val open = engine.execute(
                BrowserActionRequest("gpu", workspace.absolutePath, BrowserAction.Open(html.toPath().toUri().toString(), waitMillis = 100)),
            )
            assertTrue(open.toString(), open is BrowserActionOutcome.Text)
            val result = engine.execute(
                BrowserActionRequest("gpu", workspace.absolutePath, BrowserAction.Eval("JSON.stringify({gl: window.__webgl, gpu: window.__webgpu})")),
            ) as BrowserActionOutcome.Text
            assertTrue(result.content, result.content.contains("WebGL 2.0"))
            assertTrue(result.content, result.content.contains("\"gpu\":true"))
            // 输出能力信息便于排查，并验证 WebGPU 开关状态被记录
            println("Headless graphics capabilities: ${result.content}")
            val webgpuResult = engine.execute(
                BrowserActionRequest(
                    "gpu",
                    workspace.absolutePath,
                    BrowserAction.Eval("(async () => { if (!navigator.gpu) return 'no-gpu'; try { const a = await navigator.gpu.requestAdapter(); return a ? 'adapter-ok' : 'no-adapter'; } catch (e) { return 'error:' + e; } })()"),
                ),
            ) as BrowserActionOutcome.Text
            println("Headless WebGPU adapter: ${webgpuResult.content}")
            assertTrue(webgpuResult.content, webgpuResult.content.contains("adapter-ok"))
        } finally {
            engine.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun allowsLocalWebSocketAndBlocksNonLocalPlainWebSocket() = kotlinx.coroutines.runBlocking {
        val workspace = temp.newFolder("ws-workspace")
        val wsServer = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        wsServer.soTimeout = 8000
        val wsPort = wsServer.localPort
        val serverThread = thread(isDaemon = true, name = "ws-test-server") {
            runCatching {
                wsServer.accept().use { socket ->
                    socket.soTimeout = 8000
                    val input = socket.getInputStream().buffered()
                    val headers = StringBuilder()
                    fun readLine(): String {
                        val sb = StringBuilder()
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            sb.append(b.toChar())
                            if (sb.endsWith("\r\n")) break
                        }
                        return sb.toString()
                    }
                    while (true) {
                        val line = readLine()
                        if (line.isEmpty() || line == "\r\n") break
                        headers.append(line)
                    }
                    val key = Regex("(?i)Sec-WebSocket-Key:\\s*([^\\r\\n]+)").find(headers.toString())?.groupValues?.get(1)?.trim()
                    if (key != null) {
                        val accept = Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                        )
                        val out = socket.getOutputStream()
                        out.write(
                            ("HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                        )
                        val payload = "hello-ws".toByteArray(Charsets.UTF_8)
                        out.write(byteArrayOf(0x81.toByte(), payload.size.toByte()) + payload)
                        out.flush()
                        Thread.sleep(1500)
                    }
                }
            }
        }
        val html = File(workspace, "ws.html")
        html.writeText(
            """
            <!doctype html><html><body><script>
              window.__ws = 'connecting';
              const local = new WebSocket('ws://127.0.0.1:$wsPort/socket');
              local.onopen = () => { window.__ws = 'open'; };
              local.onmessage = (e) => { window.__wsMsg = e.data; };
              local.onerror = () => { if (window.__ws === 'connecting') window.__ws = 'error'; };
              local.onclose = () => { if (window.__ws === 'connecting') window.__ws = 'closed'; };
              window.__bad = 'connecting';
              const bad = new WebSocket('ws://example.com/blocked');
              bad.onopen = () => { window.__bad = 'open'; };
              bad.onerror = () => { if (window.__bad === 'connecting') window.__bad = 'error'; };
              bad.onclose = () => { if (window.__bad === 'connecting') window.__bad = 'closed'; };
            </script></body></html>
            """.trimIndent(),
        )
        val engine = PlaywrightBrowserEngine()
        try {
            val open = engine.execute(
                BrowserActionRequest("ws", workspace.absolutePath, BrowserAction.Open(html.toPath().toUri().toString(), waitMillis = 500)),
            )
            assertTrue(open.toString(), open is BrowserActionOutcome.Text)
            val eval = engine.execute(
                BrowserActionRequest(
                    "ws",
                    workspace.absolutePath,
                    BrowserAction.Eval("JSON.stringify({ws: window.__ws, msg: window.__wsMsg || '', bad: window.__bad})"),
                ),
            ) as BrowserActionOutcome.Text
            assertTrue(eval.content, eval.content.contains("\"ws\":\"open\""))
            assertTrue(eval.content, eval.content.contains("hello-ws"))
            assertTrue(eval.content, eval.content.contains("\"bad\":\"error\"") || eval.content.contains("\"bad\":\"closed\""))
        } finally {
            engine.shutdown()
            runCatching { wsServer.close() }
            serverThread.join(2000)
        }
    }
}
