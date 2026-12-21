package ai.okou.android.chat

import android.icu.lang.UCharacter
import android.icu.lang.UProperty

private val singleGrapheme = Regex("""\X""")

// Let the device decide which emoji it knows. Never consume part of a title word.
private fun String.isStatusEmoji(): Boolean {
    if (!singleGrapheme.matches(this)) return false
    val first = codePointAt(0)
    return UCharacter.hasBinaryProperty(first, UProperty.EMOJI_PRESENTATION) ||
        ('\uFE0F' in this && UCharacter.hasBinaryProperty(first, UProperty.EMOJI))
}

internal data class ChatStatusTitle(val emoji: String?, val text: String) {
    val canClear: Boolean
        get() = emoji != null && text.isNotBlank()

    fun withStatus(status: String?): String? =
        when {
            status == emoji -> null
            status == null -> text.takeIf { canClear }
            text.isEmpty() -> status
            else -> "$status $text"
        }
}

internal fun String?.canSetChatStatus() =
    this != null && any { !it.isWhitespace() && !it.isWebWhitespace() }

internal fun chatStatusTitle(title: String): ChatStatusTitle {
    val trimmed = title.trimJsWhitespace()
    val token = trimmed.substringBefore(' ')
    if (!token.isStatusEmoji()) return ChatStatusTitle(null, trimmed)
    return ChatStatusTitle(token, trimmed.substringAfter(' ', "").trimStart(Char::isWebWhitespace))
}
