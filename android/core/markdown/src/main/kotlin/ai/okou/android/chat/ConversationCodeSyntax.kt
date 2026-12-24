package ai.okou.android.chat

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import java.util.Locale

private enum class CodeGrammar(words: String = "", val comment: String? = null) {
    Json("true false null"),
    Jsonc("true false null", "//"),
    Proto(
        "syntax package import public weak option message enum service rpc returns stream " +
            "oneof reserved repeated optional required map string bytes bool int32 int64 uint32 " +
            "uint64 double float true false",
        "//",
    ),
    Graphql(
        "query mutation subscription fragment on schema type input interface implements " +
            "union enum scalar directive extend true false null",
        "#",
    ),
    Hcl(
        "terraform provider resource data module variable output locals for in if true false null",
        "//",
    ),
    Dart(
        "abstract as async await break case catch class const continue default do dynamic else " +
            "enum export extends false final for if implements import in is late mixin new null " +
            "override required return static super switch this throw true try var void while yield",
        "//",
    ),
    Php(
        "abstract as break case catch class const continue default echo else elseif extends false " +
            "final for foreach function if implements include interface namespace new null private " +
            "protected public require return static switch throw trait true try use while",
        "//",
    ),
    PowerShell(
        "begin break catch class continue default do else elseif end exit filter finally for " +
            "foreach function if in param process return switch throw trap try until while",
        "#",
    ),
    Kotlin(
        "as break class continue do else false for fun if in interface is null object package " +
            "return super this throw true try typealias val var when while by catch finally " +
            "import override private public internal protected suspend data sealed companion",
        "//",
    ),
    JavaScript(
        "async await break case catch class const continue default delete do else export extends " +
            "false finally for from function if import in instanceof let new null of return " +
            "super switch this throw true try typeof undefined var void while yield interface " +
            "type enum implements readonly as satisfies",
        "//",
    ),
    Python(
        "and as assert async await break class continue def del elif else except False finally " +
            "for from global if import in is lambda None nonlocal not or pass raise return " +
            "True try while with yield",
        "#",
    ),
    Jsx(comment = "//"),
    Java(
        "abstract assert boolean break byte case catch char class const continue default do " +
            "double else enum extends false final finally float for if implements import " +
            "instanceof int interface long native new null package private protected public record " +
            "return short static strictfp super switch synchronized this throw throws transient " +
            "true try var void volatile while yield",
        "//",
    ),
    Rust(
        "as async await break const continue crate dyn else enum extern false fn for if impl " +
            "in let loop match mod move mut pub ref return self Self static struct super trait " +
            "true type unsafe use where while",
        "//",
    ),
    Go(
        "break case chan const continue default defer else fallthrough false for func go goto " +
            "if import interface map nil package range return select struct switch true type var",
        "//",
    ),
    Sql(
        "add all alter and as asc avg begin between by case check column commit count create " +
            "cross database default delete desc distinct drop else end exists false foreign from " +
            "full group having if in index inner insert into is join key left like limit max min " +
            "not null offset on or order outer over partition primary references returning right " +
            "rollback select set sum table then true union unique update values view when where " +
            "with",
        "--",
    ),
    Swift(
        "actor as async await break case catch class continue default defer do else enum " +
            "extension false fileprivate final for func guard if import in init internal is let " +
            "nil open override private protocol public repeat return self static struct switch " +
            "throw throws true try var where while",
        "//",
    ),
    C(
        "auto bool break case char class const constexpr continue default delete do double " +
            "else enum explicit extern false float for friend if inline int long namespace new " +
            "nullptr operator private protected public register return short signed sizeof static " +
            "struct switch template this throw true try typedef typename union unsigned using " +
            "virtual void volatile while",
        "//",
    ),
    Shell(
        "alias break case cd continue do done echo elif else esac eval exec exit export fi for " +
            "function if in local printf read return set shift source then unset until while",
        "#",
    ),
    Ruby(
        "alias and begin break case class def defined do else elsif end ensure false for if in " +
            "module next nil not or redo rescue retry return self super then true undef unless " +
            "until when while yield require include extend attr_reader attr_writer attr_accessor",
        "#",
    ),
    CSharp(
        "abstract as async await base bool break byte case catch char checked class const " +
            "continue decimal default delegate do double else enum event explicit extern false " +
            "finally fixed float for foreach goto if implicit in int interface internal is lock " +
            "long namespace new null object operator out override params private protected public " +
            "readonly record ref return sbyte sealed short sizeof stackalloc static string struct " +
            "switch this throw true try typeof uint ulong unchecked unsafe ushort using var " +
            "virtual void volatile while",
        "//",
    ),
    Yaml(
        "true false null yes no on off",
        "#",
    ),
    Toml(
        "true false",
        "#",
    ),
    Ini(
        "true false yes no on off",
        "#",
    ),
    Dockerfile(
        "from run cmd label maintainer expose env add copy entrypoint volume user workdir arg " +
            "onbuild stopsignal healthcheck shell as",
        "#",
    ),
    Makefile(
        "ifeq ifneq ifdef ifndef else endif include sinclude export unexport override define " +
            "endef vpath",
        "#",
    ),
    Markup,
    Css,
    Markdown,
    Diff;

    val keywords = words.split(' ').toSet()
    val json
        get() = this == Json || this == Jsonc

    val blockComments
        get() = comment == "//" || this == Css || this == Sql

    val backticks
        get() = this == JavaScript || this == Jsx || this == Go || this == Shell || this == Sql

    val tripleQuotes
        get() =
            this == Python ||
                this == Kotlin ||
                this == Swift ||
                this == Toml ||
                this == Graphql ||
                this == Dart

    val keyed
        get() = this == Yaml || this == Toml || this == Css || this == Ini || this == Makefile

    val caseInsensitiveKeywords
        get() = this == Sql || this == Dockerfile || this == PowerShell || this == Php
}

private fun codeLanguage(info: String) =
    when (info.lowercase(Locale.ROOT)) {
        "js",
        "mjs",
        "cjs",
        "javascript" -> "JavaScript" to CodeGrammar.JavaScript
        "ts",
        "typescript" -> "TypeScript" to CodeGrammar.JavaScript
        "jsx" -> "JSX" to CodeGrammar.Jsx
        "tsx" -> "TSX" to CodeGrammar.Jsx
        "kt",
        "kts",
        "kotlin" -> "Kotlin" to CodeGrammar.Kotlin
        "gradle" -> "Gradle" to CodeGrammar.Kotlin
        "py",
        "python" -> "Python" to CodeGrammar.Python
        "rb",
        "ruby" -> "Ruby" to CodeGrammar.Ruby
        "json" -> "JSON" to CodeGrammar.Json
        "jsonc" -> "JSONC" to CodeGrammar.Jsonc
        "proto",
        "protobuf" -> "Protobuf" to CodeGrammar.Proto
        "graphql",
        "gql" -> "GraphQL" to CodeGrammar.Graphql
        "tf",
        "terraform" -> "Terraform" to CodeGrammar.Hcl
        "hcl" -> "HCL" to CodeGrammar.Hcl
        "dart" -> "Dart" to CodeGrammar.Dart
        "php" -> "PHP" to CodeGrammar.Php
        "ps1",
        "powershell" -> "PowerShell" to CodeGrammar.PowerShell
        "java" -> "Java" to CodeGrammar.Java
        "cs",
        "csharp" -> "C#" to CodeGrammar.CSharp
        "rs",
        "rust" -> "Rust" to CodeGrammar.Rust
        "go",
        "golang" -> "Go" to CodeGrammar.Go
        "sql" -> "SQL" to CodeGrammar.Sql
        "html",
        "htm" -> "HTML" to CodeGrammar.Markup
        "xml" -> "XML" to CodeGrammar.Markup
        "css" -> "CSS" to CodeGrammar.Css
        "scss" -> "SCSS" to CodeGrammar.Css
        "sh",
        "shell" -> "Shell" to CodeGrammar.Shell
        "bash" -> "Bash" to CodeGrammar.Shell
        "zsh" -> "Zsh" to CodeGrammar.Shell
        "yaml",
        "yml" -> "YAML" to CodeGrammar.Yaml
        "toml" -> "TOML" to CodeGrammar.Toml
        "ini" -> "INI" to CodeGrammar.Ini
        "cfg",
        "conf" -> "Config" to CodeGrammar.Ini
        "properties" -> "Properties" to CodeGrammar.Ini
        "env" -> "Env" to CodeGrammar.Ini
        "dockerfile" -> "Dockerfile" to CodeGrammar.Dockerfile
        "makefile",
        "mk" -> "Makefile" to CodeGrammar.Makefile
        "md",
        "markdown" -> "Markdown" to CodeGrammar.Markdown
        "swift" -> "Swift" to CodeGrammar.Swift
        "c",
        "h" -> "C" to CodeGrammar.C
        "cpp",
        "c++",
        "hpp",
        "cc",
        "cxx" -> "C++" to CodeGrammar.C
        "diff",
        "patch" -> "Diff" to CodeGrammar.Diff
        else -> null
    }

fun codeLanguageName(info: String): String =
    codeLanguage(info)?.first ?: if (info.equals("mermaid", ignoreCase = true)) "Mermaid" else info

fun codeHighlight(
    text: String,
    language: String?,
    colors: ColorScheme,
    background: Color,
): AnnotatedString {
    val grammar = language?.let(::codeLanguage)?.second ?: return AnnotatedString(text)
    val palette = SyntaxPalette(colors, background)
    return when (grammar) {
        CodeGrammar.Diff -> palette.diff(text)
        CodeGrammar.Markdown -> palette.markdown(text)
        else -> palette.source(text, grammar)
    }
}

/**
 * The colours iOS code blocks use: the default highlighter theme of the Textual library, whose
 * keywords are semibold. They follow the [background] and not the app's scheme, whose neutral roles
 * would leave keywords and numbers in the colour of plain text.
 */
private class SyntaxPalette(colors: ColorScheme, background: Color) {
    private val inks = if (background.luminance() > 0.5f) LightSyntaxInks else DarkSyntaxInks
    private val ink = { color: Color ->
        SpanStyle(color = codeInk(color, background, colors.onSurface))
    }
    val keyword = ink(inks.keyword).copy(fontWeight = FontWeight.SemiBold)
    val string = ink(inks.string)
    val number = ink(inks.number)
    val comment = ink(inks.comment)
    val inserted = ink(inks.inserted)
    val deleted = ink(inks.deleted)
}

private class SyntaxInks(
    val keyword: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
    val inserted: Color,
    val deleted: Color,
)

private val LightSyntaxInks =
    SyntaxInks(
        keyword = Color(red = 0.607592f, green = 0.137526f, blue = 0.576284f),
        string = Color(red = 0.77f, green = 0.102f, blue = 0.086f),
        number = Color(red = 0.11f, green = 0f, blue = 0.81f),
        comment = Color(red = 0.36526f, green = 0.421879f, blue = 0.475154f),
        inserted = Color(red = 0.203922f, green = 0.780392f, blue = 0.34902f),
        deleted = Color(red = 1f, green = 0.219608f, blue = 0.235294f),
    )

private val DarkSyntaxInks =
    SyntaxInks(
        keyword = Color(red = 0.988394f, green = 0.37355f, blue = 0.638329f),
        string = Color(red = 0.989117f, green = 0.41558f, blue = 0.365684f),
        number = Color(red = 0.814983f, green = 0.749393f, blue = 0.412334f),
        comment = Color(red = 0.423943f, green = 0.474618f, blue = 0.525183f),
        inserted = Color(red = 0.188235f, green = 0.819608f, blue = 0.345098f),
        deleted = Color(red = 1f, green = 0.258824f, blue = 0.270588f),
    )

private fun SyntaxPalette.diff(text: String) = buildAnnotatedString {
    append(text)
    var start = 0
    while (start < text.length) {
        val end = text.lineEnd(start)
        val style =
            when (text[start]) {
                '+' -> inserted
                '-' -> deleted
                '@' -> number
                ' ',
                '\n' -> null
                else -> comment
            }
        if (style != null) addStyle(style, start, end)
        start = end + 1
    }
}

private fun SyntaxPalette.markdown(text: String) = buildAnnotatedString {
    append(text)
    var index = 0
    while (index < text.length) {
        val start = index
        val char = text[index]
        val lineStart = start == 0 || text[start - 1] == '\n'
        val style =
            when {
                lineStart && (char == '#' || char == '>' || text.startsWith("```", start)) -> {
                    index = text.lineEnd(start)
                    if (char == '>') comment else keyword
                }
                char == '`' -> {
                    index = text.quotedCodeEnd(start, char, false, multiline = false)
                    string
                }
                else -> {
                    index++
                    if (char in "*_[]~" || (lineStart && char in "-+")) number else null
                }
            }
        if (style != null) addStyle(style, start, index)
    }
}

private fun SyntaxPalette.source(text: String, grammar: CodeGrammar): AnnotatedString {
    val lineComment = grammar.comment
    val markup = grammar == CodeGrammar.Markup || grammar == CodeGrammar.Jsx
    val keywords =
        if (grammar == CodeGrammar.Jsx) CodeGrammar.JavaScript.keywords else grammar.keywords
    return buildAnnotatedString {
        append(text)
        var index = 0
        var inTag = false
        while (index < text.length) {
            val start = index
            val char = text[index]
            val next = text.getOrNull(index + 1)
            val style =
                when {
                    markup && text.startsWith("<!--", start) -> {
                        index = text.afterDelimiter("-->", start + 4)
                        comment
                    }
                    markup && char == '<' && next != null && (next.isLetter() || next in "/!?") -> {
                        inTag = true
                        index += 2
                        while (index < text.length && text[index].isMarkupName()) index++
                        keyword
                    }
                    markup && char == '>' -> {
                        index++
                        inTag = false
                        null
                    }
                    grammar == CodeGrammar.Markup && !inTag -> {
                        index++
                        null
                    }
                    (lineComment != null && text.startsWith(lineComment, index)) ||
                        (char == '#' &&
                            (grammar == CodeGrammar.Hcl || grammar == CodeGrammar.Php)) ||
                        (grammar == CodeGrammar.Ini && char == ';') -> {
                        index = text.lineEnd(start)
                        comment
                    }
                    grammar.blockComments && text.startsWith("/*", index) -> {
                        index = text.afterDelimiter("*/", index + 2)
                        comment
                    }
                    (grammar == CodeGrammar.Toml || grammar == CodeGrammar.Ini) &&
                        char == '[' &&
                        text.isLineStartAfterSpaces(start) -> {
                        index = text.lineEnd(start)
                        keyword
                    }
                    grammar == CodeGrammar.Rust &&
                        char == '\'' &&
                        next?.isLetter() == true &&
                        text.getOrNull(start + 2) != '\'' -> {
                        index++
                        null
                    }
                    char == '"' ||
                        (char == '\'' && !grammar.json) ||
                        char == '`' && grammar.backticks -> {
                        val triple =
                            grammar.tripleQuotes &&
                                next == char &&
                                text.getOrNull(index + 2) == char
                        index = text.quotedCodeEnd(index, char, triple)
                        if (grammar.json && text.afterSpaces(index) == ':') {
                            keyword
                        } else {
                            string
                        }
                    }
                    (grammar.json && char == '-' && next?.isDigit() == true) ||
                        char.isDigit() ||
                        (grammar == CodeGrammar.Css && char == '#') -> {
                        index++
                        while (
                            index < text.length &&
                                (text[index].isLetterOrDigit() ||
                                    text[index] == '_' ||
                                    text[index] == '.' ||
                                    (grammar.json &&
                                        (text[index] == '-' || text[index] == '+') &&
                                        (text[index - 1] == 'e' || text[index - 1] == 'E')))
                        ) index++
                        number
                    }
                    char.isLetter() ||
                        char == '_' ||
                        char == '$' ||
                        (grammar == CodeGrammar.C && char == '#') ||
                        (grammar == CodeGrammar.Makefile &&
                            char == '.' &&
                            text.isLineStartAfterSpaces(start)) -> {
                        index++
                        while (
                            index < text.length &&
                                (text[index].isLetterOrDigit() ||
                                    text[index] == '_' ||
                                    text[index] == '$' ||
                                    grammar.keyed && text[index] == '-' ||
                                    ((grammar == CodeGrammar.Ini ||
                                        grammar == CodeGrammar.Makefile) && text[index] == '.'))
                        ) index++
                        val word = text.substring(start, index)
                        val separator =
                            if (grammar.keyed || inTag) text.afterSpaces(index) else null
                        val keywordWord =
                            if (grammar.caseInsensitiveKeywords) word.lowercase(Locale.ROOT)
                            else word
                        when {
                            keywordWord in keywords || (grammar == CodeGrammar.C && char == '#') ->
                                keyword
                            (grammar == CodeGrammar.Shell || grammar == CodeGrammar.Makefile) &&
                                char == '$' -> number
                            separator == '=' && (inTag || grammar == CodeGrammar.Toml) -> number
                            separator == ':' &&
                                (grammar == CodeGrammar.Yaml || grammar == CodeGrammar.Css) ->
                                keyword
                            (grammar == CodeGrammar.Ini || grammar == CodeGrammar.Makefile) &&
                                (separator == '=' || separator == ':') &&
                                text.isLineStartAfterSpaces(start) -> keyword
                            grammar == CodeGrammar.Css && separator == '{' -> string
                            else -> null
                        }
                    }
                    else -> {
                        index++
                        null
                    }
                }
            if (style != null) addStyle(style, start, index)
        }
    }
}

private fun String.lineEnd(start: Int) = indexOf('\n', start).takeIf { it >= 0 } ?: length

private fun String.afterDelimiter(delimiter: String, start: Int): Int {
    val end = indexOf(delimiter, start)
    return if (end < 0) length else end + delimiter.length
}

private fun Char.isMarkupName() = isLetterOrDigit() || this in "-:._"

private fun String.afterSpaces(start: Int): Char? {
    var index = start
    while (index < length && (this[index] == ' ' || this[index] == '\t')) index++
    return getOrNull(index)
}

private fun String.isLineStartAfterSpaces(start: Int): Boolean {
    var index = start - 1
    while (index >= 0 && (this[index] == ' ' || this[index] == '\t')) index--
    return index < 0 || this[index] == '\n'
}

private fun String.quotedCodeEnd(
    start: Int,
    quote: Char,
    triple: Boolean,
    multiline: Boolean = triple || quote == '`',
): Int {
    val delimiter = if (triple) quote.toString().repeat(3) else quote.toString()
    var index = start + delimiter.length
    while (index < length) {
        if (startsWith(delimiter, index)) return index + delimiter.length
        if (!multiline && this[index] == '\n') return index
        index += if (this[index] == '\\' && index + 1 < length) 2 else 1
    }
    return length
}

/** [ink], moved toward the text colour only as far as it takes to read on [background]. */
private fun codeInk(ink: Color, background: Color, foreground: Color): Color {
    for (step in 0 until CodeInkSteps) {
        val color = lerp(ink, foreground, step / CodeInkSteps.toFloat())
        val a = color.luminance()
        val b = background.luminance()
        if ((maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f) >= 4.5f) return color
    }
    return foreground
}

private const val CodeInkSteps = 20
