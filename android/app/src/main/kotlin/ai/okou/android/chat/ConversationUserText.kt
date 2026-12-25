package ai.okou.android.chat

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomNode
import org.commonmark.node.Link

// Match UserMessageBlocks' visible indices, including the note's position in a quote group.
internal fun HistoryMessage.userMessageLinks(
    context: ConversationActionContext,
    externalActions: ConversationExternalActions? = null,
): Map<String, List<UserMessageLink>> = buildMap {
    fun collect(blocks: List<HistoryBlock>, prefix: String) {
        var index = 0
        for (block in blocks) {
            if (block.kind == HistoryBlockKind.Attachment) continue
            val key = "$prefix/${index++}"
            when {
                block.inlineReference != null ->
                    put(key, listOf(UserMessageLink.Reference(key, block.inlineReference)))
                block.kind == HistoryBlockKind.Text -> {
                    val urls = userMessageUrls(block.text, key, context, externalActions)
                    if (urls.isNotEmpty()) put(key, urls)
                }
                block.feedback != null -> collect(block.feedback.note, key)
            }
        }
    }
    collect(blocks, "$id/user")
}

// Keep positions in the literal source. Markdown rendering would change both selection and copy.
internal fun userMessageUrls(
    text: String,
    key: String,
    context: ConversationActionContext,
    externalActions: ConversationExternalActions? = null,
): List<UserMessageLink.Url> {
    if (!mayContainUrlCandidate(text)) return emptyList()
    val result = mutableListOf<UserMessageLink.Url>()
    parseConversationMarkdownWithLinks(text, allowUrlAfterIdeograph = true)
        .accept(
            object : AbstractVisitor() {
                private fun add(start: Int, label: String, destination: String) {
                    if (!text.startsWith(label, start)) return
                    val classified =
                        classifyBuiltInConversationActionUrl(destination, context)
                            ?: externalActions?.classifyUrl(destination, context)
                    if (classified is ConversationActionBlock.Unavailable) return
                    val link = conversationLink(destination) ?: return
                    result += UserMessageLink.Url("$key/$start", start, start + label.length, link)
                }

                override fun visit(node: CustomNode) {
                    if (node !is BareConversationLink) return visitChildren(node)
                    val span = node.sourceSpans.singleOrNull() ?: return
                    add(span.inputIndex, node.raw, node.destination)
                }

                override fun visit(link: Link) {
                    val span = link.sourceSpans.singleOrNull() ?: return
                    if (text.startsWith("<${link.destination}>", span.inputIndex)) {
                        add(span.inputIndex + 1, link.destination, link.destination)
                    }
                }
            },
        )
    return result
}
