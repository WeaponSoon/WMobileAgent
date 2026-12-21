package com.wmobile.agent.domain

object ProviderTemplates {
    const val SESSION_ID_PLACEHOLDER = "{{session_id}}"

    val defaults = listOf(
        ProviderConfig(
            id = "deepseek",
            name = "DeepSeek",
            protocol = ApiProtocol.OPENAI,
            baseUrl = "https://api.deepseek.com/v1",
            modelsUrl = "https://api.deepseek.com/v1/models",
        ),
        ProviderConfig(
            id = "opencode-go",
            name = "OpenCode Go",
            protocol = ApiProtocol.OPENAI,
            baseUrl = "https://opencode.ai/inference/go/openai/v1",
            modelsUrl = "https://opencode.ai/inference/go/v1/models",
            headers = mapOf("x-opencode-session" to SESSION_ID_PLACEHOLDER),
            userAgent = "WMobileAgent/1.0",
        ),
        ProviderConfig(
            id = "opencode-zen",
            name = "OpenCode Zen",
            protocol = ApiProtocol.OPENAI,
            baseUrl = "https://opencode.ai/inference/openai/v1",
            modelsUrl = "https://opencode.ai/inference/v1/models",
            headers = mapOf("x-opencode-session" to SESSION_ID_PLACEHOLDER),
            userAgent = "WMobileAgent/1.0",
        ),
    )
}
