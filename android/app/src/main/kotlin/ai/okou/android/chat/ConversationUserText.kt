package ai.okou.android.chat

import androidx.compose.ui.text.AnnotatedString

/** Text the user typed, with its web addresses marked as links. */
internal fun AnnotatedString.Builder.appendTyped(text: String) {
    val start = length
    append(text)
    for (address in text.webAddresses()) {
        addStringAnnotation(
            ConversationLinkAnnotation,
            text.substring(address),
            start + address.first,
            start + address.last + 1,
        )
    }
}

// A typed address is linked only when it names its scheme and does not continue a word.
private val WebAddress =
    Regex(
        """(?<![A-Za-z0-9])https?://[^\s<>"“”「」『』《》（）【】，。；：！？、]+""",
        RegexOption.IGNORE_CASE,
    )
private const val TrailingPunctuation = ".,;:!?'\"*_~"

private fun String.webAddresses(): List<IntRange> =
    WebAddress.findAll(this)
        .mapNotNull { match ->
            var address = match.value
            while (address.endsWithPunctuation()) address = address.dropLast(1)
            val first = match.range.first
            (first until first + address.length).takeIf { conversationLink(address) != null }
        }
        .toList()

private fun String.endsWithPunctuation(): Boolean =
    when (val last = lastOrNull()) {
        null -> false
        ')' -> unpaired('(', last)
        ']' -> unpaired('[', last)
        '}' -> unpaired('{', last)
        else -> last in TrailingPunctuation
    }

private fun String.unpaired(open: Char, close: Char): Boolean =
    count { it == close } > count { it == open }

internal fun HistoryBlock.referencePath(): String? =
    when (val reference = inlineReference) {
        is HistoryInlineReference.Chat -> "/chats/${reference.threadId}"
        is HistoryInlineReference.Project -> "/projects/${reference.projectId}"
        // Other references open nothing on Android yet, so they stay plain text.
        else -> null
    }
