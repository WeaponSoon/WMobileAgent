package com.wmobile.agent.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.wmobile.agent.AppContainer
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.command.CommandTaskOutcome
import com.wmobile.agent.command.CommandTaskSpec
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

@OptIn(ExperimentalTestApi::class)
class UiSmokeTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    @Test(timeout = 90_000)
    fun navigatesEmptyScreensWithoutComposeErrors() = runComposeUiTest {
        val container = AppContainer(temp.newFolder("data").toPath())
        val state = AppState(container)
        try {
            setContent { AgentDesktopApp(state) }
            waitForIdle()
            // 设置页各标签
            onNodeWithText("设置").performClick()
            waitForIdle()
            onNodeWithText("模型与供应商").assertIsDisplayed()
            onNodeWithText("工具与通用").performClick()
            waitForIdle()
            onNodeWithText("全局自定义指令").assertIsDisplayed()
            onNodeWithText("数据与备份").performClick()
            waitForIdle()
            onNodeWithText("备份与恢复").assertIsDisplayed()
            onNodeWithText("关于").performClick()
            waitForIdle()
            onNodeWithText("WMobileAgent for macOS").assertIsDisplayed()
            // 工作区页
            onNodeWithText("工作区").performClick()
            waitForIdle()
            onAllNodesWithText("新建工作区").onFirst().assertIsDisplayed()
            // H5 调试页
            onNodeWithText("H5 调试").performClick()
            waitForIdle()
            onAllNodesWithText("本地静态服务").onFirst().assertIsDisplayed()
            onAllNodesWithText("无头浏览器引擎").onFirst().assertExists()
            // 后台任务页
            onNodeWithText("后台任务").performClick()
            waitForIdle()
            onNodeWithText("暂无后台任务").assertIsDisplayed()
            // 会话页与新建会话对话框
            onAllNodesWithText("会话").onFirst().performClick()
            waitForIdle()
            onAllNodesWithText("新建会话").onFirst().performClick()
            waitForIdle()
            onNodeWithText("自动生成标题").assertIsDisplayed()
            onNodeWithText("取消").performClick()
            waitForIdle()
            // 新建工作区对话框
            onNodeWithText("工作区").performClick()
            waitForIdle()
            onAllNodesWithText("新建工作区").onFirst().performClick()
            waitForIdle()
            onNodeWithText("本地目录路径").assertIsDisplayed()
            onNodeWithText("取消").performClick()
            waitForIdle()
        } finally {
            container.shutdownBlocking()
        }
    }

    @Test(timeout = 90_000)
    fun sessionBackgroundTaskPanelFiltersCurrentSessionAndShowsOutput() = runDesktopComposeUiTest(width = 1400, height = 1100) {
        val wsDir = temp.newFolder("bg-workspace")
        val container = AppContainer(temp.newFolder("data").toPath())
        var runningId: String? = null
        try {
            runBlocking {
                container.repository.ensureDefaults()
                container.repository.saveProvider(
                    ProviderConfig(
                        id = "bg-provider",
                        name = "BG Provider",
                        protocol = ApiProtocol.OPENAI,
                        baseUrl = "https://api.example.com/v1",
                        modelsUrl = "https://api.example.com/v1/models",
                        apiKey = "key",
                    ),
                )
                container.repository.saveModel(
                    ModelConfig(
                        id = "bg-model",
                        providerId = "bg-provider",
                        remoteId = "bg-model-remote",
                        displayName = "BG Model",
                        contextWindow = 64000,
                        maxOutputTokens = 4096,
                    ),
                )
                container.repository.saveWorkspace(
                    Workspace("bg-ws", "BG 工作区", wsDir.canonicalPath, createdAt = 100L),
                )
                container.repository.saveSession(
                    Session(
                        id = "bg-session",
                        title = "后台任务测试会话",
                        workspaceId = "bg-ws",
                        modelId = "bg-model",
                        compressionThreshold = 0.8f,
                        createdAt = 100L,
                        updatedAt = 200L,
                    ),
                )
                container.repository.saveSession(
                    Session(
                        id = "other-session",
                        title = "其他会话",
                        workspaceId = "bg-ws",
                        modelId = "bg-model",
                        compressionThreshold = 0.8f,
                        createdAt = 100L,
                        updatedAt = 200L,
                    ),
                )
            }
            // 避免后台任务完成通知触发示例供应商请求
            container.commandTaskManager.onBackgroundTaskFinished = null
            val sessionSpec = { sessionId: String, description: String, script: String ->
                CommandTaskSpec(
                    sessionId = sessionId,
                    toolName = "execute_command",
                    description = description,
                    executable = File("/bin/sh"),
                    args = listOf("-c", script),
                    environment = emptyMap(),
                    workingDir = wsDir,
                    timeoutMs = 20_000,
                    outputLimitBytes = 100_000,
                )
            }
            val taskId = runBlocking {
                val outcome = container.commandTaskManager.startBackground(
                    sessionSpec("bg-session", "bg-session-output", "echo session-bg-output"),
                )
                (outcome as CommandTaskOutcome.Backgrounded).task.id
            }
            val otherTaskId = runBlocking {
                val outcome = container.commandTaskManager.startBackground(
                    sessionSpec("other-session", "bg-other-output", "echo other-output"),
                )
                (outcome as CommandTaskOutcome.Backgrounded).task.id
            }
            val state = AppState(container)
            setContent { AgentDesktopApp(state) }
            waitUntil("initial data loaded", 8_000) {
                state.sessions.value.count { it.id == "bg-session" || it.id == "other-session" } == 2 &&
                    state.workspaces.value.any { it.id == "bg-ws" } &&
                    state.models.value.any { it.id == "bg-model" }
            }
            waitUntil("background task completed", 10_000) {
                container.commandTaskManager.getTaskInfo(taskId)?.status == BackgroundTaskStatus.COMPLETED &&
                    container.commandTaskManager.getTaskInfo(otherTaskId)?.status == BackgroundTaskStatus.COMPLETED
            }
            waitForIdle()
            onAllNodesWithText("后台任务测试会话").onFirst().performClick()
            waitUntil("session opened", 8_000) {
                state.selectedSessionId.value == "bg-session"
            }
            waitForIdle()
            // 会话标题栏存在本会话后台任务入口，默认收起
            onNodeWithTag("session-background-tasks-toggle").assertIsDisplayed()
            onNodeWithTag("session-background-tasks-panel").assertDoesNotExist()

            onNodeWithTag("session-background-tasks-toggle").performClick()
            waitForIdle()
            onNodeWithTag("session-background-tasks-panel").assertIsDisplayed()
            onNodeWithText("本会话后台任务（运行中 0 · 共 1）").assertIsDisplayed()
            onAllNodesWithText("execute_command · bg-session-output").onFirst().assertIsDisplayed()
            assertTrue(
                "不应显示其他会话的后台任务",
                onAllNodesWithText("bg-other-output").fetchSemanticsNodes().isEmpty(),
            )

            // 展开查看输出（已结束任务只加载一次）
            onNodeWithTag("session-bg-task-toggle-$taskId").performClick()
            waitUntil("task output visible", 8_000) {
                onAllNodesWithText("session-bg-output", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("session-bg-output", substring = true).onFirst().assertIsDisplayed()
            onNodeWithTag("session-bg-task-kill-$taskId").assertDoesNotExist()
            onNodeWithText("收起输出").assertIsDisplayed()

            // 收起面板
            onNodeWithTag("session-background-tasks-collapse").performClick()
            waitForIdle()
            onNodeWithTag("session-background-tasks-panel").assertDoesNotExist()

            // 运行中任务显示结束按钮并弹出确认框
            runningId = runBlocking {
                val outcome = container.commandTaskManager.startBackground(
                    sessionSpec("bg-session", "bg-running-output", "sleep 30"),
                )
                (outcome as CommandTaskOutcome.Backgrounded).task.id
            }
            waitUntil("running task registered", 8_000) {
                container.commandTaskManager.getTaskInfo(runningId!!)?.status == BackgroundTaskStatus.RUNNING &&
                    state.backgroundTasks.value.any { it.id == runningId }
            }
            waitForIdle()
            assertEquals(1, state.backgroundTasks.value.count { it.sessionId == "bg-session" && it.status == BackgroundTaskStatus.RUNNING })
            onNodeWithTag("session-background-tasks-toggle").performClick()
            waitForIdle()
            onNodeWithText("本会话后台任务（运行中 1 · 共 2）").assertIsDisplayed()
            onNodeWithTag("session-bg-task-kill-$runningId").assertIsDisplayed()
            onNodeWithTag("session-bg-task-kill-$runningId").performClick()
            waitForIdle()
            onNodeWithText("结束后台任务").assertIsDisplayed()
            onNodeWithText("确定结束后台任务 $runningId（bg-running-output）吗？\n会立即终止该任务及其全部子进程。").assertIsDisplayed()
            onNodeWithText("取消").performClick()
            waitForIdle()
            onNodeWithTag("session-background-tasks-panel").assertIsDisplayed()
        } finally {
            runCatching {
                runBlocking { container.commandTaskManager.killTask(runningId ?: "") }
            }
            container.shutdownBlocking()
        }
    }

    @Test(timeout = 90_000)
    fun rendersSeededWorkspaceSessionMessagesAndProviders() = runDesktopComposeUiTest(width = 1400, height = 1600) {
        val wsDir = temp.newFolder("ui-workspace")
        File(wsDir, "README.md").writeText("# UI 工作区\n")
        File(wsDir, "页面.html").writeText("<h1>UI</h1>")
        val imgFile = File(temp.root, "attached.png")
        ImageIO.write(BufferedImage(16, 12, BufferedImage.TYPE_INT_ARGB), "png", imgFile)
        val container = AppContainer(temp.newFolder("data").toPath())
        runBlocking {
            container.repository.ensureDefaults()
            container.repository.saveProvider(
                ProviderConfig(
                    id = "ui-provider",
                    name = "UI Provider",
                    protocol = ApiProtocol.OPENAI,
                    baseUrl = "https://api.example.com/v1",
                    modelsUrl = "https://api.example.com/v1/models",
                    apiKey = "key",
                ),
            )
            container.repository.saveModel(
                ModelConfig(
                    id = "ui-model",
                    providerId = "ui-provider",
                    remoteId = "ui-model-remote",
                    displayName = "UI Model",
                    reasoningLevels = listOf("low", "high"),
                    contextWindow = 64000,
                    maxOutputTokens = 4096,
                    supportsImages = true,
                ),
            )
            container.repository.saveWorkspace(
                Workspace("ui-ws", "UI 工作区", wsDir.canonicalPath, createdAt = 100L),
            )
            container.repository.saveSession(
                Session(
                    id = "ui-session",
                    title = "UI 测试会话",
                    workspaceId = "ui-ws",
                    modelId = "ui-model",
                    compressionThreshold = 0.8f,
                    createdAt = 100L,
                    updatedAt = 200L,
                ),
            )
            container.repository.appendMessage(
                Message(
                    sessionId = "ui-session",
                    role = MessageRole.USER,
                    content = "你好，AI",
                    attachments = listOf(
                        Attachment("attached.png", imgFile.absolutePath, "image/png", AttachmentKind.IMAGE),
                    ),
                    createdAt = 1000L,
                ),
            )
            val assistantId = container.repository.appendMessage(
                Message(
                    sessionId = "ui-session",
                    role = MessageRole.ASSISTANT,
                    content = "### 标题\n\n- 列表一\n- 列表二\n\n| 列A | 列B |\n|---|---|\n| 1 | 这是一段比较长的说明文字，用于验证同一行单元格高度一致并且边框不会错位，同时检查表格列宽自动分配是否合理。这是一段比较长的说明文字，用于验证同一行单元格高度一致并且边框不会错位，同时检查表格列宽自动分配是否合理。这是一段比较长的说明文字，用于验证同一行单元格高度一致并且边框不会错位，同时检查表格列宽自动分配是否合理。 |\n\n```kotlin\nval x = 42\n```\n\n[链接](https://example.com)",
                    reasoning = "这是思考过程内容",
                    toolCalls = listOf(ToolCall("call_ui_1", "execute_command", "{\"command\":\"pwd\"}")),
                    status = com.wmobile.agent.domain.MessageStatus.COMPLETE,
                    createdAt = 1001L,
                ),
            )
            container.repository.appendMessage(
                Message(
                    sessionId = "ui-session",
                    role = MessageRole.TOOL,
                    content = "退出码：0\n输出：\n/ui-workspace",
                    toolCallId = "call_ui_1",
                    toolName = "execute_command",
                    toolArguments = "{\"command\":\"pwd\"}",
                    status = com.wmobile.agent.domain.MessageStatus.COMPLETE,
                    createdAt = 1002L,
                ),
            )
            container.repository.appendMessage(
                Message(
                    sessionId = "ui-session",
                    role = MessageRole.SUMMARY,
                    content = "摘要内容",
                    status = com.wmobile.agent.domain.MessageStatus.COMPLETE,
                    createdAt = 1003L,
                ),
            )
            container.repository.appendMessage(
                Message(
                    sessionId = "ui-session",
                    role = MessageRole.SYSTEM,
                    content = "请求模型失败：示例错误",
                    status = com.wmobile.agent.domain.MessageStatus.ERROR,
                    createdAt = 1004L,
                ),
            )
            check(assistantId > 0)
            container.settingsStore.setLastSelectedWorkspaceId("ui-ws")
        }
        val state = AppState(container)
        try {
            setContent { AgentDesktopApp(state) }
            waitUntil("initial data loaded", 8_000) {
                state.sessions.value.any { it.id == "ui-session" } &&
                    state.workspaces.value.any { it.id == "ui-ws" } &&
                    state.models.value.any { it.id == "ui-model" }
            }
            waitForIdle()
            // 打开会话并渲染各种消息与 Markdown
            onAllNodesWithText("UI 测试会话").onFirst().performClick()
            waitUntil("messages visible", 8_000) {
                state.messages.value.size == 5
            }
            waitForIdle()
            onNodeWithText("你好，AI").assertIsDisplayed()
            onAllNodesWithText("思考过程", substring = true).onFirst().assertIsDisplayed()
            onAllNodesWithText("工具调用").onFirst().assertIsDisplayed()
            onNodeWithText("列A").assertIsDisplayed()
            val cell00 = onNodeWithTag("md-table-cell-0-0").fetchSemanticsNode()
            val cell01 = onNodeWithTag("md-table-cell-0-1").fetchSemanticsNode()
            val cell10 = onNodeWithTag("md-table-cell-1-0").fetchSemanticsNode()
            val cell11 = onNodeWithTag("md-table-cell-1-1").fetchSemanticsNode()
            assertEquals("同一行单元格高度应一致", cell00.size.height, cell01.size.height)
            assertEquals("同一行单元格高度应一致", cell10.size.height, cell11.size.height)
            assertTrue("长文本行应比单行行更高", cell10.size.height > cell00.size.height)
            assertTrue("列宽应按内容权重分配", cell01.size.width > cell00.size.width)
            onNodeWithText("请求模型失败：示例错误").assertIsDisplayed()

            // 工作区文件浏览
            onNodeWithText("工作区").performClick()
            waitUntil("workspace files loaded", 8_000) {
                state.workspaceBrowser.value.items.any { it.name == "README.md" } &&
                    state.selectedWorkspaceId.value == "ui-ws"
            }
            waitForIdle()
            onAllNodesWithText("README.md").onFirst().assertIsDisplayed()
            onAllNodesWithText("页面.html").onFirst().assertIsDisplayed()
            onAllNodesWithText("UI 工作区").onFirst().assertIsDisplayed()

            // 设置：供应商与模型
            onNodeWithText("设置").performClick()
            waitForIdle()
            onAllNodesWithText("UI Provider").onFirst().assertIsDisplayed()
            onAllNodesWithText("UI Model").onFirst().assertIsDisplayed()
            onAllNodesWithText("默认模型").onFirst().assertIsDisplayed()
            onNodeWithText("新建供应商").performClick()
            waitForIdle()
            onNodeWithText("API 协议").assertIsDisplayed()
            onNodeWithText("取消").performClick()
            waitForIdle()
            // 网页与浏览器标签可渲染
            onNodeWithText("网页与浏览器").performClick()
            waitForIdle()
            onAllNodesWithText("网页搜索（web_search）").onFirst().assertIsDisplayed()
            onAllNodesWithText("无头浏览器（Playwright Chromium）").onFirst().assertIsDisplayed()
        } finally {
            container.shutdownBlocking()
        }
    }
}
