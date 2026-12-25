package ai.okou.android.designsystem.components.identity

private val grapheme = Regex("\\X")

/**
 * Returns the first extended grapheme cluster from trimmed [text] that satisfies [predicate],
 * uppercased when that stays a single grapheme cluster; otherwise returns the original grapheme
 * cluster (for example, `ß` stays `ß` instead of expanding to `SS`). Returns `null` when [text] is
 * null, blank, or has no matching grapheme cluster.
 */
fun okouAvatarInitial(text: String?, predicate: (String) -> Boolean = { true }): String? {
    val trimmed = text?.trim() ?: return null
    if (trimmed.isEmpty()) return null
    val initial =
        grapheme.findAll(trimmed).firstOrNull { predicate(it.value) }?.value ?: return null
    val uppercase = initial.uppercase()
    // Keep the first grapheme whole, including initials such as ß that expand in uppercase.
    return if (grapheme.matches(uppercase)) uppercase else initial
}
