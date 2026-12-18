package com.wmobile.agent.domain

object ToolStepLimit {
    const val MIN = 16
    const val MAX = 8192
    const val DEFAULT = 512

    fun isValid(steps: Int): Boolean = steps in MIN..MAX

    fun clamp(steps: Int): Int = steps.coerceIn(MIN, MAX)
}
