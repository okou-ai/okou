package ai.okou.android.chat

// Browsing is allowed even when the exact path cannot be submitted to the Projects API.
internal fun String.validProjectPath(): Boolean =
    startsWith('/') &&
        hasAtMostCodePoints(1024) &&
        this == trimJsWhitespace() &&
        none { it == '\u0000' || it == '\r' || it == '\n' }

internal val ProjectFolder.displayPath: String
    get() = path.abbreviatingHome(home)

private fun String.abbreviatingHome(home: String): String =
    when {
        this == home -> "~"
        home == "/" -> "~$this"
        startsWith("$home/") -> "~" + removePrefix(home)
        else -> this
    }

// Some hosts trim the requested name and return a different directory.
internal fun FolderRead.Listing.matches(requested: String?): Boolean {
    if (requested == null) return true
    val address = if (requested.startsWith('~')) path.abbreviatingHome(home) else path
    return requested == address || (address != "/" && requested == "$address/")
}

internal fun String.projectFolderName(home: String? = null): String? =
    if (this == home) "~" else substringAfterLast('/').ifEmpty { null }

internal val FolderRead.Listing.breadcrumbs: List<String>
    get() =
        generateSequence(path) { current ->
                if (current == home || current == "/") null
                else current.substringBeforeLast('/').ifEmpty { "/" }
            }
            .toList()
            .asReversed()
