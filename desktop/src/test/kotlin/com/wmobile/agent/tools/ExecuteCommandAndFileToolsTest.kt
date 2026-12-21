package com.wmobile.agent.tools

import com.wmobile.agent.command.BackgroundTaskCompletion
import com.wmobile.agent.command.BackgroundTaskStatus
import com.wmobile.agent.command.CommandTaskManager
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

class ExecuteCommandAndFileToolsTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private lateinit var paths: AppPaths
    private lateinit var taskManager: CommandTaskManager
    private lateinit var workspaceDir: File
    private lateinit var workspace: Workspace
    private lateinit var context: ToolContext
    private lateinit var commandTool: ExecuteCommandTool

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        paths = AppPaths(temp.newFolder("data").toPath())
        taskManager = CommandTaskManager(scope)
        workspaceDir = temp.newFolder("workspace")
        workspace = Workspace("w1", "测试工作区", workspaceDir.canonicalPath, createdAt = 1L)
        context = ToolContext(workspace, "session-1", paths)
        commandTool = ExecuteCommandTool(taskManager)
    }

    @After
    fun tearDown() {
        taskManager.shutdown()
        scope.cancel()
    }

    private fun obj(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject(build)

    private suspend fun runTool(tool: AgentTool, args: JsonObject): ToolResult = tool.execute(args, context)

    @Test(timeout = 20_000)
    fun definitionsUseSingleCommandToolWithoutPythonOrGitWrappers() {
        val searchService = object : com.wmobile.agent.network.WebSearchService {
            override suspend fun search(
                baseUrl: String,
                apiKey: String,
                query: String,
                count: Int,
                includeContent: Boolean,
                timeoutSeconds: Int,
            ) = com.wmobile.agent.network.WebSearchCallResult.Failure("unused")
        }
        val fetchService = object : com.wmobile.agent.network.WebFetchService {
            override suspend fun fetch(baseUrl: String, apiKey: String, url: String, timeoutSeconds: Int) =
                com.wmobile.agent.network.WebFetchCallResult.Failure("unused")
        }
        val renderEngine = object : com.wmobile.agent.browser.WebRenderEngine {
            override suspend fun render(request: com.wmobile.agent.browser.WebRenderRequest) =
                com.wmobile.agent.browser.WebRenderResult.Failure("unused")
        }
        val automation = object : com.wmobile.agent.browser.BrowserAutomation {
            override suspend fun execute(request: com.wmobile.agent.browser.BrowserActionRequest) =
                com.wmobile.agent.browser.BrowserActionOutcome.Failure("unused")
            override suspend fun closeSession(sessionId: String) = Unit
            override suspend fun shutdown() = Unit
        }
        val cipher = com.wmobile.agent.data.AesGcmSecretCipher(com.wmobile.agent.data.LocalKeyFileProvider(paths.masterKeyFile))
        val searchStore = com.wmobile.agent.data.JsonWebSearchConfigStore(paths, cipher)
        val fetchStore = com.wmobile.agent.data.JsonWebFetchConfigStore(paths, cipher)
        val names = defaultAgentTools(taskManager, searchStore, searchService, renderEngine, automation, fetchStore, fetchService)
            .map { it.definition.name }
        assertTrue(names.contains("execute_command"))
        assertFalse(names.contains("python_exec"))
        assertFalse(names.contains("git"))
        assertTrue(names.containsAll(listOf("read_text", "write_text", "append_text", "replace_text", "delete_file", "list_files", "read_image")))
        assertTrue(names.containsAll(listOf("background_task_wait", "background_task_output", "background_task_kill")))
        assertTrue(names.containsAll(listOf("web_provider_status", "web_search", "web_fetch", "browser")))
        assertEquals(names.size, names.toSet().size)
        assertEquals(15, names.size)
    }

    @Test(timeout = 20_000)
    fun runsPythonGitShellStdinCwdAndReportsExitCodes() = runBlocking {
        val python = runTool(commandTool, obj { put("command", "python3 -c \"print('py', 6 * 7)\"") })
        assertFalse(python.content, python.isError)
        assertTrue(python.content, python.content.contains("退出码：0"))
        assertTrue(python.content, python.content.contains("py 42"))

        val git = runTool(commandTool, obj {
            put(
                "command",
                "git init -q . && printf 'hello\\n' > hello.txt && " +
                    "git -c user.name=Test -c user.email=test@example.com add hello.txt && " +
                    "git -c user.name=Test -c user.email=test@example.com commit -q -m init && " +
                    "git log --oneline -1",
            )
        })
        assertFalse(git.content, git.isError)
        assertTrue(git.content, git.content.contains("init"))
        assertTrue(File(workspaceDir, ".git").isDirectory)

        val sub = File(workspaceDir, "sub dir").apply { mkdirs() }
        val pwd = runTool(commandTool, obj {
            put("command", "pwd -P")
            put("cwd", "sub dir")
        })
        assertFalse(pwd.isError)
        assertTrue(pwd.content, pwd.content.contains(sub.canonicalPath))

        val outsideDir = temp.newFolder("outside-cwd")
        val outsidePwd = runTool(commandTool, obj {
            put("command", "pwd -P")
            put("cwd", outsideDir.absolutePath)
        })
        assertFalse(outsidePwd.isError)
        assertTrue(outsidePwd.content, outsidePwd.content.contains(outsideDir.canonicalPath))

        val stdin = runTool(commandTool, obj {
            put("command", "cat")
            put("stdin", "来自标准输入\n")
        })
        assertFalse(stdin.isError)
        assertTrue(stdin.content, stdin.content.contains("来自标准输入"))

        val failed = runTool(commandTool, obj { put("command", "echo oops >&2; exit 3") })
        assertTrue(failed.isError)
        assertTrue(failed.content, failed.content.contains("退出码：3"))
        assertTrue(failed.content, failed.content.contains("oops"))
    }

    @Test(timeout = 25_000)
    fun timeoutTerminatesAndBackgroundWaitKillWork() = runBlocking {
        val started = System.currentTimeMillis()
        val timedOut = runTool(commandTool, obj {
            put("command", "sleep 5")
            put("timeoutSeconds", 1)
        })
        val elapsed = System.currentTimeMillis() - started
        assertTrue(timedOut.isError)
        assertTrue(timedOut.content, timedOut.content.contains("执行超时"))
        assertTrue("elapsed=$elapsed", elapsed < 4_500)

        val completionRef = AtomicReference<BackgroundTaskCompletion>()
        val latch = CountDownLatch(1)
        taskManager.onBackgroundTaskFinished = {
            completionRef.set(it)
            latch.countDown()
        }
        val startedBg = runTool(commandTool, obj {
            put("command", "echo start; sleep 0.3; echo done")
            put("background", true)
        })
        assertFalse(startedBg.content, startedBg.isError)
        val taskId = Regex("后台任务ID：(bg-[a-f0-9]+)").find(startedBg.content)?.groupValues?.get(1)
        assertNotNull(startedBg.content, taskId)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val completion = completionRef.get()
        assertNotNull(completion)
        assertEquals(BackgroundTaskStatus.COMPLETED, completion.info.status)
        assertEquals(0, completion.info.exitCode)
        assertTrue(completion.output, completion.output.contains("start"))
        assertTrue(completion.output, completion.output.contains("done"))

        val output = runTool(BackgroundTaskOutputTool(taskManager), obj { put("taskId", taskId!!) })
        assertFalse(output.isError)
        assertTrue(output.content, output.content.contains("已完成"))
        assertTrue(output.content, output.content.contains("done"))
        val wait = runTool(BackgroundTaskWaitTool(taskManager), obj {
            put("taskId", taskId)
            put("timeoutMs", 2000)
        })
        assertFalse(wait.isError)
        assertTrue(wait.content, wait.content.contains("退出码：0"))

        val killBg = runTool(commandTool, obj {
            put("command", "sleep 10")
            put("background", true)
        })
        val killId = Regex("后台任务ID：(bg-[a-f0-9]+)").find(killBg.content)?.groupValues?.get(1)
        assertNotNull(killBg.content, killId)
        val killed = runTool(BackgroundTaskKillTool(taskManager), obj { put("taskId", killId!!) })
        assertFalse(killed.isError)
        val result = taskManager.waitForTask(killId!!, 5000, 20_000)
        assertNotNull(result)
        assertEquals(BackgroundTaskStatus.KILLED, result!!.info.status)
    }

    @Test(timeout = 25_000)
    fun timeoutCanTransferToBackground() = runBlocking {
        val outcome = runTool(commandTool, obj {
            put(
                "command",
                "python3 -u -c \"import time; print('start', flush=True); time.sleep(1.3); print('end', flush=True)\"",
            )
            put("timeoutSeconds", 1)
            put("onTimeout", "background")
        })
        assertFalse(outcome.content, outcome.isError)
        assertTrue(outcome.content, outcome.content.contains("转入后台执行"))
        val taskId = Regex("后台任务ID：(bg-[a-f0-9]+)").find(outcome.content)?.groupValues?.get(1)
        assertNotNull(outcome.content, taskId)
        val result = taskManager.waitForTask(taskId!!, 6000, 50_000)
        assertNotNull(result)
        assertTrue(result!!.finished)
        assertEquals(BackgroundTaskStatus.COMPLETED, result.info.status)
        assertEquals(0, result.info.exitCode)
        assertTrue(result.output, result.output.contains("start"))
        assertTrue(result.output, result.output.contains("end"))
    }

    @Test(timeout = 20_000)
    fun workspaceFileToolsEnforceBoundariesAndWorkWithUnicode() = runBlocking {
        val write = runTool(WriteTextTool(), obj {
            put("path", "中文目录/笔记.md")
            put("content", "第一行\n")
        })
        assertFalse(write.content, write.isError)
        assertTrue(File(workspaceDir, "中文目录/笔记.md").isFile)

        val append = runTool(AppendTextTool(), obj {
            put("path", "中文目录/笔记.md")
            put("content", "旧文本\n")
        })
        assertFalse(append.content, append.isError)
        val replace = runTool(ReplaceTextTool(), obj {
            put("path", "中文目录/笔记.md")
            put("old", "旧文本")
            put("new", "新文本")
        })
        assertFalse(replace.content, replace.isError)
        assertTrue(replace.content, replace.content.contains("替换 1 处"))

        val read = runTool(ReadTextTool(), obj { put("path", "中文目录/笔记.md") })
        assertEquals("第一行\n新文本\n", read.content)

        val absRead = runTool(ReadTextTool(), obj {
            put("path", File(workspaceDir, "中文目录/笔记.md").absolutePath)
        })
        assertFalse(absRead.isError)
        assertEquals(read.content, absRead.content)

        val list = runTool(ListFilesTool(), obj { put("recursive", true) })
        assertFalse(list.content, list.isError)
        assertTrue(list.content, list.content.contains("中文目录/"))
        assertTrue(list.content, list.content.contains("中文目录/笔记.md"))

        val png = File(workspaceDir, "图片.png")
        val image = BufferedImage(32, 24, BufferedImage.TYPE_INT_ARGB)
        ImageIO.write(image, "png", png)
        val readImage = runTool(ReadImageTool(), obj { put("path", "图片.png") })
        assertFalse(readImage.content, readImage.isError)
        assertTrue(readImage.content, readImage.content.contains("32 x 24"))
        assertEquals(1, readImage.attachments.size)
        assertEquals(AttachmentKind.IMAGE, readImage.attachments.single().kind)
        assertEquals("image/png", readImage.attachments.single().mimeType)
        assertEquals(png.canonicalPath, readImage.attachments.single().path)

        val outside = File(temp.root, "outside-secret.txt").apply { writeText("SECRET") }
        for (path in listOf("../outside-secret.txt", outside.absolutePath, "中文目录/../../outside-secret.txt")) {
            val blocked = runTool(ReadTextTool(), obj { put("path", path) })
            assertTrue("$path should be blocked", blocked.isError)
            assertFalse(blocked.content.contains("SECRET"))
        }
        val blockedWrite = runTool(WriteTextTool(), obj {
            put("path", "../escaped.txt")
            put("content", "x")
        })
        assertTrue(blockedWrite.isError)
        assertFalse(File(temp.root, "escaped.txt").exists())

        val deleteDir = runTool(DeleteFileTool(), obj { put("path", "中文目录") })
        assertTrue(deleteDir.isError)
        val deleteFile = runTool(DeleteFileTool(), obj { put("path", "中文目录/笔记.md") })
        assertFalse(deleteFile.isError)
        assertFalse(File(workspaceDir, "中文目录/笔记.md").exists())
    }
}
