package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalWorkspaceFeedbackLayer
import ai.okou.android.OkouPreviewWindowPage
import ai.okou.android.R
import ai.okou.android.SettingsModal
import ai.okou.android.WorkspaceFeedbackLayer
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.LocalFilePreviewItem
import ai.okou.android.artifacts.LocalFilePreviewKind
import ai.okou.android.artifacts.LocalFilePreviewScreen
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.ReadOnlyPreviewMarkdown
import ai.okou.android.artifacts.localFilePreviewKind
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.web.LocalAuthenticatedWebOpener
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource

@Composable
internal fun rememberWorkspaceComposerAttachmentPreviews(
    model: ChatComposerModel,
    target: ComposerTarget,
    threadId: String,
    inlineImages: InlineArtifactImages?,
    openUploadedAttachment: ((ChatAttachmentReference) -> Unit)? = null,
    hostDraftPreviewInRoute: Boolean = false,
): ComposerAttachmentPreviews =
    remember(
        model,
        target,
        threadId,
        inlineImages,
        openUploadedAttachment,
        hostDraftPreviewInRoute,
    ) {
        WorkspaceComposerAttachmentPreviews(
            model = model,
            target = target,
            threadId = threadId,
            inlineImages = inlineImages,
            openUploaded = openUploadedAttachment,
            hostDraftPreviewInRoute = hostDraftPreviewInRoute,
        )
    }

@Stable
private class WorkspaceComposerAttachmentPreviews(
    private val model: ChatComposerModel,
    private val target: ComposerTarget,
    private val threadId: String,
    inlineImages: InlineArtifactImages?,
    override val openUploaded: ((ChatAttachmentReference) -> Unit)?,
    private val hostDraftPreviewInRoute: Boolean,
) : ComposerAttachmentPreviews {
    override val uploadedImageThumbnail:
        (@Composable (ChatAttachmentReference, Modifier) -> Unit)? =
        inlineImages?.let { images ->
            { reference, modifier ->
                ChatAttachmentImage(
                    reference,
                    images,
                    threadId,
                    localFile = null,
                    modifier = modifier,
                    describe = false,
                )
            }
        }

    override fun canPreviewLocalFile(contentType: String, filename: String): Boolean =
        localFilePreviewKind(contentType, filename) != null

    @Composable
    override fun UnsupportedFileSheet(
        filename: String,
        contentType: String,
        size: Long?,
        file: LocalFileState,
        tooLarge: Boolean,
        onClose: () -> Unit,
    ) {
        ChatAttachmentFilePreview(
            filename = filename,
            contentType = contentType,
            size = size,
            file = file,
            tooLarge = tooLarge,
            close = onClose,
        )
    }

    @Composable
    override fun ModalPreview(
        visit: ChatDraftPreviewVisit,
        attachments: List<DraftChatAttachment>,
        onClose: () -> Unit,
    ) {
        if (hostDraftPreviewInRoute) return
        ModalLocalFileViewerDialog(onBack = onClose) { dismiss ->
            key(visit) {
                ChatDraftPreviewViewer(
                    model = model,
                    target = target,
                    visit = visit,
                    attachments = attachments,
                    wide = false,
                    handleSystemBack = false,
                    onBack = dismiss,
                )
            }
        }
    }
}

@Composable
internal fun ChatDraftPreviewViewer(
    model: ChatComposerModel,
    target: ComposerTarget,
    visit: ChatDraftPreviewVisit,
    attachments: List<DraftChatAttachment>,
    wide: Boolean,
    onBack: () -> Unit,
    handleSystemBack: Boolean = true,
) {
    val byKey = remember(attachments) { attachments.filter { it.staged }.associateBy { it.key } }
    val items =
        remember(model, visit, byKey) {
            when (val preview = visit.target) {
                is ChatDraftPreviewTarget.Images ->
                    preview.keys.map { key ->
                        val image = byKey[key]
                        LocalFilePreviewItem(
                            accessKey = key,
                            kind = LocalFilePreviewKind.Image,
                            filename = image?.filename.orEmpty(),
                            contentType = image?.resolvedContentType() ?: "image/*",
                            size = image?.size,
                            file =
                                image?.let { LocalFileState.Ready(model.attachmentFile(it.key)) }
                                    ?: LocalFileState.Unavailable,
                        )
                    }
                is ChatDraftPreviewTarget.File -> {
                    val active = byKey[preview.key]
                    val filename = active?.filename ?: preview.filename
                    val contentType = active?.resolvedContentType() ?: preview.contentType
                    val kind =
                        localFilePreviewKind(contentType, filename)
                            ?: localFilePreviewKind(preview.contentType, preview.filename)
                    listOfNotNull(
                        kind?.let {
                            LocalFilePreviewItem(
                                accessKey = preview.key,
                                kind = it,
                                filename = filename,
                                contentType = contentType,
                                size = active?.size ?: preview.size,
                                file =
                                    active?.let {
                                        LocalFileState.Ready(model.attachmentFile(it.key))
                                    } ?: LocalFileState.Unavailable,
                            )
                        },
                    )
                }
            }
        }
    val startIndex = (visit.target as? ChatDraftPreviewTarget.Images)?.start ?: 0
    val scopeTitle =
        stringResource(
            if (visit.target is ChatDraftPreviewTarget.Images) {
                R.string.artifact_scope_unsent_images
            } else {
                R.string.chat_attachments
            },
        )
    LocalFileViewer(
        items = items,
        startIndex = startIndex,
        wide = wide,
        onBack = onBack,
        scopeTitle = scopeTitle,
        canAccess = { key ->
            model.draftPreviewVisit === visit &&
                model.uiState.value.draftKey(target) == visit.draftKey &&
                model.uiState.value.attachments(target).any { it.key == key && it.staged }
        },
        handleSystemBack = handleSystemBack,
    )
}

@Composable
internal fun LocalFileViewer(
    item: LocalFilePreviewItem,
    wide: Boolean,
    onBack: () -> Unit,
    scopeTitle: String? = null,
    canAccess: (String) -> Boolean = { true },
    handleSystemBack: Boolean = true,
) {
    LocalFileViewer(
        items = listOf(item),
        startIndex = 0,
        wide = wide,
        onBack = onBack,
        scopeTitle = scopeTitle,
        canAccess = canAccess,
        handleSystemBack = handleSystemBack,
    )
}

@Composable
internal fun LocalFileViewer(
    items: List<LocalFilePreviewItem>,
    wide: Boolean,
    onBack: () -> Unit,
    startIndex: Int = 0,
    scopeTitle: String? = null,
    canAccess: (String) -> Boolean = { true },
    handleSystemBack: Boolean = true,
) {
    LocalFilePreviewScreen(
        items = items,
        wide = wide,
        onBack = onBack,
        startIndex = startIndex,
        scopeTitle = scopeTitle,
        canAccess = canAccess,
        handleSystemBack = handleSystemBack,
        markdown = rememberReadOnlyPreviewMarkdown(),
        summary = { type, size, name -> attachmentSummary(type, size, name) },
    )
}

@Composable
internal fun ModalLocalFileViewerDialog(
    onBack: () -> Unit,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    var leave by remember { mutableStateOf<(() -> Unit)?>(null) }
    SettingsModal(
        onDismiss = { leave?.invoke() ?: onBack() },
        fullScreen = true,
        pageOwnsGround = true,
    ) {
        OkouPreviewWindowPage(onDismissed = onBack) { dismiss ->
            SideEffect { leave = dismiss }
            val dialogBackOwner = LocalView.current.findViewTreeOnBackPressedDispatcherOwner()
            // The underlying Mail or fork sheet stays mounted behind this window.
            CompositionLocalProvider(
                LocalWorkspaceFeedbackLayer provides WorkspaceFeedbackLayer.Overlay,
            ) {
                if (dialogBackOwner != null) {
                    CompositionLocalProvider(
                        LocalOnBackPressedDispatcherOwner provides dialogBackOwner,
                    ) {
                        content(dismiss)
                    }
                } else {
                    content(dismiss)
                }
            }
        }
    }
}

@Composable
internal fun rememberReadOnlyPreviewMarkdown(): ReadOnlyPreviewMarkdown {
    val context = LocalContext.current
    return remember(context) {
        ReadOnlyPreviewMarkdown(
            parse = { text ->
                ArtifactMarkdownDocument(text, inlineImages = false) { markdownTimeFormat(context) }
            },
            actions = { active, feedback -> rememberReadOnlyMarkdownActions(active, feedback) },
        )
    }
}

@Composable
private fun rememberReadOnlyMarkdownActions(
    active: Boolean,
    onFeedback: (CopyFeedbackNotice) -> Unit,
): ArtifactDocumentActions {
    val context = LocalContext.current
    val latestWebOpener by rememberUpdatedState(LocalAuthenticatedWebOpener.current)
    val latestInteractive by rememberUpdatedState(active && LocalDestinationInteractive.current)
    val latestFeedback by rememberUpdatedState(onFeedback)
    fun reportError(@StringRes message: Int) {
        latestFeedback(CopyFeedbackNotice(message, isError = true))
    }
    return remember(context) {
        ArtifactDocumentActions(
            media =
                ChatArtifactActions(
                    open = { _, _ ->
                        if (latestInteractive) reportError(UiR.string.okou_link_unavailable)
                    },
                    restoreKey = null,
                    restored = {},
                    canOpenInlineMedia = false,
                ),
            links =
                ConversationLinkActions(
                    open = { link, _ ->
                        if (!latestInteractive) return@ConversationLinkActions
                        when (link) {
                            is ConversationLink.Web ->
                                if (!openWebLink(context, link.url, latestWebOpener)) {
                                    reportError(UiR.string.browser_unavailable)
                                }
                            is ConversationLink.Mail ->
                                if (!openMailLink(context, link.uri)) {
                                    reportError(UiR.string.mail_app_unavailable)
                                }
                            is ConversationLink.Chat,
                            is ConversationLink.Workflow ->
                                reportError(R.string.conversation_link_unavailable)
                        }
                    },
                    restoreKey = null,
                    restored = {},
                ),
            code =
                ConversationCodeActions(
                    open = null,
                    returning = null,
                    restored = {},
                    feedback = { if (latestInteractive) latestFeedback(it) },
                    mermaid = null,
                ),
        )
    }
}
