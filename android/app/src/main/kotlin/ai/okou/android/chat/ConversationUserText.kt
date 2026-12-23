package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * iOS `UserMessageInlineText`: the words as typed, with addresses that open and the chats, projects
 * and templates they name set apart in medium weight on the muted ground.
 */
@Composable
internal fun UserMessageText(
    blocks: List<HistoryBlock>,
    style: TextStyle,
    key: String,
    links: ConversationLinkActions?,
) {
    val ground = LocalOkouColors.current.tokens.muted
    val text =
        remember(blocks, ground) {
            userMessageText(blocks, SpanStyle(fontWeight = FontWeight.Medium, background = ground))
        }
    ConversationLinkText(text, style, key, links, chatIcon = false)
}

internal fun userMessageText(blocks: List<HistoryBlock>, reference: SpanStyle): AnnotatedString =
    buildAnnotatedString {
        for (block in blocks) {
            val start = length
            if (block.kind == HistoryBlockKind.Text) {
                append(block.text)
                for (address in block.text.webAddresses()) {
                    addStringAnnotation(
                        ConversationLinkAnnotation,
                        block.text.substring(address),
                        start + address.first,
                        start + address.last + 1,
                    )
                }
            } else {
                append(block.title ?: block.text)
                addStyle(reference, start, length)
                block.referencePath()?.let {
                    addStringAnnotation(ConversationLinkAnnotation, it, start, length)
                }
            }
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

private fun HistoryBlock.referencePath(): String? =
    when (val target = (Json.parseToJsonElement(text) as? JsonObject)?.mentionTarget()) {
        is ComposerMentionTarget.Chat -> "/chats/${target.threadId}"
        is ComposerMentionTarget.Project -> "/projects/${target.projectId}"
        // Other references open nothing on Android yet, so they stay plain text.
        else -> null
    }
