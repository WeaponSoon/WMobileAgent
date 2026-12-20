package com.wmobile.agent.command

object GitCommandParser {
    /**
     * 将手动输入的 Git 命令解析为参数数组：
     * - 可带可不带开头的 `git`；
     * - 支持单引号/双引号和反斜杠转义；
     * - 不经过 shell 展开（不做管道、重定向、通配符或变量替换）。
     */
    fun parse(raw: String): List<String> {
        val input = raw.trim()
        if (input.isEmpty()) throw IllegalArgumentException("请输入 Git 命令")
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaping = false
        var hasToken = false
        for (ch in input) {
            if (escaping) {
                current.append(ch)
                hasToken = true
                escaping = false
                continue
            }
            if (ch == '\\' && quote != '\'') {
                escaping = true
                hasToken = true
                continue
            }
            if (quote != null) {
                if (ch == quote) {
                    quote = null
                } else {
                    current.append(ch)
                    hasToken = true
                }
                continue
            }
            when {
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    hasToken = true
                }
                ch.isWhitespace() -> {
                    if (hasToken) {
                        tokens.add(current.toString())
                        current.clear()
                        hasToken = false
                    }
                }
                else -> {
                    current.append(ch)
                    hasToken = true
                }
            }
        }
        if (quote != null) throw IllegalArgumentException("Git 命令中的引号未闭合")
        if (escaping) {
            current.append('\\')
            hasToken = true
        }
        if (hasToken) tokens.add(current.toString())
        if (tokens.isEmpty()) throw IllegalArgumentException("请输入 Git 命令")
        val args = if (tokens.first().equals("git", ignoreCase = true)) {
            tokens.drop(1)
        } else {
            tokens
        }
        if (args.isEmpty()) throw IllegalArgumentException("请输入 Git 子命令或参数")
        return args
    }
}
