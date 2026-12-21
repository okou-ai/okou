package ai.okou.android.artifacts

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
