package com.wmobile.agent.tools

import com.wmobile.agent.browser.BrowserAction
import com.wmobile.agent.browser.BrowserActionOutcome
import com.wmobile.agent.browser.BrowserActionRequest
import com.wmobile.agent.browser.BrowserAutomation
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/**
 * 桌面端增强版无头浏览器工具：除 web_fetch 的一次性渲染/截图外，
 * 提供按会话保持状态的浏览器自动化（打开、快照、点击、填写、键盘、上传、PDF、Cookie、存储、控制台/网络日志）。
 */
class BrowserTool(
    private val automation: BrowserAutomation,
) : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "browser",
        description = "使用无头 Chromium（Playwright）调试网页/H5，并在当前会话中保持浏览器页面状态。适用于需要登录、点击、填写表单、等待元素、查看控制台/网络错误、生成 PDF 或验证交互的自动化调试。" +
            "首次调用前请先用 web_provider_status 或设置页确认无头浏览器已安装；" +
            "简单静态获取用 web_fetch(mode=static)，一次性渲染/截图用 web_fetch(mode=render/screenshot)，需要多步交互时用本工具。" +
            "action 可选：" +
            "open（打开 URL，支持 http/https 和当前工作区内的 file://，可选 waitUntil/waitForSelector/waitMillis/viewportWidth/viewportHeight/deviceScaleFactor/userAgent）；" +
            "snapshot（返回标题、URL、页面文本、可交互元素及 CSS 选择器列表，可选 includeText/includeInteractive/includeAria/selector/maxChars）；" +
            "screenshot（PNG 截图，支持 fullPage 或 selector 元素截图（二者不可同时使用），可用 path 保存到工作区，省略 path 时作为图片附件返回）；" +
            "pdf（打印当前页面为 PDF 并保存到工作区，支持 path/printBackground/format/landscape）；" +
            "eval（执行 JS 表达式并返回结果）；" +
            "click/fill/type/press/select/hover/scroll/wait（交互操作，均支持 CSS selector，type/press 省略 selector 时作用于当前焦点）；" +
            "back/forward/reload（历史与刷新）；" +
            "cookies（读取 Cookie，可选 urls）；storage（读取 localStorage/sessionStorage，kind=local|session）；" +
            "console（读取控制台输出与页面异常，可选 clear=true 读取后清空）；network（读取网络请求状态/耗时/失败原因，可选 clear=true）；" +
            "setViewport（调整视口 width/height）；upload（向文件输入框上传工作区内文件，需 selector 与 paths）；" +
            "close（关闭本会话浏览器上下文释放内存；空闲 15 分钟也会自动关闭）。" +
            "安全策略：仅允许 https:// 与 localhost/127.0.0.1 的 http://；file:// 仅允许当前工作区文件；子资源、重定向、WebSocket 同样受控；" +
            "弹窗、下载与 JS 对话框（alert/confirm）会自动关闭/拒绝，请勿依赖它们。" +
            "截图与 PDF 尺寸/大小有上限（截图最多 32768px 高、6400 万像素）；所有动作默认超时 30 秒（timeoutSeconds 可调 1～120）。" +
            "H5 手动调试（真实窗口、WebGL/WebGPU、开发者工具）请使用应用内“H5 调试”页面启动本地静态服务并在 Chromium 调试窗口打开。",
        parameters = objectSchema(
            properties = mapOf(
                "action" to stringEnumSchema(
                    "操作类型",
                    listOf(
                        "open", "snapshot", "screenshot", "pdf", "eval", "click", "fill", "type", "press",
                        "select", "hover", "scroll", "wait", "back", "forward", "reload", "cookies",
                        "storage", "console", "network", "setViewport", "upload", "close",
                    ),
                ),
                "url" to stringSchema("open 目标地址（http/https 或当前工作区内 file://）"),
                "waitUntil" to stringEnumSchema("open 等待状态：load（默认）、domcontentloaded、networkidle、commit", listOf("load", "domcontentloaded", "networkidle", "commit")),
                "waitForSelector" to stringSchema("open 时等待该 CSS 选择器对应元素可见"),
                "waitMillis" to integerSchema("open 完成后的额外等待毫秒数（默认 500，范围 0～60000）；wait 动作的等待毫秒数（0～60000）", minimum = 0, maximum = 60000),
                "viewportWidth" to integerSchema("open 视口宽度（默认 1280，范围 320～7680）", minimum = 320, maximum = 7680),
                "viewportHeight" to integerSchema("open 视口高度（默认 800，范围 240～7680）", minimum = 240, maximum = 7680),
                "deviceScaleFactor" to stringSchema("open 设备像素比（默认 1.0，范围 0.5～4.0）"),
                "userAgent" to stringSchema("open 自定义 User-Agent（会重建该会话浏览器上下文）"),
                "selector" to stringSchema("CSS 选择器：用于 snapshot 文本范围、screenshot 元素截图、click/fill/type/press/select/hover/scroll/wait/upload"),
                "fullPage" to booleanSchema("screenshot 是否截取完整页面（默认 false；提供 selector 时按元素截图）"),
                "includeText" to booleanSchema("snapshot 是否包含页面文本（默认 true）"),
                "includeInteractive" to booleanSchema("snapshot 是否包含可交互元素及选择器（默认 true）"),
                "includeAria" to booleanSchema("snapshot 是否包含 ARIA 无障碍快照（默认 false）"),
                "maxChars" to integerSchema("snapshot 文本最大字符数（默认 20000，范围 500～100000）", minimum = 500, maximum = 100000),
                "path" to stringSchema("screenshot/pdf 输出路径（相对工作区或工作区内绝对路径；screenshot 省略时作为图片附件返回，pdf 省略时自动保存到 .agent/browser/）"),
                "printBackground" to booleanSchema("pdf 是否打印背景（默认 true）"),
                "format" to stringSchema("pdf 纸张格式，例如 A4、Letter（默认 Chromium 默认纸张）"),
                "landscape" to booleanSchema("pdf 是否横向（默认 false）"),
                "expression" to stringSchema("eval 要执行的 JavaScript 表达式（可传函数，如 () => document.title）"),
                "value" to stringSchema("fill 要填入的文本（可为空字符串以清空输入框）"),
                "text" to stringSchema("type 要逐字输入的文本"),
                "key" to stringSchema("press 按键名称，例如 Enter、Tab、ArrowDown、Control+A、Meta+L"),
                "button" to stringEnumSchema("click 鼠标按键：left（默认）、right、middle", listOf("left", "right", "middle")),
                "clickCount" to integerSchema("click 点击次数（默认 1，范围 1～3）", minimum = 1, maximum = 3),
                "values" to stringArraySchema("select 要选择的选项值/标签（可传字符串数组或单个字符串）"),
                "delayMs" to integerSchema("type 每个字符之间的延迟毫秒数（默认 0，范围 0～1000）", minimum = 0, maximum = 1000),
                "deltaX" to stringSchema("scroll 横向滚动像素（默认 0）"),
                "deltaY" to stringSchema("scroll 纵向滚动像素（默认 600；指定 selector 时先滚动到元素再按需滚轮）"),
                "state" to stringEnumSchema("wait 等待元素状态：visible（默认）、attached、hidden、detached", listOf("visible", "attached", "hidden", "detached")),
                "urls" to stringArraySchema("cookies 可选：筛选指定 URL 的 Cookie"),
                "kind" to stringEnumSchema("storage 存储类型：local（默认，localStorage）、session（sessionStorage）", listOf("local", "session")),
                "clear" to booleanSchema("console/network 是否在返回当前日志后清空（默认 false）"),
                "width" to integerSchema("setViewport 视口宽度（320～7680）", minimum = 320, maximum = 7680),
                "height" to integerSchema("setViewport 视口高度（240～7680）", minimum = 240, maximum = 7680),
                "paths" to stringArraySchema("upload 要上传的工作区内文件路径列表（相对工作区或工作区内绝对路径）"),
                "timeoutSeconds" to integerSchema("本次动作超时时间（秒），默认 30，范围 1～120", minimum = 1, maximum = 120),
            ),
            required = listOf("action"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val actionName = arguments.requireString("action").trim().lowercase()
        val timeoutMillis = (arguments.optionalInt("timeoutSeconds") ?: 30).let {
            if (it !in 1..120) throw IllegalArgumentException("timeoutSeconds 必须在 1～120 之间（当前 $it）")
            it * 1000L
        }
        val action = when (actionName) {
            "open" -> parseOpen(arguments, timeoutMillis)
            "snapshot" -> BrowserAction.Snapshot(
                includeText = arguments.optionalBoolean("includeText") ?: true,
                includeInteractive = arguments.optionalBoolean("includeInteractive") ?: true,
                includeAria = arguments.optionalBoolean("includeAria") ?: false,
                maxChars = (arguments.optionalInt("maxChars") ?: 20_000).also {
                    if (it !in 500..100_000) throw IllegalArgumentException("maxChars 必须在 500～100000 之间")
                },
                selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() },
            )
            "screenshot" -> {
                val fullPage = arguments.optionalBoolean("fullPage") ?: false
                val selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() }
                if (fullPage && selector != null) {
                    throw IllegalArgumentException("参数冲突：fullPage 与 selector 不能同时使用（元素截图不支持整页）")
                }
                BrowserAction.Screenshot(
                    fullPage = fullPage,
                    selector = selector,
                    timeoutMillis = timeoutMillis,
                )
            }
            "pdf" -> BrowserAction.Pdf(
                printBackground = arguments.optionalBoolean("printBackground") ?: true,
                format = arguments.optionalString("format")?.trim()?.takeIf { it.isNotEmpty() },
                landscape = arguments.optionalBoolean("landscape") ?: false,
            )
            "eval" -> BrowserAction.Eval(
                expression = arguments.requireString("expression"),
                timeoutMillis = timeoutMillis,
            )
            "click" -> {
                val button = arguments.optionalString("button")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (button != null && button !in setOf("left", "right", "middle")) {
                    throw IllegalArgumentException("button 仅支持 left、right、middle（当前 $button）")
                }
                BrowserAction.Click(
                    selector = arguments.requireString("selector"),
                    button = button,
                    clickCount = (arguments.optionalInt("clickCount") ?: 1).also {
                        if (it !in 1..3) throw IllegalArgumentException("clickCount 必须在 1～3 之间")
                    },
                    timeoutMillis = timeoutMillis,
                )
            }
            "fill" -> BrowserAction.Fill(
                selector = arguments.requireString("selector"),
                value = requirePresentString(arguments, "value"),
                timeoutMillis = timeoutMillis,
            )
            "type" -> BrowserAction.TypeText(
                selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() },
                text = requirePresentString(arguments, "text"),
                delayMillis = (arguments.optionalInt("delayMs") ?: 0).also {
                    if (it !in 0..1000) throw IllegalArgumentException("delayMs 必须在 0～1000 之间")
                },
                timeoutMillis = timeoutMillis,
            )
            "press" -> BrowserAction.Press(
                selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() },
                key = arguments.requireString("key"),
                timeoutMillis = timeoutMillis,
            )
            "select" -> BrowserAction.SelectOption(
                selector = arguments.requireString("selector"),
                values = arguments.optionalStringList("values")?.filter { it.isNotEmpty() }.orEmpty().also {
                    if (it.isEmpty()) throw IllegalArgumentException("缺少参数 values（选项值数组）")
                },
                timeoutMillis = timeoutMillis,
            )
            "hover" -> BrowserAction.Hover(
                selector = arguments.requireString("selector"),
                timeoutMillis = timeoutMillis,
            )
            "scroll" -> parseScroll(arguments)
            "wait" -> parseWait(arguments, timeoutMillis)
            "back" -> BrowserAction.Back
            "forward" -> BrowserAction.Forward
            "reload" -> BrowserAction.Reload
            "cookies" -> BrowserAction.Cookies(
                urls = arguments.optionalStringList("urls").orEmpty().filter { it.isNotBlank() },
            )
            "storage" -> BrowserAction.Storage(
                kind = arguments.optionalString("kind")?.trim()?.lowercase()?.ifEmpty { "local" } ?: "local",
            )
            "console" -> BrowserAction.ConsoleLogs(clear = arguments.optionalBoolean("clear") ?: false)
            "network" -> BrowserAction.NetworkLogs(clear = arguments.optionalBoolean("clear") ?: false)
            "setviewport" -> BrowserAction.SetViewport(
                width = arguments.optionalInt("width")?.also {
                    if (it !in 320..7680) throw IllegalArgumentException("width 必须在 320～7680 之间")
                } ?: throw IllegalArgumentException("缺少必需参数：width"),
                height = arguments.optionalInt("height")?.also {
                    if (it !in 240..7680) throw IllegalArgumentException("height 必须在 240～7680 之间")
                } ?: throw IllegalArgumentException("缺少必需参数：height"),
            )
            "upload" -> BrowserAction.Upload(
                selector = arguments.requireString("selector"),
                paths = arguments.optionalStringList("paths").orEmpty().filter { it.isNotBlank() }.also {
                    if (it.isEmpty()) throw IllegalArgumentException("缺少参数 paths（工作区内文件路径列表）")
                },
                timeoutMillis = timeoutMillis,
            )
            "close" -> BrowserAction.Close
            else -> throw IllegalArgumentException(
                "参数 action 无效：$actionName（可选值：open、snapshot、screenshot、pdf、eval、click、fill、" +
                    "type、press、select、hover、scroll、wait、back、forward、reload、cookies、storage、console、" +
                    "network、setViewport、upload、close）",
            )
        }

        val outcome = automation.execute(
            BrowserActionRequest(
                sessionId = context.sessionId,
                workspaceRoot = context.workspace.rootPath,
                action = action,
            ),
        )
        when (outcome) {
            is BrowserActionOutcome.Text -> ToolResult(outcome.content)
            is BrowserActionOutcome.Failure -> ToolResult(outcome.message, isError = true)
            is BrowserActionOutcome.Screenshot -> deliverScreenshot(outcome, arguments, context)
            is BrowserActionOutcome.Pdf -> deliverPdf(outcome, arguments, context)
        }
    }

    private fun parseOpen(arguments: JsonObject, timeoutMillis: Long): BrowserAction.Open {
        val url = arguments.requireString("url").trim()
        val waitUntil = arguments.optionalString("waitUntil")?.trim()?.takeIf { it.isNotEmpty() }
        if (waitUntil != null && waitUntil.lowercase() !in setOf("load", "domcontentloaded", "networkidle", "commit")) {
            throw IllegalArgumentException("waitUntil 仅支持 load、domcontentloaded、networkidle、commit")
        }
        val waitMillis = arguments.optionalInt("waitMillis") ?: 500
        if (waitMillis !in 0..60_000) throw IllegalArgumentException("waitMillis 必须在 0～60000 之间")
        val viewportWidth = arguments.optionalInt("viewportWidth")?.also {
            if (it !in 320..7680) throw IllegalArgumentException("viewportWidth 必须在 320～7680 之间")
        }
        val viewportHeight = arguments.optionalInt("viewportHeight")?.also {
            if (it !in 240..7680) throw IllegalArgumentException("viewportHeight 必须在 240～7680 之间")
        }
        val dsf = optionalPrimitiveDouble(arguments, "deviceScaleFactor")?.also {
            if (it !in 0.5..4.0) throw IllegalArgumentException("deviceScaleFactor 必须在 0.5～4.0 之间")
        }
        return BrowserAction.Open(
            url = url,
            waitUntil = waitUntil,
            waitForSelector = arguments.optionalString("waitForSelector")?.trim()?.takeIf { it.isNotEmpty() },
            waitMillis = waitMillis,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            deviceScaleFactor = dsf,
            userAgent = arguments.optionalString("userAgent")?.trim()?.takeIf { it.isNotEmpty() },
            timeoutMillis = timeoutMillis,
        )
    }

    private fun parseScroll(arguments: JsonObject): BrowserAction.Scroll {
        val selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() }
        var dx = optionalPrimitiveDouble(arguments, "deltaX") ?: 0.0
        var dy = optionalPrimitiveDouble(arguments, "deltaY") ?: 0.0
        if (selector == null && dx == 0.0 && dy == 0.0) dy = 600.0
        return BrowserAction.Scroll(selector = selector, deltaX = dx, deltaY = dy)
    }

    private fun parseWait(arguments: JsonObject, timeoutMillis: Long): BrowserAction.Wait {
        val selector = arguments.optionalString("selector")?.trim()?.takeIf { it.isNotEmpty() }
        val millis = arguments.optionalInt("waitMillis")?.also {
            if (it !in 0..60_000) throw IllegalArgumentException("waitMillis 必须在 0～60000 之间")
        }
        val state = arguments.optionalString("state")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (state != null && state !in setOf("visible", "attached", "hidden", "detached")) {
            throw IllegalArgumentException("state 仅支持 visible、attached、hidden、detached")
        }
        if (selector == null && millis == null) {
            return BrowserAction.Wait(selector = null, millis = 1000, state = null, timeoutMillis = timeoutMillis)
        }
        return BrowserAction.Wait(selector = selector, millis = millis, state = state, timeoutMillis = timeoutMillis)
    }

    private fun deliverScreenshot(
        outcome: BrowserActionOutcome.Screenshot,
        arguments: JsonObject,
        context: ToolContext,
    ): ToolResult {
        val rawPath = arguments.optionalString("path")?.trim()?.takeIf { it.isNotEmpty() }
        val outputFile: File
        val relativePath: String?
        if (rawPath != null) {
            val fs = WorkspaceFs(context.workspace.rootPath)
            val entry = fs.resolveEntry(rawPath)
            if (entry.exists && entry.isDirectory) {
                throw IllegalArgumentException("目标路径是目录，无法写入截图：${entry.relativePath}")
            }
            fs.writeBytes(entry, outcome.bytes)
            outputFile = entry.file ?: throw IllegalStateException("截图文件信息缺失：${entry.relativePath}")
            relativePath = entry.relativePath
        } else {
            val dir = context.paths?.cacheSubdir("browser-${sanitizeComponent(context.sessionId)}")
                ?: Files.createTempDirectory("wmobile-browser").let { java.nio.file.Paths.get(it.toString()) }
            val target = dir.resolve(UUID.randomUUID().toString() + ".png")
            Files.write(target, outcome.bytes)
            outputFile = target.toFile()
            relativePath = null
        }
        val attachment = Attachment(
            displayName = rawPath?.let { File(it).name }.takeUnless { it.isNullOrBlank() } ?: "browser-screenshot.png",
            path = outputFile.absolutePath,
            mimeType = "image/png",
            kind = AttachmentKind.IMAGE,
        )
        val content = buildString {
            appendLine("浏览器截图成功")
            appendLine("URL: ${outcome.finalUrl}")
            appendLine("尺寸: ${outcome.width} x ${outcome.height}")
            appendLine("大小: ${formatByteSize(outcome.bytes.size.toLong())}")
            appendLine("fullPage: ${if (outcome.fullPageTruncated) "true（已截断）" else if (arguments.optionalBoolean("fullPage") == true) "true" else "false"}")
            if (outcome.fullPageTruncated) {
                appendLine(
                    "说明: 完整页面高度约 ${outcome.requestedHeight} px，超过最大高度 32768 px 或 6400 万像素限制" +
                        "（当前宽度下最多 ${outcome.maxAllowedHeight} px），仅截取顶部 ${outcome.height} px。",
                )
            }
            if (relativePath != null) {
                appendLine("已保存到工作区: $relativePath")
                appendLine("绝对路径: ${outputFile.absolutePath}")
            } else {
                appendLine("已作为图片附件返回（缓存文件: ${outputFile.absolutePath}）")
            }
            append("图片已作为附件提供，可直接查看。")
        }
        return ToolResult(content, attachments = listOf(attachment))
    }

    private fun deliverPdf(
        outcome: BrowserActionOutcome.Pdf,
        arguments: JsonObject,
        context: ToolContext,
    ): ToolResult {
        val fs = WorkspaceFs(context.workspace.rootPath)
        val rawPath = arguments.optionalString("path")?.trim()?.takeIf { it.isNotEmpty() }
        val targetPath = rawPath ?: defaultPdfPath(outcome.finalUrl)
        val entry = fs.resolveEntry(targetPath)
        if (entry.exists && entry.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法写入 PDF：${entry.relativePath}")
        }
        fs.writeBytes(entry, outcome.bytes)
        val file = entry.file ?: throw IllegalStateException("PDF 文件信息缺失：${entry.relativePath}")
        return ToolResult(
            buildString {
                appendLine("PDF 已生成")
                appendLine("URL: ${outcome.finalUrl}")
                appendLine("大小: ${formatByteSize(outcome.bytes.size.toLong())}（${outcome.bytes.size} 字节）")
                appendLine("路径: ${entry.relativePath}")
                appendLine("绝对路径: ${file.absolutePath}")
                append("可用系统应用或文本提取工具继续处理。")
            },
        )
    }

    private fun defaultPdfPath(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val hash = digest.take(4).joinToString("") { "%02x".format(it) }
        return ".agent/browser/${System.currentTimeMillis()}-$hash.pdf"
    }

    private fun requirePresentString(arguments: JsonObject, key: String): String {
        val element = arguments[key]
        if (element == null || element is JsonNull) throw IllegalArgumentException("缺少必需参数：$key")
        if (element !is JsonPrimitive || !element.isString) {
            throw IllegalArgumentException("参数 $key 必须是字符串")
        }
        return element.content
    }

    private fun optionalPrimitiveDouble(arguments: JsonObject, key: String): Double? {
        val element = arguments[key]
        if (element == null || element is JsonNull) return null
        if (element !is JsonPrimitive) throw IllegalArgumentException("参数 $key 必须是数字")
        return element.content.trim().toDoubleOrNull()
            ?: throw IllegalArgumentException("参数 $key 必须是数字")
    }

    private fun sanitizeComponent(raw: String): String = buildString {
        for (ch in raw.take(80)) {
            append(if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_')
        }
    }.ifBlank { "session" }
}
