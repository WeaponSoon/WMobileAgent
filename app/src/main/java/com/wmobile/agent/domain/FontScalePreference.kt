package com.wmobile.agent.domain

enum class FontScalePreference(val id: Int, val label: String, val scale: Float) {
    SYSTEM(0, "跟随系统", 1.0f),
    SMALL(1, "小 · 85%", 0.85f),
    NORMAL(2, "标准 · 100%", 1.0f),
    LARGE(3, "大 · 115%", 1.15f),
    EXTRA_LARGE(4, "特大 · 130%", 1.3f);

    companion object {
        fun fromId(id: Int): FontScalePreference = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}
