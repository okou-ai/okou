package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeReturn
import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.FullCodePage
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.rememberFullCodePageState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberPageStateHolder
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import okio.ByteString

data class ArtifactDocumentActions(
    val media: ChatArtifactActions,
    val links: ConversationLinkActions,
    val code: ConversationCodeActions,
) {
    internal val restoring: Boolean
        get() = media.restoreKey != null || code.returning != null

    internal fun withReplyFallback(
        requestTitleFocus: () -> Boolean,
    ): ArtifactDocumentActions =
        copy(
            media =
                media.copy(
                    restoreReply = {
                        if (requestTitleFocus()) {
                            media.restored()
                            code.returning?.let(code.restored)
                        }
                    },
                ),
        )
}

data class ArtifactChatSourceRequest(
    val chat: ConversationLink.Chat,
    val origin: ArtifactDocumentChatOrigin,
)

/** Workspace actions shared by catalog, conversation and resource previews. */
class ArtifactPreviewActions(
    @StringRes internal val attachmentsLabel: Int,
    @StringRes internal val replyContentLabel: Int,
    @StringRes internal val unavailableChatLabel: Int,
    @StringRes internal val returnPreviewLabel: Int,
    internal val resolveSourceChat: (String) -> ArtifactSourceChat?,
    internal val onSource: ((ArtifactChatSourceRequest) -> Unit)?,
    internal val chatReturn: ArtifactChatReturnChannel?,
    internal val markdown: @Composable () -> ReadOnlyPreviewMarkdown,
    internal val forwardQuoteToDocumentOverlay: Boolean,
    internal val textSelectionModifier:
        @Composable
        (ArtifactPreviewState?, () -> Unit) -> (@Composable (SelectionState) -> Modifier)?,
    internal val pdfSelectionQuote:
        @Composable
        (ArtifactPreviewState?, () -> Unit) -> PdfSelectionQuoteAction?,
    internal val onRetry: (() -> Unit)? = null,
)

/** Keep root Find across overlays. Each linked document has its own pager, Find and save picker. */
@Composable
fun ArtifactDocumentHost(
    model: ArtifactCatalogModel,
    visit: ArtifactPreviewVisit,
    wide: Boolean,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    page: ArtifactPageState,
    saveLauncher: ActivityResultLauncher<Intent>,
    actions: ArtifactPreviewActions,
    scopeTitle: String? = null,
    standalone: StandalonePreviewOptions? = null,
) {
    val rootFind = remember(visit) { PreviewFindStore() }
    val pages: @Composable (ArtifactDocumentOverlay.Visit?, () -> Unit) -> Unit = { linked, back ->
        val root = linked == null
        val current = linked?.visit ?: visit
        val state = if (root) page else rememberArtifactPageState()
        ArtifactPreviewPages(
            model = model,
            visit = current,
            wide = wide,
            onBack = back,
            backLabel = if (root) backLabel else actions.returnPreviewLabel,
            page = state,
            saveLauncher = if (root) saveLauncher else rememberArtifactSaveLauncher(model, state),
            resolveSourceChat = actions.resolveSourceChat,
            onSource = actions.onSource.takeIf { root },
            unavailableChatLabel = actions.unavailableChatLabel,
            scopeTitle =
                scopeTitle.takeIf { root } ?: current.scopeTitleRes?.let { stringResource(it) },
            overlay = linked,
            chatReturn = actions.chatReturn.takeIf { root },
            standalone = standalone.takeIf { root },
            findStore = linked?.findStore ?: rootFind,
            allowQuote = root || actions.forwardQuoteToDocumentOverlay,
            textSelectionModifier = actions.textSelectionModifier,
            pdfSelectionQuote = actions.pdfSelectionQuote,
            onRetry = actions.onRetry,
        )
    }
    if (standalone == null && !visit.canHostDocumentOverlay) {
        pages(null, onBack)
        return
    }
    val interactive = LocalDestinationInteractive.current
    val overlay = retainLivePageContent(interactive, model.previewStore.documentOverlay)
    val rootReading = rememberPageStateHolder()
    PreviewOverlayHost(
        overlays = model.previewStore.overlays,
        markdown = actions.markdown(),
        wide = wide,
        overlay = overlay,
        closeDocument = { model.previewStore.closeDocumentOverlay(it) },
        exportAccess = { id ->
            val previews = remember(model, id) { model.observePreview(id) }
            val preview by previews.collectAsStateWithLifecycle()
            val allowed: () -> Boolean = {
                // A picker result can arrive before lifecycle collection resumes.
                val live = previews.value
                val grant = preview?.access?.save
                grant != null &&
                    live != null &&
                    !live.problem.isImageUnavailable &&
                    live.access?.previewOnly != true &&
                    live.access?.save == grant
            }
            allowed
        },
    ) { entry ->
        if (entry == null) {
            rootReading.SaveableStateProvider("root") { pages(null, onBack) }
            return@PreviewOverlayHost
        }
        val close = { model.previewStore.closeDocumentOverlay(entry) }
        when (entry) {
            is ArtifactDocumentOverlay.FullCode -> {
                val preview by
                    remember(model, entry.openerArtifactId) {
                            model.observePreview(entry.openerArtifactId)
                        }
                        .collectAsStateWithLifecycle()
                val current = preview
                val document = (current?.content as? ArtifactContent.Text)?.markdown
                val code = document?.codeAt(entry.target)
                val source =
                    if (
                        current?.content == null ||
                            current.problem.isImageUnavailable ||
                            document?.revision != entry.openerRevision
                    ) {
                        null
                    } else retainLivePageContent(LocalDestinationInteractive.current, code)
                DocumentCodePage(source, wide, entry.initiallyExpanded, close)
            }
            is ArtifactDocumentOverlay.Diagram ->
                ChatDiagramViewer(
                    entry.diagram,
                    entry.description,
                    wide,
                    close,
                    current = { model.previewStore.documentOverlay === entry },
                    initiallyExpanded = entry.initiallyExpanded,
                )
            is ArtifactDocumentOverlay.Visit -> pages(entry, close)
        }
    }
}

@Composable
fun rememberDocumentActions(
    model: ArtifactCatalogModel,
    id: String,
    revision: ByteString,
    expanded: Boolean,
    export: ArtifactExportControls,
    resolveSourceChat: (String) -> ArtifactSourceChat?,
    @StringRes unavailableChatLabel: Int,
    onSource: ((ArtifactChatSourceRequest) -> Unit)?,
    active: Boolean,
    overlay: ArtifactDocumentOverlay.Visit? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
): ArtifactDocumentActions {
    val allowDocumentOverlay = overlay == null
    val context = LocalContext.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val sharedMermaid = LocalConversationMermaidRenderer.current
    val mermaid =
        sharedMermaid
            ?: remember(context.applicationContext) {
                ConversationMermaidRenderer(context.applicationContext)
            }
    val interactive = active && LocalDestinationInteractive.current
    val resumed = active && rememberDestinationResumed()
    val latestInteractive by rememberUpdatedState(interactive)
    val latestExpanded by rememberUpdatedState(expanded)
    val returning =
        model.previewStore.documentReturn?.takeIf {
            resumed && allowDocumentOverlay && it.artifactId == id && it.revision == revision
        }
    val returningOverlay = returning?.takeIf { it.openingFocus != null }
    val returningCode = returning?.codeReturn
    val returningChat =
        if (returningOverlay == null) {
            chatReturn?.pending?.takeIf {
                resumed &&
                    allowDocumentOverlay &&
                    it.artifactId == id &&
                    it.revision == revision &&
                    it.openingFocus != null
            }
        } else null
    fun failure(message: Int) {
        export.onLinkCopyFeedback(CopyFeedbackNotice(message, isError = true))
    }
    val restore = returningOverlay?.openingFocus ?: returningChat?.openingFocus
    val restored = {
        if (returningOverlay != null) model.previewStore.finishDocumentReturn(returningOverlay)
        else if (returningChat != null) chatReturn?.consumeFocus(returningChat)
    }
    fun onOverlayOpened() {
        chatReturn?.clearOnOverlayOpen()
        export.leavePreview()
    }
    fun open(visit: ArtifactPreviewVisit, focus: String) {
        if (!latestInteractive) return
        val opened =
            if (overlay == null) {
                model.previewStore.openDocumentVisit(id, focus, visit, latestExpanded)
            } else {
                model.previewStore.replaceDocumentOverlayVisit(overlay, visit, latestExpanded)
            }
        if (opened) onOverlayOpened() else failure(UiR.string.okou_link_unavailable)
    }
    fun openMedia(focus: String, autoPlay: Boolean) {
        if (
            latestInteractive &&
                model.previewStore.openDocumentImages(id, focus, latestExpanded, autoPlay)
        ) {
            onOverlayOpened()
        }
    }
    fun openArtifact(item: MessageArtifact, focus: String) {
        val destination = item.previewLink
        if (destination == id) {
            failure(UiR.string.okou_link_unavailable)
            return
        }
        val entry = ArtifactItem(destination, item.defaultTitle, item.kind, null).previewEntry()
        open(
            ArtifactPreviewVisit(
                null,
                listOf(entry),
                0,
                scopeTitleRes = R.string.artifact_title,
            ),
            focus,
        )
    }
    fun artifact(link: String, focus: String) {
        if (!latestInteractive) return
        val item = model.parseArtifact(link)
        if (item == null) {
            failure(UiR.string.okou_link_unavailable)
            return
        }
        openArtifact(item, focus)
    }
    val sourceAction = onSource.takeIf { allowDocumentOverlay }
    return ArtifactDocumentActions(
        ChatArtifactActions(
            open = ::artifact,
            openPreview = (::open).takeIf { allowDocumentOverlay },
            openInlineImage =
                if (allowDocumentOverlay) {
                    { _, focus -> openMedia(focus, autoPlay = false) }
                } else null,
            openInlineVideo =
                if (allowDocumentOverlay) {
                    { _, focus -> openMedia(focus, autoPlay = true) }
                } else null,
            canOpenInlineMedia = allowDocumentOverlay,
            restoreKey = restore,
            restored = restored,
            images = model.inlineImages,
            threadId = artifactDocumentImageScope(id),
        ),
        ConversationLinkActions(
            open = { link, focus ->
                if (!latestInteractive) return@ConversationLinkActions
                when (link) {
                    is ConversationLink.Web -> {
                        val destination = model.parseArtifact(link)
                        if (destination != null) {
                            openArtifact(destination, focus)
                        } else if (!openWebLink(context, link.url, authenticatedWebOpener)) {
                            export.onBrowserLaunchFailure()
                        }
                    }
                    is ConversationLink.Chat -> {
                        if (sourceAction != null && resolveSourceChat(link.threadId) != null) {
                            model.previewStore.clearDocumentReturn()
                            export.leavePreview()
                            sourceAction(
                                ArtifactChatSourceRequest(
                                    link,
                                    ArtifactDocumentChatOrigin(id, revision, focus),
                                ),
                            )
                        } else failure(unavailableChatLabel)
                    }
                    is ConversationLink.Mail ->
                        if (!openMailLink(context, link.uri))
                            failure(UiR.string.mail_app_unavailable)
                    is ConversationLink.Workflow -> failure(unavailableChatLabel)
                }
            },
            restoreKey = restore,
            restored = restored,
        ),
        ConversationCodeActions(
            open =
                if (allowDocumentOverlay) {
                    { target, offset ->
                        if (
                            latestInteractive &&
                                model.previewStore.openDocumentFullCode(
                                    id,
                                    target,
                                    offset,
                                    latestExpanded,
                                )
                        ) {
                            onOverlayOpened()
                        }
                    }
                } else null,
            returning =
                returningCode?.let { ConversationCodeReturn(it.target, it.previewOffsetPx) },
            restored = { returningCode?.let(model.previewStore::finishDocumentCodeReturn) },
            feedback = export.onLinkCopyFeedback,
            mermaid = mermaid,
        ),
    )
}

@Composable
private fun DocumentCodePage(
    source: ConversationCodeSource?,
    wide: Boolean,
    initiallyExpanded: Boolean,
    back: () -> Unit,
) {
    var expanded by rememberSavedBoolean(initiallyExpanded)
    val state = rememberFullCodePageState(source)
    ImageViewerSurface(
        wide,
        expanded,
        { expanded = it },
        toolbar = { _, _ -> },
    ) { modifier ->
        Box(modifier.fillMaxSize()) {
            FullCodePage(
                source,
                wide,
                expanded,
                back,
                expand = { expanded = !expanded },
                state = state,
            )
        }
    }
}
