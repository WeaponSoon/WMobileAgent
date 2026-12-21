package com.wmobile.agent.network

import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object ReasoningReplayPolicy {
    const val OPENAI_RAW_TYPE = "openai_chat_completions"

    private val supportedOpenAiFields = linkedSetOf(
        "reasoning_details",
        "encrypted_content",
        "thought_signature",
        "thoughtSignature",
    )

    private val kimiK3Regex = Regex("(^|[^a-z0-9])kimi[-_./ ]*k3(?:\\.1)?(?![a-z0-9])")
    private val qwen4Regex = Regex("(^|[^a-z0-9])qwen[-_./ ]*4(?![0-9])")
    private val glm54Regex = Regex("(^|[^a-z0-9])glm[-_./ ]*5[._-]4(?![a-z0-9])")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun shouldReplayReasoningContent(
        provider: ProviderConfig,
        model: ModelConfig,
        toolsPresent: Boolean,
    ): Boolean {
        val remoteId = model.remoteId.trim().lowercase()
        if (kimiK3Regex.containsMatchIn(remoteId)) return true
        if (qwen4Regex.containsMatchIn(remoteId)) return true
        if (glm54Regex.containsMatchIn(remoteId)) return true
        if (isOpenRouter(provider)) return true
        return toolsPresent && (
            provider.id.equals("deepseek", ignoreCase = true) ||
                remoteId.contains("deepseek")
            )
    }

    fun isSupportedOpenAiField(key: String): Boolean = key in supportedOpenAiFields

    private fun isOpenRouter(provider: ProviderConfig): Boolean =
        provider.id.contains("openrouter", ignoreCase = true) ||
            provider.baseUrl.contains("openrouter.ai", ignoreCase = true)

    fun replayableOpenAiFields(
        contentJson: String?,
        provider: ProviderConfig,
        model: ModelConfig,
    ): JsonObject? {
        val trimmed = contentJson?.trim()
        if (trimmed.isNullOrEmpty()) return null
        val root = try {
            json.parseToJsonElement(trimmed) as? JsonObject
        } catch (t: Throwable) {
            null
        } ?: return null
        if (root.str("type") != OPENAI_RAW_TYPE) return null
        if (root.str("providerId") != provider.id) return null
        val sameModel = root.str("model") == model.remoteId
        val fields = root["fields"] as? JsonObject ?: return null
        val filtered = LinkedHashMap<String, JsonElement>()
        fields.forEach { (key, value) ->
            val canReplay = sameModel || (key == "reasoning_details" && isOpenRouter(provider))
            if (canReplay && isSupportedOpenAiField(key) && isMeaningfulRawValue(value)) {
                filtered[key] = value
            }
        }
        return if (filtered.isEmpty()) null else JsonObject(filtered)
    }

    fun encodeOpenAiRawPayload(
        providerId: String,
        model: String,
        fields: JsonObject,
    ): String? {
        val filtered = LinkedHashMap<String, JsonElement>()
        fields.forEach { (key, value) ->
            if (isSupportedOpenAiField(key) && isMeaningfulRawValue(value)) {
                filtered[key] = value
            }
        }
        if (filtered.isEmpty()) return null
        return buildJsonObject {
            put("type", OPENAI_RAW_TYPE)
            put("providerId", providerId)
            put("model", model)
            put("fields", JsonObject(filtered))
        }.toString()
    }

    fun mergeStreamString(existing: String, addition: String): String {
        if (addition.isEmpty()) return existing
        if (existing.isEmpty()) return addition
        if (addition == existing) return existing
        if (addition.startsWith(existing)) return addition
        return existing + addition
    }

    fun hasAnthropicContent(contentJson: String?): Boolean {
        val trimmed = contentJson?.trim()
        if (trimmed.isNullOrEmpty()) return false
        return try {
            json.parseToJsonElement(trimmed) is JsonArray
        } catch (t: Throwable) {
            false
        }
    }

    private fun isMeaningfulRawValue(value: JsonElement): Boolean = when (value) {
        is JsonNull -> false
        is JsonPrimitive -> value.content.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
    }

    private fun JsonObject.str(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.content
    }
}
