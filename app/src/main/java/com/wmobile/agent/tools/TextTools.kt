package com.wmobile.agent.tools

import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private const val MAX_TEXT_FILE_BYTES = 5 * 1024 * 1024
private const val MAX_LIST_ENTRIES = 2000
private const val MAX_LIST_DEPTH = 10

private const val UTF8_NAME = "UTF-8"

private fun formatSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes 字节"
    bytes < 1024L * 1024L -> "${bytes / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
}

private fun ensureTextSize(size: Long, label: String) {
    if (size > MAX_TEXT_FILE_BYTES) {
        throw IllegalArgumentException(
            "$label 大小 ${formatSize(size)} 超过单文件限制 ${formatSize(MAX_TEXT_FILE_BYTES.toLong())}"
        )
    }
}

class ReadTextTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "read_text",
        description = "读取工作区内的文本文件（UTF-8），支持相对工作区路径及工作区内绝对路径。单个文件限制 5 MB。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("文件路径；相对于工作区根目录，或工作区内绝对路径"),
            ),
            required = listOf("path"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.requireString("path")
        val file = fs.resolve(path)
        if (!file.exists()) throw IllegalArgumentException("文件不存在：${fs.relative(file)}")
        if (!file.isFile) throw IllegalArgumentException("不是普通文件：${fs.relative(file)}")
        ensureTextSize(file.length(), "文件")
        val text = file.readText(Charsets.UTF_8)
        ToolResult(if (text.isEmpty()) "(空文件)" else text)
    }
}

class WriteTextTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "write_text",
        description = "以 UTF-8 写入文本文件（覆盖已有内容，自动创建父目录）。支持相对工作区路径及工作区内绝对路径，单个文件限制 5 MB。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("文件路径；相对于工作区根目录，或工作区内绝对路径"),
                "content" to stringSchema("要写入的完整文本内容（UTF-8）"),
            ),
            required = listOf("path", "content"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.requireString("path")
        val content = arguments.optionalString("content") ?: throw IllegalArgumentException("缺少必需参数：content")
        val file = fs.resolve(path)
        if (file.exists() && file.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法写入文件：${fs.relative(file)}")
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        ensureTextSize(bytes.size.toLong(), "写入内容")
        val parent = file.parentFile ?: throw IllegalArgumentException("无法确定目标文件的父目录：${fs.relative(file)}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${fs.relative(parent)}")
        }
        file.writeBytes(bytes)
        ToolResult("已写入 ${fs.relative(file)}（${formatSize(bytes.size.toLong())}，UTF-8）")
    }
}

class AppendTextTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "append_text",
        description = "以 UTF-8 向文本文件末尾追加内容（文件不存在时自动创建，自动创建父目录）。单个文件限制 5 MB。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("文件路径；相对于工作区根目录，或工作区内绝对路径"),
                "content" to stringSchema("要追加的文本内容（UTF-8）"),
            ),
            required = listOf("path", "content"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.requireString("path")
        val content = arguments.optionalString("content") ?: throw IllegalArgumentException("缺少必需参数：content")
        val file = fs.resolve(path)
        if (file.exists() && file.isDirectory) {
            throw IllegalArgumentException("目标路径是目录，无法追加：${fs.relative(file)}")
        }
        val existingSize = if (file.exists()) file.length() else 0L
        val bytes = content.toByteArray(Charsets.UTF_8)
        ensureTextSize(existingSize + bytes.size.toLong(), "追加后的文件")
        val parent = file.parentFile ?: throw IllegalArgumentException("无法确定目标文件的父目录：${fs.relative(file)}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("无法创建目录：${fs.relative(parent)}")
        }
        FileOutputStream(file, true).use { it.write(bytes) }
        val total = existingSize + bytes.size.toLong()
        ToolResult("已追加到 ${fs.relative(file)}（新增 ${formatSize(bytes.size.toLong())}，当前共 ${formatSize(total)}）")
    }
}

class ReplaceTextTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "replace_text",
        description = "在 UTF-8 文本文件中进行字面量替换。默认要求 old 在文件中唯一出现；设置 all=true 可替换全部匹配。结果返回替换次数。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("文件路径；相对于工作区根目录，或工作区内绝对路径"),
                "old" to stringSchema("要被替换的原始文本（字面量，不是正则表达式）"),
                "new" to stringSchema("替换后的新文本"),
                "all" to booleanSchema("是否替换所有匹配项，默认 false（要求 old 唯一出现）"),
            ),
            required = listOf("path", "old", "new"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.requireString("path")
        val old = arguments.optionalString("old") ?: throw IllegalArgumentException("缺少必需参数：old")
        if (old.isEmpty()) throw IllegalArgumentException("参数 old 不能为空")
        val new = arguments.optionalString("new") ?: throw IllegalArgumentException("缺少必需参数：new")
        val all = arguments.optionalBoolean("all") ?: false
        val file = fs.resolve(path)
        if (!file.exists()) throw IllegalArgumentException("文件不存在：${fs.relative(file)}")
        if (!file.isFile) throw IllegalArgumentException("不是普通文件：${fs.relative(file)}")
        ensureTextSize(file.length(), "文件")
        val text = file.readText(Charsets.UTF_8)

        var count = 0
        var index = text.indexOf(old)
        while (index >= 0) {
            count++
            index = text.indexOf(old, index + old.length)
        }
        if (count == 0) throw IllegalArgumentException("未在文件中找到要替换的 old 文本：${fs.relative(file)}")
        if (!all && count > 1) {
            throw IllegalArgumentException(
                "old 文本在文件中出现 $count 次，不唯一；请提供更长的唯一文本，或设置 all=true 替换全部"
            )
        }
        val updated = if (all) text.replace(old, new) else text.replaceFirst(old, new)
        val bytes = updated.toByteArray(Charsets.UTF_8)
        ensureTextSize(bytes.size.toLong(), "替换后的文件")
        file.writeBytes(bytes)
        val replaced = if (all) count else 1
        ToolResult("已在 ${fs.relative(file)} 中替换 $replaced 处匹配文本")
    }
}

class DeleteFileTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "delete_file",
        description = "删除工作区内的单个文件（仅支持普通文件，不支持目录）。路径必须位于工作区内。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("要删除的文件路径；相对于工作区根目录，或工作区内绝对路径"),
            ),
            required = listOf("path"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.requireString("path")
        val file = fs.resolve(path)
        if (!file.exists()) throw IllegalArgumentException("文件不存在：${fs.relative(file)}")
        if (file.isDirectory) throw IllegalArgumentException("仅支持删除文件，不支持删除目录：${fs.relative(file)}")
        if (!file.isFile) throw IllegalArgumentException("不是普通文件：${fs.relative(file)}")
        if (!file.delete()) throw IOException("删除文件失败：${fs.relative(file)}")
        ToolResult("已删除文件：${fs.relative(file)}")
    }
}

class ListFilesTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "list_files",
        description = "列出工作区内指定目录的文件与子目录（默认仅当前目录，recursive=true 时递归列出）。" +
            "每行显示相对路径、目录以 / 结尾、文件附带大小；最多返回 2000 项。",
        parameters = objectSchema(
            properties = mapOf(
                "path" to stringSchema("目录路径；相对于工作区根目录或工作区内绝对路径，默认为工作区根目录"),
                "recursive" to booleanSchema("是否递归列出子目录，默认 false"),
            ),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val fs = WorkspaceFs(context.workspace.rootPath, context.workspace.treeUri)
        val path = arguments.optionalString("path")?.takeIf { it.isNotBlank() } ?: "."
        val recursive = arguments.optionalBoolean("recursive") ?: false
        val dir = fs.resolve(path, allowRoot = true)
        if (!dir.exists()) throw IllegalArgumentException("目录不存在：${fs.relative(dir)}")
        if (!dir.isDirectory) throw IllegalArgumentException("不是目录：${fs.relative(dir)}")

        val lines = ArrayList<String>()
        val visited = HashSet<String>()
        var truncated = false
        var depthReached = false

        fun collect(current: File, depth: Int) {
            if (truncated) return
            val key = try {
                current.canonicalPath
            } catch (e: IOException) {
                return
            }
            if (!visited.add(key)) return
            val children = try {
                current.listFiles()?.sortedBy { it.name }
            } catch (e: SecurityException) {
                null
            } ?: return
            for (child in children) {
                if (lines.size >= MAX_LIST_ENTRIES) {
                    truncated = true
                    return
                }
                val canonical = try {
                    child.canonicalFile
                } catch (e: IOException) {
                    continue
                }
                if (!fs.isInside(canonical)) continue
                val rel = fs.relative(child)
                when {
                    canonical.isDirectory -> {
                        lines.add("$rel/")
                        if (recursive) {
                            if (depth + 1 > MAX_LIST_DEPTH) {
                                depthReached = true
                            } else {
                                collect(canonical, depth + 1)
                            }
                        }
                    }
                    canonical.isFile -> lines.add("$rel (${formatSize(canonical.length())})")
                }
            }
        }

        collect(dir, 0)
        val result = buildString {
            if (lines.isEmpty()) {
                append("目录为空：${fs.relative(dir)}")
            } else {
                append("目录：${fs.relative(dir)}\n")
                append(lines.joinToString("\n"))
            }
            if (truncated) append("\n...（结果已截断，最多显示 $MAX_LIST_ENTRIES 项）")
            if (depthReached) append("\n...（子目录层级超过 $MAX_LIST_DEPTH 层，更深内容未列出）")
        }
        ToolResult(result)
    }
}
