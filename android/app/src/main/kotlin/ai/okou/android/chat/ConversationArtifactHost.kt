package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactMarkdownContent
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.MessageArtifact
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.icon
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.label
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.foundation.Image as ComposeImage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

internal val BaseConversationParseHooks =
    MarkdownParseHooks(
        parseArtifact = { parseMessageArtifact(it)?.toMarkdownArtifactMatch() },
        resolveInlineImage = ::inlineImageSource,
    )

@Composable
internal fun artifactImageLabel(): String = stringResource(ArtifactsR.string.artifact_image)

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
    val mermaidPreview = artifacts?.toMermaidPreviewActions()
    val htmlImages = artifacts?.images?.let { ChatHtmlPreviewImageResolver(it, artifacts.threadId) }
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
                        highlight.takeIf { imagePath != null && findImage == imagePath },
                    )
                }
            }
        }
    val galleries =
        remember(
            blocks,
            focusPrefix,
            artifacts?.mediaGalleryEnabled,
            renderImage != null,
            compactReply,
            links?.canOpenNonMail,
            findImage,
        ) {
            if (
                artifacts?.mediaGalleryEnabled == true &&
                    renderImage != null &&
                    !compactReply &&
                    findImage == null
            )
                blocks.replyMediaSpans(focusPrefix, links?.canOpenNonMail == true)
            else emptyMap()
        }
    return MarkdownEmbedSlots(
        media = galleries,
        renderMedia = { items ->
            if (artifacts != null) ConversationMediaGallery(items, artifacts, links)
        },
        mermaidPreview = mermaidPreview,
        htmlImages = htmlImages,
        renderCard = renderCard,
        renderAction = renderAction,
        renderImage = renderImage,
        copyTable = { source, path ->
            withCurrentCopyImages(artifacts) { authorized ->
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

@Composable
internal fun MessageArtifactCard(
    artifact: ReplyArtifact,
    turnKey: String,
    actions: ChatArtifactActions,
    imageKey: String? = null,
) {
    val inputMode = LocalInputModeManager.current
    val (link, title) = artifact
    val gallery = actions.openInlineImage
    val focusKey =
        if (gallery != null && imageKey != null) imageKey else artifact.turnFocusKey(turnKey)
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val resumed = rememberDestinationResumed()
    val restoreFocus =
        actions.restored.takeIf { interactive && resumed && actions.restoreKey == focusKey }
    val kind = artifact.kind
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val restore =
        if (restoreFocus == null) Modifier
        else
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) restoreFocus()
            }
    ConversationResourceCard(
        Modifier.conversationFrame(),
        contentModifier = restore,
        onClick = { (gallery ?: actions.open)(link, focusKey) },
    ) { cardContent ->
        ConversationResourceCardHeader(
            modifier = cardContent,
            leading = {
                val visualCard = kind == ArtifactKind.Image || kind == ArtifactKind.Video
                val leading =
                    if (visualCard)
                        Modifier.size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.surfaceContainerHigh)
                    else Modifier.size(20.dp)
                val images = actions.images
                val thumbnail =
                    if (visualCard && images != null) {
                        val thumbnailSource = remember(link) { inlineImageSource(link) ?: link }
                        remember(images, actions.threadId, thumbnailSource) {
                                images.observeThumbnail(actions.threadId, thumbnailSource)
                            }
                            .collectAsStateWithLifecycle(
                                images.thumbnail(actions.threadId, thumbnailSource),
                            )
                            .value
                    } else null
                Box(leading, contentAlignment = Alignment.Center) {
                    if (thumbnail != null) {
                        ComposeImage(
                            remember(thumbnail) { thumbnail.asImageBitmap() },
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Icon(painterResource(kind.icon()), null, Modifier.size(20.dp))
                    }
                }
            },
            trailing = { ConversationResourceCardTrailingIcon(UiR.drawable.okou_ic_chevron_right) },
        ) {
            ConversationResourceCardTitle(title)
            Text(
                stringResource(kind.label()),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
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
        val artifacts = actions?.media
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
