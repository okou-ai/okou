package ai.okou.android.artifacts

import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import java.util.Locale

const val MAX_ARTIFACT_TEXT_BYTES = 256L * 1024

val documentCodeExtensionLanguages: Map<String, String> =
    mapOf(
        "xml" to "xml",
        "yaml" to "yaml",
        "yml" to "yaml",
        "toml" to "toml",
        "ini" to "ini",
        "cfg" to "cfg",
        "conf" to "conf",
        "properties" to "properties",
        "env" to "env",
        "jsonc" to "jsonc",
        "proto" to "proto",
        "graphql" to "graphql",
        "gql" to "graphql",
        "tf" to "tf",
        "hcl" to "hcl",
        "dart" to "dart",
        "php" to "php",
        "ps1" to "ps1",
        "css" to "css",
        "scss" to "scss",
        "js" to "js",
        "mjs" to "js",
        "cjs" to "js",
        "jsx" to "jsx",
        "ts" to "ts",
        "tsx" to "tsx",
        "kt" to "kt",
        "kts" to "kt",
        "gradle" to "gradle",
        "java" to "java",
        "py" to "py",
        "rb" to "rb",
        "rs" to "rs",
        "go" to "go",
        "c" to "c",
        "h" to "c",
        "cpp" to "cpp",
        "hpp" to "cpp",
        "cc" to "cpp",
        "cxx" to "cpp",
        "cs" to "cs",
        "swift" to "swift",
        "sh" to "sh",
        "bash" to "bash",
        "zsh" to "zsh",
        "sql" to "sql",
        "diff" to "diff",
        "patch" to "diff",
        "mk" to "makefile",
    )

val extensionlessCodeLanguages: Map<String, String> =
    mapOf(
        "dockerfile" to "dockerfile",
        "makefile" to "makefile",
    )

val extensionlessDocumentNames: Set<String> =
    extensionlessCodeLanguages.keys + setOf("readme", "license", "licence", "changelog", "authors")

val documentExtensionMimeTypes: Map<String, String> = buildMap {
    put("txt", "text/plain")
    put("log", "text/plain")
    put("md", "text/markdown")
    put("markdown", "text/markdown")
    put("csv", "text/csv")
    put("tsv", "text/tab-separated-values")
    put("json", "application/json")
    put("har", "application/json")
    put("geojson", "application/geo+json")
    for (ext in documentCodeExtensionLanguages.keys) {
        put(
            ext,
            when (ext) {
                "xml" -> "application/xml"
                "yaml",
                "yml" -> "text/yaml"
                "css" -> "text/css"
                "js",
                "mjs",
                "cjs" -> "text/javascript"
                else -> "text/plain"
            },
        )
    }
}

/**
 * Standalone HTML files stay outside [documentExtensionMimeTypes] so hosted/static sites keep their
 * own preview boundary, while archive entries with these extensions remain previewable as source.
 */
private val archiveOnlyDocumentMimeTypes: Map<String, String> =
    mapOf(
        "html" to "text/html",
        "htm" to "text/html",
    )

fun isArchiveDocumentExtension(extension: String): Boolean {
    val ext = extension.lowercase(Locale.ROOT)
    return ext in documentExtensionMimeTypes || ext in archiveOnlyDocumentMimeTypes
}

fun archiveDocumentMimeTypeForExtension(extension: String): String? =
    when (val ext = extension.lowercase(Locale.ROOT)) {
        "pdf" -> "application/pdf"
        else -> archiveOnlyDocumentMimeTypes[ext] ?: documentExtensionMimeTypes[ext]
    }

private val codeMimeLanguages =
    mapOf(
        "application/jsonc" to "jsonc",
        "text/jsonc" to "jsonc",
        "text/x-proto" to "proto",
        "text/x-protobuf" to "proto",
        "application/graphql" to "graphql",
        "text/graphql" to "graphql",
        "text/x-terraform" to "tf",
        "text/x-hcl" to "hcl",
        "application/dart" to "dart",
        "text/x-dart" to "dart",
        "application/x-httpd-php" to "php",
        "text/x-php" to "php",
        "text/x-powershell" to "ps1",
        "application/xml" to "xml",
        "text/xml" to "xml",
        "text/yaml" to "yaml",
        "text/x-yaml" to "yaml",
        "application/yaml" to "yaml",
        "application/x-yaml" to "yaml",
        "application/toml" to "toml",
        "text/x-toml" to "toml",
        "text/css" to "css",
        "text/javascript" to "js",
        "application/javascript" to "js",
        "application/x-javascript" to "js",
        "text/typescript" to "ts",
        "application/typescript" to "ts",
        "text/x-typescript" to "ts",
        "text/x-python" to "py",
        "application/x-python-code" to "py",
        "text/x-kotlin" to "kt",
        "text/x-java-source" to "java",
        "text/x-java" to "java",
        "text/x-rust" to "rs",
        "text/x-go" to "go",
        "text/x-c" to "c",
        "text/x-csrc" to "c",
        "text/x-chdr" to "c",
        "text/x-c++" to "cpp",
        "text/x-c++src" to "cpp",
        "text/x-c++hdr" to "cpp",
        "text/x-csharp" to "cs",
        "text/x-swift" to "swift",
        "text/x-ruby" to "rb",
        "application/x-ruby" to "rb",
        "application/x-sh" to "sh",
        "text/x-sh" to "sh",
        "text/x-shellscript" to "sh",
        "application/sql" to "sql",
        "text/x-sql" to "sql",
        "text/x-diff" to "diff",
        "text/x-patch" to "diff",
        "text/x-ini" to "ini",
        "text/x-properties" to "properties",
        "text/x-makefile" to "makefile",
        "text/x-dockerfile" to "dockerfile",
    )

private val jsonDocumentTypes = setOf("application/json", "text/json", "application/geo+json")

private val documentTypes =
    setOf(
        "text/plain",
        "text/markdown",
        "text/x-markdown",
        "text/csv",
        "text/comma-separated-values",
        "text/tab-separated-values",
    ) + jsonDocumentTypes + codeMimeLanguages.keys

private val markdownExtensions = setOf("md", "markdown")

sealed interface ArtifactDocumentFormat {
    data object PlainText : ArtifactDocumentFormat

    data object Markdown : ArtifactDocumentFormat

    data object Csv : ArtifactDocumentFormat

    data object Tsv : ArtifactDocumentFormat

    data object Json : ArtifactDocumentFormat

    data class Code(val language: String) : ArtifactDocumentFormat
}

fun isPreviewableDocument(contentType: String, filename: String): Boolean =
    artifactFileTypeForFilename(contentType, filename) in documentTypes

fun artifactDocumentFormat(contentType: String, filename: String): ArtifactDocumentFormat {
    val type = artifactFileTypeForFilename(contentType, filename)
    val extension = filename.fileExtension()
    val baseName = filename.basename().lowercase(Locale.ROOT)
    return when (type) {
        "text/markdown",
        "text/x-markdown" -> ArtifactDocumentFormat.Markdown
        "text/csv",
        "text/comma-separated-values" -> ArtifactDocumentFormat.Csv
        "text/tab-separated-values" -> ArtifactDocumentFormat.Tsv
        in jsonDocumentTypes ->
            if (extension == "jsonc") ArtifactDocumentFormat.Code("jsonc")
            else ArtifactDocumentFormat.Json
        "text/html" -> ArtifactDocumentFormat.Code("html")
        in codeMimeLanguages -> ArtifactDocumentFormat.Code(codeMimeLanguages.getValue(type))
        "text/plain",
        FALLBACK_BINARY_MIME_TYPE,
        "" ->
            when {
                extension in markdownExtensions -> ArtifactDocumentFormat.Markdown
                extension == "csv" -> ArtifactDocumentFormat.Csv
                extension == "tsv" -> ArtifactDocumentFormat.Tsv
                documentExtensionMimeTypes[extension] in jsonDocumentTypes ->
                    ArtifactDocumentFormat.Json
                extension == "html" || extension == "htm" -> ArtifactDocumentFormat.Code("html")
                extension in documentCodeExtensionLanguages ->
                    ArtifactDocumentFormat.Code(documentCodeExtensionLanguages.getValue(extension))
                extension.isEmpty() && baseName in extensionlessCodeLanguages ->
                    ArtifactDocumentFormat.Code(extensionlessCodeLanguages.getValue(baseName))
                else -> ArtifactDocumentFormat.PlainText
            }
        else -> ArtifactDocumentFormat.PlainText
    }
}

fun isMarkdownDocument(contentType: String, filename: String): Boolean =
    artifactDocumentFormat(contentType, filename) == ArtifactDocumentFormat.Markdown

fun artifactFileTypeForFilename(contentType: String, filename: String): String {
    val normalizedType = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    if (normalizedType == FALLBACK_BINARY_MIME_TYPE || normalizedType.isEmpty()) {
        archiveMimeTypeForFilename(filename)?.let {
            return it
        }
        sqliteMimeTypeForFilename(filename)?.let {
            return it
        }
    }
    val extension = filename.fileExtension()
    val resolved = artifactFileType(contentType, extension)
    if (
        (resolved == FALLBACK_BINARY_MIME_TYPE || resolved.isEmpty()) &&
            extension.isEmpty() &&
            filename.basename().lowercase(Locale.ROOT) in extensionlessDocumentNames
    ) {
        return "text/plain"
    }
    return resolved
}

fun artifactFileType(contentType: String, extension: String): String {
    val type = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    if (type != FALLBACK_BINARY_MIME_TYPE && type.isNotEmpty()) return type
    val ext = extension.lowercase(Locale.ROOT)
    if (ext == "pdf") return "application/pdf"
    if (ext == "sqlite" || ext == "sqlite3" || ext == "db") return "application/vnd.sqlite3"
    return supplementalMediaMimeTypeForExtension(ext)
        ?: documentExtensionMimeTypes[ext]
        ?: platformMediaMimeTypeFromOs(ext)
        ?: type
}

private fun String.basename(): String = substringAfterLast('/').substringAfterLast('\\')

private fun String.fileExtension(): String {
    val name = basename()
    val dot = name.lastIndexOf('.')
    return if (dot < 0 || dot == name.lastIndex) ""
    else name.substring(dot + 1).lowercase(Locale.ROOT)
}
