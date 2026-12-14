package com.wmobile.agent.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException

internal fun objectSchema(
    properties: Map<String, JsonObject>,
    required: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        properties.forEach { (name, schema) -> put(name, schema) }
    }
    if (required.isNotEmpty()) {
        putJsonArray("required") {
            required.forEach { add(JsonPrimitive(it)) }
        }
    }
    put("additionalProperties", false)
}

internal fun stringSchema(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

internal fun stringEnumSchema(description: String, values: List<String>): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    putJsonArray("enum") {
        values.forEach { add(JsonPrimitive(it)) }
    }
}

internal fun booleanSchema(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

internal fun integerSchema(description: String, minimum: Int? = null, maximum: Int? = null): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
    if (minimum != null) put("minimum", minimum)
    if (maximum != null) put("maximum", maximum)
}

internal fun stringArraySchema(description: String): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    putJsonObject("items") {
        put("type", "string")
    }
}

internal fun JsonObject.optionalString(key: String): String? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive || !element.isString) {
        throw IllegalArgumentException("参数 $key 必须是字符串")
    }
    return element.content
}

internal fun JsonObject.requireString(key: String): String {
    val value = optionalString(key) ?: throw IllegalArgumentException("缺少必需参数：$key")
    if (value.isBlank()) throw IllegalArgumentException("参数 $key 不能为空")
    return value
}

internal fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive) throw IllegalArgumentException("参数 $key 必须是布尔值")
    return element.booleanOrNull
        ?: element.content.takeIf { it == "true" || it == "false" }?.toBoolean()
        ?: throw IllegalArgumentException("参数 $key 必须是布尔值")
}

internal fun JsonObject.optionalInt(key: String): Int? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    if (element !is JsonPrimitive) throw IllegalArgumentException("参数 $key 必须是整数")
    return element.intOrNull
        ?: element.content.toIntOrNull()
        ?: throw IllegalArgumentException("参数 $key 必须是整数")
}

internal fun JsonObject.optionalStringList(key: String): List<String>? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    return when (element) {
        is JsonArray -> element.mapIndexed { index, item ->
            val primitive = item as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw IllegalArgumentException("参数 $key[$index] 必须是字符串")
            }
            primitive.content
        }
        is JsonPrimitive -> {
            if (!element.isString) throw IllegalArgumentException("参数 $key 必须是字符串数组")
            listOf(element.content)
        }
        else -> throw IllegalArgumentException("参数 $key 必须是字符串数组")
    }
}

internal suspend fun runIoTool(block: () -> ToolResult): ToolResult = withContext(Dispatchers.IO) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ToolResult(
            content = e.message?.takeIf { it.isNotBlank() } ?: "工具执行失败：${e.javaClass.simpleName}",
            isError = true,
        )
    }
}

internal class WorkspaceFs(rootPath: String, private val treeUri: String? = null) {
    val root: File? = rootPath.takeIf { it.isNotBlank() }?.let { path ->
        File(path).canonicalFile.also { dir ->
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                throw IOException("无法创建工作区目录：${dir.path}")
            }
        }
    }

    private fun relativeUnavailable(path: String): IllegalArgumentException {
        val message = if (!treeUri.isNullOrBlank()) {
            "工作目录为空/目录不存在，当前工作区仅提供 SAF 目录 URI（$treeUri），工具不支持通过 SAF 访问相对路径：$path；请使用绝对路径或更换为本地目录工作区"
        } else {
            "工作目录不存在，无法解析相对路径：$path；请使用绝对路径或修复工作区目录"
        }
        return IllegalArgumentException(message)
    }

    fun resolve(path: String, allowRoot: Boolean = false): File {
        if (path.isBlank()) throw IllegalArgumentException("路径不能为空")
        val raw = File(path)
        val rootDir = root
        if (rootDir == null) {
            if (!raw.isAbsolute) throw relativeUnavailable(path)
            return try {
                raw.canonicalFile
            } catch (e: IOException) {
                throw IllegalArgumentException("无法解析路径：$path")
            }
        }
        val candidate = if (raw.isAbsolute) raw else File(rootDir, path)
        val canonical = try {
            candidate.canonicalFile
        } catch (e: IOException) {
            throw IllegalArgumentException("无法解析路径：$path")
        }
        if (!isInside(canonical)) {
            throw SecurityException("路径超出工作区范围：$path")
        }
        if (!allowRoot && canonical.path == rootDir.path) {
            throw IllegalArgumentException("路径不能指向工作区根目录：$path")
        }
        return canonical
    }

    fun isInside(file: File): Boolean {
        val rootDir = root ?: return true
        val canonicalPath = try {
            file.canonicalPath
        } catch (e: IOException) {
            return false
        }
        return canonicalPath == rootDir.path || canonicalPath.startsWith(rootDir.path + File.separator)
    }

    fun relative(file: File): String {
        val rootDir = root
        val canonical = try {
            file.canonicalFile
        } catch (e: IOException) {
            file.absoluteFile
        }
        if (rootDir == null) return canonical.path
        if (canonical.path == rootDir.path) return "."
        val prefix = rootDir.path + File.separator
        return if (canonical.path.startsWith(prefix)) {
            canonical.path.substring(prefix.length).replace(File.separatorChar, '/')
        } else {
            file.name
        }
    }
}
