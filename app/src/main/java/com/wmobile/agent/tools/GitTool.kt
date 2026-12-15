package com.wmobile.agent.tools

import kotlinx.serialization.json.JsonObject
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.diff.DiffEntry
import org.eclipse.jgit.treewalk.filter.PathFilterGroup
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GitTool : AgentTool {
    override val definition: ToolDefinition = ToolDefinition(
        name = "git",
        description = "使用 JGit 对工作区内的 Git 仓库执行操作（不调用外部 git 命令）。" +
            "action 支持 init/status/add/commit/log/diff。" +
            "init/status/add/commit/log/diff 均在 path 指定的目录（默认工作区根目录）或其上层工作区范围内定位仓库；" +
            "files 用于 add 指定文件或 diff 路径过滤（相对于仓库根目录）；" +
            "commit 需要 message，author/email 缺省时使用 WMobile Agent <agent@wmobile.local>；log 支持 maxCount。" +
            "工作区仅通过 SAF 授权且未授予“所有文件访问权限”时，Git 无法直接访问工作区文件，会返回明确错误。",
        parameters = objectSchema(
            properties = mapOf(
                "action" to stringEnumSchema(
                    "Git 操作类型",
                    listOf("init", "status", "add", "commit", "log", "diff"),
                ),
                "path" to stringSchema("用于定位仓库或初始化仓库的路径；相对于工作区根目录或工作区内绝对路径，默认工作区根目录"),
                "files" to stringArraySchema("文件路径列表（相对于仓库根目录）：add 时指定要暂存的文件，缺省为全部；diff 时用作路径过滤"),
                "message" to stringSchema("提交说明，仅 action=commit 时必填"),
                "author" to stringSchema("提交作者名称，仅 action=commit 时可选，默认 WMobile Agent"),
                "email" to stringSchema("提交作者邮箱，仅 action=commit 时可选，默认 agent@wmobile.local"),
                "maxCount" to integerSchema("log 返回的最大提交条数，默认 20", minimum = 1, maximum = 500),
            ),
            required = listOf("action"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val action = arguments.requireString("action").trim().lowercase(Locale.ROOT)
        val pathArg = arguments.optionalString("path")?.takeIf { it.isNotBlank() }
        val files = arguments.optionalStringList("files")
        val safWorkspace = !context.workspace.treeUri.isNullOrBlank()
        if (safWorkspace) {
            val blocked = directFileAccessBlockedMessage(context.appContext, context.workspace, "git")
            if (blocked != null) throw IllegalStateException(blocked)
        }
        val fs = WorkspaceFs(context.appContext, context.workspace.rootPath, treeUri = null)
        val target = if (pathArg != null) {
            fs.resolve(pathArg, allowRoot = true)
        } else {
            fs.root ?: throw IllegalArgumentException(
                if (safWorkspace) {
                    "工作目录缺少本地路径，无法定位 Git 仓库；请使用 SAF 文件工具或重新选择工作区目录"
                } else {
                    "工作目录不存在，无法定位 Git 仓库；请通过 path 传入绝对路径或修复工作区目录"
                }
            )
        }

        when (action) {
            "init" -> doInit(fs, target)
            "status" -> withRepository(fs, target, pathArg) { git, repoRoot -> doStatus(git, repoRoot) }
            "add" -> withRepository(fs, target, pathArg) { git, repoRoot -> doAdd(git, repoRoot, files) }
            "commit" -> withRepository(fs, target, pathArg) { git, repoRoot ->
                doCommit(git, repoRoot, arguments)
            }
            "log" -> withRepository(fs, target, pathArg) { git, repoRoot ->
                doLog(git, repoRoot, arguments.optionalInt("maxCount") ?: 20)
            }
            "diff" -> withRepository(fs, target, pathArg) { git, repoRoot -> doDiff(git, repoRoot, files) }
            else -> throw IllegalArgumentException(
                "不支持的 git action：$action（支持 init/status/add/commit/log/diff）"
            )
        }
    }

    private fun doInit(fs: WorkspaceFs, target: File): ToolResult {
        if (target.exists() && !target.isDirectory) {
            throw IllegalArgumentException("初始化路径不是目录：${fs.relative(target)}")
        }
        if (!target.exists() && !target.mkdirs() && !target.exists()) {
            throw IOException("无法创建目录：${fs.relative(target)}")
        }
        if (File(target, ".git").exists()) {
            throw IllegalArgumentException("Git 仓库已存在：${fs.relative(target)}")
        }
        val git = try {
            Git.init().setDirectory(target).call()
        } catch (e: Exception) {
            throw IOException("初始化 Git 仓库失败（${fs.relative(target)}）：${e.message ?: e.javaClass.simpleName}", e)
        }
        return try {
            val branch = runCatching { git.repository.branch }.getOrNull()
            ToolResult(
                buildString {
                    appendLine("Git 仓库已初始化：${fs.relative(target)}")
                    append("分支：${branch ?: "(默认)"}")
                }
            )
        } finally {
            git.close()
        }
    }

    private fun withRepository(
        fs: WorkspaceFs,
        target: File,
        pathArg: String?,
        block: (Git, File) -> ToolResult,
    ): ToolResult {
        if (!target.exists()) {
            throw IllegalArgumentException("路径不存在：${fs.relative(target)}")
        }
        if (!target.isDirectory) {
            throw IllegalArgumentException("路径不是目录：${fs.relative(target)}")
        }
        val repoRoot = findRepositoryRoot(fs, target) ?: throw IllegalStateException(
            "未在工作区内找到 Git 仓库（路径：${pathArg ?: "."}）；请先执行 git action=init"
        )
        val git = try {
            Git.open(repoRoot)
        } catch (e: Exception) {
            throw IOException("打开 Git 仓库失败（${fs.relative(repoRoot)}）：${e.message ?: e.javaClass.simpleName}", e)
        }
        return try {
            block(git, repoRoot)
        } finally {
            git.close()
        }
    }

    private fun findRepositoryRoot(fs: WorkspaceFs, target: File): File? {
        var current = target.canonicalFile
        val rootDir = fs.root
        while (true) {
            if (File(current, ".git").exists()) return current
            if (rootDir != null && current.path == rootDir.path) return null
            val parent = current.parentFile ?: return null
            val parentCanonical = try {
                parent.canonicalFile
            } catch (e: IOException) {
                return null
            }
            if (rootDir != null && !fs.isInside(parentCanonical)) return null
            current = parentCanonical
        }
    }

    private fun doStatus(git: Git, repoRoot: File): ToolResult {
        val status = git.status().call()
        val branch = runCatching { git.repository.branch }.getOrNull() ?: "(未知)"
        val sections = listOf(
            "已暂存的新文件" to status.added,
            "已暂存的修改" to status.changed,
            "已暂存的删除" to status.removed,
            "未暂存的修改" to status.modified,
            "未暂存的删除" to status.missing,
            "未跟踪文件" to status.untracked,
            "冲突文件" to status.conflicting,
        )
        return ToolResult(
            buildString {
                appendLine("仓库：${repoRoot.path}")
                appendLine("分支：$branch")
                if (status.isClean) {
                    append("状态：干净（没有未提交的改动）")
                } else {
                    append("状态：有未提交的改动")
                    for ((title, files) in sections) {
                        if (files.isEmpty()) continue
                        appendLine()
                        appendLine("$title（${files.size}）：")
                        files.sorted().forEach { appendLine("  $it") }
                    }
                }
            }.trimEnd()
        )
    }

    private fun doAdd(git: Git, repoRoot: File, files: List<String>?): ToolResult {
        val patterns = if (files == null || files.isEmpty() || files.any { it.isBlank() }) {
            if (files != null && files.any { it.isBlank() }) {
                throw IllegalArgumentException("files 中不能包含空路径")
            }
            listOf(".")
        } else {
            files.map { repoRelativePath(repoRoot, it) }
        }
        val addCommand = git.add()
        patterns.forEach { addCommand.addFilepattern(it) }
        addCommand.call()
        val all = patterns.any { it == "." }
        if (all) {
            git.add().setUpdate(true).addFilepattern(".").call()
        } else {
            for (pattern in patterns) {
                // 对已跟踪但已被删除的文件也要把删除记入暂存区
                runCatching { git.add().setUpdate(true).addFilepattern(pattern).call() }
            }
        }
        return ToolResult(
            "已暂存以下路径：\n" + patterns.joinToString("\n") { "  $it" }
        )
    }

    private fun doCommit(git: Git, repoRoot: File, arguments: JsonObject): ToolResult {
        val message = arguments.requireString("message")
        val author = arguments.optionalString("author")?.takeIf { it.isNotBlank() } ?: DEFAULT_AUTHOR
        val email = arguments.optionalString("email")?.takeIf { it.isNotBlank() } ?: DEFAULT_EMAIL
        val status = git.status().call()
        if (status.added.isEmpty() && status.changed.isEmpty() && status.removed.isEmpty() && status.conflicting.isEmpty()) {
            throw IllegalStateException("没有已暂存的改动可提交，请先执行 git action=add")
        }
        val commit = git.commit()
            .setMessage(message)
            .setAuthor(author, email)
            .setCommitter(author, email)
            .call()
        return ToolResult(
            buildString {
                appendLine("提交成功")
                appendLine("仓库：${repoRoot.path}")
                appendLine("提交：${commit.abbreviate(7).name()}")
                appendLine("完整哈希：${commit.name}")
                appendLine("作者：${commit.authorIdent.name} <${commit.authorIdent.emailAddress}>")
                append("消息：${commit.fullMessage.trim()}")
            }
        )
    }

    private fun doLog(git: Git, repoRoot: File, maxCount: Int): ToolResult {
        val limit = maxCount.coerceIn(1, 500)
        val commits = git.log().setMaxCount(limit).call().toList()
        if (commits.isEmpty()) {
            return ToolResult("仓库 ${repoRoot.path} 还没有提交记录")
        }
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.getDefault())
        return ToolResult(
            buildString {
                appendLine("仓库：${repoRoot.path}")
                appendLine("最近 ${commits.size} 条提交（最多 $limit 条）：")
                commits.forEachIndexed { index, commit ->
                    if (index > 0) appendLine()
                    appendLine("提交 ${commit.abbreviate(7).name()}（${commit.name}）")
                    appendLine("作者：${commit.authorIdent.name} <${commit.authorIdent.emailAddress}>")
                    appendLine("时间：${dateFormat.format(Date(commit.commitTime * 1000L))}")
                    append("消息：${commit.fullMessage.trim().replace("\n", "\n      ")}")
                    if (index < commits.lastIndex) appendLine()
                }
            }
        )
    }

    private fun doDiff(git: Git, repoRoot: File, files: List<String>?): ToolResult {
        val filters = files
            ?.filter { it.isNotBlank() }
            ?.map { repoRelativePath(repoRoot, it) }
            ?.filter { it != "." }
            .orEmpty()
        val out = ByteArrayOutputStream()
        val diffCommand = git.diff().setOutputStream(out)
        if (filters.isNotEmpty()) {
            diffCommand.setPathFilter(PathFilterGroup.createFromStrings(filters))
        }
        val entries = diffCommand.call()
        if (entries.isEmpty()) {
            return ToolResult("没有未暂存的差异（工作区与暂存区一致）")
        }
        val summary = entries.joinToString("\n") { entry ->
            val marker = when (entry.changeType) {
                DiffEntry.ChangeType.ADD -> "A"
                DiffEntry.ChangeType.COPY -> "C"
                DiffEntry.ChangeType.DELETE -> "D"
                DiffEntry.ChangeType.MODIFY -> "M"
                DiffEntry.ChangeType.RENAME -> "R"
                else -> "?"
            }
            if (entry.oldPath == entry.newPath) "$marker\t${entry.newPath}"
            else "$marker\t${entry.oldPath} -> ${entry.newPath}"
        }

        val patch = out.toString("UTF-8")
        val truncated = patch.length > MAX_PATCH_CHARS
        val patchText = if (truncated) {
            patch.take(MAX_PATCH_CHARS) + "\n...（差异内容过长，已截断，共 ${patch.length} 字符）"
        } else {
            patch
        }
        return ToolResult(
            buildString {
                appendLine("仓库：${repoRoot.path}")
                appendLine("差异文件（${entries.size}）：")
                appendLine(summary)
                if (patchText.isNotBlank()) {
                    appendLine()
                    append("补丁：\n")
                    append(patchText.trimEnd())
                }
            }.trimEnd()
        )
    }

    private fun repoRelativePath(repoRoot: File, input: String): String {
        if (input.isBlank()) throw IllegalArgumentException("files 中不能包含空路径")
        val rootCanonical = repoRoot.canonicalFile
        val raw = File(input)
        val candidate = if (raw.isAbsolute) raw else File(rootCanonical, input)
        val canonical = try {
            candidate.canonicalFile
        } catch (e: IOException) {
            throw IllegalArgumentException("无法解析仓库内路径：$input")
        }
        if (canonical.path == rootCanonical.path) return "."
        val prefix = rootCanonical.path + File.separator
        if (!canonical.path.startsWith(prefix)) {
            throw SecurityException("路径超出仓库范围：$input")
        }
        return canonical.path.substring(prefix.length).replace(File.separatorChar, '/')
    }

    private companion object {
        const val DEFAULT_AUTHOR = "WMobile Agent"
        const val DEFAULT_EMAIL = "agent@wmobile.local"
        const val MAX_PATCH_CHARS = 120_000
    }
}
