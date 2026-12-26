package com.wmobile.agent.domain

import kotlinx.serialization.Serializable

@Serializable
data class SubagentPreset(
    val id: String,
    val name: String,
    val description: String = "",
    val modelId: String? = null,
    val reasoningLevel: String? = null,
    val systemPrompt: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

object SubagentPresetRules {
    const val DEFAULT_ID = "default"
    const val DEFAULT_NAME = "Default"
    const val MAX_NAME_LENGTH = 60
    const val MAX_DESCRIPTION_LENGTH = 500
    const val MAX_SYSTEM_PROMPT_LENGTH = 32_000

    fun defaultPreset(now: Long = System.currentTimeMillis()): SubagentPreset = SubagentPreset(
        id = DEFAULT_ID,
        name = DEFAULT_NAME,
        description = "",
        modelId = null,
        reasoningLevel = null,
        systemPrompt = "",
        createdAt = now,
        updatedAt = now,
    )

    fun normalize(preset: SubagentPreset, now: Long = System.currentTimeMillis()): SubagentPreset {
        val name = if (preset.id == DEFAULT_ID) DEFAULT_NAME else preset.name.trim()
        return preset.copy(
            name = name,
            description = preset.description.trim(),
            modelId = preset.modelId?.trim()?.takeIf { it.isNotEmpty() },
            reasoningLevel = preset.reasoningLevel?.trim()?.takeIf { it.isNotEmpty() },
            systemPrompt = preset.systemPrompt.trim(),
            createdAt = if (preset.createdAt <= 0L) now else preset.createdAt,
            updatedAt = now,
        )
    }

    fun validate(preset: SubagentPreset, existing: List<SubagentPreset>): String? {
        val normalized = normalize(preset)
        if (normalized.id.isBlank()) return "Subagent 预设 ID 不能为空"
        val isDefault = normalized.id == DEFAULT_ID
        if (!isDefault) {
            if (normalized.name.isEmpty()) return "预设名称不能为空"
            if (normalized.name.length > MAX_NAME_LENGTH) {
                return "预设名称不能超过 $MAX_NAME_LENGTH 个字符"
            }
            if (normalized.name.equals(DEFAULT_NAME, ignoreCase = true)) {
                return "预设名称“Default”为内置保留名称"
            }
        }
        if (normalized.description.length > MAX_DESCRIPTION_LENGTH) {
            return "预设描述不能超过 $MAX_DESCRIPTION_LENGTH 个字符"
        }
        if (normalized.systemPrompt.length > MAX_SYSTEM_PROMPT_LENGTH) {
            return "系统提示词不能超过 $MAX_SYSTEM_PROMPT_LENGTH 个字符"
        }
        val duplicate = existing.firstOrNull { other ->
            other.id != normalized.id &&
                other.name.trim().equals(normalized.name, ignoreCase = true)
        }
        if (duplicate != null) return "已存在同名预设：${normalized.name}"
        return null
    }
}
