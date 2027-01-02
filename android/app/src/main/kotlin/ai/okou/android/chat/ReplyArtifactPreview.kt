package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ViewerCountMode
import ai.okou.android.artifacts.inlineArtifactIdentity
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.messageArtifact
import ai.okou.android.artifacts.previewEntry
import ai.okou.android.artifacts.replyArtifact
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Table cells and repeated mentions can render an artifact as a text link instead of a card.
private fun MarkdownContent.artifactLinks(
    prefix: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<MarkdownInsert.Card> =
    text.inlineLinks(prefix).mapNotNull { (range, link, key) ->
        val artifact = link.messageArtifact() ?: return@mapNotNull null
        if (!canOpenLink(link)) return@mapNotNull null
        MarkdownInsert.Card(
            range.start,
            range.end,
            artifact.replyArtifact(text.text.substring(range.start, range.end)),
            inlineKey = "link/$key",
        )
    }

internal class ReplyMediaOpen(
    val messageId: String,
    val markdown: ReplyMarkdown,
    val source: String,
    val focusKey: String,
    val autoPlay: Boolean,
    val countMode: ViewerCountMode = ViewerCountMode.Visible,
) {
    // A gallery renders a linked card through its inline media ID. The viewer keeps
    // the original link, including any fragment, for that same control.
    fun matches(focus: String, page: ArtifactPreviewEntry): Boolean =
        focus == focusKey && (page.source == source || inlineImageSource(page.source) == source)

    fun orderedPages(
        turnKey: String,
        canOpenLink: (ConversationLink) -> Boolean,
    ): List<Pair<String, ArtifactPreviewEntry>> {
        val inlineMedia = mutableSetOf<String>()
        val pages = linkedMapOf<String, Pair<String, ArtifactPreviewEntry>>()

        fun addPage(identity: String, focus: String, page: ArtifactPreviewEntry) {
            // Keep the first position, but use the tapped destination and return control.
            if (matches(focus, page)) {
                pages[identity] = focus to page
            } else {
                pages.putIfAbsent(identity, focus to page)
            }
        }

        fun addCard(card: ReplyArtifact, focus: String) =
            addPage(card.identity, focus, card.previewEntry())

        markdown.parsed.forEachIndexed { index, blocks ->
            val block = "$messageId/$index"
            val inserts = blocks.galleryInserts { path, content ->
                content.artifactLinks("$block/$path", canOpenLink)
            }
            for ((path, insert) in inserts) {
                when (insert) {
                    is MarkdownInsert.Card ->
                        addCard(insert.artifact, insert.viewerFocusKey(block, path))
                    is MarkdownInsert.Image -> {
                        val page = insert.previewEntry(canOpenLink) ?: continue
                        val focus = insert.viewerFocusKey(block, path)
                        val identity = inlineArtifactIdentity(page.source) ?: focus
                        // Repeated inline tiles retain their own alt text and return control.
                        if (inlineMedia.add(identity)) addPage(identity, focus, page)
                        else pages[focus] = focus to page
                    }
                    is MarkdownInsert.Action -> Unit
                }
            }
        }
        for (card in markdown.footer.cards) addCard(card, card.turnFocusKey(turnKey))
        return pages.values.toList()
    }
}

internal fun ConversationLinkActions.withReplyPreviews(
    artifacts: ChatArtifactActions?,
): ConversationLinkActions {
    val openItem = artifacts?.openInlineImage ?: return this
    return copy(
        open = { link, key ->
            val artifact = link.messageArtifact()
            if (artifact != null) openItem(artifact.previewLink, "link/$key") else open(link, key)
        },
    )
}

/** The turn keeps the pending tap while the gallery resolves against the displayed reply. */
@Composable
internal fun replyArtifactActions(
    actions: ChatArtifactActions?,
    pendingMedia: MutableState<ReplyMediaOpen?>,
    messageId: String,
    markdown: ReplyMarkdown?,
    artifactTurnKey: String,
    links: ConversationLinkActions?,
): ChatArtifactActions? {
    var request by pendingMedia
    val openPreview = actions?.openPreview ?: return actions
    val images = actions.images ?: return actions
    val opening = request
    if (opening != null) {
        val threadId = actions.threadId
        LaunchedEffect(opening, images, threadId, links?.canOpenNonMail) {
            val candidates =
                withContext(Dispatchers.Default) {
                    opening.orderedPages(artifactTurnKey) { links?.canOpen(it) == true }
                }
            if (request !== opening) return@LaunchedEffect
            val key = opening.focusKey
            val unavailable = images.unavailableSources(threadId)
            val pages = candidates.filter { (focus, page) ->
                focus == key ||
                    (page.source !in unavailable &&
                        (inlineImageSource(page.source) ?: page.source) !in unavailable)
            }
            val start = pages.indexOfFirst { (focus, page) -> opening.matches(focus, page) }
            request = null
            if (start >= 0) {
                val names = images.authorizedNames(threadId)
                val gallery = pages.map { (_, page) ->
                    val description = page.description.ifBlank { names[page.source].orEmpty() }
                    val item =
                        if (page.item == null && images.isKnownVideo(threadId, page.source)) {
                            ArtifactItem(page.source, description, ArtifactKind.Video, null)
                        } else page.item
                    page.copy(description = description, item = item)
                }
                openPreview(
                    ArtifactPreviewVisit(
                        threadId,
                        gallery,
                        start,
                        autoPlayInitial = opening.autoPlay,
                        scopeTitleRes = R.string.artifact_scope_reply_content,
                        countMode = opening.countMode,
                    ),
                    key,
                )
            }
        }
    }
    if (markdown == null) return actions
    return remember(actions, pendingMedia, messageId, markdown) {
        actions.copy(
            openInlineImage = { source, key ->
                pendingMedia.value =
                    ReplyMediaOpen(messageId, markdown, source, key, autoPlay = false)
            },
            openInlineVideo = { source, key ->
                pendingMedia.value =
                    ReplyMediaOpen(messageId, markdown, source, key, autoPlay = true)
            },
            openGalleryItem = { source, key, autoPlay ->
                pendingMedia.value =
                    ReplyMediaOpen(
                        messageId,
                        markdown,
                        source,
                        key,
                        autoPlay,
                        ViewerCountMode.AccessibilityOnly,
                    )
            },
        )
    }
}
