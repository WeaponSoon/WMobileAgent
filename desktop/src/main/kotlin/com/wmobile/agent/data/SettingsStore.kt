package com.wmobile.agent.data

import com.wmobile.agent.domain.FontScalePreference
import com.wmobile.agent.domain.ToolStepLimit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class ThemePreference(val id: Int, val label: String) {
    SYSTEM(0, "跟随系统"),
    LIGHT(1, "浅色"),
    DARK(2, "深色");

    companion object {
        fun fromId(id: Int): ThemePreference = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

@Serializable
data class AppSettings(
    val defaultModelId: String? = null,
    val fontScaleId: Int = FontScalePreference.NORMAL.id,
    val themeId: Int = ThemePreference.SYSTEM.id,
    val maxToolSteps: Int = ToolStepLimit.DEFAULT,
    val closeToTray: Boolean = true,
    val notifyBackgroundTasks: Boolean = true,
    val customInstructions: String = "",
    val headlessViewportWidth: Int = 1280,
    val headlessViewportHeight: Int = 800,
    val headlessDeviceScaleFactor: Double = 1.0,
    val lastSelectedSessionId: String? = null,
    val lastSelectedWorkspaceId: String? = null,
) {
    val fontScale: FontScalePreference get() = FontScalePreference.fromId(fontScaleId)
    val theme: ThemePreference get() = ThemePreference.fromId(themeId)
}

class SettingsStore(
    private val paths: AppPaths,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val lock = Any()
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun load(): AppSettings {
        val raw = AtomicFiles.readTextOrNull(paths.settingsFile) ?: return AppSettings()
        val loaded = runCatching { json.decodeFromString<AppSettings>(raw) }
            .getOrElse { AppSettings() }
        return loaded.copy(
            maxToolSteps = ToolStepLimit.clamp(loaded.maxToolStepsOrDefault()),
            headlessViewportWidth = loaded.headlessViewportWidth.coerceIn(320, 7680),
            headlessViewportHeight = loaded.headlessViewportHeight.coerceIn(240, 7680),
            headlessDeviceScaleFactor = loaded.headlessDeviceScaleFactor.coerceIn(0.5, 4.0),
        )
    }

    private fun AppSettings.maxToolStepsOrDefault(): Int =
        if (maxToolSteps in ToolStepLimit.MIN..ToolStepLimit.MAX) maxToolSteps else ToolStepLimit.DEFAULT

    private fun update(transform: (AppSettings) -> AppSettings) {
        synchronized(lock) {
            val updated = transform(_settings.value)
            _settings.value = updated
            AtomicFiles.writeText(paths.settingsFile, json.encodeToString(updated))
        }
    }

    fun setDefaultModelId(modelId: String?) =
        update { it.copy(defaultModelId = modelId?.trim()?.takeIf { v -> v.isNotEmpty() }) }

    fun setFontScale(preference: FontScalePreference) =
        update { it.copy(fontScaleId = preference.id) }

    fun setTheme(preference: ThemePreference) =
        update { it.copy(themeId = preference.id) }

    fun setMaxToolSteps(steps: Int) {
        require(ToolStepLimit.isValid(steps)) {
            "工具步骤上限必须在 ${ToolStepLimit.MIN}～${ToolStepLimit.MAX} 之间（含边界）"
        }
        update { it.copy(maxToolSteps = steps) }
    }

    fun setCloseToTray(enabled: Boolean) = update { it.copy(closeToTray = enabled) }

    fun setNotifyBackgroundTasks(enabled: Boolean) =
        update { it.copy(notifyBackgroundTasks = enabled) }

    fun setCustomInstructions(text: String) =
        update { it.copy(customInstructions = text.take(20_000)) }

    fun setHeadlessViewport(width: Int, height: Int, deviceScaleFactor: Double) {
        update {
            it.copy(
                headlessViewportWidth = width.coerceIn(320, 7680),
                headlessViewportHeight = height.coerceIn(240, 7680),
                headlessDeviceScaleFactor = deviceScaleFactor.coerceIn(0.5, 4.0),
            )
        }
    }

    fun setLastSelectedSessionId(sessionId: String?) =
        update { it.copy(lastSelectedSessionId = sessionId) }

    fun setLastSelectedWorkspaceId(workspaceId: String?) =
        update { it.copy(lastSelectedWorkspaceId = workspaceId) }

    internal fun reload() {
        synchronized(lock) { _settings.value = load() }
    }
}
