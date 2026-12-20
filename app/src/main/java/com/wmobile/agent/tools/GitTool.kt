package com.wmobile.agent.tools

import android.content.Context
import com.wmobile.agent.domain.GitRemotePolicy
import com.wmobile.agent.native.GitProcessManager
import com.wmobile.agent.native.NativeProcessResult
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.util.Locale

class GitTool(context: Context) : AgentTool {
    private val manager = GitProcessManager(context.applicationContext)

    override val definition: ToolDefinition = ToolDefinition(
        name = "git",
        description = "使用原生完整 Git（独立子进程）对工作区内的 Git 仓库执行操作，支持超时强制终止、输出上限和并发池。" +
            "action 支持 init/status/add/commit/log/diff/raw/clone/fetch/pull/push/" +
            "remote-list/remote-add/remote-remove/remote-set-url。" +
            "raw 可通过 args 执行本地 Git 子命令（第一个元素是子命令），禁止联网命令和远程 URL；" +
            "网络操作通过 clone/fetch/pull/push/remote-* 的 url/remote 参数传入，并强制校验远程地址策略：" +
            "允许 HTTPS、本地路径/file://，只有 allowCleartext=true 时允许局域网或本机 HTTP；" +
            "当前不内置 SSH 客户端，不支持 ssh://、scp 形式、git://、ftp://。" +
            "init/status/add/commit/log/diff 在 path 指定的目录（默认工作区根目录）或其上层工作区范围内定位仓库；" +
            "clone 的 path 表示工作区内目标目录（可省略，省略时在工作区根目录执行并由 Git 创建目录）；" +
            "commit 需要 message，author/email 缺省时使用 WMobile Agent <agent@wmobile.local>；log 支持 maxCount；" +
            "files 用于 add 指定文件或 diff 路径过滤（相对于仓库根目录）。" +
            "超时可用 timeoutMs 调整（默认本地 30 秒、网络 120 秒，最大 600 秒）；" +
            "工作区仅通过 SAF 授权且未授予“所有文件访问权限”时，Git 无法直接访问工作区文件，会返回明确错误。",
        parameters = objectSchema(
            properties = mapOf(
                "action" to stringEnumSchema(
                    "Git 操作类型",
                    listOf(
                        "init", "status", "add", "commit", "log", "diff", "raw", "clone",
                        "fetch", "pull", "push", "remote-list", "remote-add", "remote-remove", "remote-set-url",
                    ),
                ),
                "path" to stringSchema("定位仓库或初始化仓库的路径（相对于工作区根目录或工作区内绝对路径）；clone 时为目标目录；默认工作区根目录"),
                "files" to stringArraySchema("文件路径列表（相对于仓库根目录）：add 时指定要暂存的文件，缺省为全部；diff 时用作路径过滤"),
                "message" to stringSchema("提交说明，仅 action=commit 时必填"),
                "author" to stringSchema("提交作者名称，仅 action=commit 时可选，默认 WMobile Agent"),
                "email" to stringSchema("提交作者邮箱，仅 action=commit 时可选，默认 agent@wmobile.local"),
                "maxCount" to integerSchema("log 返回的最大提交条数，默认 20", minimum = 1, maximum = 500),
                "url" to stringSchema("远程仓库地址，用于 clone、remote-add、remote-set-url"),
                "remote" to stringSchema("远程仓库名称或远程 URL，用于 fetch/pull/push；省略时校验仓库所有已配置远程"),
                "branch" to stringSchema("分支或 ref 名称，用于 clone/fetch/pull/push 的可选参数"),
                "name" to stringSchema("远程仓库名称，用于 remote-add/remote-remove/remote-set-url"),
                "args" to stringArraySchema("仅 action=raw 使用：本地 Git 子命令及参数数组，第一个元素必须是允许的本地子命令"),
                "allowCleartext" to booleanSchema("是否允许 HTTP 明文连接局域网/本机 Git 远程；默认 false，公网 HTTP 始终拒绝"),
                "timeoutMs" to integerSchema(
                    "命令执行超时时间（毫秒），默认本地 ${GitProcessManager.DEFAULT_LOCAL_TIMEOUT_MS}、网络 ${GitProcessManager.DEFAULT_NETWORK_TIMEOUT_MS}",
                    minimum = GitProcessManager.MIN_TIMEOUT_MS.toInt(),
                    maximum = GitProcessManager.MAX_TIMEOUT_MS.toInt(),
                ),
            ),
            required = listOf("action"),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = runIoTool {
        val action = arguments.requireString("action").trim().lowercase(Locale.ROOT)
        if (action !in ACTIONS) {
            throw IllegalArgumentException(
                "不支持的 git action：$action（支持 ${ACTIONS.joinToString("/")}）"
            )
        }
        val allowCleartext = arguments.optionalBoolean("allowCleartext") ?: false
        val timeoutMs = parseTimeout(arguments, action)
        val pathArg = arguments.optionalString("path")?.takeIf { it.isNotBlank() }
        val files = arguments.optionalStringList("files")
        if (files != null && files.any { it.isBlank() }) {
            throw IllegalArgumentException("files 中不能包含空路径")
        }
        val safWorkspace = !context.workspace.treeUri.isNullOrBlank()
        if (safWorkspace) {
            val blocked = directFileAccessBlockedMessage(context.appContext, context.workspace, "git")
            if (blocked != null) throw IllegalStateException(blocked)
        }
        val fs = WorkspaceFs(context.appContext, context.workspace.rootPath, treeUri = null)
        val root = fs.root ?: throw IllegalStateException(
            if (safWorkspace) {
                "工作目录缺少本地路径，无法执行 Git 操作；请使用 SAF 文件工具或重新选择工作区目录"
            } else {
                "工作目录不存在，无法执行 Git 操作"
            }
        )

        return@runIoTool when (action) {
            "init" -> doInit(fs, resolveTarget(fs, root, pathArg, allowRoot = true), timeoutMs)
            "clone" -> doClone(fs, root, pathArg, arguments, allowCleartext, timeoutMs)
            "remote-list", "remote-add", "remote-remove", "remote-set-url" ->
                doRemote(fs, root, pathArg, action, arguments, allowCleartext, timeoutMs)
            "fetch", "pull", "push" ->
                doNetwork(fs, root, pathArg, action, arguments, allowCleartext, timeoutMs)
            "raw" -> doRaw(fs, root, pathArg, arguments, timeoutMs)
            else -> {
                val target = resolveTarget(fs, root, pathArg, allowRoot = true)
                withRepository(fs, target, pathArg) { repoRoot ->
                    when (action) {
                        "status" -> doStatus(repoRoot, timeoutMs)
                        "add" -> doAdd(repoRoot, files, timeoutMs)
                        "commit" -> doCommit(repoRoot, arguments, timeoutMs)
                        "log" -> doLog(repoRoot, arguments, timeoutMs)
                        "diff" -> doDiff(repoRoot, files, timeoutMs)
                        else -> throw IllegalArgumentException("不支持的 git action：$action")
                    }
                }
            }
        }
    }

    private fun resolveTarget(fs: WorkspaceFs, root: File, pathArg: String?, allowRoot: Boolean): File {
        return if (pathArg != null) {
            fs.resolve(pathArg, allowRoot = allowRoot)
        } else {
            root
        }
    }

    private suspend fun doInit(fs: WorkspaceFs, target: File, timeoutMs: Long): ToolResult {
        if (target.exists() && !target.isDirectory) {
            throw IllegalArgumentException("初始化路径不是目录：${fs.relative(target)}")
        }
        if (!target.exists() && !target.mkdirs() && !target.exists()) {
            throw IOException("无法创建目录：${fs.relative(target)}")
        }
        if (File(target, ".git").exists()) {
            throw IllegalArgumentException("Git 仓库已存在：${fs.relative(target)}")
        }
        val result = manager.execute(listOf("init"), target, timeoutMs, defaultGitEnv())
        return toToolResult(result, timeoutMs, emptyMessage = "Git 仓库已初始化：${fs.relative(target)}")
    }

    private suspend fun doStatus(repoRoot: File, timeoutMs: Long): ToolResult {
        val result = manager.execute(listOf("status", "--short", "--branch"), repoRoot, timeoutMs, defaultGitEnv())
        return toToolResult(result, timeoutMs, emptyMessage = "工作区干净")
    }

    private suspend fun doAdd(repoRoot: File, files: List<String>?, timeoutMs: Long): ToolResult {
        val args = if (files == null || files.isEmpty()) {
            listOf("add", "-A", "--", ".")
        } else {
            val paths = files.map { repoRelativePath(repoRoot, it) }
            listOf("add", "-A", "--") + paths
        }
        val result = manager.execute(args, repoRoot, timeoutMs, defaultGitEnv())
        return toToolResult(result, timeoutMs, emptyMessage = "已暂存")
    }

    private suspend fun doCommit(repoRoot: File, arguments: JsonObject, timeoutMs: Long): ToolResult {
        val message = arguments.requireString("message")
        val author = arguments.optionalString("author")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_AUTHOR
        val email = arguments.optionalString("email")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_EMAIL
        val env = defaultGitEnv() + mapOf(
            "GIT_AUTHOR_NAME" to author,
            "GIT_AUTHOR_EMAIL" to email,
            "GIT_COMMITTER_NAME" to author,
            "GIT_COMMITTER_EMAIL" to email,
        )
        val result = manager.execute(
            listOf(
                "-c", "user.name=$author",
                "-c", "user.email=$email",
                "commit", "-m", message,
            ),
            repoRoot,
            timeoutMs,
            env,
        )
        return toToolResult(result, timeoutMs)
    }

    private suspend fun doLog(repoRoot: File, arguments: JsonObject, timeoutMs: Long): ToolResult {
        val limit = (arguments.optionalInt("maxCount") ?: 20).coerceIn(1, 500)
        val result = manager.execute(
            listOf(
                "log",
                "--date=iso",
                "--pretty=format:%h %ad %an <%ae>%n%s%n%b",
                "-n", limit.toString(),
            ),
            repoRoot,
            timeoutMs,
            defaultGitEnv(),
        )
        return toToolResult(result, timeoutMs, emptyMessage = "仓库还没有提交记录")
    }

    private suspend fun doDiff(repoRoot: File, files: List<String>?, timeoutMs: Long): ToolResult {
        val filters = files
            ?.filter { it.isNotBlank() }
            ?.map { repoRelativePath(repoRoot, it) }
            ?.filter { it != "." }
            .orEmpty()
        val args = mutableListOf("diff", "--no-ext-diff", "--no-color")
        if (filters.isNotEmpty()) {
            args.add("--")
            args.addAll(filters)
        }
        val result = manager.execute(args, repoRoot, timeoutMs, defaultGitEnv())
        if (result.failureMessage != null || result.timedOut || result.outputLimitExceeded || result.exitCode != 0) {
            return toToolResult(result, timeoutMs)
        }
        val output = combinedOutput(result).trimEnd()
        if (output.isEmpty()) {
            return ToolResult("没有未暂存的差异（工作区与暂存区一致）")
        }
        val truncated = output.length > MAX_PATCH_CHARS
        val patch = if (truncated) {
            output.take(MAX_PATCH_CHARS) + "\n...（差异内容过长，已截断，共 ${output.length} 字符）"
        } else {
            output
        }
        return ToolResult("仓库：${repoRoot.path}\n$patch")
    }

    private suspend fun doRaw(
        fs: WorkspaceFs,
        root: File,
        pathArg: String?,
        arguments: JsonObject,
        timeoutMs: Long,
    ): ToolResult {
        val rawArgs = arguments.optionalStringList("args")
            ?: throw IllegalArgumentException("action=raw 需要 args 参数（本地 Git 子命令及参数数组）")
        if (rawArgs.isEmpty()) throw IllegalArgumentException("args 不能为空")
        val command = rawArgs.first().trim()
        if (command.startsWith("-")) {
            throw IllegalArgumentException("args 第一个元素必须是本地 Git 子命令，不能是选项")
        }
        if (command.lowercase(Locale.ROOT) !in ALLOWED_RAW_COMMANDS) {
            throw IllegalArgumentException(
                "action=raw 不支持子命令：$command（网络命令请使用 clone/fetch/pull/push/remote-*，其余常用本地子命令可用 raw）"
            )
        }
        for (arg in rawArgs.drop(1)) {
            if (GitRemotePolicy.isRemoteUrl(arg) || arg.contains("://")) {
                throw IllegalArgumentException("action=raw 不允许携带远程 URL；网络操作请使用专用 action 并经过地址策略校验")
            }
            val lower = arg.lowercase(Locale.ROOT)
            if (lower == "--upload-pack" || lower.startsWith("--upload-pack=") ||
                lower == "--receive-pack" || lower.startsWith("--receive-pack=") ||
                lower == "--exec" || lower.startsWith("--exec=")
            ) {
                throw IllegalArgumentException("action=raw 不允许使用该参数：$arg")
            }
        }
        val target = resolveTarget(fs, root, pathArg, allowRoot = true)
        return withRepository(fs, target, pathArg) { repoRoot ->
            val result = manager.execute(rawArgs, repoRoot, timeoutMs, defaultGitEnv())
            toToolResult(result, timeoutMs)
        }
    }

    private suspend fun doClone(
        fs: WorkspaceFs,
        root: File,
        pathArg: String?,
        arguments: JsonObject,
        allowCleartext: Boolean,
        timeoutMs: Long,
    ): ToolResult {
        val url = arguments.optionalString("url")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("action=clone 需要 url 参数")
        GitRemotePolicy.validate(url, allowCleartext)?.let { error ->
            throw IllegalArgumentException("Git 远程地址未通过安全策略：$error")
        }
        val branch = arguments.optionalString("branch")?.trim()?.takeIf { it.isNotEmpty() }
        val dest = pathArg?.let { fs.resolve(it, allowRoot = true) }
        val args = mutableListOf("clone")
        if (branch != null) {
            args.add("--branch")
            args.add(branch)
        }
        args.add("--")
        args.add(url)
        if (dest != null) {
            args.add(dest.absolutePath)
        }
        val workingDir = if (dest != null) dest.parentFile ?: root else root
        if (!workingDir.isDirectory) {
            throw IllegalArgumentException("克隆目标目录的父目录不存在：${workingDir.absolutePath}")
        }
        val result = manager.execute(args, workingDir, timeoutMs, defaultGitEnv())
        return toToolResult(result, timeoutMs)
    }

    private suspend fun doRemote(
        fs: WorkspaceFs,
        root: File,
        pathArg: String?,
        action: String,
        arguments: JsonObject,
        allowCleartext: Boolean,
        timeoutMs: Long,
    ): ToolResult {
        val target = resolveTarget(fs, root, pathArg, allowRoot = true)
        return withRepository(fs, target, pathArg) { repoRoot ->
            when (action) {
                "remote-list" -> {
                    val result = manager.execute(listOf("remote", "-v"), repoRoot, timeoutMs, defaultGitEnv())
                    toToolResult(result, timeoutMs, emptyMessage = "未配置远程仓库")
                }
                "remote-add", "remote-set-url" -> {
                    val name = requireRemoteName(arguments)
                    val url = arguments.optionalString("url")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("action=$action 需要 url 参数")
                    GitRemotePolicy.validate(url, allowCleartext)?.let { error ->
                        throw IllegalArgumentException("Git 远程地址未通过安全策略：$error")
                    }
                    val sub = if (action == "remote-add") "add" else "set-url"
                    val result = manager.execute(
                        listOf("remote", sub, name, url),
                        repoRoot,
                        timeoutMs,
                        defaultGitEnv(),
                    )
                    toToolResult(result, timeoutMs)
                }
                "remote-remove" -> {
                    val name = requireRemoteName(arguments)
                    val result = manager.execute(listOf("remote", "remove", name), repoRoot, timeoutMs, defaultGitEnv())
                    toToolResult(result, timeoutMs)
                }
                else -> throw IllegalArgumentException("不支持的远程 action：$action")
            }
        }
    }

    private suspend fun doNetwork(
        fs: WorkspaceFs,
        root: File,
        pathArg: String?,
        action: String,
        arguments: JsonObject,
        allowCleartext: Boolean,
        timeoutMs: Long,
    ): ToolResult {
        val target = resolveTarget(fs, root, pathArg, allowRoot = true)
        return withRepository(fs, target, pathArg) { repoRoot ->
            val remoteArg = arguments.optionalString("remote")?.trim()?.takeIf { it.isNotEmpty() }
            val branch = arguments.optionalString("branch")?.trim()?.takeIf { it.isNotEmpty() }
            if (branch != null && (branch.startsWith("-") || branch.any { it.isWhitespace() })) {
                throw IllegalArgumentException("branch 参数无效：$branch")
            }
            val urls = collectRemoteUrls(repoRoot, remoteArg, timeoutMs)
            for (url in urls) {
                GitRemotePolicy.validate(url, allowCleartext)?.let { error ->
                    throw IllegalArgumentException("Git 远程地址未通过安全策略（${GitRemotePolicy.sanitizeForMessage(url)}）：$error")
                }
            }
            val args = mutableListOf(action)
            if (action == "pull") args.add("--no-edit")
            if (remoteArg != null) args.add(remoteArg)
            if (branch != null) args.add(branch)
            val networkArgs = mutableListOf("-c", "http.followRedirects=false")
            networkArgs.addAll(args)
            val result = manager.execute(networkArgs, repoRoot, timeoutMs, defaultGitEnv())
            toToolResult(result, timeoutMs)
        }
    }

    private suspend fun collectRemoteUrls(
        repoRoot: File,
        remoteArg: String?,
        timeoutMs: Long,
    ): List<String> {
        if (remoteArg != null) {
            if (GitRemotePolicy.isRemoteUrl(remoteArg) || GitRemotePolicy.isUrlLike(remoteArg)) {
                return listOf(remoteArg)
            }
            val name = validateRemoteName(remoteArg)
            val result = manager.execute(
                listOf("remote", "get-url", "--all", name),
                repoRoot,
                timeoutMs,
                defaultGitEnv(),
            )
            if (!result.succeeded) {
                throw IllegalArgumentException(
                    "无法解析远程仓库 $name：${processFailureText(result, timeoutMs)}"
                )
            }
            val urls = result.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (urls.isEmpty()) throw IllegalArgumentException("远程仓库 $name 未配置 URL")
            return urls
        }
        val result = manager.execute(listOf("remote", "-v"), repoRoot, timeoutMs, defaultGitEnv())
        if (!result.succeeded) {
            throw IllegalArgumentException("读取远程仓库配置失败：${processFailureText(result, timeoutMs)}")
        }
        return result.stdout.lineSequence()
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                parts.getOrNull(1)?.takeIf { it.isNotBlank() }
            }
            .distinct()
            .toList()
    }

    private fun requireRemoteName(arguments: JsonObject): String {
        val name = arguments.optionalString("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("该 action 需要 name 参数")
        return validateRemoteName(name)
    }

    private fun validateRemoteName(name: String): String {
        if (!REMOTE_NAME_REGEX.matches(name)) {
            throw IllegalArgumentException("远程名称无效：$name（仅允许字母、数字、点、下划线和连字符）")
        }
        return name
    }

    private fun defaultGitEnv(): Map<String, String> = mapOf(
        "GIT_AUTHOR_NAME" to DEFAULT_AUTHOR,
        "GIT_AUTHOR_EMAIL" to DEFAULT_EMAIL,
        "GIT_COMMITTER_NAME" to DEFAULT_AUTHOR,
        "GIT_COMMITTER_EMAIL" to DEFAULT_EMAIL,
        "GIT_EDITOR" to "true",
        "GIT_SEQUENCE_EDITOR" to "true",
    )

    private suspend fun withRepository(
        fs: WorkspaceFs,
        target: File,
        pathArg: String?,
        block: suspend (File) -> ToolResult,
    ): ToolResult {
        if (!target.exists()) {
            throw IllegalArgumentException("路径不存在：${fs.relative(target)}")
        }
        if (!target.isDirectory) {
            throw IllegalArgumentException("路径不是目录：${fs.relative(target)}")
        }
        val repoRoot = findRepositoryRoot(fs, target)
            ?: throw IllegalStateException("未在工作区内找到 Git 仓库（路径：${pathArg ?: "."}）；请先执行 git action=init")
        return block(repoRoot)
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
            } catch (_: IOException) {
                return null
            }
            if (rootDir != null && !fs.isInside(parentCanonical)) return null
            current = parentCanonical
        }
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

    private fun parseTimeout(arguments: JsonObject, action: String): Long {
        val fallback = if (action in NETWORK_ACTIONS) {
            GitProcessManager.DEFAULT_NETWORK_TIMEOUT_MS
        } else {
            GitProcessManager.DEFAULT_LOCAL_TIMEOUT_MS
        }
        val timeoutMs = arguments.optionalInt("timeoutMs")?.toLong() ?: fallback
        if (timeoutMs !in GitProcessManager.MIN_TIMEOUT_MS..GitProcessManager.MAX_TIMEOUT_MS) {
            throw IllegalArgumentException(
                "timeoutMs 必须在 ${GitProcessManager.MIN_TIMEOUT_MS}～${GitProcessManager.MAX_TIMEOUT_MS} 之间"
            )
        }
        return timeoutMs
    }

    private fun toToolResult(
        result: NativeProcessResult,
        timeoutMs: Long,
        emptyMessage: String? = null,
    ): ToolResult {
        result.failureMessage?.let { failure ->
            return ToolResult("Git 子进程执行失败：$failure", isError = true)
        }
        if (result.timedOut) {
            return ToolResult(
                "Git 命令执行超时（${timeoutMs} 毫秒），已终止整个进程组。${diagnosticSuffix(result)}",
                isError = true,
            )
        }
        if (result.outputLimitExceeded) {
            return ToolResult(
                "Git 输出超过 ${GitProcessManager.OUTPUT_LIMIT_BYTES} 字节上限，已终止整个进程组。${diagnosticSuffix(result)}",
                isError = true,
            )
        }
        val output = combinedOutput(result).trim()
        if (result.exitCode != 0) {
            val detail = output.ifEmpty { diagnosticSuffix(result).trim() }
            return ToolResult(
                "Git 命令失败（exit=${result.exitCode}）：${detail.take(4000)}",
                isError = true,
            )
        }
        return ToolResult(output.ifEmpty { emptyMessage ?: "" })
    }

    private fun processFailureText(result: NativeProcessResult, timeoutMs: Long): String = when {
        result.failureMessage != null -> result.failureMessage
        result.timedOut -> "命令执行超时（${timeoutMs} 毫秒）"
        result.outputLimitExceeded -> "输出超过限制"
        else -> {
            val output = combinedOutput(result).trim()
            output.ifEmpty { "exit=${result.exitCode}" }.take(4000)
        }
    }

    private fun combinedOutput(result: NativeProcessResult): String {
        val out = result.stdout.trim()
        val err = result.stderr.trim()
        return when {
            out.isEmpty() -> err
            err.isEmpty() -> out
            else -> "$out\n$err"
        }
    }

    private fun diagnosticSuffix(result: NativeProcessResult): String {
        val text = combinedOutput(result).trim()
        if (text.isEmpty()) return ""
        return "\n" + text.take(4000)
    }

    private companion object {
        const val DEFAULT_AUTHOR = "WMobile Agent"
        const val DEFAULT_EMAIL = "agent@wmobile.local"
        const val MAX_PATCH_CHARS = 120_000

        val REMOTE_NAME_REGEX = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]*$""")
        val NETWORK_ACTIONS = setOf("clone", "fetch", "pull", "push")
        val ACTIONS = setOf(
            "init", "status", "add", "commit", "log", "diff", "raw", "clone",
            "fetch", "pull", "push", "remote-list", "remote-add", "remote-remove", "remote-set-url",
        )
        val ALLOWED_RAW_COMMANDS = setOf(
            "branch", "tag", "checkout", "switch", "restore", "merge", "rebase",
            "cherry-pick", "revert", "reset", "rm", "mv", "show", "show-ref",
            "rev-parse", "rev-list", "cat-file", "ls-files", "ls-tree", "diff",
            "diff-tree", "log", "shortlog", "describe", "blame", "clean", "stash",
            "worktree", "config", "grep", "for-each-ref", "update-index", "read-tree",
            "write-tree", "commit-tree", "checkout-index", "symbolic-ref", "notes",
            "format-patch", "am", "apply", "merge-base", "cherry", "whatchanged",
            "show-branch", "name-rev", "hash-object", "count-objects", "fsck", "gc",
            "maintenance", "reflog", "replace", "bisect", "add", "commit", "status",
            "init", "help", "version", "var",
        )
    }
}
