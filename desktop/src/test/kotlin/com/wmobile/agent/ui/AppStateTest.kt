package com.wmobile.agent.ui

import com.wmobile.agent.AppContainer
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.data.ThemePreference
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.DiscoveredModel
import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.WebFetchConfigStatus
import com.wmobile.agent.domain.WebSearchConfigStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.imageio.ImageIO

class AppStateTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private suspend fun eventually(timeoutMs: Long = 8_000, description: String = "condition", condition: suspend () -> Boolean) {
        try {
            withTimeout(timeoutMs) {
                while (!condition()) delay(20)
            }
        } catch (e: Throwable) {
            throw AssertionError("等待超时：$description", e)
        }
    }

    private suspend fun <T> withState(block: suspend (AppState, AppContainer) -> T): T {
        val container = AppContainer(temp.newFolder("data-${System.nanoTime()}").toPath())
        val state = AppState(container)
        try {
            eventually(description = "initializing=false") { !state.initializing.value }
            return block(state, container)
        } finally {
            runCatching { container.shutdownBlocking() }
        }
    }

    private suspend fun seedProviderAndModel(state: AppState, container: AppContainer): Pair<String, String> {
        val provider = ProviderConfig(
            id = "p-test",
            name = "Test Provider",
            protocol = ApiProtocol.OPENAI,
            baseUrl = "https://api.example.com/v1",
            modelsUrl = "https://api.example.com/v1/models",
            apiKey = "key-123",
        )
        state.saveProvider(provider)
        eventually(description = "provider saved") { state.providers.value.any { it.id == "p-test" } }
        val model = ModelConfig(
            id = "m-test",
            providerId = "p-test",
            remoteId = "test-model",
            displayName = "Test Model",
            reasoningLevels = listOf("low", "high"),
            contextWindow = 64000,
            maxOutputTokens = 4096,
        )
        state.saveModel(model)
        eventually(description = "model saved") { state.models.value.any { it.id == "m-test" } }
        return provider.id to model.id
    }

    @Test(timeout = 60_000)
    fun workspacesUnrestrictedFileBrowserAndSessionLifecycle() = runBlocking { withState { state, container ->
        val wsDir = temp.newFolder("projects", "任意项目")
        state.createWorkspace("我的项目", wsDir.absolutePath)
        eventually(description = "workspace created") { state.workspaces.value.any { it.name == "我的项目" } }
        val workspace = state.workspaces.value.first { it.name == "我的项目" }
        eventually(description = "workspace selected") { state.selectedWorkspaceId.value == workspace.id }
        eventually(description = "browser loaded") { !state.workspaceBrowser.value.loading }
        assertEquals(workspace.id, state.workspaceBrowser.value.workspaceId)

        // 新建文件/目录，文本读写
        state.createFileInBrowser("笔记.txt")
        eventually(description = "file created") { File(wsDir, "笔记.txt").isFile }
        eventually(description = "file listed") { state.workspaceBrowser.value.items.any { it.name == "笔记.txt" } }
        val fileItem = state.workspaceBrowser.value.items.first { it.name == "笔记.txt" }
        state.writeWorkspaceTextFile(fileItem, "第一行\n第二行").getOrThrow()
        assertEquals("第一行\n第二行", state.readWorkspaceTextFile(fileItem))

        state.createDirectoryInBrowser("子目录")
        eventually(description = "dir listed") { state.workspaceBrowser.value.items.any { it.name == "子目录" && it.isDirectory } }
        state.openWorkspaceDirectory("子目录")
        eventually(description = "enter subdir") { state.workspaceBrowser.value.relativePath == "子目录" }
        state.createFileInBrowser("inner.txt")
        eventually(description = "inner created") { File(wsDir, "子目录/inner.txt").isFile }
        state.goUpWorkspaceDirectory()
        eventually(description = "back to root") { state.workspaceBrowser.value.relativePath == "" && !state.workspaceBrowser.value.loading }
        eventually(description = "root items loaded") { state.workspaceBrowser.value.items.any { it.name == "笔记.txt" } }

        // 复制粘贴、重命名、删除
        val rootItem = state.workspaceBrowser.value.items.first { it.name == "笔记.txt" }
        state.copyBrowserItem(rootItem)
        assertEquals(rootItem.relativePath, state.fileClipboard.value?.relativePath)
        state.pasteIntoCurrentDirectory()
        eventually(description = "paste copied file") { File(wsDir, "笔记 (2).txt").isFile }
        eventually(description = "copy listed") { state.workspaceBrowser.value.items.any { it.name == "笔记 (2).txt" } }
        val copyItem = state.workspaceBrowser.value.items.first { it.name == "笔记 (2).txt" }
        state.renameBrowserItem(copyItem, "重命名.txt")
        eventually(description = "renamed") { File(wsDir, "重命名.txt").isFile && !File(wsDir, "笔记 (2).txt").exists() }
        eventually(description = "rename listed") { state.workspaceBrowser.value.items.any { it.name == "重命名.txt" } }
        val renamed = state.workspaceBrowser.value.items.first { it.name == "重命名.txt" }
        state.deleteBrowserItem(renamed)
        eventually(description = "deleted") { !File(wsDir, "重命名.txt").exists() }

        // 导入外部文件到当前目录
        val external = temp.newFile("external.md").apply { writeText("# 导入") }
        state.importExternalFilesIntoCurrentDirectory(listOf(external))
        eventually(description = "external imported") { File(wsDir, "external.md").isFile }
        eventually(description = "external listed") { state.workspaceBrowser.value.items.any { it.name == "external.md" } }

        // 供应商/模型与会话
        val (_, modelId) = seedProviderAndModel(state, container)
        state.setDefaultModel(modelId)
        eventually(description = "default model") { state.settings.value.defaultModelId == modelId }
        assertNotNull(state.settings.value.defaultModelId)

        state.createSession(
            workspaceId = workspace.id,
            modelId = modelId,
            title = "自定义标题",
            autoGenerateTitle = false,
            compressionThreshold = 0.7f,
            reasoningLevel = "high",
        )
        eventually(description = "session created") { state.selectedSessionId.value != null }
        val sessionId = state.selectedSessionId.value!!
        val session = container.repository.getSession(sessionId)!!
        assertEquals("自定义标题", session.title)
        assertEquals("high", session.reasoningLevel)
        assertEquals(0.7f, session.compressionThreshold)
        assertEquals(workspace.id, session.workspaceId)
        assertTrue(session.titleCustomized)
        assertTrue(session.titleLocked)
        assertEquals(sessionId, state.settings.value.lastSelectedSessionId)

        // 编辑会话
        state.updateSession(sessionId, "更新后的标题", modelId, 0.85f, "low")
        eventually(description = "session updated") { container.repository.getSession(sessionId)?.title == "更新后的标题" }
        val updated = container.repository.getSession(sessionId)!!
        assertEquals(0.85f, updated.compressionThreshold)
        assertEquals("low", updated.reasoningLevel)

        // 草稿切换保留
        state.onComposerTextChange("未发送的草稿")
        state.selectSession(null)
        assertNull(state.selectedSessionId.value)
        assertEquals("", state.composerText.value)
        state.selectSession(sessionId)
        assertEquals("未发送的草稿", state.composerText.value)
        state.clearComposer()
        assertEquals("", state.composerText.value)

        // 附件：图片复制到数据目录，文本内联，其他记录路径
        val imageFile = temp.newFile("截图.png")
        ImageIO.write(BufferedImage(20, 10, BufferedImage.TYPE_INT_ARGB), "png", imageFile)
        val textFile = temp.newFile("说明.md").apply { writeText("# 说明\n正文") }
        val otherFile = temp.newFile("data.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 0)) }
        state.addAttachmentFiles(listOf(imageFile, textFile, otherFile))
        eventually(description = "attachments added") { state.composerAttachments.value.size == 3 }
        val attachments = state.composerAttachments.value
        val imageAttachment = attachments.first { it.displayName == "截图.png" }
        assertEquals(AttachmentKind.IMAGE, imageAttachment.kind)
        assertEquals("image/png", imageAttachment.mimeType)
        assertTrue(File(imageAttachment.path).isFile)
        assertTrue(imageAttachment.path.contains("attachments"))
        val textAttachment = attachments.first { it.displayName == "说明.md" }
        assertEquals(AttachmentKind.TEXT_CONTENT, textAttachment.kind)
        assertTrue(textAttachment.textContent!!.contains("正文"))
        val otherAttachment = attachments.first { it.displayName == "data.bin" }
        assertEquals(AttachmentKind.OTHER_PATH, otherAttachment.kind)
        assertEquals(otherFile.canonicalPath, File(otherAttachment.path).canonicalPath)
        state.removeComposerAttachment(0)
        assertEquals(2, state.composerAttachments.value.size)

        // 删除会话清理文件，随后删除工作区归档关联会话
        state.deleteSession(sessionId)
        eventually(description = "session deleted") { container.repository.getSession(sessionId) == null }
        assertNull(state.selectedSessionId.value)
        assertFalse(container.paths.messageFile(sessionId).toFile().exists())

        state.createSession(workspace.id, modelId, "归档测试", false, 0.8f, null)
        eventually(description = "second session created") { state.selectedSessionId.value != null }
        val secondId = state.selectedSessionId.value!!
        state.deleteWorkspace(workspace.id)
        eventually(description = "workspace deleted") { state.workspaces.value.none { it.id == workspace.id } }
        eventually(description = "session archived") { container.repository.getSession(secondId)?.archived == true }
        assertEquals(workspace.id, container.repository.getSession(secondId)?.workspaceId)
        // 本地文件仍然保留
        assertTrue(File(wsDir, "笔记.txt").isFile)
        assertTrue(File(wsDir, "external.md").isFile)
        assertNull(state.selectedSessionId.value)
        }
}

    @Test(timeout = 60_000)
    fun providerModelSettingsWebConfigAndBackupFlows() = runBlocking { withState { state, container ->
        // 无效供应商被拒绝（公网 HTTP 且未允许明文）
        state.saveProvider(
            ProviderConfig(
                id = "bad",
                name = "Bad",
                protocol = ApiProtocol.OPENAI,
                baseUrl = "http://example.com/v1",
                modelsUrl = "http://example.com/v1/models",
            ),
        )
        delay(100)
        assertTrue(state.providers.value.none { it.id == "bad" })

        val (providerId, modelId) = seedProviderAndModel(state, container)
        // discovered models 保存新增与更新
        state.saveDiscoveredModels(
            providerId,
            listOf(
                DiscoveredModel("test-model", "Test Model Updated", contextWindow = 128000, maxOutputTokens = 8192, supportsImages = true, reasoningLevels = listOf("low", "high")),
                DiscoveredModel("test-model-2", "Test Model 2", contextWindow = 32000, maxOutputTokens = 2048),
            ),
        )
        eventually(description = "discovered models saved") { state.models.value.size == 2 }
        val updatedModel = state.models.value.first { it.remoteId == "test-model" }
        assertEquals(128000, updatedModel.contextWindow)
        assertTrue(updatedModel.supportsImages)
        val addedModel = state.models.value.first { it.remoteId == "test-model-2" }
        assertEquals("Test Model 2", addedModel.displayName)

        // 默认模型与删除保护
        state.setDefaultModel(addedModel.id)
        eventually(description = "default model set") { state.settings.value.defaultModelId == addedModel.id }
        state.deleteModel(addedModel.id)
        eventually(description = "model deleted") { state.models.value.none { it.id == addedModel.id } }
        assertNull(state.settings.value.defaultModelId)

        // 设置项
        state.setTheme(ThemePreference.DARK)
        state.setFontScale(FontScalePreference.LARGE)
        state.setCloseToTray(false)
        state.setNotifyBackgroundTasks(false)
        state.setCustomInstructions("自定义指令内容")
        state.setHeadlessViewport(1600, 900, 2.0)
        state.setMaxToolSteps(200)
        eventually(description = "settings applied") {
            val s = state.settings.value
            s.theme == ThemePreference.DARK && s.fontScale == FontScalePreference.LARGE &&
                !s.closeToTray && !s.notifyBackgroundTasks && s.customInstructions == "自定义指令内容" &&
                s.headlessViewportWidth == 1600 && s.headlessViewportHeight == 900 &&
                s.headlessDeviceScaleFactor == 2.0 && s.maxToolSteps == 200
        }
        state.setMaxToolSteps(1)
        delay(50)
        assertEquals(200, state.settings.value.maxToolSteps)

        // 网页配置保存与读取（加密）
        state.saveWebSearchConfig("https://api.example.com/search", "search-key", true)
        eventually(description = "search config saved") { state.webSearchConfig.value is WebSearchConfigStatus.Ready }
        val searchConfig = (state.webSearchConfig.value as WebSearchConfigStatus.Ready).config
        assertEquals("https://api.example.com/search", searchConfig.baseUrl)
        assertEquals("search-key", searchConfig.apiKey)
        assertTrue(searchConfig.enabled)
        assertFalse(container.paths.webSearchConfigFile.toFile().readText().contains("search-key"))

        state.saveWebFetchConfig("https://api.example.com/fetch", "fetch-key", true)
        eventually(description = "fetch config saved") { state.webFetchConfig.value is WebFetchConfigStatus.Ready }
        val fetchConfig = (state.webFetchConfig.value as WebFetchConfigStatus.Ready).config
        assertEquals("fetch-key", fetchConfig.apiKey)
        state.saveWebFetchConfig("http://example.com/fetch", "key", true)
        delay(100)
        assertTrue((state.webFetchConfig.value as WebFetchConfigStatus.Ready).config.baseUrl == "https://api.example.com/fetch")

        // 无效网页配置被拒绝
        state.saveWebFetchConfig("https://api.example.com/fetch", "", true)
        delay(100)
        assertEquals("fetch-key", (state.webFetchConfig.value as WebFetchConfigStatus.Ready).config.apiKey)

        // 备份导出与恢复（AppState 刷新内存状态）
        val wsDir = temp.newFolder("backup-ws")
        state.createWorkspace("备份工作区", wsDir.absolutePath)
        eventually(description = "workspace for backup") { state.workspaces.value.any { it.name == "备份工作区" } }
        val ws = state.workspaces.value.first { it.name == "备份工作区" }
        state.createSession(ws.id, modelId, "备份会话", false, 0.8f, null)
        eventually(description = "session for backup") { state.selectedSessionId.value != null }
        val sessId = state.selectedSessionId.value!!
        container.repository.appendMessage(Message(sessionId = sessId, role = MessageRole.USER, content = "备份消息"))
        state.exportBackup(null)
        eventually(description = "backup exported") { state.backups.value.isNotEmpty() }
        val backup = state.backups.value.first()
        assertTrue(backup.file.toFile().isFile)

        // 修改数据后恢复
        state.setTheme(ThemePreference.LIGHT)
        state.setCustomInstructions("changed")
        state.deleteSession(sessId)
        eventually(description = "session deleted before restore") { container.repository.getSession(sessId) == null }
        state.importBackup(backup.file)
        eventually(description = "backup imported") {
            state.settings.value.theme == ThemePreference.DARK &&
                state.settings.value.customInstructions == "自定义指令内容" &&
                container.repository.getSession(sessId) != null
        }
        assertEquals("备份会话", container.repository.getSession(sessId)!!.title)
        assertEquals(listOf("备份消息"), container.repository.getMessages(sessId).map { it.content })
        assertEquals(1, state.models.value.size)
        eventually(description = "backups refreshed with safety backup") { state.backups.value.size >= 2 }
        assertTrue(state.backups.value.size >= 2)

        // 删除供应商级联模型
        state.deleteProvider(providerId)
        eventually(description = "provider deleted") { state.providers.value.none { it.id == providerId } && state.models.value.isEmpty() }
        }
}

    @Test(timeout = 60_000)
    fun webDebugServerPreviewLogsAndErrors() = runBlocking { withState { state, container ->
        val wsDir = temp.newFolder("h5")
        File(wsDir, "index.html").writeText(
            """
            <!doctype html><html><head><title>H5 预览</title></head>
            <body><h1 id="t">初始</h1><img id="img" src="tex.png">
            <script>
              console.log('h5-console-ready');
              document.getElementById('t').textContent = '渲染完成 ' + (21 * 2);
              fetch('data.json').then(r => r.json()).then(d => console.log('fetched', d.ok));
            </script></body></html>
            """.trimIndent(),
        )
        ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), "png", File(wsDir, "tex.png"))
        File(wsDir, "data.json").writeText("{\"ok\":true}")

        state.startWebServerForPath(wsDir.absolutePath)
        eventually(description = "server started") { state.webDebug.value.serverRunning && state.webDebug.value.serverUrl != null }
        val debug = state.webDebug.value
        assertFalse(debug.serverRootIsFile)
        assertTrue(debug.serverUrl!!.startsWith("http://127.0.0.1:"))
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        val httpResp = client.send(
            HttpRequest.newBuilder(URI.create(debug.serverUrl!! + "index.html")).timeout(Duration.ofSeconds(5)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, httpResp.statusCode())
        assertTrue(httpResp.body().contains("H5 预览"))

        // 应用内无头预览：截图 + 文本 + 控制台 + 网络
        state.previewWebDebug(debug.serverUrl!!, 640, 480, 150, false)
        eventually(description = "preview done") { !state.webDebug.value.previewLoading && state.webDebug.value.previewUrl != null }
        val previewed = state.webDebug.value
        assertNull(previewed.previewError)
        assertNotNull(previewed.previewImage)
        assertEquals(640, previewed.previewWidth)
        assertEquals(480, previewed.previewHeight)
        assertFalse(previewed.previewFullPageTruncated)
        assertNotNull(ImageIO.read(java.io.ByteArrayInputStream(previewed.previewImage!!)))
        assertTrue(previewed.previewText ?: "", previewed.previewText!!.contains("渲染完成 42"))
        assertTrue(previewed.previewConsole ?: "", previewed.previewConsole!!.contains("h5-console-ready"))
        assertTrue(previewed.previewConsole ?: "", previewed.previewConsole!!.contains("fetched"))
        assertTrue(previewed.previewNetwork ?: "", previewed.previewNetwork!!.contains("data.json"))
        assertTrue(previewed.previewNetwork ?: "", previewed.previewNetwork!!.contains("tex.png"))

        // 单 HTML 文件服务（同目录资源可访问）
        val singleFile = File(wsDir, "index.html")
        state.startWebServerForPath(singleFile.absolutePath)
        eventually(description = "single server started") { state.webDebug.value.serverRunning && state.webDebug.value.serverRootIsFile }
        val singleUrl = state.webDebug.value.serverUrl!!
        val rootResp = client.send(
            HttpRequest.newBuilder(URI.create(singleUrl)).timeout(Duration.ofSeconds(5)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, rootResp.statusCode())
        assertTrue(rootResp.body().contains("H5 预览"))
        val texResp = client.send(
            HttpRequest.newBuilder(URI.create(singleUrl + "tex.png")).timeout(Duration.ofSeconds(5)).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        assertEquals(200, texResp.statusCode())

        // 预览非本机 HTTP 地址 -> 被策略拦截并展示错误
        state.previewWebDebug("http://example.com/blocked", 640, 480, 0, false)
        eventually(description = "preview blocked") { !state.webDebug.value.previewLoading && state.webDebug.value.previewError != null }
        assertTrue(state.webDebug.value.previewError!!.contains("仅支持 https") || state.webDebug.value.previewError!!.contains("无法打开网页"))

        // 停止服务
        state.stopWebServer()
        assertFalse(state.webDebug.value.serverRunning)
        assertNull(state.webDebug.value.serverUrl)
        val failed = runCatching {
            client.send(
                HttpRequest.newBuilder(URI.create(singleUrl)).timeout(Duration.ofSeconds(2)).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        }
        assertTrue(failed.isFailure)

        // 启动不存在路径返回错误
        state.startWebServerForPath("/path/definitely/not/exists")
        eventually(description = "server error") { state.webDebug.value.serverError != null }
        assertFalse(state.webDebug.value.serverRunning)
    }
    }
}
