package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.MessageArtifact
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.ViewerCountMode
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.messageArtifactIdentity
import ai.okou.android.artifacts.messageArtifactLink
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.artifacts.parsePreviewTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8

internal data class ReplyArtifact(val link: String, val title: String) {
    val identity: String
    val kind: ArtifactKind

    init {
        val target = parseMessageArtifact(link)
        identity = target?.identityKey ?: link
        kind = target?.kind ?: ArtifactKind.File
    }

    // The footer keeps the first link for each artifact, which can have a different fragment.
    // Use the same identity for focus without putting a capability URL into saved state.
    val focusId = identity.encodeUtf8().sha256().hex()

    fun turnFocusKey(turnKey: String) = turnCardFocusKey(turnKey, focusId)

    fun previewEntry() =
        ArtifactPreviewEntry(link, title, item = ArtifactItem(link, title, kind, null))
}

private fun turnCardFocusKey(turnKey: String, focusId: String) = "$turnKey/artifact/$focusId"

internal fun ChatArtifactActions.withReplyCardFocus(
    entry: ConversationMessage,
): ChatArtifactActions {
    val focus = restoreKey ?: return this
    val reply = imageFocusReply(focus) ?: return this
    if ("/card/" !in focus || entry.work.none { it.id == reply }) return this
    // A newer reply moved the card out of the body. Keep its artifact identity.
    return copy(restoreKey = turnCardFocusKey(entry.key, focus.substringAfterLast('/')))
}

internal fun imageFocusKey(messageBlock: String, path: String, source: String?) =
    "image/$messageBlock/$path/${source.hashCode()}"

internal fun replyArtifactIdentity(source: String): String? =
    when (val target = parsePreviewTarget(source)) {
        is PreviewTarget.ExternalMedia -> messageArtifactIdentity(target.rawUrl)
        is PreviewTarget.MessageLink -> target.artifact.identityKey
        else -> null
    }

internal fun MarkdownInsert.Card.toReplyArtifact(): ReplyArtifact = ReplyArtifact(link, title)

internal fun MarkdownInsert.viewerFocusKey(messageBlock: String, path: String): String =
    when (this) {
        is MarkdownInsert.Card ->
            inlineKey ?: "image/$messageBlock/$path/card/${toReplyArtifact().focusId}"
        is MarkdownInsert.Image -> imageFocusKey(messageBlock, "$path/$ordinal", source)
        is MarkdownInsert.Action ->
            imageFocusKey(
                messageBlock,
                "$path/action/$start",
                (payload as ConversationActionBlock).originalUrl,
            )
    }

internal fun Sequence<Pair<String, MarkdownInsert>>.previewPages(
    messageBlock: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<Pair<String, ArtifactPreviewEntry>> = mapNotNull { (path, insert) ->
    when (insert) {
        is MarkdownInsert.Card ->
            insert.viewerFocusKey(messageBlock, path) to insert.toReplyArtifact().previewEntry()
        is MarkdownInsert.Image -> {
            val source = insert.source ?: return@mapNotNull null
            val outerArtifact = insert.outerLink?.let(::messageArtifactLink) != null
            if (
                insert.outerLink?.let(::conversationLink)?.let(canOpenLink) == true || outerArtifact
            )
                return@mapNotNull null
            insert.viewerFocusKey(messageBlock, path) to
                ArtifactPreviewEntry(source, insert.description)
        }
        is MarkdownInsert.Action -> null
    }
}
    .toList()

internal fun ConversationLink.replyArtifact(): MessageArtifact? =
    if (this is ConversationLink.Web && !hasParentTraversal) parseMessageArtifact(url.toString())
    else null

// Table cells and repeated mentions can render an artifact as a text link instead of a card.
internal fun MarkdownContent.artifactLinks(
    prefix: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<MarkdownInsert.Card> =
    text.inlineLinks(prefix).mapNotNull { (range, link, key) ->
        val artifact = link.replyArtifact() ?: return@mapNotNull null
        if (!canOpenLink(link)) return@mapNotNull null
        MarkdownInsert.Card(
            range.start,
            range.end,
            artifact.previewLink,
            text.text.substring(range.start, range.end),
            inlineKey = "link/$key",
        )
    }

internal fun ReplyMarkdown.previewPages(
    messageId: String,
    turnKey: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<Pair<String, ArtifactPreviewEntry>> = buildList {
    parsed.forEachIndexed { index, markdown ->
        val block = "$messageId/$index"
        addAll(
            markdown
                .galleryInserts { path, content ->
                    content.artifactLinks("$block/$path", canOpenLink)
                }
                .previewPages(block, canOpenLink),
        )
    }
    for (card in footer.cards) {
        add(card.turnFocusKey(turnKey) to card.previewEntry())
    }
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
        for ((focus, page) in markdown.previewPages(messageId, turnKey, canOpenLink)) {
            val identity = replyArtifactIdentity(page.source) ?: focus
            // Only links and cards carry an item. Keep each inline tile's own alt text.
            if (page.item == null && !inlineMedia.add(identity)) {
                pages[focus] = focus to page
                continue
            }
            // Keep the first position, but use the tapped destination and return control.
            if (matches(focus, page)) {
                pages[identity] = focus to page
            } else {
                pages.putIfAbsent(identity, focus to page)
            }
        }
        return pages.values.toList()
    }
}

internal fun ConversationLinkActions.withReplyPreviews(
    artifacts: ChatArtifactActions?,
): ConversationLinkActions {
    val openItem = artifacts?.openInlineImage ?: return this
    return copy(
        open = { link, key ->
            val artifact = link.replyArtifact()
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
