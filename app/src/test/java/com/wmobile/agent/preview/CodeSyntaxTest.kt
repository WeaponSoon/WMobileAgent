package com.wmobile.agent.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeSyntaxTest {

    @Test
    fun detectsPreviewKindsAndLanguages() {
        val markdown = TextPreviewPolicy.detect("README.md", null)
        assertEquals(PreviewKind.MARKDOWN, markdown.kind)
        assertEquals("Markdown", markdown.label)
        assertNull(markdown.language)

        assertEquals(PreviewKind.MARKDOWN, TextPreviewPolicy.detect("NOTES.MARKDOWN", "text/plain").kind)
        assertEquals(PreviewKind.MARKDOWN, TextPreviewPolicy.detect("note", "text/markdown; charset=utf-8").kind)
        assertEquals(PreviewKind.MARKDOWN, TextPreviewPolicy.detect("doc.mkd", null).kind)

        val kotlin = TextPreviewPolicy.detect("Main.kt", "text/plain")
        assertEquals(PreviewKind.CODE, kotlin.kind)
        assertEquals("kotlin", kotlin.language?.id)
        assertEquals("Kotlin", kotlin.label)
        assertEquals("kotlin", TextPreviewPolicy.detect("build.KTS", null).language?.id)
        assertEquals("python", TextPreviewPolicy.detect("script.PY", null).language?.id)
        assertEquals("typescript", TextPreviewPolicy.detect("App.tsx", null).language?.id)
        assertEquals("javascript", TextPreviewPolicy.detect("index.mjs", null).language?.id)
        assertEquals("json", TextPreviewPolicy.detect("data.json", "application/json").language?.id)
        assertEquals("xml", TextPreviewPolicy.detect("index.html", null).language?.id)
        assertEquals("xml", TextPreviewPolicy.detect("icon.svg", null).language?.id)
        assertEquals("css", TextPreviewPolicy.detect("site.scss", null).language?.id)
        assertEquals("shell", TextPreviewPolicy.detect("Dockerfile", null).language?.id)
        assertEquals("shell", TextPreviewPolicy.detect("setup.sh", null).language?.id)
        assertEquals("yaml", TextPreviewPolicy.detect("config.yml", null).language?.id)
        assertEquals("sql", TextPreviewPolicy.detect("query.sql", null).language?.id)
        assertEquals("go", TextPreviewPolicy.detect("main.go", null).language?.id)
        assertEquals("rust", TextPreviewPolicy.detect("lib.rs", null).language?.id)
        assertEquals("swift", TextPreviewPolicy.detect("App.swift", null).language?.id)
        assertEquals("csharp", TextPreviewPolicy.detect("Program.cs", null).language?.id)
        assertEquals("cpp", TextPreviewPolicy.detect("main.cpp", null).language?.id)
        assertEquals("groovy", TextPreviewPolicy.detect("build.gradle", null).language?.id)
        assertEquals("toml", TextPreviewPolicy.detect("Cargo.toml", null).language?.id)
        assertEquals("java", TextPreviewPolicy.detect("src/Main.java", null).language?.id)

        val plainTxt = TextPreviewPolicy.detect("notes.txt", "text/plain")
        assertEquals(PreviewKind.PLAIN, plainTxt.kind)
        assertEquals("纯文本", plainTxt.label)
        assertNull(plainTxt.language)

        val unknown = TextPreviewPolicy.detect("README", null)
        assertEquals(PreviewKind.PLAIN, unknown.kind)
        assertEquals("纯文本", unknown.label)
    }

    @Test
    fun excerptKeepsShortContent() {
        val content = "hello\nworld"
        val excerpt = TextPreviewPolicy.excerpt(content, maxChars = 100)
        assertEquals(content, excerpt.text)
        assertFalse(excerpt.truncated)
        assertEquals(content.length, excerpt.totalChars)

        val exact = TextPreviewPolicy.excerpt("abcde", maxChars = 5)
        assertEquals("abcde", exact.text)
        assertFalse(exact.truncated)
    }

    @Test
    fun excerptTruncatesAtLimitAndTotal() {
        val content = "a".repeat(100)
        val excerpt = TextPreviewPolicy.excerpt(content, maxChars = 40)
        assertTrue(excerpt.truncated)
        assertEquals(40, excerpt.text.length)
        assertEquals("a".repeat(40), excerpt.text)
        assertEquals(100, excerpt.totalChars)
    }

    @Test
    fun excerptPrefersNearbyNewlineBoundary() {
        val content = "line1\n" + "b".repeat(100)
        val excerpt = TextPreviewPolicy.excerpt(content, maxChars = 12)
        assertTrue(excerpt.truncated)
        assertEquals("line1\n", excerpt.text)
        assertTrue(excerpt.text.length <= 12)
        assertEquals(content.length, excerpt.totalChars)

        val farNewline = "a".repeat(5000) + "\n" + "b".repeat(5000)
        val beyondWindow = TextPreviewPolicy.excerpt(farNewline, maxChars = 4900)
        assertTrue(beyondWindow.truncated)
        assertEquals(4900, beyondWindow.text.length)
        assertFalse(beyondWindow.text.contains('\n'))

        val withinWindow = TextPreviewPolicy.excerpt(farNewline, maxChars = 5005)
        assertTrue(withinWindow.truncated)
        assertEquals(5001, withinWindow.text.length)
        assertTrue(withinWindow.text.endsWith("\n"))
    }

    @Test
    fun excerptNeverSplitsSurrogatePair() {
        val content = "a" + "\uD83D\uDE00" + "b".repeat(20)
        val excerpt = TextPreviewPolicy.excerpt(content, maxChars = 2)
        assertTrue(excerpt.truncated)
        assertEquals("a", excerpt.text)
        assertFalse(excerpt.text.last().isHighSurrogate())
        assertEquals(content.length, excerpt.totalChars)

        val emojiOnly = "\uD83D\uDE00".repeat(10)
        val second = TextPreviewPolicy.excerpt(emojiOnly, maxChars = 1)
        assertEquals(0, second.text.length)
        assertTrue(second.truncated)
    }

    @Test
    fun highlightsKotlinTokens() {
        val source = listOf(
            "@Composable",
            "fun Greeting(name: String): String {",
            "    val count = 42",
            "    // greet user",
            "    val block = \"\"\"line1",
            "line2\"\"\"",
            "    return \"Hello, \$name\" + count",
            "}",
        ).joinToString("\n")
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Kotlin)
        assertValidTokens(source, tokens)
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.KEYWORD).containsAll(listOf("fun", "val", "return")))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.ANNOTATION).contains("@Composable"))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.NUMBER).contains("42"))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.COMMENT).contains("// greet user"))
        val strings = tokensOf(source, tokens, SyntaxTokenType.STRING)
        assertTrue(strings.any { it.contains("line1") && it.contains("line2") })
        assertTrue(strings.contains("\"Hello, \$name\""))
    }

    @Test
    fun highlightsPythonTripleStringsDecoratorsAndComments() {
        val source = listOf(
            "@decorator",
            "def greet(name):",
            "    \"\"\"Doc",
            "    string\"\"\"",
            "    # note",
            "    return 7",
            "",
            "value = f\"Hello {name}\"  # trailing",
        ).joinToString("\n")
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Python)
        assertValidTokens(source, tokens)
        assertEquals(listOf("@decorator"), tokensOf(source, tokens, SyntaxTokenType.ANNOTATION))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.KEYWORD).containsAll(listOf("def", "return")))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.NUMBER).contains("7"))
        val comments = tokensOf(source, tokens, SyntaxTokenType.COMMENT)
        assertTrue(comments.contains("# note"))
        assertTrue(comments.contains("# trailing"))
        val strings = tokensOf(source, tokens, SyntaxTokenType.STRING)
        assertTrue(strings.any { it.startsWith("\"\"\"Doc") && it.endsWith("string\"\"\"") })
        assertTrue(strings.contains("\"Hello {name}\""))
    }

    @Test
    fun highlightsJsonStringsBooleansAndNumbers() {
        val source = "{\"name\": \"agent\", \"enabled\": true, \"count\": 12, \"ratio\": 1.5e2}"
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Json)
        assertValidTokens(source, tokens)
        val strings = tokensOf(source, tokens, SyntaxTokenType.STRING)
        assertEquals(listOf("\"name\"", "\"agent\"", "\"enabled\"", "\"count\"", "\"ratio\""), strings)
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.KEYWORD).contains("true"))
        val numbers = tokensOf(source, tokens, SyntaxTokenType.NUMBER)
        assertTrue(numbers.containsAll(listOf("12", "1.5e2")))
    }

    @Test
    fun highlightsSqlKeywordsCaseInsensitively() {
        val source = "SeLeCt id, name FrOm users WHERE age >= 18 -- filter\n/* block */ AND active = TRUE"
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Sql)
        assertValidTokens(source, tokens)
        val keywords = tokensOf(source, tokens, SyntaxTokenType.KEYWORD)
        assertTrue(keywords.contains("SeLeCt"))
        assertTrue(keywords.contains("FrOm"))
        assertTrue(keywords.contains("WHERE"))
        assertTrue(keywords.contains("AND"))
        assertTrue(keywords.contains("TRUE"))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.NUMBER).contains("18"))
        val comments = tokensOf(source, tokens, SyntaxTokenType.COMMENT)
        assertTrue(comments.contains("-- filter"))
        assertTrue(comments.contains("/* block */"))
    }

    @Test
    fun highlightsHtmlCommentsTagsAttributesAndValues() {
        val source = "<!-- comment --><div title=\"a > b\" class=\"box\" data-id='7'>Hello &amp; <b>world</b></div>"
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.XmlHtml)
        assertValidTokens(source, tokens)
        assertEquals(listOf("<!-- comment -->"), tokensOf(source, tokens, SyntaxTokenType.COMMENT))
        val keywords = tokensOf(source, tokens, SyntaxTokenType.KEYWORD)
        assertTrue(keywords.containsAll(listOf("div", "b")))
        val annotations = tokensOf(source, tokens, SyntaxTokenType.ANNOTATION)
        assertEquals(listOf("title", "class", "data-id"), annotations)
        val strings = tokensOf(source, tokens, SyntaxTokenType.STRING)
        assertEquals(listOf("\"a > b\"", "\"box\"", "'7'"), strings)

        val cdataSource = "<root><![CDATA[<tag>raw</tag>]]></root>"
        val cdataTokens = CodeSyntaxHighlighter.highlight(cdataSource, CodeLanguages.XmlHtml)
        assertValidTokens(cdataSource, cdataTokens)
        assertTrue(tokensOf(cdataSource, cdataTokens, SyntaxTokenType.STRING).contains("<![CDATA[<tag>raw</tag>]]>"))
        assertEquals(listOf("root", "root"), tokensOf(cdataSource, cdataTokens, SyntaxTokenType.KEYWORD))
    }

    @Test
    fun highlightsCssCommentsStringsNumbersAtRulesAndProperties() {
        val source = "body { color: red; margin: 10px; /* note */ } @media (min-width: 600px) { a { background: \"red\"; } }"
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Css)
        assertValidTokens(source, tokens)
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.COMMENT).contains("/* note */"))
        val keywords = tokensOf(source, tokens, SyntaxTokenType.KEYWORD)
        assertTrue(keywords.contains("@media"))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.NUMBER).containsAll(listOf("10px", "600px")))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.STRING).contains("\"red\""))
        val annotations = tokensOf(source, tokens, SyntaxTokenType.ANNOTATION)
        assertTrue(annotations.containsAll(listOf("color", "margin", "background")))
    }

    @Test
    fun highlightsCDirectivesAsAnnotations() {
        val source = "#include <stdio.h>\nint main() { return 0; }"
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.C)
        assertValidTokens(source, tokens)
        assertEquals(listOf("#include <stdio.h>"), tokensOf(source, tokens, SyntaxTokenType.ANNOTATION))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.KEYWORD).containsAll(listOf("int", "return")))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.NUMBER).contains("0"))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.COMMENT).isEmpty())
    }

    @Test
    fun handlesRustLifetimesWithoutSwallowingLine() {
        val source = "fn borrow<'a>(value: &'a str) -> usize {\n    let n = 5;\n    let c = 'x';\n    n\n}"
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Rust)
        assertValidTokens(source, tokens)
        val strings = tokensOf(source, tokens, SyntaxTokenType.STRING)
        assertEquals(listOf("'x'"), strings)
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.KEYWORD).containsAll(listOf("fn", "let", "usize")))
        assertTrue(tokensOf(source, tokens, SyntaxTokenType.NUMBER).contains("5"))
        assertFalse(strings.any { it.contains('\n') })
    }

    @Test
    fun handlesMultilineBacktickAndUnclosedQuotes() {
        val jsSource = "const msg = `line1\nline2 \$value`;\nlet n = 3;"
        val jsTokens = CodeSyntaxHighlighter.highlight(jsSource, CodeLanguages.JavaScript)
        assertValidTokens(jsSource, jsTokens)
        val jsStrings = tokensOf(jsSource, jsTokens, SyntaxTokenType.STRING)
        assertTrue(jsStrings.contains("`line1\nline2 \$value`"))
        assertTrue(tokensOf(jsSource, jsTokens, SyntaxTokenType.KEYWORD).containsAll(listOf("const", "let")))
        assertTrue(tokensOf(jsSource, jsTokens, SyntaxTokenType.NUMBER).contains("3"))

        val goSource = "var raw = `a\\`\nfunc main() {}"
        val goTokens = CodeSyntaxHighlighter.highlight(goSource, CodeLanguages.Go)
        assertValidTokens(goSource, goTokens)
        assertTrue(tokensOf(goSource, goTokens, SyntaxTokenType.STRING).contains("`a\\`"))
        assertTrue(tokensOf(goSource, goTokens, SyntaxTokenType.KEYWORD).contains("func"))

        val unclosed = "const s = 'unterminated\nconst n = 1;"
        val unclosedTokens = CodeSyntaxHighlighter.highlight(unclosed, CodeLanguages.JavaScript)
        assertValidTokens(unclosed, unclosedTokens)
        val stringTokens = tokensOf(unclosed, unclosedTokens, SyntaxTokenType.STRING)
        assertTrue(stringTokens.none { it.contains('\n') })
        assertTrue(tokensOf(unclosed, unclosedTokens, SyntaxTokenType.NUMBER).contains("1"))
        assertTrue(tokensOf(unclosed, unclosedTokens, SyntaxTokenType.KEYWORD).contains("const"))
    }

    @Test
    fun handlesEmptyAndUnknownLanguage() {
        assertTrue(CodeSyntaxHighlighter.highlight("", CodeLanguages.Kotlin).isEmpty())
        assertTrue(CodeSyntaxHighlighter.highlight("", CodeLanguages.Java).isEmpty())

        val unknown = TextPreviewPolicy.detect("file.unknown", null)
        assertEquals(PreviewKind.PLAIN, unknown.kind)
        assertNull(unknown.language)

        val plain = PreviewDescriptor(PreviewKind.CODE, CodeLanguage("plain", "自定义"))
        assertEquals("自定义", plain.label)
        val emptyLanguage = CodeLanguage("minimal", "Minimal", lineComments = emptyList(), blockComments = emptyList())
        val source = "hello 123"
        val tokens = CodeSyntaxHighlighter.highlight(source, emptyLanguage)
        assertValidTokens(source, tokens)
        assertEquals(listOf("123"), tokensOf(source, tokens, SyntaxTokenType.NUMBER))
        assertNotNull(plain.language)
    }

    @Test
    fun highlightsLargeInputInLinearTime() {
        val line = "fun value(name: String): Int = 42 // comment\n"
        val source = line.repeat(1200)
        assertTrue(source.length >= 50_000)
        val started = System.nanoTime()
        val tokens = CodeSyntaxHighlighter.highlight(source, CodeLanguages.Kotlin)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertValidTokens(source, tokens)
        assertTrue(tokens.isNotEmpty())
        assertTrue("highlight took too long: ${elapsedMs}ms", elapsedMs < 5000)
    }

    private fun tokensOf(
        source: String,
        tokens: List<SyntaxToken>,
        type: SyntaxTokenType,
    ): List<String> = tokens.filter { it.type == type }.map { source.substring(it.start, it.end) }

    private fun assertValidTokens(source: String, tokens: List<SyntaxToken>) {
        var lastEnd = 0
        for (token in tokens) {
            assertTrue("token out of order: $token", token.start >= lastEnd)
            assertTrue("empty token: $token", token.end > token.start)
            assertTrue("token out of range: $token", token.end <= source.length)
            assertTrue("token bounds: $token", token.start >= 0)
            if (token.start > 0 && token.start < source.length) {
                assertFalse(
                    "token splits surrogate pair at start: $token",
                    source[token.start - 1].isHighSurrogate() && source[token.start].isLowSurrogate(),
                )
            }
            if (token.end > 0 && token.end < source.length) {
                assertFalse(
                    "token splits surrogate pair at end: $token",
                    source[token.end - 1].isHighSurrogate() && source[token.end].isLowSurrogate(),
                )
            }
            lastEnd = token.end
        }
    }
}
