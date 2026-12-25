package com.wmobile.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import com.wmobile.agent.browser.PlaywrightBrowserEngine
import com.wmobile.agent.browser.WebRenderMode
import com.wmobile.agent.browser.WebRenderRequest
import com.wmobile.agent.browser.WebRenderResult
import com.wmobile.agent.domain.validateRemoteDeviceId
import com.wmobile.agent.domain.validateRemoteRelayUrl
import com.wmobile.agent.remote.RemoteE2E
import com.wmobile.agent.remote.RemoteHostClient
import com.wmobile.agent.ui.AgentDesktopApp
import com.wmobile.agent.ui.AppState
import com.wmobile.agent.ui.FileDialogs
import com.wmobile.agent.ui.MainScreen
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Frame
import java.awt.desktop.AppReopenedEvent
import java.awt.desktop.AppReopenedListener
import java.nio.file.Files
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    System.setProperty("apple.awt.application.name", "WMobileAgent")
    val dataDirIndex = args.indexOf("--data-dir")
    if (dataDirIndex >= 0 && dataDirIndex + 1 < args.size) {
        val dir = args[dataDirIndex + 1].takeIf { it.isNotBlank() }
        if (dir != null) System.setProperty("wmobile.data.dir", dir)
    } else {
        args.firstOrNull { it.startsWith("--data-dir=") }?.substringAfter("=")?.takeIf { it.isNotBlank() }?.let {
            System.setProperty("wmobile.data.dir", it)
        }
    }

    if (args.contains("--browser-self-test")) {
        runBrowserSelfTest()
        return
    }

    if (args.contains("--remote-host")) {
        runRemoteHostCli(args.toList())
        return
    }

    application {
        val container = remember { AppContainer() }
        val state = remember { AppState(container) }
        val settings by state.settings.collectAsState()
        val appIcon = painterResource("icon.png")
        val windowState = rememberWindowState(
            size = DpSize(1360.dp, 860.dp),
            position = WindowPosition.Aligned(Alignment.Center),
        )
        val trayState = rememberTrayState()
        var composeWindow by remember { mutableStateOf<androidx.compose.ui.awt.ComposeWindow?>(null) }

        DisposableEffect(Unit) {
            val hook = Thread({ runCatching { container.shutdownBlocking() } }, "wmobile-shutdown-hook")
            runCatching { Runtime.getRuntime().addShutdownHook(hook) }
            onDispose { runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
        }

        val showWindow: () -> Unit = {
            composeWindow?.let { window ->
                runCatching {
                    val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null
                    if (desktop != null && desktop.isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) {
                        desktop.requestForeground(true)
                    }
                }
                runCatching {
                    if (window.extendedState and Frame.ICONIFIED != 0) {
                        window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
                    }
                    window.isVisible = true
                    window.toFront()
                    window.requestFocus()
                }
            }
        }
        val quitApp: () -> Unit = {
            runCatching { state.shutdown() }
            exitApplication()
        }

        // 点击程序坞图标 / 重新打开应用时（窗口已隐藏或已经关闭）恢复主窗口
        DisposableEffect(Unit) {
            val desktop = runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null }.getOrNull()
            val listener = AppReopenedListener { _: AppReopenedEvent -> showWindow() }
            val registered = desktop != null &&
                runCatching { desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED) }.getOrDefault(false) &&
                runCatching { desktop.addAppEventListener(listener) }.isSuccess
            onDispose {
                if (registered) runCatching { desktop?.removeAppEventListener(listener) }
            }
        }

        Tray(
            icon = appIcon,
            state = trayState,
            tooltip = "WMobileAgent",
            onAction = {
                if (composeWindow?.isVisible == true) {
                    composeWindow?.isVisible = false
                } else {
                    showWindow()
                }
            },
            menu = {
                Item("显示主窗口", onClick = showWindow)
                Item("新建会话", onClick = {
                    showWindow()
                    state.requestCreateSessionDialog()
                })
                Separator()
                Item("设置…", onClick = {
                    showWindow()
                    state.openScreen(MainScreen.SETTINGS)
                })
                Separator()
                Item("退出 WMobileAgent", onClick = quitApp)
            },
        )

        Window(
            onCloseRequest = {
                if (settings.closeToTray) {
                    composeWindow?.isVisible = false
                } else {
                    quitApp()
                }
            },
            state = windowState,
            title = "WMobileAgent",
            icon = appIcon,
        ) {
            SideEffect {
                composeWindow = window
                runCatching { window.minimumSize = Dimension(1120, 720) }
            }
            LaunchedEffect(Unit) {
                state.refreshBrowserStatus()
            }
            MenuBar {
                Menu("文件", mnemonic = 'F') {
                    Item(
                        "新建会话",
                        shortcut = KeyShortcut(Key.N, meta = true),
                        onClick = {
                            showWindow()
                            state.requestCreateSessionDialog()
                        },
                    )
                    Item(
                        "新建工作区",
                        onClick = {
                            showWindow()
                            state.openScreen(MainScreen.WORKSPACES)
                            state.requestCreateWorkspaceDialog()
                        },
                    )
                    Item(
                        "打开工作区文件夹…",
                        onClick = {
                            showWindow()
                            val dir = FileDialogs.chooseDirectory("选择工作区文件夹")
                            if (dir != null) {
                                state.openScreen(MainScreen.WORKSPACES)
                                state.createWorkspace("", dir.absolutePath)
                            }
                        },
                    )
                    Separator()
                    Item(
                        "设置…",
                        shortcut = KeyShortcut(Key.Comma, meta = true),
                        onClick = {
                            showWindow()
                            state.openScreen(MainScreen.SETTINGS)
                        },
                    )
                    Separator()
                    Item(
                        "退出 WMobileAgent",
                        shortcut = KeyShortcut(Key.Q, meta = true),
                        onClick = quitApp,
                    )
                }
                Menu("视图", mnemonic = 'V') {
                    Item("会话", onClick = { showWindow(); state.openSessionsHome() })
                    Item("工作区", onClick = { showWindow(); state.openScreen(MainScreen.WORKSPACES) })
                    Item("H5 调试", onClick = { showWindow(); state.openScreen(MainScreen.WEB_DEBUG) })
                    Item("后台任务", onClick = { showWindow(); state.openScreen(MainScreen.TASKS) })
                    Item("设置", onClick = { showWindow(); state.openScreen(MainScreen.SETTINGS) })
                }
                Menu("帮助", mnemonic = 'H') {
                    Item("关于 WMobileAgent", onClick = {
                        showWindow()
                        state.requestAboutDialog()
                    })
                }
            }
            Box {
                AgentDesktopApp(state)
            }
        }
    }
}

/**
 * 无界面远程宿主模式：使用与桌面端相同的数据目录运行 Agent，主动外连中继服务器，
 * 供手机通过中继操作。日志输出到标准输出，Ctrl+C 退出。
 * 用法：WMobileAgent --remote-host --relay-url http://127.0.0.1:8787 --remote-token <token> --device-id pc
 */
private fun runRemoteHostCli(args: List<String>) {
    fun option(name: String): String? =
        args.firstOrNull { it.startsWith("$name=") }?.substringAfter("=")
            ?: args.indexOf(name).takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }

    val relayUrl = (option("--relay-url") ?: System.getenv("WMOBILE_RELAY_URL") ?: "").trim()
    val token = (option("--remote-token") ?: System.getenv("WMOBILE_RELAY_TOKEN") ?: "").trim()
    val e2eKey = RemoteE2E.normalizeKey(option("--remote-e2e-key") ?: System.getenv("WMOBILE_REMOTE_E2E_KEY") ?: "")
    val deviceId = (option("--device-id") ?: System.getenv("WMOBILE_DEVICE_ID") ?: "pc").trim().ifEmpty { "pc" }
    val urlError = validateRemoteRelayUrl(relayUrl)
    if (urlError != null) {
        System.err.println("remote.host 参数错误：$urlError")
        exitProcess(2)
    }
    validateRemoteDeviceId(deviceId)?.let { error ->
        System.err.println("remote.host 参数错误：$error")
        exitProcess(2)
    }
    if (token.isEmpty()) {
        System.err.println("remote.host 参数错误：请通过 --remote-token 或 WMOBILE_RELAY_TOKEN 提供访问令牌")
        exitProcess(2)
    }
    if (e2eKey.isEmpty()) {
        System.err.println("remote.host 参数错误：请通过 --remote-e2e-key 或 WMOBILE_REMOTE_E2E_KEY 提供端到端密钥")
        exitProcess(2)
    }
    RemoteE2E.validateKey(e2eKey)?.let { error ->
        System.err.println("remote.host 参数错误：$error")
        exitProcess(2)
    }

    val container = AppContainer()
    runBlocking { runCatching { container.repository.ensureDefaults() } }
    val client = RemoteHostClient(
        relayUrl = relayUrl,
        token = token,
        deviceId = deviceId,
        e2eKey = e2eKey,
        e2eStateStore = container.remoteE2EStateStore,
        repository = container.repository,
        sessionManager = container.sessionManager,
        scope = container.scope,
        defaultModelIdProvider = { container.settingsStore.settings.value.defaultModelId },
        deviceName = "WMobileAgent Desktop",
    )
    val hook = Thread({
        runCatching { client.stop() }
        runCatching { container.shutdownBlocking() }
    }, "wmobile-remote-host-shutdown")
    runCatching { Runtime.getRuntime().addShutdownHook(hook) }
    println("remote.host starting relay=$relayUrl device=$deviceId")
    println("remote.web phone-url=$relayUrl/")
    client.start()
    runBlocking {
        client.status.collect { status ->
            println("remote.host phase=${status.phase}${status.message?.let { " message=$it" } ?: ""}")
        }
    }
}

/**
 * 无界面自检：用于打包后排查无头浏览器/Playwright 驱动是否正常。
 * 用法：WMobileAgent --browser-self-test
 */
private fun runBrowserSelfTest() {
    val code = runBlocking {
        val engine = PlaywrightBrowserEngine()
        try {
            val status = engine.status()
            println("browser.status available=${status.available} version=${status.version} path=${status.executablePath} message=${status.message}")
            val dir = Files.createTempDirectory("wmobile-selftest")
            val file = dir.resolve("index.html")
            Files.writeString(file, "<!doctype html><html><body><h1 id=\"ok\">selftest</h1><script>document.getElementById('ok').textContent='selftest-ok-'+ (6*7)</script></body></html>")
            val result = engine.render(
                WebRenderRequest(
                    url = file.toUri().toString(),
                    mode = WebRenderMode.TEXT,
                    waitMillis = 50,
                    allowedFileRoot = dir.toString(),
                    timeoutMillis = 20_000,
                ),
            )
            when (result) {
                is WebRenderResult.Content -> {
                    println("browser.render ok: ${result.text.trim()}")
                    runCatching { Files.deleteIfExists(file); Files.deleteIfExists(dir) }
                    if (result.text.contains("selftest-ok-42")) 0 else 2
                }
                is WebRenderResult.Screenshot -> {
                    println("browser.render unexpected screenshot")
                    2
                }
                is WebRenderResult.Failure -> {
                    println("browser.render failed: ${result.message}")
                    1
                }
            }
        } catch (t: Throwable) {
            println("browser.selftest error: ${t.javaClass.name}: ${t.message}")
            1
        } finally {
            runCatching { engine.shutdown() }
        }
    }
    exitProcess(code)
}
