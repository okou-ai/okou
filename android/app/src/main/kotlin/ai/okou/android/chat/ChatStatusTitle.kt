package ai.okou.android.chat

import android.os.Build

// Web uses the first pictograph, flag pair or keycap anywhere in the title.
// Android 9's ICU predates Extended_Pictographic. Exclude keycap bases, single regional
// indicators and skin tone modifiers from its broader Emoji property.
private val statusEmoji = run {
    val pictograph =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) """\p{IsExtended_Pictographic}"""
        else """(?![#*0-9\x{1F1E6}-\x{1F1FF}\x{1F3FB}-\x{1F3FF}])\p{IsEmoji}"""
    // Consume the entire grapheme, including variation selectors, modifiers and ZWJ sequences.
    Regex("""[\x{1F1E6}-\x{1F1FF}]{2}|[#*0-9]\uFE0F?\u20E3|(?=$pictograph)\X""")
}

internal data class ChatStatusTitle(val emoji: String?, val text: String) {
    val hasAnotherEmoji: Boolean
        get() = statusEmoji.containsMatchIn(text)

    fun withStatus(status: String?): String =
        when {
            status == null -> text
            text.isEmpty() -> status
            else -> "$status $text"
        }
}

internal fun chatStatusTitle(title: String): ChatStatusTitle {
    val match = statusEmoji.find(title) ?: return ChatStatusTitle(null, title.trim())
    val before = title.substring(0, match.range.first).trim()
    val after = title.substring(match.range.last + 1).trim()
    return ChatStatusTitle(match.value, "$before $after".trim())
}
