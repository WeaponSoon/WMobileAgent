package com.wmobile.agent.preview

import java.util.Locale

enum class PreviewKind { MARKDOWN, CODE, PLAIN }

data class PreviewDescriptor(
    val kind: PreviewKind,
    val language: CodeLanguage? = null,
) {
    val label: String
        get() = when (kind) {
            PreviewKind.MARKDOWN -> "Markdown"
            PreviewKind.CODE -> language?.displayName ?: "代码"
            PreviewKind.PLAIN -> "纯文本"
        }
}

data class PreviewExcerpt(
    val text: String,
    val truncated: Boolean,
    val totalChars: Int,
)

object TextPreviewPolicy {
    const val MAX_PREVIEW_CHARS = 200_000
    private const val NEWLINE_SEARCH_WINDOW = 4096

    private val markdownExtensions = setOf("md", "markdown", "mdown", "mkd")
    private val markdownMimeTypes = setOf("text/markdown", "text/x-markdown")

    private val codeExtensions: Map<String, CodeLanguage> = buildMap {
        fun register(extensions: List<String>, language: CodeLanguage) {
            extensions.forEach { put(it, language) }
        }
        register(listOf("kt", "kts"), CodeLanguages.Kotlin)
        register(listOf("java"), CodeLanguages.Java)
        register(listOf("py", "pyw"), CodeLanguages.Python)
        register(listOf("js", "mjs", "cjs", "jsx"), CodeLanguages.JavaScript)
        register(listOf("ts", "tsx"), CodeLanguages.TypeScript)
        register(listOf("json", "jsonc"), CodeLanguages.Json)
        register(listOf("xml", "html", "htm", "xhtml", "svg"), CodeLanguages.XmlHtml)
        register(listOf("css", "scss", "less"), CodeLanguages.Css)
        register(listOf("sh", "bash", "zsh"), CodeLanguages.Shell)
        register(listOf("c", "h"), CodeLanguages.C)
        register(listOf("cpp", "cc", "cxx", "hpp", "hh"), CodeLanguages.Cpp)
        register(listOf("cs"), CodeLanguages.CSharp)
        register(listOf("go"), CodeLanguages.Go)
        register(listOf("rs"), CodeLanguages.Rust)
        register(listOf("swift"), CodeLanguages.Swift)
        register(listOf("sql"), CodeLanguages.Sql)
        register(listOf("yaml", "yml"), CodeLanguages.Yaml)
        register(listOf("gradle", "groovy"), CodeLanguages.Groovy)
        register(listOf("toml"), CodeLanguages.Toml)
    }

    private val codeFileNames: Map<String, CodeLanguage> = mapOf(
        "dockerfile" to CodeLanguages.Shell,
        "containerfile" to CodeLanguages.Shell,
        "makefile" to CodeLanguages.Shell,
        "gnumakefile" to CodeLanguages.Shell,
    )

    private val codeMimeTypes: Map<String, CodeLanguage> = mapOf(
        "application/json" to CodeLanguages.Json,
        "application/xml" to CodeLanguages.XmlHtml,
        "text/xml" to CodeLanguages.XmlHtml,
        "text/html" to CodeLanguages.XmlHtml,
        "application/xhtml+xml" to CodeLanguages.XmlHtml,
        "text/css" to CodeLanguages.Css,
        "application/javascript" to CodeLanguages.JavaScript,
        "text/javascript" to CodeLanguages.JavaScript,
        "text/x-python" to CodeLanguages.Python,
        "text/x-java-source" to CodeLanguages.Java,
        "text/x-java" to CodeLanguages.Java,
        "application/x-sh" to CodeLanguages.Shell,
        "application/x-shellscript" to CodeLanguages.Shell,
        "application/yaml" to CodeLanguages.Yaml,
        "text/yaml" to CodeLanguages.Yaml,
        "application/x-yaml" to CodeLanguages.Yaml,
        "application/sql" to CodeLanguages.Sql,
        "application/toml" to CodeLanguages.Toml,
    )

    fun detect(fileName: String, mimeType: String?): PreviewDescriptor {
        val baseName = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringAfterLast(':')
            .lowercase(Locale.ROOT)
        val extension = if (baseName.lastIndexOf('.') > 0) {
            baseName.substring(baseName.lastIndexOf('.') + 1)
        } else {
            ""
        }
        val normalizedMime = mimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
            .orEmpty()

        if (extension in markdownExtensions || normalizedMime in markdownMimeTypes) {
            return PreviewDescriptor(PreviewKind.MARKDOWN)
        }
        codeFileNames[baseName]?.let { return PreviewDescriptor(PreviewKind.CODE, it) }
        codeExtensions[extension]?.let { return PreviewDescriptor(PreviewKind.CODE, it) }
        codeMimeTypes[normalizedMime]?.let { return PreviewDescriptor(PreviewKind.CODE, it) }
        return PreviewDescriptor(PreviewKind.PLAIN)
    }

    fun excerpt(content: String, maxChars: Int = MAX_PREVIEW_CHARS): PreviewExcerpt {
        val total = content.length
        if (maxChars >= total) {
            return PreviewExcerpt(content, truncated = false, totalChars = total)
        }
        var cut = maxChars.coerceAtLeast(0)
        cut = avoidSurrogateSplit(content, cut)
        if (cut > 0) {
            val searchStart = (cut - NEWLINE_SEARCH_WINDOW).coerceAtLeast(0)
            val newline = content.lastIndexOf('\n', cut - 1)
            if (newline >= searchStart) {
                cut = avoidSurrogateSplit(content, newline + 1)
            }
        }
        return PreviewExcerpt(
            text = content.substring(0, cut),
            truncated = true,
            totalChars = total,
        )
    }

    private fun avoidSurrogateSplit(content: String, index: Int): Int {
        var cut = index.coerceIn(0, content.length)
        if (cut > 0 && cut < content.length) {
            val before = content[cut - 1]
            val after = content[cut]
            if (before.isHighSurrogate() && after.isLowSurrogate()) {
                cut -= 1
            }
        }
        return cut
    }
}
