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
import com.wmobile.agent.ui.AgentDesktopApp
import com.wmobile.agent.ui.AppState
import com.wmobile.agent.ui.FileDialogs
import com.wmobile.agent.ui.MainScreen
import java.awt.Dimension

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
