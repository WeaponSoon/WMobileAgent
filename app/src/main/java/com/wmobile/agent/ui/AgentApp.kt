package com.wmobile.agent.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.domain.FontScalePreference

@Composable
fun AgentApp(viewModel: AgentViewModel) {
    val colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    val fontScalePreference by viewModel.fontScalePreference.collectAsStateWithLifecycle()
    val scale = if (fontScalePreference == FontScalePreference.SYSTEM) 1.0f else fontScalePreference.scale
    val typography = remember(scale) { Typography().scaled(scale) }
    MaterialTheme(colorScheme = colorScheme, typography = typography) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            AgentAppContent(viewModel)
        }
    }
}

private fun Typography.scaled(scale: Float): Typography = copy(
    displayLarge = displayLarge.scaled(scale),
    displayMedium = displayMedium.scaled(scale),
    displaySmall = displaySmall.scaled(scale),
    headlineLarge = headlineLarge.scaled(scale),
    headlineMedium = headlineMedium.scaled(scale),
    headlineSmall = headlineSmall.scaled(scale),
    titleLarge = titleLarge.scaled(scale),
    titleMedium = titleMedium.scaled(scale),
    titleSmall = titleSmall.scaled(scale),
    bodyLarge = bodyLarge.scaled(scale),
    bodyMedium = bodyMedium.scaled(scale),
    bodySmall = bodySmall.scaled(scale),
    labelLarge = labelLarge.scaled(scale),
    labelMedium = labelMedium.scaled(scale),
    labelSmall = labelSmall.scaled(scale),
)

private fun TextStyle.scaled(scale: Float): TextStyle = copy(
    fontSize = fontSize * scale,
    lineHeight = lineHeight * scale,
)

@Composable
private fun AgentAppContent(viewModel: AgentViewModel) {
    val snackbarHostState = remember { SnackbarHostState() }
    val errorDialog by viewModel.errorDialog.collectAsStateWithLifecycle()
    val publicPermissionRequest by viewModel.publicPermissionRequest.collectAsStateWithLifecycle()
    val selectedSessionId by viewModel.selectedSessionId.collectAsStateWithLifecycle()
    val activeSessionIds by viewModel.activeSessionIds.collectAsStateWithLifecycle()
    val titleGenerationSessionIds by viewModel.titleGenerationSessionIds.collectAsStateWithLifecycle()
    val incomingShare by viewModel.incomingShare.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    val intentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.onPublicPermissionResult(null)
    }
    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        viewModel.onPublicPermissionResult(grants.isNotEmpty() && grants.values.all { it })
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(publicPermissionRequest?.id) {
        val request = publicPermissionRequest ?: return@LaunchedEffect
        if (request.intent != null) {
            runCatching { intentLauncher.launch(request.intent) }
                .onFailure { viewModel.onPublicPermissionLaunchFailed(it.message ?: "未知错误") }
        } else if (request.useLegacyPermission) {
            runCatching { legacyPermissionLauncher.launch(viewModel.legacyStoragePermissions()) }
                .onFailure { viewModel.onPublicPermissionLaunchFailed(it.message ?: "未知错误") }
        } else {
            viewModel.onPublicPermissionResult(false)
        }
        viewModel.onPublicPermissionRequestHandled(request.id)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var appResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    appResumed = true
                    viewModel.onAppResumed()
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    appResumed = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val hasRunningTasks = activeSessionIds.isNotEmpty() || titleGenerationSessionIds.isNotEmpty()
    LaunchedEffect(appResumed, hasRunningTasks) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@LaunchedEffect
        if (!appResumed || !hasRunningTasks) return@LaunchedEffect
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return@LaunchedEffect
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) {
            return@LaunchedEffect
        }
        prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
        runCatching {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val errorMessage = errorDialog
    if (errorMessage != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissErrorDialog() },
            title = { Text("提示") },
            text = { Text(errorMessage) },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissErrorDialog() }) {
                    Text("确定")
                }
            },
        )
    }

    val showingShare = incomingShare != null
    BackHandler(enabled = showingShare) {
        viewModel.cancelIncomingShare()
    }
    val inChat = !showingShare && selectedTab == 0 && selectedSessionId != null
    BackHandler(enabled = !showingShare && inChat) {
        viewModel.selectSession(null)
    }
    BackHandler(enabled = !showingShare && !inChat && selectedTab != 0) {
        selectedTab = 0
    }
    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        contentWindowInsets = WindowInsets.systemBars.only(
            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,
        ),
        bottomBar = {
            if (!showingShare && !inChat) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Chat, contentDescription = null) },
                        label = { Text("会话") },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.Folder, contentDescription = null) },
                        label = { Text("工作区") },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        label = { Text("设置") },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (showingShare) {
                ShareReceiveScreen(viewModel = viewModel)
            } else {
                when (selectedTab) {
                    0 -> SessionScreen(viewModel = viewModel)
                    1 -> WorkspaceScreen(viewModel = viewModel)
                    2 -> ProviderScreen(viewModel = viewModel)
                }
            }
        }
    }
}

private const val PREFS_NAME = "agent_prefs"
private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
