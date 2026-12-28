package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.ConversationHtmlViewport
import ai.okou.android.chat.LocalHtmlViewport
import ai.okou.android.chat.LocalMarkdownFind
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.OkouBanner
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyState
import ai.okou.android.designsystem.components.statusandfeedback.okouShimmer
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.rememberPageStateHolder
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedFloat
import ai.okou.android.state.rememberSavedLong
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

const val PreviewAspectRatio = 16f / 9f

internal val LocalReadingScroll = compositionLocalOf<ScrollState?> { null }
internal val ReadingTopPadding = 16.dp
internal val ReadingBottomPadding = 24.dp

/** A file can use the full reading width for a list or opt into the scrolling column. */
internal data class ReadingViewport(
    val frame: Modifier,
    val horizontalInset: Dp,
    val footerProblem: ArtifactProblem?,
    val active: Boolean,
    private val scrollState: ScrollState?,
) {
    @Composable
    fun ReadingColumn(content: @Composable ColumnScope.() -> Unit) {
        Column(
            frame
                .then(if (scrollState != null) Modifier.verticalScroll(scrollState) else Modifier)
                .pageBottomInset()
                .padding(
                    start = horizontalInset,
                    end = horizontalInset,
                    top = ReadingTopPadding,
                    bottom = ReadingBottomPadding + LocalViewerCountHeight.current,
                ),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            content()
            footerProblem?.let { PreviewFeedback(it.previewLabel()) }
        }
    }

    @Composable
    fun ReadingStatus(content: @Composable () -> Unit) {
        ReadingColumn {
            Box(Modifier.fillMaxWidth().testTag("artifact_preview_surface")) { content() }
        }
    }
}

@Composable
internal fun ReadingList(
    state: LazyListState,
    modifier: Modifier,
    horizontalInset: Dp,
    problem: ArtifactProblem?,
    content: LazyListScope.() -> Unit,
) {
    val bottomInset = rememberPageBottomInset()
    // Keep both side insets on the scrolling surface.
    LazyColumn(
        modifier = modifier.fillMaxWidth().then(bottomInset.modifier),
        state = state,
        contentPadding =
            bottomInset.contentPadding(
                top = ReadingTopPadding,
                bottom = ReadingBottomPadding + LocalViewerCountHeight.current,
                horizontal = horizontalInset,
            ),
    ) {
        content()
        if (problem != null) {
            item(key = "feedback", contentType = "feedback") {
                PreviewFeedback(problem.previewLabel(), Modifier.padding(top = OkouSpace.sm))
            }
        }
    }
}

@Composable
internal fun Modifier.readingRowFocus(
    key: String,
    returnKey: String?,
    onReturnFocusConsumed: () -> Unit,
): Modifier {
    if (key != returnKey) return this
    val requester = remember { FocusRequester() }
    val reveal = remember { BringIntoViewRequester() }
    val input = LocalInputModeManager.current
    val consume by rememberUpdatedState(onReturnFocusConsumed)
    LaunchedWhenInteractive(key) {
        reveal.bringIntoView()
        requester.restoreFocusIfKeyboard(input)
        consume()
    }
    return bringIntoViewRequester(reveal).focusRequester(requester)
}

@Composable
fun ArtifactReadingPreviewFrame(
    wide: Boolean,
    saveResult: ArtifactSaveResult?,
    sharing: Boolean,
    shareSnackbar: SnackbarHostState?,
    modifier: Modifier = Modifier,
    opening: Boolean = false,
    structured: ArtifactStructuredText? = null,
    active: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    ArtifactReadingViewport(
        wide = wide,
        chrome =
            ViewerPageChrome(
                saveResult = saveResult,
                sharing = sharing,
                opening = opening,
                shareSnackbar = shareSnackbar,
            ),
        modifier = modifier,
        structured = structured,
        active = active,
    ) {
        ReadingColumn(content)
    }
}

@Composable
internal fun ArtifactReadingViewport(
    wide: Boolean,
    chrome: ViewerPageChrome,
    modifier: Modifier,
    active: Boolean,
    scrollState: ScrollState = rememberScrollState(),
    scrollEnabled: Boolean = true,
    htmlViewport: ConversationHtmlViewport? = null,
    structured: ArtifactStructuredText? = null,
    footerProblem: ArtifactProblem? = null,
    content: @Composable ReadingViewport.() -> Unit,
) {
    val feedback =
        resolveViewerActionFeedback(
            sharing = chrome.sharing,
            saveResult = chrome.saveResult,
            opening = chrome.opening,
        )
    CompositionLocalProvider(
        LocalContentColor provides MaterialTheme.colorScheme.onSurface,
        LocalHtmlViewport provides htmlViewport,
        LocalReadingScroll provides scrollState,
    ) {
        Box(
            modifier
                .fillMaxSize()
                .then(
                    if (htmlViewport == null) Modifier
                    else Modifier.layoutBounds(htmlViewport.bounds),
                ),
            contentAlignment = Alignment.TopCenter,
        ) {
            DiffReadingArea(
                (structured as? ArtifactStructuredText.Code)?.diff,
                active,
                scrollState,
            ) { reading ->
                val viewport =
                    ReadingViewport(
                        frame = reading.widthIn(max = 768.dp).fillMaxWidth(),
                        horizontalInset = if (wide) 32.dp else 20.dp,
                        footerProblem = footerProblem,
                        active = active,
                        scrollState = scrollState.takeIf { scrollEnabled },
                    )
                viewport.content()
            }
            if (feedback != null || chrome.shareSnackbar != null) {
                ViewerActionFeedbackOverlay(
                    feedback = feedback,
                    snackbar = chrome.shareSnackbar,
                    modifier = Modifier.align(Alignment.BottomCenter).pageBottomInset(),
                )
            }
        }
    }
}

data class ArtifactSourceChat(val id: String, val title: String?)

/** Preview body shared by sequence pages and one-off artifact links. */
@Composable
fun ArtifactPreview(
    source: ViewerMediaSource,
    position: ScrollState,
    wide: Boolean,
    chrome: ViewerPageChrome,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    paging: Boolean = false,
    documentActions: ArtifactDocumentActions? = null,
    mediaState: ArtifactPreviewMediaState? = null,
    onOpenZipEntry: ((archiveName: String, index: ZipArchiveIndex, entryIndex: Int) -> Unit)? =
        null,
    onOpenSqliteObject: ((SqliteSchemaObject) -> Unit)? = null,
    returnFocusKey: String? = null,
    onReturnFocusConsumed: () -> Unit = {},
    onOpenWith: (() -> Unit)? = null,
    openWithEnabled: Boolean = true,
    onOpenInBrowser: (() -> Unit)? = null,
    find: PreviewFindController? = null,
    textSelectionModifier: (@Composable (SelectionState) -> Modifier)? = null,
) {
    val preview = source.preview
    val focusActive = active && LocalDestinationInteractive.current
    // Keep a saved offset until the page has a reading range again.
    val atTop by remember(position) { derivedStateOf { position.value == 0 } }
    val scrollEnabled = preview?.content != null || preview?.problem != null || atTop
    val htmlPreviewHost = LocalMarkdownHtmlPreview.current
    val latestPaging = rememberUpdatedState(paging)
    val hasHtmlPreviews =
        (preview?.content as? ArtifactContent.Text)?.markdown?.hasHtmlPreviews == true
    val htmlViewport =
        if (htmlPreviewHost != null && hasHtmlPreviews) {
            remember(htmlPreviewHost, position) {
                ConversationHtmlViewport(
                    isScrolling = { position.isScrollInProgress || latestPaging.value },
                    heights = htmlPreviewHost.heights,
                    start = htmlPreviewHost::start,
                )
            }
        } else null
    ArtifactReadingViewport(
        wide = wide,
        chrome = chrome,
        modifier =
            modifier
                .focusProperties {
                    canFocus = false
                    if (!focusActive) onEnter = { cancelFocusChange() }
                }
                .focusGroup(),
        scrollState = position,
        scrollEnabled = scrollEnabled,
        footerProblem = preview?.takeIf { it.hasReadableContent }?.problem,
        structured = (preview?.content as? ArtifactContent.Text)?.structured,
        active = active,
        htmlViewport = htmlViewport,
    ) {
        PreviewContent(
            source = source,
            paging = paging,
            documentActions = documentActions,
            startupLoading = chrome.startupLoading,
            mediaState = mediaState,
            onCopyFeedback = chrome.onFeedback,
            onOpenZipEntry = onOpenZipEntry,
            onOpenSqliteObject = onOpenSqliteObject,
            returnFocusKey = returnFocusKey,
            onReturnFocusConsumed = onReturnFocusConsumed,
            onOpenWith = onOpenWith,
            openWithEnabled = openWithEnabled,
            onRetry = chrome.recovery.retry,
            onOpenInBrowser = onOpenInBrowser,
            find = find,
            textSelectionModifier = textSelectionModifier,
        )
    }
}

@Composable
internal fun PreviewFeedback(@StringRes label: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(label),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ReadingViewport.PreviewContent(
    source: ViewerMediaSource,
    paging: Boolean,
    documentActions: ArtifactDocumentActions?,
    startupLoading: Boolean?,
    mediaState: ArtifactPreviewMediaState?,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)?,
    onOpenZipEntry: ((archiveName: String, index: ZipArchiveIndex, entryIndex: Int) -> Unit)?,
    onOpenSqliteObject: ((SqliteSchemaObject) -> Unit)?,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    onRetry: (() -> Unit)?,
    onOpenInBrowser: (() -> Unit)?,
    find: PreviewFindController?,
    textSelectionModifier: (@Composable (SelectionState) -> Modifier)?,
) {
    val preview = source.preview
    val content = preview?.content
    val problem = preview?.problem
    val isAudioCandidate =
        preview?.item?.kind == ArtifactKind.Audio ||
            (content is ArtifactContent.Media && !content.video)
    val localAudioState =
        rememberReadableFileState(
            (source as? ViewerMediaSource.Artifact)?.localFile?.takeIf { isAudioCandidate },
        )
    val readableLocalAudio = localAudioState is LocalFileState.Ready && !problem.isImageUnavailable
    val checkingLocalAudio =
        localAudioState is LocalFileState.Loading && !problem.isImageUnavailable
    val waiting =
        (problem == null &&
            (content == null || content is ArtifactContent.PreparedFile) &&
            !readableLocalAudio) || checkingLocalAudio
    val readStartedAt = rememberRetainedPreviewReadStart(preview, waiting)
    val localAudioLoading = rememberPreparationSkeleton(preparing = checkingLocalAudio)
    val waited = (startupLoading ?: rememberContentReadSkeleton(readStartedAt)) || localAudioLoading
    var preparedNeighbor by remember { mutableStateOf(!active) }
    LaunchedEffect(active) { if (!active) preparedNeighbor = true }
    val showLoading = waiting && (!active || preparedNeighbor || waited)
    val interactiveActive = active && LocalDestinationInteractive.current
    val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
    // A page can briefly show a placeholder while leaving or reentering the pager's
    // prepared range. Keep document blocks and archive scroll positions across that gap.
    val pageState = rememberPageStateHolder()
    if (content is ArtifactContent.FilePreview && content != ArtifactContent.Unsupported) {
        val archiveName =
            preview.item?.title?.takeIf { it.isNotBlank() }
                ?: preview.access?.name?.takeIf { it.isNotBlank() }
                ?: stringResource(MediaR.string.artifact_zip)
        pageState.SaveableStateProvider("file") {
            FilePreviewBody(
                content = content,
                onOpenEntry = { archive, index ->
                    onOpenZipEntry?.invoke(archiveName, archive.index, index)
                },
                onOpenObject = { _, schemaObject -> onOpenSqliteObject?.invoke(schemaObject) },
                returnFocusKey = returnFocusKey,
                onReturnFocusConsumed = onReturnFocusConsumed,
                find = find,
                onOpenWith = onOpenWith.takeIf { problem == null },
                openWithEnabled = openWithEnabled,
            )
        }
        return
    }
    if (active && !waiting && content !is ArtifactContent.Text) {
        DisablePreviewFind(find)
    }
    ReadingColumn {
        when {
            content is ArtifactContent.Text ->
                ArtifactTextPreviewBody(
                    text = content.text,
                    markdown = content.markdown,
                    interactiveActive = interactiveActive,
                    documentActions = documentActions,
                    modifier = surface,
                    structured = content.structured,
                    truncation = content.truncation,
                    canExport = preview.access?.save != null && !preview.access.previewOnly,
                    onCopyFeedback = onCopyFeedback,
                    wrapDocument = { body -> pageState.SaveableStateProvider("document", body) },
                    active = active,
                    find = find,
                    selectionKey = preview.id,
                    selectionModifier = textSelectionModifier,
                )
            content is ArtifactContent.Image ->
                Image(
                    remember(content) { content.bitmap.asImageBitmap() },
                    preview.item?.title,
                    surface
                        .aspectRatio(content.bitmap.width.toFloat() / content.bitmap.height)
                        .previewPictureFrame(),
                    contentScale = ContentScale.Fit,
                )
            !checkingLocalAudio &&
                ((content is ArtifactContent.Media && !content.video) || readableLocalAudio) ->
                key(preview?.id) {
                    val audioSource =
                        if (
                            source is ViewerMediaSource.Artifact &&
                                !readableLocalAudio &&
                                source.localFile != null
                        ) {
                            source.copy(localFile = null)
                        } else source
                    AudioMediaPreview(
                        source = audioSource,
                        active = active,
                        paging = paging,
                        problem = problem,
                        mediaState = mediaState,
                        onRetry = onRetry,
                        modifier = surface,
                    )
                }
            problem == null && content == ArtifactContent.Unsupported && onOpenInBrowser != null ->
                Box(surface) {
                    OpenInBrowserStatus(
                        label = MediaR.string.artifact_preview_unsupported,
                        icon = preview.item?.kind?.icon() ?: UiR.drawable.okou_ic_description,
                        onOpenInBrowser = onOpenInBrowser,
                        focusable = interactiveActive,
                    )
                }
            !checkingLocalAudio && (problem != null || content == ArtifactContent.Unsupported) ->
                Box(surface) {
                    PreviewStatus(
                        problem?.previewLabel() ?: MediaR.string.artifact_preview_unsupported,
                        icon = preview.item?.kind?.icon() ?: UiR.drawable.okou_ic_description,
                        ratio = preview.item?.kind != ArtifactKind.Audio,
                        onOpenWith =
                            onOpenWith.takeIf {
                                problem == ArtifactProblem.Unsupported || problem.canRetry
                            },
                        openWithEnabled = openWithEnabled,
                        onRetry = onRetry.takeIf { problem != null && problem.canRetry },
                        actionsFocusable = interactiveActive,
                    )
                }
            showLoading ->
                Box(surface) {
                    PreviewLoading(
                        Modifier.fillMaxWidth()
                            .then(
                                if (isAudioCandidate) Modifier.height(AudioPreviewHeight)
                                else Modifier.aspectRatio(PreviewAspectRatio),
                            ),
                        announce = interactiveActive && waited,
                    )
                }
        }
    }
}

/** A page on the web that is opened, not drawn, here says so and offers the way on. */
@Composable
private fun OpenInBrowserStatus(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    onOpenInBrowser: (() -> Unit)?,
    focusable: Boolean,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = maxWidth / PreviewAspectRatio),
            contentAlignment = Alignment.Center,
        ) {
            PreviewEmptyState(
                icon = icon,
                label = stringResource(label),
                action =
                    onOpenInBrowser?.let { open ->
                        {
                            PreviewOutlineButton(
                                label = stringResource(UiR.string.okou_action_open_in_browser),
                                onClick = { if (focusable) open() },
                                modifier =
                                    Modifier.focusProperties { if (!focusable) canFocus = false }
                                        .testTag("artifact_website_open_button"),
                                icon = UiR.drawable.okou_ic_open_in_new,
                            )
                        }
                    },
            )
        }
    }
}

@Composable
internal fun ReadingViewport.FilePreviewBody(
    content: ArtifactContent.FilePreview,
    onOpenEntry: (ArtifactContent.Zip, Int) -> Unit,
    onOpenObject: (ArtifactContent.Sqlite, SqliteSchemaObject) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    find: PreviewFindController?,
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    @StringRes unsafeLabel: Int = R.string.artifact_zip_invalid,
) {
    val settled = LocalPagerSettled.current
    if (active && content !is ArtifactContent.Zip) DisablePreviewFind(find)
    val status =
        when (content) {
            is ArtifactContent.Zip -> {
                ArtifactZipArchiveBody(
                    index = content.index,
                    problem = footerProblem,
                    active = active,
                    onOpenEntry = { if (settled) onOpenEntry(content, it) },
                    modifier = frame.testTag("artifact_preview_surface"),
                    horizontalInset = horizontalInset,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                    find = find,
                )
                return
            }
            is ArtifactContent.Sqlite -> {
                ArtifactSqliteOverviewBody(
                    index = content.index,
                    active = active && settled,
                    onOpenObject = { onOpenObject(content, it) },
                    modifier = frame.testTag("artifact_preview_surface"),
                    horizontalInset = horizontalInset,
                    problem = footerProblem,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                )
                return
            }
            ArtifactContent.ZipEmpty -> R.string.artifact_zip_empty
            ArtifactContent.ZipOversized -> R.string.artifact_zip_too_large
            ArtifactContent.ZipTooManyEntries -> R.string.artifact_zip_too_many_entries
            ArtifactContent.ZipUnsafe -> unsafeLabel
            ArtifactContent.ZipInvalid -> R.string.artifact_zip_invalid
            ArtifactContent.SqliteEmpty -> R.string.artifact_sqlite_empty
            ArtifactContent.SqliteOversized -> R.string.artifact_sqlite_too_large
            ArtifactContent.SqliteInvalid -> R.string.artifact_sqlite_invalid
            ArtifactContent.Unsupported -> MediaR.string.artifact_preview_unsupported
        }
    val allowOpen =
        content.allowsExternalOpen() &&
            content != ArtifactContent.ZipEmpty &&
            content != ArtifactContent.SqliteEmpty
    val icon =
        when (content) {
            ArtifactContent.SqliteEmpty,
            ArtifactContent.SqliteOversized,
            ArtifactContent.SqliteInvalid -> UiR.drawable.okou_ic_database
            ArtifactContent.Unsupported -> UiR.drawable.okou_ic_description
            else -> UiR.drawable.okou_ic_folder_zip
        }
    ReadingStatus {
        PreviewStatus(
            status,
            icon = icon,
            onOpenWith = onOpenWith.takeIf { allowOpen },
            openWithEnabled = openWithEnabled,
            actionsFocusable = active && LocalDestinationInteractive.current,
        )
    }
}

@Composable
fun ArtifactTextPreviewBody(
    text: String,
    markdown: ArtifactMarkdownContent?,
    interactiveActive: Boolean,
    documentActions: ArtifactDocumentActions?,
    modifier: Modifier = Modifier,
    structured: ArtifactStructuredText? = null,
    truncation: ArtifactTextTruncation? = null,
    canExport: Boolean = false,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
    wrapDocument: @Composable (@Composable () -> Unit) -> Unit = { it() },
    active: Boolean = interactiveActive,
    find: PreviewFindController? = null,
    selectionKey: Any? = null,
    selectionModifier: (@Composable (SelectionState) -> Modifier)? = null,
) {
    val selectionState = remember(selectionKey) { SelectionState() }
    if (
        interactiveActive &&
            LocalPagerSettled.current &&
            canExport &&
            structured == null &&
            text.isNotEmpty()
    ) {
        key(selectionKey, text) {
            ViewerCopyAction(
                label =
                    stringResource(
                        if (truncation == null) R.string.artifact_copy_content
                        else R.string.artifact_copy_preview,
                    ),
                onCopy =
                    rememberStructuredCopyAction(
                        text = { text },
                        copiedMessage = R.string.artifact_content_copied,
                        failedMessage = R.string.artifact_content_copy_failed,
                        onFeedback = onCopyFeedback,
                    ),
            )
        }
    }
    val content: @Composable (Modifier) -> Unit = { bodyModifier ->
        val contextMenuModifier = selectionModifier?.invoke(selectionState) ?: Modifier
        SelectionContainer(
            state = selectionState,
            modifier = bodyModifier.then(contextMenuModifier),
        ) {
            val style = MaterialTheme.typography.bodyLarge
            when {
                markdown != null -> {
                    BindPreviewFindMode(
                        find = find,
                        enabled = active && text.isNotEmpty(),
                        mode = PreviewFindMode.NavigateMatches,
                    )
                    val markdownFind =
                        rememberMarkdownFind(markdown, find?.takeIf { active && it.isOpen })
                    wrapDocument {
                        CompositionLocalProvider(
                            LocalDestinationInteractive provides interactiveActive,
                            LocalMarkdownFind provides markdownFind,
                        ) {
                            markdown.Content(style, documentActions)
                        }
                    }
                }
                structured != null ->
                    wrapDocument {
                        CompositionLocalProvider(
                            LocalDestinationInteractive provides interactiveActive,
                        ) {
                            ArtifactStructuredTextPreview(
                                structured = structured,
                                onCopyFeedback = onCopyFeedback,
                                active = active,
                                find = find,
                                selectionActive = {
                                    selectionState.selectedTexts.any { it.isNotEmpty() }
                                },
                            )
                        }
                    }
                else ->
                    ArtifactPlainTextPreview(
                        text = text,
                        style = style,
                        active = active,
                        find = find,
                    )
            }
        }
    }
    if (truncation == null) {
        content(modifier)
    } else {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PreviewStatusBanner(
                text = artifactTextTruncationNotice(truncation, canExport),
                textModifier = Modifier.testTag("artifact_text_truncation_notice"),
            )
            content(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ArtifactPlainTextPreview(
    text: String,
    style: TextStyle,
    active: Boolean,
    find: PreviewFindController?,
) {
    val baseText = remember(text) { AnnotatedString(text) }
    val textFind =
        rememberSingleTextFind(
            searchText = text,
            baseText = baseText,
            active = active,
            find = find,
        )
    val bringIntoView = remember { BringIntoViewRequester() }
    var textLayout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    BringTextRangeIntoView(
        bringIntoView = bringIntoView,
        textLayout = textLayout,
        activeRange = textFind.activeRange,
        navigationKey = textFind.navigationKey,
    )
    Text(
        text = textFind.shownText,
        modifier =
            Modifier.fillMaxWidth()
                .bringIntoViewRequester(bringIntoView)
                .testTag("artifact_plain_text_source"),
        style = style,
        onTextLayout = { textLayout = it },
    )
}

@Composable
private fun artifactTextTruncationNotice(
    truncation: ArtifactTextTruncation,
    canExport: Boolean,
): String {
    val context = LocalContext.current
    val locale = LocalLocale.current.platformLocale
    val totalLabel = truncation.totalBytes?.let { Formatter.formatShortFileSize(context, it) }
    val displayedRows = truncation.displayedRows
    if (displayedRows != null) {
        val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
        val rowsLabel = numberFormat.format(displayedRows)
        return when {
            totalLabel != null && canExport ->
                stringResource(
                    R.string.artifact_table_truncated_of_total_exportable,
                    rowsLabel,
                    totalLabel,
                )
            totalLabel != null ->
                stringResource(
                    R.string.artifact_table_truncated_of_total,
                    rowsLabel,
                    totalLabel,
                )
            canExport -> stringResource(R.string.artifact_table_truncated_exportable, rowsLabel)
            else -> stringResource(R.string.artifact_table_truncated, rowsLabel)
        }
    }
    val previewBytes = truncation.previewBytes ?: MAX_TEXT_BYTES
    val previewLabel = Formatter.formatShortFileSize(context, previewBytes)
    val showTotal = totalLabel != null && totalLabel != previewLabel
    return when {
        showTotal && canExport ->
            stringResource(
                R.string.artifact_text_truncated_of_total_exportable,
                previewLabel,
                totalLabel,
            )
        showTotal ->
            stringResource(
                R.string.artifact_text_truncated_of_total,
                previewLabel,
                totalLabel,
            )
        canExport -> stringResource(R.string.artifact_text_truncated_exportable, previewLabel)
        else -> stringResource(R.string.artifact_text_truncated, previewLabel)
    }
}

@Composable
fun PreviewLoading(
    modifier: Modifier,
    announce: Boolean = LocalDestinationInteractive.current,
) {
    val accessibility =
        if (announce && LocalDestinationInteractive.current) {
            val label = stringResource(MediaR.string.artifact_preview_loading)
            Modifier.semantics {
                    contentDescription = label
                    liveRegion = LiveRegionMode.Polite
                }
                .testTag("artifact_preview_loading")
        } else Modifier
    // iOS `OkouPictureLoading`: content of an unknown shape waits on the neutral hover ground,
    // with the skeleton shimmer crossing it.
    val okou = LocalOkouColors.current
    Spacer(
        modifier
            .clip(RoundedCornerShape(OkouRadius.small))
            .background(okou.fillHover)
            .okouShimmer(okou.tokens.background)
            .then(accessibility),
    )
}

/**
 * A cover or picture in the reading column, framed as iOS `OkouResultCard` frames its cover: the
 * chat card corner and a hairline over the neutral ground, so a white page never melts into the
 * white page around it.
 */
@Composable
private fun Modifier.previewPictureFrame(): Modifier {
    val shape = MaterialTheme.shapes.medium
    return clip(shape)
        .background(LocalOkouColors.current.fillHover)
        .border(OkouSpace.hairline, MaterialTheme.colorScheme.outlineVariant, shape)
}

/** iOS `OkouBanner` in its `.status` tone: a status line in the reading flow. */
@Composable
internal fun PreviewStatusBanner(
    text: String,
    modifier: Modifier = Modifier,
    textModifier: Modifier = Modifier,
) {
    OkouBanner(
        message = text,
        icon = MediaR.drawable.okou_ic_info,
        modifier = modifier.fillMaxWidth(),
        textModifier = textModifier,
    )
}

/**
 * The outline action of an empty state or a reading page: [OkouActionButton]'s compact outline (iOS
 * `OkouButtonStyle(isPrimary: false, isCompact: true)`), with an optional 16 dp glyph.
 */
@Composable
internal fun PreviewOutlineButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
) {
    OkouActionButton(
        label = label,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        treatment = OkouActionTreatment.Outline,
        isCompact = true,
        isCapsule = false,
        leadingIcon =
            icon?.let { glyph ->
                {
                    Icon(
                        painterResource(glyph),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.inline),
                    )
                }
            },
    )
}

/** iOS `OkouEmptyState` for a preview that cannot show its content. Never red. */
@Composable
internal fun PreviewEmptyState(
    @DrawableRes icon: Int,
    label: String,
    modifier: Modifier = Modifier,
    announce: Boolean = true,
    action: (@Composable () -> Unit)? = null,
) {
    OkouEmptyState(
        title = label,
        icon = icon,
        modifier = modifier,
        announce = announce,
        actions = action?.let { content -> { content() } },
    )
}

@Composable
fun PreviewStatus(
    @StringRes label: Int,
    ratio: Boolean = true,
    onOpenWith: (() -> Unit)? = null,
    openWithEnabled: Boolean = true,
    onRetry: (() -> Unit)? = null,
    actionsFocusable: Boolean = true,
    @DrawableRes icon: Int = UiR.drawable.okou_ic_description,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = if (ratio) maxWidth / PreviewAspectRatio else AudioPreviewHeight
        // The empty state carries iOS's own 24dp padding.
        Box(
            Modifier.fillMaxWidth().heightIn(min = height),
            contentAlignment = Alignment.Center,
        ) {
            PreviewEmptyState(
                icon = icon,
                label = stringResource(label),
                action =
                    if (onRetry == null && onOpenWith == null) null
                    else {
                        {
                            ViewerRecoveryActions(
                                retry = onRetry,
                                openWith = onOpenWith,
                                openWithEnabled = openWithEnabled,
                                focusable = actionsFocusable,
                            )
                        }
                    },
            )
        }
    }
}

@Composable
fun AudioMediaPreview(
    source: ViewerMediaSource,
    active: Boolean,
    paging: Boolean,
    problem: ArtifactProblem?,
    mediaState: ArtifactPreviewMediaState?,
    modifier: Modifier,
    onRetry: (() -> Unit)? = null,
) {
    val content = (source.preview?.content as? ArtifactContent.Media)?.takeIf { !it.video }
    val localFile: Any? =
        (source as? ViewerMediaSource.Local)?.file
            ?: (source as? ViewerMediaSource.Artifact)?.localFile
    val opened = mediaState?.opened ?: rememberSavedBoolean()
    val position = mediaState?.position ?: rememberSavedLong()
    val speed = mediaState?.speed ?: rememberSavedFloat(1f)
    val muted = mediaState?.muted ?: rememberSavedBoolean()
    val currentRead by rememberUpdatedState(content)
    var failedRead by remember { mutableStateOf<ArtifactContent.Media?>(null) }
    var failedWithoutRemote by remember(localFile) { mutableStateOf(false) }
    LaunchedEffect(content) {
        if (content != null && content !== failedRead) failedWithoutRemote = false
    }
    val onPlaybackFailure = {
        val current = currentRead
        if (current != null) failedRead = current else failedWithoutRemote = true
    }
    val failed =
        (content != null && failedRead === content) || (content == null && failedWithoutRemote)
    Box(modifier) {
        if (failed) {
            PreviewStatus(
                MediaR.string.artifact_preview_unavailable,
                ratio = false,
                onRetry =
                    onRetry?.let { readAgain ->
                        {
                            failedRead = null
                            failedWithoutRemote = false
                            readAgain()
                        }
                    },
                actionsFocusable = active && LocalDestinationInteractive.current,
                icon = UiR.drawable.okou_ic_audio_file,
            )
        } else {
            AudioArtifactPreview(
                source = source,
                active = active,
                playerOpened = opened,
                playbackPosition = position,
                onPlaybackFailure = onPlaybackFailure,
                paging = paging,
                playbackSpeed = speed,
                muted = muted,
            )
        }
    }
    if (!failed) problem?.let { PreviewFeedback(it.previewLabel()) }
}
