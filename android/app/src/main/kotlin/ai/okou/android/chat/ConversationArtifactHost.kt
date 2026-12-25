package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactMarkdownContent
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.MessageArtifact
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.fileArtifactKind
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPendingInteraction
import android.graphics.Bitmap
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.ByteString.Companion.encodeUtf8
import org.commonmark.ext.gfm.tables.TableBlock

private fun ChatArtifactActions.toMermaidPreviewActions(): MermaidPreviewActions =
    MermaidPreviewActions(
        open =
            openPreview?.let { open ->
                { selection ->
                    val page =
                        ArtifactPreviewEntry(
                            MermaidChatImageSource,
                            selection.description,
                            diagram =
                                MermaidDiagramVisit(
                                    selection.bitmap,
                                    selection.renderer,
                                    selection.request,
                                ),
                        )
                    open(ArtifactPreviewVisit(threadId, listOf(page), 0), selection.focusKey)
                }
            },
        restoreKey = restoreKey,
        restored = restored,
        restoreReply = restoreReply,
    )

private class ChatHtmlPreviewImageResolver(
    private val images: InlineArtifactImages,
    private val threadId: String,
) : HtmlPreviewImageResolver {
    override val cacheKey: Any = Pair(images, threadId)

    override suspend fun resolveManagedImage(
        url: String,
        awaitReady: suspend () -> Boolean,
    ): Bitmap? {
        val managed =
            inlineImageSource(url)?.takeUnless {
                parsePreviewTarget(it) is PreviewTarget.ExternalMedia
            } ?: return null
        if (!awaitReady()) return null
        val image =
            images.observe(InlineImageRequest(threadId, managed, 800)).filterNotNull().first {
                it.status != InlineImageStatus.Loading
            }
        return image.bitmap
    }
}

private fun MessageArtifact.toMarkdownArtifactMatch(): MarkdownArtifactMatch =
    MarkdownArtifactMatch(
        identityKey = identityKey,
        defaultTitle = defaultTitle,
        previewLink = previewLink,
        isImage = kind == ArtifactKind.Image,
        isMedia = kind == ArtifactKind.Image || kind == ArtifactKind.Video,
        mayRenderInlineMedia = mayRenderInlineMedia,
        readOnlyFallbackLabel =
            when (this) {
                is MessageArtifact.AuthenticatedFile -> filename
                is MessageArtifact.Reference -> if (mayRenderInlineMedia) null else defaultTitle
                is MessageArtifact.PublishedFile,
                is MessageArtifact.PublishedSite,
                is MessageArtifact.HostedSite -> defaultTitle
            },
    )

internal object WorkspaceArtifactParser : ConversationArtifactParser {
    override fun parseArtifact(destination: String): MarkdownArtifactMatch? =
        parseMessageArtifact(destination)?.toMarkdownArtifactMatch()

    override fun resolveInlineImage(source: String): String? = inlineImageSource(source)

    override fun replyArtifactIdentity(source: String): String? =
        ai.okou.android.chat.replyArtifactIdentity(source)
}

internal val BaseConversationParseHooks =
    MarkdownParseHooks(
        parseArtifact = WorkspaceArtifactParser::parseArtifact,
        resolveInlineImage = WorkspaceArtifactParser::resolveInlineImage,
    )

@Stable
internal class WorkspaceAttachmentVisualSource(
    private val images: InlineArtifactImages,
    private val threadId: String,
) : ConversationAttachmentVisualSource {
    override fun canUseUploadedVisual(attachment: ChatAttachmentReference): Boolean =
        images.canUseUploadedVisual(attachment.attachmentPreviewId())

    @Composable
    override fun observeRemoteVisual(
        attachment: ChatAttachmentReference,
        widthPx: Int,
        fetch: Boolean,
    ): ConversationRemoteVisual? {
        val source = remember(attachment) { attachment.attachmentPreviewId() }
        val request =
            remember(threadId, source, widthPx) { InlineImageRequest(threadId, source, widthPx) }
        val remote = images.visibleImageState(request, fetch = fetch) ?: return null
        val status =
            when {
                remote.status == InlineImageStatus.Unavailable ->
                    ConversationRemoteVisualStatus.Unavailable
                remote.status == InlineImageStatus.Loading -> ConversationRemoteVisualStatus.Loading
                remote.status.failed -> ConversationRemoteVisualStatus.Failed
                else -> ConversationRemoteVisualStatus.Ready
            }
        return ConversationRemoteVisual(
            bitmap = remote.bitmap,
            isAnimated = remote.isAnimated,
            status = status,
        )
    }

    override fun retryFailedVisual(attachment: ChatAttachmentReference) {
        images.retryFailedThumbnails(attachment.attachmentPreviewId())
    }

    override fun equals(other: Any?): Boolean =
        other is WorkspaceAttachmentVisualSource &&
            images === other.images &&
            threadId == other.threadId

    override fun hashCode(): Int = 31 * System.identityHashCode(images) + threadId.hashCode()
}

@Stable
internal data class WorkspaceArtifactPresentation(
    val actions: ChatArtifactActions,
    private val turnPendingMedia: MutableState<ReplyMediaOpen?>? = null,
) : ConversationArtifactPresentation {
    override val parser: ConversationArtifactParser = WorkspaceArtifactParser
    override val threadId: String
        get() = actions.threadId

    override val visualSource: ConversationAttachmentVisualSource? =
        actions.images?.let { WorkspaceAttachmentVisualSource(it, actions.threadId) }

    override val hasInlineImages: Boolean
        get() = actions.images != null

    override val mediaGalleryEnabled: Boolean
        get() = actions.mediaGalleryEnabled

    override val canOpenPreview: Boolean
        get() = actions.openPreview != null

    override val restoreKey: String?
        get() = actions.restoreKey

    override val restoreReply: (() -> Unit)?
        get() = actions.restoreReply

    override fun restored() {
        actions.restored()
    }

    override fun withRestoreKey(key: String?): ConversationArtifactPresentation =
        if (actions.restoreKey == key) this else copy(actions = actions.copy(restoreKey = key))

    override fun withRestoreReply(restore: () -> Unit): ConversationArtifactPresentation =
        copy(actions = actions.copy(restoreReply = restore))

    override fun authorizedCopyImageNames(): Map<String, String> =
        actions.images?.authorizedNames(actions.threadId).orEmpty()

    override fun copyHooks(
        imageLabel: String,
        authorizedNames: Map<String, String>,
    ): MarkdownCopyHooks = replyCopyHooks(imageLabel, authorizedNames)

    override fun openArtifactReference(artifactId: String, focusKey: String) {
        actions.open(artifactId, focusKey)
    }

    override fun openMessageAttachments(
        attachments: List<ChatAttachmentReference>,
        index: Int,
        localFiles: Map<String, File>,
        focusKey: String,
    ) {
        val openPreview = actions.openPreview
        if (openPreview != null) {
            // The viewer pages through the pictures before it reaches the other files.
            val ordered =
                attachments.withIndex().sortedBy {
                    val kind = fileArtifactKind(it.value.contentType, it.value.filename)
                    kind != ArtifactKind.Image && kind != ArtifactKind.Video
                }
            openPreview(
                ArtifactPreviewVisit(
                    actions.threadId,
                    ordered.map { (_, file) ->
                        val id = file.attachmentPreviewId()
                        val kind = fileArtifactKind(file.contentType, file.filename)
                        ArtifactPreviewEntry(
                            id,
                            file.filename,
                            localFile =
                                localFiles[file.id].takeIf {
                                    kind == ArtifactKind.Image ||
                                        kind == ArtifactKind.Video ||
                                        kind == ArtifactKind.Audio ||
                                        kind == ArtifactKind.Pdf
                                },
                            item = ArtifactItem(id, file.filename, kind, null),
                        )
                    },
                    ordered.indexOfFirst { it.index == index },
                    autoPlayInitial =
                        fileArtifactKind(
                            attachments[index].contentType,
                            attachments[index].filename,
                        ) == ArtifactKind.Video,
                    scopeTitleRes = R.string.artifact_scope_message_attachments,
                ),
                focusKey,
            )
        } else {
            actions.open(attachments[index].attachmentPreviewId(), focusKey)
        }
    }

    @Composable
    override fun rememberTurnPresentation(turnKey: String): ConversationArtifactPresentation {
        val pendingMedia = rememberPendingInteraction<ReplyMediaOpen>(turnKey)
        return remember(this, pendingMedia) { copy(turnPendingMedia = pendingMedia) }
    }

    @Composable
    override fun rememberReplyScope(
        artifactTurnKey: String,
        messageId: String,
        markdown: ReplyMarkdown?,
        links: ConversationLinkActions?,
    ): Pair<ConversationArtifactPresentation, ConversationLinkActions?> {
        val pendingMedia =
            turnPendingMedia ?: rememberPendingInteraction<ReplyMediaOpen>(artifactTurnKey)
        val scoped =
            replyArtifactActions(
                actions,
                pendingMedia,
                messageId,
                markdown,
                artifactTurnKey,
                links,
            )
        val replyLinks =
            remember(links, scoped?.openInlineImage) { links?.withReplyPreviews(scoped) }
        val presentation =
            remember(scoped, turnPendingMedia) {
                scoped?.let { WorkspaceArtifactPresentation(it, turnPendingMedia) } ?: this
            }
        return presentation to replyLinks
    }

    @Composable
    override fun rememberMarkdownEmbeds(
        blocks: List<MarkdownBlock>,
        compactReply: Boolean,
        focusPrefix: String,
        artifactTurnKey: String,
        links: ConversationLinkActions?,
        highlight: ConversationFindHighlight?,
        findImage: String?,
        renderAction: MarkdownActionSlot,
    ): MarkdownEmbedSlots =
        conversationMarkdownEmbeds(
            blocks = blocks,
            compactReply = compactReply,
            artifacts = actions,
            focusPrefix = focusPrefix,
            artifactTurnKey = artifactTurnKey,
            links = links,
            highlight = highlight,
            findImage = findImage,
            renderAction = renderAction,
        )

    @Composable
    override fun RemainingArtifacts(
        cards: List<ConversationReplyArtifact>,
        turnKey: String,
        modifier: Modifier,
    ) {
        val replyCards = remember(cards) { cards.map(ConversationReplyArtifact::toReplyArtifact) }
        RemainingReplyArtifacts(
            cards = replyCards,
            turnKey = turnKey,
            actions = actions,
            modifier = modifier,
        )
    }
}

internal fun ChatArtifactActions.toConversationPresentation(): ConversationArtifactPresentation =
    WorkspaceArtifactPresentation(this)

@Composable
internal fun artifactImageLabel(): String = stringResource(MediaR.string.artifact_image)

@Composable
internal fun conversationMarkdownEmbeds(
    blocks: List<MarkdownBlock>,
    compactReply: Boolean,
    artifacts: ChatArtifactActions?,
    focusPrefix: String,
    artifactTurnKey: String,
    links: ConversationLinkActions?,
    highlight: ConversationFindHighlight?,
    findImage: String?,
    renderAction: MarkdownActionSlot,
): MarkdownEmbedSlots {
    val imageLabel = artifactImageLabel()
    val mermaidPreview = remember(artifacts) { artifacts?.toMermaidPreviewActions() }
    val htmlImages =
        remember(artifacts?.images, artifacts?.threadId) {
            artifacts?.images?.let { ChatHtmlPreviewImageResolver(it, artifacts.threadId) }
        }
    val imageHighlight = highlight.takeIf { findImage != null }
    val currentRenderAction by rememberUpdatedState(renderAction)
    val renderActionSlot: MarkdownActionSlot = remember {
        { insert, actionFocusPrefix, inlineText ->
            currentRenderAction(insert, actionFocusPrefix, inlineText)
        }
    }
    val hasInlineImages = artifacts != null && artifacts.images != null
    val galleries =
        remember(
            blocks,
            focusPrefix,
            artifacts?.mediaGalleryEnabled,
            hasInlineImages,
            compactReply,
            findImage,
        ) {
            if (
                artifacts?.mediaGalleryEnabled == true &&
                    hasInlineImages &&
                    !compactReply &&
                    findImage == null
            )
                blocks.replyMediaSpans(focusPrefix)
            else emptyMap()
        }
    return remember(
        galleries,
        artifacts,
        focusPrefix,
        artifactTurnKey,
        links,
        imageHighlight,
        findImage,
        imageLabel,
        mermaidPreview,
        htmlImages,
        renderActionSlot,
    ) {
        val renderCard: (@Composable (MarkdownInsert.Card, String) -> Unit)? =
            if (artifacts == null) null
            else {
                { insert, path ->
                    MessageArtifactCard(
                        insert.toReplyArtifact(),
                        artifactTurnKey,
                        artifacts,
                        imageKey = insert.viewerFocusKey(focusPrefix, path),
                    )
                }
            }
        val renderImage: MarkdownImageSlot? =
            if (artifacts == null || artifacts.images == null) null
            else {
                { insert, path ->
                    val imagePath = path?.let { "$it/${insert.ordinal}" }
                    key(insert.ordinal, insert.source) {
                        ConversationInlineImage(
                            insert.description,
                            insert.source,
                            insert.outerLink,
                            imagePath?.let { imageFocusKey(focusPrefix, it, insert.source) },
                            artifacts,
                            links,
                            imageHighlight.takeIf { imagePath != null && findImage == imagePath },
                        )
                    }
                }
            }
        val presentation = artifacts?.toConversationPresentation()
        MarkdownEmbedSlots(
            media = galleries,
            renderMedia = { items ->
                if (artifacts != null) ConversationMediaGallery(items, artifacts, links)
            },
            mermaidPreview = mermaidPreview,
            htmlImages = htmlImages,
            renderCard = renderCard,
            renderAction = renderActionSlot,
            renderImage = renderImage,
            copyTable = { source, path ->
                withCurrentCopyImages(presentation) { authorized ->
                    val document =
                        if (mayContainUrlCandidate(source.text)) {
                            parseConversationMarkdownWithLinks(source.text)
                        } else {
                            parseCodeMarkdownDocument(source.text)
                        }
                    (document.markdownBlockAt(path) as? TableBlock)?.markdownForCopy(
                        replyCopyHooks(imageLabel, authorized),
                        source.timeFormat,
                        BaseConversationParseHooks,
                    )
                }
            },
        )
    }
}

internal fun replyCopyHooks(
    imageLabel: String,
    authorizedNames: Map<String, String>,
): MarkdownCopyHooks {
    fun webLink(value: String): String =
        if (value.startsWith('/')) "${BuildConfig.WEB_ORIGIN.trimEnd('/')}$value" else value

    fun HttpUrl.stableTarget(): String? =
        toString().takeIf { query == null && !encodedPath.startsWith("/cdn-cgi/image/") }

    fun target(source: String, outer: String?): String? {
        if (outer != null) {
            when (val artifact = parseMessageArtifact(outer)) {
                is MessageArtifact.Reference ->
                    return artifact.canonicalLink.takeIf { it in authorizedNames }?.let(::webLink)
                is MessageArtifact.AuthenticatedFile -> return null
                is MessageArtifact.PublishedFile -> return artifact.url.stableTarget()
                is MessageArtifact.PublishedSite -> return artifact.url.stableTarget()
                is MessageArtifact.HostedSite -> return artifact.url.stableTarget()
                null -> Unit
            }
            return when (val link = conversationLink(outer)) {
                is ConversationLink.Chat -> webLink(outer)
                is ConversationLink.Web -> link.url.stableTarget()
                is ConversationLink.Mail -> link.uri.takeIf { '?' !in it }
                is ConversationLink.Workflow,
                null -> null
            }
        }
        if (source.startsWith("/artifacts/")) return webLink(source)
        return (parsePreviewTarget(source) as? PreviewTarget.ExternalMedia)?.url?.stableTarget()
    }

    return MarkdownCopyHooks(imageLabel, authorizedNames, ::target)
}

/** The artifact loader builds one tree off the UI thread for rendering and viewer targets. */
internal class ArtifactMarkdownDocument(
    private val source: String,
    private val inlineImages: Boolean = true,
    timeFormat: (() -> MarkdownTimeFormat)? = null,
) : ArtifactMarkdownContent {
    private fun parse(format: MarkdownTimeFormat?) =
        markdownBlocks(
            source,
            artifactCards = false,
            interactiveLinks = true,
            inlineImages = inlineImages,
            showCode = true,
            parseHooks = BaseConversationParseHooks,
            timeFormat = format,
            htmlPreview = inlineImages,
        )

    // Restore the scroll offset against the localized text on the first measure.
    private val hasTime = source.mayContainMarkdownTime()
    private val initialFormat = if (hasTime) timeFormat?.invoke() else null
    // A return path can outlive the loaded file. Keep only its revision in navigation.
    override val revision = source.encodeUtf8().sha256()
    private val blocks = parse(initialFormat)
    override val images = blocks.galleryInserts().previewPages(DocumentBlock) { true }
    // A linked image is still loaded inline even though it has no gallery entry.
    override val hasInlineMedia =
        images.isNotEmpty() || blocks.galleryInserts().any { it.second is MarkdownInsert.Image }
    override val hasHtmlPreviews = blocks.hasHtmlPreview()

    override fun codeAt(target: ConversationCodeTarget) = blocks.codeAt(target.path)?.source

    @Composable
    override fun Content(style: TextStyle, actions: ArtifactDocumentActions?) {
        val format =
            if (hasTime) LocalMarkdownTimeFormat.current ?: rememberMarkdownTimeFormat() else null
        val content =
            if (format != initialFormat) {
                var formatted by remember(this) { mutableStateOf(blocks) }
                LaunchedEffect(this, format) {
                    formatted = withContext(Dispatchers.Default) { parse(format) }
                }
                formatted
            } else blocks
        val artifacts = remember(actions?.media) { actions?.media?.toConversationPresentation() }
        val links = actions?.links
        val code = actions?.let {
            ConversationCodeBody(it.code, "document", 0, it.media.restoreReply)
        }
        val feedback by rememberUpdatedState(actions?.code?.feedback)
        val copy =
            if (actions != null) remember { ConversationCopyActions { feedback?.invoke(it) } }
            else null
        if (rememberDestinationResumed()) {
            RestoreMarkdownFocus(
                content,
                DocumentBlock,
                artifacts,
                links,
                code,
                artifacts?.restoreReply,
            )
        }
        CompositionLocalProvider(LocalConversationCopy provides copy) {
            HistoryMarkdownBlocks(
                content,
                style,
                artifacts,
                focusPrefix = DocumentBlock,
                artifactTurnKey = DocumentBlock,
                modifier = Modifier.fillMaxWidth(),
                links = links,
                code = code,
                htmlBlockScope = "document/${revision.hex()}",
            )
        }
    }

    private companion object {
        const val DocumentBlock = "document/0"
    }
}
