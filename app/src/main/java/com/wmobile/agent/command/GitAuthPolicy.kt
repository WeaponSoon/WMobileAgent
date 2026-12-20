package com.wmobile.agent.command

import com.wmobile.agent.domain.GitAuthTarget
import com.wmobile.agent.domain.GitRemotePolicy
import java.util.Locale

object GitAuthPolicy {
    private val URL_REGEX = Regex("""https?://[^\s'"]+""", RegexOption.IGNORE_CASE)

    fun extractUrls(args: List<String>): List<String> {
        return args.flatMap { arg ->
            URL_REGEX.findAll(arg).map { match ->
                match.value.trimEnd('.', ',', ';', ')', ']', '}')
            }
        }.filter { it.isNotBlank() }.distinct()
    }

    fun extractTargets(args: List<String>): List<GitAuthTarget> {
        return extractUrls(args).mapNotNull { GitRemotePolicy.authTarget(it) }.distinctBy { it.key }
    }

    /**
     * 手动 Git / AI raw 命令的安全校验：
     * - 禁止在 URL 中内嵌凭据；
     * - 禁止通过 -c 或 git config 覆盖 credential.helper / http.extraHeader / core.askPass。
     */
    fun validateArgs(args: List<String>): String? {
        for (url in extractUrls(args)) {
            if (GitRemotePolicy.hasEmbeddedCredentials(url)) {
                return "命令中的远程地址不能包含内嵌的用户名、密码或 Token，请移除后通过 Git 鉴权窗口输入"
            }
        }
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "-c" && index + 1 < args.size -> {
                    checkConfigOverride(args[index + 1])?.let { return it }
                    index += 2
                    continue
                }
                arg.startsWith("-c") && arg.length > 2 -> {
                    checkConfigOverride(arg.substring(2))?.let { return it }
                }
                arg == "--config-env" && index + 1 < args.size -> {
                    val key = args[index + 1].substringBefore('=')
                    checkConfigOverride(key)?.let { return it }
                    index += 2
                    continue
                }
                arg.startsWith("--config-env=") -> {
                    val key = arg.removePrefix("--config-env=").substringBefore('=')
                    checkConfigOverride(key)?.let { return it }
                }
            }
            index++
        }
        if (args.any { it.equals("config", ignoreCase = true) }) {
            for (arg in args) {
                val key = arg.substringBefore('=').trim().lowercase(Locale.ROOT)
                if (isSensitiveConfigKey(key)) {
                    return configOverrideMessage(key)
                }
            }
        }
        return null
    }

    suspend fun validateUrls(args: List<String>, allowCleartext: Boolean): String? {
        return extractUrls(args).firstNotNullOfOrNull { url ->
            GitRemotePolicy.validate(url, allowCleartext)?.let { error ->
                "Git 远程地址未通过安全策略（${GitRemotePolicy.sanitizeForMessage(url)}）：$error"
            }
        }
    }

    private fun checkConfigOverride(keyValue: String): String? {
        val key = keyValue.substringBefore('=').trim().lowercase(Locale.ROOT)
        if (!isSensitiveConfigKey(key)) return null
        return configOverrideMessage(key)
    }

    private fun isSensitiveConfigKey(key: String): Boolean {
        return key == "credential.helper" ||
            key == "credential.interactive" ||
            key == "core.askpass" ||
            key == "http.extraheader" ||
            (key.startsWith("http.") && key.endsWith(".extraheader"))
    }

    private fun configOverrideMessage(key: String): String {
        return "出于 Git 凭据安全策略，禁止通过命令参数覆盖 $key；请使用应用内 Git 鉴权窗口或在设置中管理 Git 凭据"
    }
}
