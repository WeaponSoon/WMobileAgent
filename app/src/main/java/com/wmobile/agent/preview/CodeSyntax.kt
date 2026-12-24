package com.wmobile.agent.preview

import java.util.Locale

enum class SyntaxTokenType { KEYWORD, STRING, COMMENT, NUMBER, ANNOTATION }

data class SyntaxToken(
    val start: Int,
    val end: Int,
    val type: SyntaxTokenType,
)

enum class SyntaxMode { GENERIC, MARKUP, CSS }

data class CodeLanguage(
    val id: String,
    val displayName: String,
    val keywords: Set<String> = emptySet(),
    val caseInsensitiveKeywords: Boolean = false,
    val lineComments: List<String> = listOf("//"),
    val blockComments: List<Pair<String, String>> = listOf("/*" to "*/"),
    val cDirectives: Boolean = false,
    val supportsAtAnnotations: Boolean = false,
    val supportsPythonDecorators: Boolean = false,
    val backtickStrings: Boolean = false,
    val backtickEscapes: Boolean = true,
    val tripleDoubleQuoteStrings: Boolean = false,
    val tripleSingleQuoteStrings: Boolean = false,
    internal val mode: SyntaxMode = SyntaxMode.GENERIC,
) {
    internal val normalizedKeywords: Set<String> =
        if (caseInsensitiveKeywords) {
            keywords.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        } else {
            keywords
        }
}

object CodeLanguages {
    val Kotlin = CodeLanguage(
        id = "kotlin",
        displayName = "Kotlin",
        keywords = setOf(
            "abstract", "actual", "annotation", "as", "break", "by", "catch", "class",
            "companion", "const", "constructor", "continue", "crossinline", "data", "do",
            "else", "enum", "expect", "external", "false", "final", "finally", "for", "fun",
            "get", "if", "import", "in", "infix", "init", "inline", "inner", "interface",
            "internal", "is", "lateinit", "noinline", "null", "object", "open", "operator",
            "out", "override", "package", "private", "protected", "public", "reified",
            "return", "sealed", "set", "super", "suspend", "tailrec", "this", "throw",
            "true", "try", "typealias", "typeof", "val", "var", "vararg", "when", "where",
            "while", "yield",
            "Any", "Unit", "Nothing", "String", "Char", "Boolean", "Int", "Long", "Short",
            "Byte", "Float", "Double", "List", "MutableList", "Map", "MutableMap", "Set",
            "MutableSet", "Array", "Pair", "Triple",
        ),
        supportsAtAnnotations = true,
        tripleDoubleQuoteStrings = true,
    )

    val Java = CodeLanguage(
        id = "java",
        displayName = "Java",
        keywords = setOf(
            "abstract", "assert", "break", "case", "catch", "class", "const", "continue",
            "default", "do", "else", "enum", "extends", "final", "finally", "for", "goto",
            "if", "implements", "import", "instanceof", "interface", "native", "new",
            "package", "private", "protected", "public", "return", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try",
            "volatile", "while", "true", "false", "null", "var", "record", "sealed",
            "permits", "yield",
            "void", "boolean", "byte", "char", "short", "int", "long", "float", "double",
            "String", "Object", "Integer", "Long", "Boolean", "Double", "Float", "List",
            "Map", "Set",
        ),
        supportsAtAnnotations = true,
        tripleDoubleQuoteStrings = true,
    )

    val Python = CodeLanguage(
        id = "python",
        displayName = "Python",
        keywords = setOf(
            "and", "as", "assert", "async", "await", "break", "class", "continue", "def",
            "del", "elif", "else", "except", "False", "finally", "for", "from", "global",
            "if", "import", "in", "is", "lambda", "None", "nonlocal", "not", "or", "pass",
            "raise", "return", "True", "try", "while", "with", "yield", "match", "case",
            "self", "cls",
            "int", "float", "str", "bool", "list", "dict", "set", "tuple", "bytes",
            "object", "print", "len", "range", "open", "super", "property",
        ),
        lineComments = listOf("#"),
        blockComments = emptyList(),
        supportsPythonDecorators = true,
        tripleDoubleQuoteStrings = true,
        tripleSingleQuoteStrings = true,
    )

    val JavaScript = CodeLanguage(
        id = "javascript",
        displayName = "JavaScript",
        keywords = setOf(
            "async", "await", "break", "case", "catch", "class", "const", "continue",
            "debugger", "default", "delete", "do", "else", "export", "extends", "finally",
            "for", "function", "if", "import", "in", "instanceof", "let", "new", "of",
            "return", "static", "super", "switch", "this", "throw", "try", "typeof", "var",
            "void", "while", "with", "yield", "true", "false", "null", "undefined", "NaN",
            "Infinity",
            "String", "Number", "Boolean", "Object", "Array", "Map", "Set", "Promise",
            "console",
        ),
        backtickStrings = true,
    )

    val TypeScript = JavaScript.copy(
        id = "typescript",
        displayName = "TypeScript",
        keywords = JavaScript.keywords + setOf(
            "interface", "type", "enum", "namespace", "declare", "abstract", "implements",
            "private", "protected", "public", "readonly", "as", "is", "keyof", "infer",
            "satisfies", "unknown", "never", "any", "number", "boolean", "string", "symbol",
            "bigint", "module",
        ),
        supportsAtAnnotations = true,
    )

    val Json = CodeLanguage(
        id = "json",
        displayName = "JSON",
        keywords = setOf("true", "false", "null"),
        lineComments = listOf("//"),
        blockComments = listOf("/*" to "*/"),
    )

    val XmlHtml = CodeLanguage(
        id = "xml",
        displayName = "HTML/XML",
        lineComments = emptyList(),
        blockComments = emptyList(),
        mode = SyntaxMode.MARKUP,
    )

    val Css = CodeLanguage(
        id = "css",
        displayName = "CSS",
        lineComments = emptyList(),
        blockComments = listOf("/*" to "*/"),
        mode = SyntaxMode.CSS,
    )

    val Shell = CodeLanguage(
        id = "shell",
        displayName = "Shell",
        keywords = setOf(
            "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until",
            "case", "esac", "function", "select", "time", "coproc", "export", "local",
            "readonly", "declare", "typeset", "unset", "set", "shift", "return", "exit",
            "break", "continue", "source", "alias", "trap", "true", "false", "echo",
            "printf", "cd", "pwd", "read", "test",
        ),
        lineComments = listOf("#"),
        blockComments = emptyList(),
        backtickStrings = true,
    )

    val C = CodeLanguage(
        id = "c",
        displayName = "C",
        keywords = setOf(
            "auto", "break", "case", "char", "const", "continue", "default", "do", "double",
            "else", "enum", "extern", "float", "for", "goto", "if", "inline", "int", "long",
            "register", "restrict", "return", "short", "signed", "sizeof", "static", "struct",
            "switch", "typedef", "union", "unsigned", "void", "volatile", "while",
            "NULL", "true", "false", "bool", "size_t", "uint8_t", "uint16_t", "uint32_t",
            "uint64_t", "int8_t", "int16_t", "int32_t", "int64_t",
        ),
        cDirectives = true,
    )

    val Cpp = C.copy(
        id = "cpp",
        displayName = "C++",
        keywords = C.keywords + setOf(
            "alignas", "alignof", "and", "and_eq", "asm", "bitand", "bitor", "catch",
            "class", "compl", "concept", "consteval", "constexpr", "constinit", "const_cast",
            "co_await", "co_return", "co_yield", "decltype", "delete", "dynamic_cast",
            "explicit", "export", "friend", "mutable", "namespace", "new", "noexcept", "not",
            "not_eq", "nullptr", "operator", "or", "or_eq", "private", "protected", "public",
            "reinterpret_cast", "requires", "static_assert", "static_cast", "template",
            "this", "thread_local", "throw", "try", "typeid", "typename", "using", "virtual",
            "wchar_t", "xor", "xor_eq", "override", "final", "string", "vector", "map",
            "set", "unique_ptr", "shared_ptr",
        ),
    )

    val CSharp = CodeLanguage(
        id = "csharp",
        displayName = "C#",
        keywords = setOf(
            "abstract", "as", "base", "bool", "break", "byte", "case", "catch", "char",
            "checked", "class", "const", "continue", "decimal", "default", "delegate", "do",
            "double", "else", "enum", "event", "explicit", "extern", "false", "finally",
            "fixed", "float", "for", "foreach", "goto", "if", "implicit", "in", "int",
            "interface", "internal", "is", "lock", "long", "namespace", "new", "null",
            "object", "operator", "out", "override", "params", "private", "protected",
            "public", "readonly", "ref", "return", "sbyte", "sealed", "short", "sizeof",
            "stackalloc", "static", "string", "struct", "switch", "this", "throw", "true",
            "try", "typeof", "uint", "ulong", "unchecked", "unsafe", "ushort", "using",
            "virtual", "void", "volatile", "while", "async", "await", "var", "record",
            "init", "required", "with",
        ),
        cDirectives = true,
    )

    val Go = CodeLanguage(
        id = "go",
        displayName = "Go",
        keywords = setOf(
            "break", "case", "chan", "const", "continue", "default", "defer", "else",
            "fallthrough", "for", "func", "go", "goto", "if", "import", "interface", "map",
            "package", "range", "return", "select", "struct", "switch", "type", "var",
            "true", "false", "nil", "iota",
            "bool", "byte", "complex64", "complex128", "error", "float32", "float64",
            "int", "int8", "int16", "int32", "int64", "rune", "string", "uint", "uint8",
            "uint16", "uint32", "uint64", "uintptr", "any", "make", "new", "len", "cap",
            "append", "copy", "delete", "panic", "recover", "print", "println",
        ),
        backtickStrings = true,
        backtickEscapes = false,
    )

    val Rust = CodeLanguage(
        id = "rust",
        displayName = "Rust",
        keywords = setOf(
            "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else",
            "enum", "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop",
            "match", "mod", "move", "mut", "pub", "ref", "return", "self", "Self", "static",
            "struct", "super", "trait", "true", "type", "unsafe", "use", "where", "while",
            "abstract", "become", "box", "do", "final", "macro", "override", "priv", "try",
            "typeof", "unsized", "virtual", "yield",
            "bool", "char", "str", "String", "i8", "i16", "i32", "i64", "i128", "isize",
            "u8", "u16", "u32", "u64", "u128", "usize", "f32", "f64", "Vec", "Option",
            "Result", "Box", "Some", "None", "Ok", "Err",
        ),
    )

    val Swift = CodeLanguage(
        id = "swift",
        displayName = "Swift",
        keywords = setOf(
            "associatedtype", "class", "deinit", "enum", "extension", "fileprivate", "func",
            "import", "init", "inout", "internal", "let", "open", "operator", "private",
            "protocol", "public", "rethrows", "static", "struct", "subscript", "typealias",
            "var", "break", "case", "continue", "default", "defer", "do", "else",
            "fallthrough", "for", "guard", "if", "in", "repeat", "return", "switch",
            "where", "while", "as", "catch", "false", "is", "nil", "super", "self", "Self",
            "throw", "throws", "true", "try", "async", "await", "some", "any",
            "Int", "Float", "Double", "Bool", "String", "Character", "Array", "Dictionary",
            "Set", "Optional", "Void", "Any",
        ),
        supportsAtAnnotations = true,
        tripleDoubleQuoteStrings = true,
    )

    val Sql = CodeLanguage(
        id = "sql",
        displayName = "SQL",
        caseInsensitiveKeywords = true,
        keywords = setOf(
            "select", "from", "where", "insert", "into", "values", "update", "set", "delete",
            "create", "table", "drop", "alter", "add", "column", "index", "view", "trigger",
            "procedure", "database", "schema", "join", "inner", "left", "right", "full",
            "outer", "cross", "on", "as", "and", "or", "not", "null", "is", "in", "like",
            "between", "exists", "group", "by", "order", "having", "limit", "offset", "union",
            "all", "distinct", "case", "when", "then", "else", "end", "primary", "key",
            "foreign", "references", "unique", "check", "default", "constraint", "asc",
            "desc", "true", "false", "count", "sum", "avg", "min", "max", "coalesce",
            "integer", "int", "bigint", "smallint", "varchar", "char", "text", "boolean",
            "date", "timestamp", "decimal", "numeric", "float", "double", "real", "blob",
            "begin", "commit", "rollback", "transaction", "grant", "revoke", "with",
        ),
        lineComments = listOf("--"),
        blockComments = listOf("/*" to "*/"),
    )

    val Yaml = CodeLanguage(
        id = "yaml",
        displayName = "YAML",
        caseInsensitiveKeywords = true,
        keywords = setOf("true", "false", "null", "yes", "no", "on", "off", "~"),
        lineComments = listOf("#"),
        blockComments = emptyList(),
    )

    val Groovy = CodeLanguage(
        id = "groovy",
        displayName = "Groovy/Gradle",
        keywords = setOf(
            "abstract", "as", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "def", "default", "do", "double", "else", "enum",
            "extends", "false", "final", "finally", "float", "for", "goto", "if",
            "implements", "import", "in", "instanceof", "int", "interface", "long",
            "native", "new", "null", "package", "private", "protected", "public", "return",
            "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "threadsafe", "throw", "throws", "trait", "transient", "true", "try", "var",
            "void", "volatile", "while",
        ),
        supportsAtAnnotations = true,
        tripleDoubleQuoteStrings = true,
        tripleSingleQuoteStrings = true,
    )

    val Toml = CodeLanguage(
        id = "toml",
        displayName = "TOML",
        keywords = setOf("true", "false", "inf", "nan"),
        lineComments = listOf("#"),
        blockComments = emptyList(),
        tripleDoubleQuoteStrings = true,
        tripleSingleQuoteStrings = true,
    )

    val all: List<CodeLanguage> = listOf(
        Kotlin, Java, Python, JavaScript, TypeScript, Json, XmlHtml, Css, Shell, C, Cpp,
        CSharp, Go, Rust, Swift, Sql, Yaml, Groovy, Toml,
    )

    fun byId(id: String): CodeLanguage? = all.firstOrNull { it.id == id }
}

object CodeSyntaxHighlighter {
    fun highlight(text: String, language: CodeLanguage): List<SyntaxToken> {
        if (text.isEmpty()) return emptyList()
        return when (language.mode) {
            SyntaxMode.MARKUP -> highlightMarkup(text)
            SyntaxMode.CSS -> highlightCss(text)
            SyntaxMode.GENERIC -> highlightGeneric(text, language)
        }
    }

    private fun highlightGeneric(text: String, language: CodeLanguage): List<SyntaxToken> {
        val tokens = ArrayList<SyntaxToken>()
        val n = text.length
        var i = 0
        var lineOnlyWhitespace = true

        fun advanceTo(newIndex: Int) {
            val end = newIndex.coerceAtMost(n)
            var p = i
            while (p < end) {
                val ch = text[p]
                if (ch == '\n') {
                    lineOnlyWhitespace = true
                } else if (!ch.isWhitespace()) {
                    lineOnlyWhitespace = false
                }
                p++
            }
            i = end
        }

        fun emit(start: Int, end: Int, type: SyntaxTokenType) {
            if (end > start) tokens.add(SyntaxToken(start, end, type))
        }

        while (i < n) {
            val c = text[i]

            var consumedComment = false
            for (prefix in language.lineComments) {
                if (text.startsWith(prefix, i)) {
                    val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                    emit(i, end, SyntaxTokenType.COMMENT)
                    advanceTo(end)
                    consumedComment = true
                    break
                }
            }
            if (consumedComment) continue

            for ((open, close) in language.blockComments) {
                if (text.startsWith(open, i)) {
                    val closeIndex = text.indexOf(close, i + open.length)
                    val end = if (closeIndex < 0) n else closeIndex + close.length
                    emit(i, end, SyntaxTokenType.COMMENT)
                    advanceTo(end)
                    consumedComment = true
                    break
                }
            }
            if (consumedComment) continue

            if (language.cDirectives && c == '#' && lineOnlyWhitespace) {
                var end = i
                while (end < n) {
                    if (text[end] == '\n') {
                        if (end > i && text[end - 1] == '\\') {
                            end++
                            continue
                        }
                        break
                    }
                    end++
                }
                emit(i, end, SyntaxTokenType.ANNOTATION)
                advanceTo(end)
                continue
            }

            if (language.supportsAtAnnotations &&
                c == '@' &&
                i + 1 < n &&
                isIdentStart(text[i + 1])
            ) {
                val end = scanAnnotation(text, i + 1, allowColon = true)
                emit(i, end, SyntaxTokenType.ANNOTATION)
                advanceTo(end)
                continue
            }

            if (language.supportsPythonDecorators &&
                c == '@' &&
                lineOnlyWhitespace &&
                i + 1 < n &&
                isIdentStart(text[i + 1])
            ) {
                val end = scanAnnotation(text, i + 1, allowColon = false)
                emit(i, end, SyntaxTokenType.ANNOTATION)
                advanceTo(end)
                continue
            }

            if (language.tripleDoubleQuoteStrings && text.startsWith("\"\"\"", i)) {
                val end = scanUntilDelimiter(text, i + 3, "\"\"\"")
                emit(i, end, SyntaxTokenType.STRING)
                advanceTo(end)
                continue
            }

            if (language.tripleSingleQuoteStrings && text.startsWith("'''", i)) {
                val end = scanUntilDelimiter(text, i + 3, "'''")
                emit(i, end, SyntaxTokenType.STRING)
                advanceTo(end)
                continue
            }

            if (language.backtickStrings && c == '`') {
                val end = scanUntilDelimiter(text, i + 1, "`", language.backtickEscapes)
                emit(i, end, SyntaxTokenType.STRING)
                advanceTo(end)
                continue
            }

            if (c == '"' || c == '\'') {
                if (language.id == "rust" && c == '\'') {
                    val end = scanRustCharLiteral(text, i)
                    if (end != null) {
                        emit(i, end, SyntaxTokenType.STRING)
                        advanceTo(end)
                    } else {
                        advanceTo(i + 1)
                    }
                    continue
                }
                val end = scanOrdinaryString(text, i, c)
                if (end != null) {
                    emit(i, end, SyntaxTokenType.STRING)
                    advanceTo(end)
                } else {
                    advanceTo(i + 1)
                }
                continue
            }

            if (c.isDigit()) {
                val end = scanNumber(text, i)
                emit(i, end, SyntaxTokenType.NUMBER)
                advanceTo(end)
                continue
            }

            if (isIdentStart(c)) {
                var j = i + 1
                while (j < n && isIdentPart(text[j])) j++
                val word = text.substring(i, j)
                val lookup = if (language.caseInsensitiveKeywords) {
                    word.lowercase(Locale.ROOT)
                } else {
                    word
                }
                if (lookup in language.normalizedKeywords) {
                    emit(i, j, SyntaxTokenType.KEYWORD)
                }
                advanceTo(j)
                continue
            }

            advanceTo(i + 1)
        }
        return tokens
    }

    private fun highlightMarkup(text: String): List<SyntaxToken> {
        val tokens = ArrayList<SyntaxToken>()
        val n = text.length
        var i = 0

        fun emit(start: Int, end: Int, type: SyntaxTokenType) {
            if (end > start) tokens.add(SyntaxToken(start, end, type))
        }

        while (i < n) {
            if (text.startsWith("<!--", i)) {
                val close = text.indexOf("-->", i + 4)
                val end = if (close < 0) n else close + 3
                emit(i, end, SyntaxTokenType.COMMENT)
                i = end
                continue
            }
            if (text.startsWith("<![CDATA[", i, ignoreCase = true)) {
                val close = text.indexOf("]]>", i + 9)
                val end = if (close < 0) n else close + 3
                emit(i, end, SyntaxTokenType.STRING)
                i = end
                continue
            }
            if (text.startsWith("<?", i)) {
                val close = text.indexOf("?>", i + 2)
                val end = if (close < 0) n else close + 2
                emit(i, end, SyntaxTokenType.ANNOTATION)
                i = end
                continue
            }
            if (text.startsWith("<!", i)) {
                val close = text.indexOf('>', i + 2)
                val end = if (close < 0) n else close + 1
                emit(i, end, SyntaxTokenType.ANNOTATION)
                i = end
                continue
            }
            if (text[i] == '<') {
                var j = i + 1
                if (j < n && text[j] == '/') j++
                val nameStart = j
                while (j < n && isTagNameChar(text[j])) j++
                if (j > nameStart) {
                    emit(nameStart, j, SyntaxTokenType.KEYWORD)
                    var expectingValue = false
                    while (j < n) {
                        val ch = text[j]
                        if (ch == '>') {
                            j++
                            break
                        }
                        if (ch.isWhitespace()) {
                            j++
                            continue
                        }
                        if (ch == '/') {
                            j++
                            continue
                        }
                        if (ch == '=') {
                            expectingValue = true
                            j++
                            continue
                        }
                        if (ch == '"' || ch == '\'') {
                            val end = scanMarkupAttributeValue(text, j, ch)
                            emit(j, end, SyntaxTokenType.STRING)
                            expectingValue = false
                            j = end
                            continue
                        }
                        val attrStart = j
                        while (j < n) {
                            val cc = text[j]
                            if (cc.isWhitespace() || cc == '=' || cc == '>' || cc == '/' ||
                                cc == '"' || cc == '\''
                            ) {
                                break
                            }
                            j++
                        }
                        if (j > attrStart) {
                            emit(
                                attrStart,
                                j,
                                if (expectingValue) {
                                    SyntaxTokenType.STRING
                                } else {
                                    SyntaxTokenType.ANNOTATION
                                },
                            )
                            expectingValue = false
                        } else {
                            j++
                        }
                    }
                    i = j
                    continue
                }
            }
            i++
        }
        return tokens
    }

    private fun highlightCss(text: String): List<SyntaxToken> {
        val tokens = ArrayList<SyntaxToken>()
        val n = text.length
        var i = 0
        var lastSignificant: Char? = null

        fun emit(start: Int, end: Int, type: SyntaxTokenType) {
            if (end > start) tokens.add(SyntaxToken(start, end, type))
        }

        while (i < n) {
            val c = text[i]
            if (text.startsWith("/*", i)) {
                val close = text.indexOf("*/", i + 2)
                val end = if (close < 0) n else close + 2
                emit(i, end, SyntaxTokenType.COMMENT)
                i = end
                continue
            }
            if (text.startsWith("//", i) && (i == 0 || text[i - 1].isWhitespace())) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                emit(i, end, SyntaxTokenType.COMMENT)
                i = end
                continue
            }
            if (c == '"' || c == '\'') {
                val end = scanOrdinaryString(text, i, c)
                if (end != null) {
                    emit(i, end, SyntaxTokenType.STRING)
                    i = end
                } else {
                    i++
                }
                continue
            }
            if (c == '@' && i + 1 < n && isCssIdentStart(text[i + 1])) {
                var j = i + 2
                while (j < n && isCssIdentPart(text[j])) j++
                emit(i, j, SyntaxTokenType.KEYWORD)
                lastSignificant = text[j - 1]
                i = j
                continue
            }
            if (c.isDigit() || (c == '.' && i + 1 < n && text[i + 1].isDigit()) ||
                (c == '-' && i + 1 < n && text[i + 1].isDigit())
            ) {
                val start = i
                val digitsStart = if (c == '-') i + 1 else i
                val end = scanNumber(text, digitsStart)
                emit(start, end, SyntaxTokenType.NUMBER)
                lastSignificant = text[end - 1]
                i = end
                continue
            }
            if (isCssIdentStart(c)) {
                var j = i + 1
                while (j < n && isCssIdentPart(text[j])) j++
                var lookahead = j
                while (lookahead < n && text[lookahead].isWhitespace()) lookahead++
                val isProperty = lookahead < n &&
                    text[lookahead] == ':' &&
                    (lastSignificant == '{' || lastSignificant == ';')
                if (isProperty) {
                    emit(i, j, SyntaxTokenType.ANNOTATION)
                }
                lastSignificant = text[j - 1]
                i = j
                continue
            }
            if (!c.isWhitespace()) lastSignificant = c
            i++
        }
        return tokens
    }

    private fun scanAnnotation(text: String, start: Int, allowColon: Boolean): Int {
        val n = text.length
        var j = start
        while (j < n) {
            val ch = text[j]
            if (isIdentPart(ch)) {
                j++
            } else if ((ch == '.' || (allowColon && ch == ':')) &&
                j + 1 < n &&
                isIdentStart(text[j + 1])
            ) {
                j++
            } else {
                break
            }
        }
        return j
    }

    private fun scanUntilDelimiter(
        text: String,
        start: Int,
        delimiter: String,
        allowEscapes: Boolean = false,
    ): Int {
        val n = text.length
        var j = start
        while (j < n) {
            if (allowEscapes && text[j] == '\\' && j + 1 < n) {
                j += 2
                continue
            }
            if (text.startsWith(delimiter, j)) return j + delimiter.length
            j++
        }
        return n
    }

    private fun scanOrdinaryString(text: String, start: Int, quote: Char): Int? {
        val n = text.length
        var j = start + 1
        while (j < n) {
            val ch = text[j]
            if (ch == '\\') {
                if (j + 1 >= n) return j + 1
                if (text[j + 1] == '\n') return j + 1
                j += 2
                continue
            }
            if (ch == quote) return j + 1
            if (ch == '\n') {
                return if (j > start + 1) j else null
            }
            j++
        }
        return if (j > start + 1) j else null
    }

    private fun scanRustCharLiteral(text: String, start: Int): Int? {
        val n = text.length
        if (start + 1 >= n) return null
        if (text[start + 1] == '\\') {
            var j = start + 2
            val limit = (start + 12).coerceAtMost(n)
            while (j < limit) {
                val ch = text[j]
                if (ch == '\'') return j + 1
                if (ch == '\n') return null
                j++
            }
            return null
        }
        val codePoint = text.codePointAt(start + 1)
        val after = start + 1 + Character.charCount(codePoint)
        if (after < n && text[after] == '\'') return after + 1
        return null
    }

    private fun scanMarkupAttributeValue(text: String, start: Int, quote: Char): Int {
        val n = text.length
        var j = start + 1
        while (j < n) {
            if (text[j] == quote) return j + 1
            j++
        }
        return n
    }

    private fun scanNumber(text: String, start: Int): Int {
        val n = text.length
        var i = start
        if (i + 1 < n && text[i] == '0') {
            val marker = text[i + 1].lowercaseChar()
            if (marker == 'x' || marker == 'b' || marker == 'o') {
                var j = i + 2
                while (j < n && isDigitForBase(text[j], marker)) j++
                if (j > i + 2) {
                    return scanNumberSuffix(text, j)
                }
            }
        }
        while (i < n && (text[i].isDigit() || text[i] == '_')) i++
        if (i + 1 < n && text[i] == '.' && text[i + 1].isDigit()) {
            i++
            while (i < n && (text[i].isDigit() || text[i] == '_')) i++
        }
        if (i < n && (text[i] == 'e' || text[i] == 'E')) {
            var exp = i + 1
            if (exp < n && (text[exp] == '+' || text[exp] == '-')) exp++
            if (exp < n && text[exp].isDigit()) {
                var k = exp
                while (k < n && (text[k].isDigit() || text[k] == '_')) k++
                i = k
            }
        }
        return scanNumberSuffix(text, i)
    }

    private fun scanNumberSuffix(text: String, start: Int): Int {
        var i = start
        val n = text.length
        while (i < n && (text[i].isLetterOrDigit() || text[i] == '_')) i++
        return i
    }

    private fun isDigitForBase(ch: Char, baseMarker: Char): Boolean = when (baseMarker) {
        'x' -> ch.isDigit() || ch.lowercaseChar() in 'a'..'f' || ch == '_'
        'b' -> ch == '0' || ch == '1' || ch == '_'
        else -> ch in '0'..'7' || ch == '_'
    }

    private fun isIdentStart(ch: Char): Boolean = ch.isLetter() || ch == '_' || ch == '$'

    private fun isIdentPart(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_' || ch == '$'

    private fun isCssIdentStart(ch: Char): Boolean = ch.isLetter() || ch == '_' || ch == '-'

    private fun isCssIdentPart(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '-'

    private fun isTagNameChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == ':' || ch == '.'
}
