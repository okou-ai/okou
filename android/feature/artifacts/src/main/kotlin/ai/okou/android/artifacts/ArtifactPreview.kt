package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.chat.ConversationHtmlViewport
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.chat.LocalHtmlViewport
import ai.okou.android.chat.LocalMarkdownFind
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.rememberArtifactMediaMuted
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactMediaSpeed
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val PreviewAspectRatio = 16f / 9f

data class ArtifactReadingPreviewHeader(
    @DrawableRes val icon: Int,
    val title: String,
    val metadata: String,
    val titleModifier: Modifier = Modifier,
)

@Composable
fun ArtifactReadingPreviewFrame(
    header: ArtifactReadingPreviewHeader?,
    wide: Boolean,
    saveResult: ArtifactSaveResult?,
    sharing: Boolean,
    shareSnackbar: SnackbarHostState?,
    modifier: Modifier = Modifier,
    opening: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
    scrollEnabled: Boolean = true,
    htmlViewport: ConversationHtmlViewport? = null,
    headerExtra: (@Composable ColumnScope.() -> Unit)? = null,
    afterHeader: (@Composable ColumnScope.() -> Unit)? = null,
    structured: ArtifactStructuredText? = null,
    active: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val horizontalInset = if (wide) 32.dp else 20.dp
    val feedback =
        resolveViewerActionFeedback(sharing = sharing, saveResult = saveResult, opening = opening)
    CompositionLocalProvider(
        LocalContentColor provides colors.onSurface,
        LocalHtmlViewport provides htmlViewport,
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
                Column(
                    reading
                        .widthIn(max = 768.dp)
                        .fillMaxWidth()
                        .then(if (scrollEnabled) Modifier.verticalScroll(scrollState) else Modifier)
                        .padding(
                            start = horizontalInset,
                            end = horizontalInset,
                            top = 16.dp,
                            bottom = 24.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (header != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(painterResource(header.icon), null, Modifier.size(20.dp))
                                Text(
                                    header.title,
                                    Modifier.semantics { heading() }
                                        .testTag("artifact_preview_title")
                                        .then(header.titleModifier),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                header.metadata,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                            headerExtra?.invoke(this)
                        }
                    }
                    afterHeader?.invoke(this)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
                }
            }
            if (feedback != null || shareSnackbar != null) {
                ViewerActionFeedbackOverlay(
                    feedback = feedback,
                    snackbar = shareSnackbar,
                    modifier = Modifier.align(Alignment.BottomCenter),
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
    sourceChat: ArtifactSourceChat?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    onSource: () -> Unit,
    chrome: ViewerPageChrome,
    onBrowserLaunchFailure: (() -> Unit)?,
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
    find: PreviewFindController? = null,
    textSelectionModifier: (@Composable (SelectionState) -> Modifier)? = null,
) {
    val preview = source.preview
    val dates = rememberLocalActivityDates()
    val context = LocalContext.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val sourceFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val titleFocus = remember { FocusRequester() }
    val browserFocusRequester = remember { FocusRequester() }
    val browserUrl = preview?.info?.browserUrl.takeUnless { preview?.problem.isImageUnavailable }
    val focusActive = active && LocalDestinationInteractive.current
    val browserFocus =
        rememberBrowserReturnFocus(
            enabled = true,
            hasBrowserUrl = browserUrl != null,
            observeLifecycle = focusActive,
            resetKey = preview?.id,
        )
    LaunchedWhenInteractive(active, sourceChat?.id, restoreSourceFocus) {
        if (
            active &&
                sourceChat != null &&
                restoreSourceFocus &&
                sourceFocus.restoreFocusIfKeyboard(inputMode)
        ) {
            onSourceFocusRestored()
        }
    }
    val returnToBrowserAction = browserFocus.shouldRestore(browserUrl != null)
    LaunchedWhenInteractive(active, browserUrl, returnToBrowserAction) {
        if (
            active &&
                returnToBrowserAction &&
                browserFocusRequester.restoreFocusIfKeyboard(inputMode)
        ) {
            browserFocus.consume()
        }
    }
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
    val header =
        preview?.item?.let { item ->
            val kind = stringResource(item.kind.label())
            val baseMetadata =
                item.createdAt?.let {
                    stringResource(UiR.string.artifact_metadata, kind, dates.timestamp(it))
                } ?: kind
            val metadata =
                if (preview.access?.previewOnly == true) {
                    stringResource(
                        UiR.string.artifact_metadata,
                        baseMetadata,
                        stringResource(MediaR.string.artifact_preview_only),
                    )
                } else baseMetadata
            val titleModifier =
                if (documentActions != null) {
                    Modifier.focusRequester(titleFocus)
                        .focusProperties { canFocus = focusActive }
                        .focusable()
                } else Modifier
            ArtifactReadingPreviewHeader(
                icon = item.kind.icon(),
                title = item.title,
                metadata = metadata,
                titleModifier = titleModifier,
            )
        }
    ArtifactReadingPreviewFrame(
        header = header,
        wide = wide,
        saveResult = chrome.saveResult,
        sharing = chrome.sharing,
        opening = chrome.opening,
        shareSnackbar = chrome.shareSnackbar,
        modifier =
            modifier
                .focusProperties {
                    canFocus = false
                    if (!focusActive) onEnter = { cancelFocusChange() }
                }
                .focusGroup(),
        scrollState = position,
        scrollEnabled = scrollEnabled,
        structured = (preview?.content as? ArtifactContent.Text)?.structured,
        active = active,
        htmlViewport = htmlViewport,
        headerExtra =
            sourceChat?.let { chat ->
                {
                    ArtifactSourceAction(chat, Modifier.focusRequester(sourceFocus), active) {
                        onSource()
                    }
                }
            },
        afterHeader =
            browserUrl?.let { url ->
                {
                    OutlinedButton(
                        onClick = {
                            if (active) {
                                browserFocus.launch(
                                    context,
                                    url,
                                    onBrowserLaunchFailure,
                                    authenticatedWebOpener,
                                    preview?.item?.title.orEmpty(),
                                )
                            }
                        },
                        modifier =
                            Modifier.focusRequester(browserFocusRequester)
                                .focusProperties { if (!active) canFocus = false }
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        FlowRow(
                            horizontalArrangement =
                                Arrangement.spacedBy(ButtonDefaults.IconSpacing),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painterResource(UiR.drawable.okou_ic_open_in_new),
                                null,
                                Modifier.size(ButtonDefaults.IconSize),
                            )
                            Text(stringResource(MediaR.string.artifact_open_website))
                        }
                    }
                }
            },
    ) {
        PreviewContent(
            source = source,
            active = active,
            paging = paging,
            documentActions =
                documentActions?.withReplyFallback { titleFocus.restoreFocusIfKeyboard(inputMode) },
            startupLoading = chrome.startupLoading,
            mediaState = mediaState,
            onCopyFeedback = chrome.onFeedback,
            onOpenZipEntry = onOpenZipEntry,
            onOpenSqliteObject = onOpenSqliteObject,
            returnFocusKey = returnFocusKey,
            onReturnFocusConsumed = onReturnFocusConsumed,
            onOpenWith = onOpenWith,
            openWithEnabled = openWithEnabled,
            find = find,
            textSelectionModifier = textSelectionModifier,
        )
        if (preview?.hasReadableContent == true) {
            preview.problem?.let { PreviewFeedback(it.previewLabel()) }
        }
    }
}

@Composable
private fun ArtifactSourceAction(
    source: ArtifactSourceChat,
    modifier: Modifier,
    active: Boolean,
    onClick: () -> Unit,
) {
    val name = source.title?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.composer_new)
    val label = stringResource(MediaR.string.artifact_view_source)
    val description = stringResource(UiR.string.artifact_metadata, label, name)
    val accessibility =
        if (active) Modifier.semantics { contentDescription = description }
        else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    ConversationTextAction(
        onClick,
        modifier
            .focusProperties { if (!active) canFocus = false }
            .testTag("artifact_source_conversation")
            .then(accessibility),
        enabled = active,
        role = Role.Button,
    ) { color ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                name,
                Modifier.weight(1f, fill = false).clearAndSetSemantics {},
                style = MaterialTheme.typography.bodyMedium,
                color = color,
            )
            Icon(
                painterResource(MediaR.drawable.okou_ic_arrow_forward),
                null,
                Modifier.size(16.dp),
                tint = color,
            )
        }
    }
}

@Composable
private fun PreviewFeedback(@StringRes label: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(label),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PreviewContent(
    source: ViewerMediaSource,
    active: Boolean,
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
    // prepared range. Keep block state until the document itself is composed again.
    val documentState = rememberArtifactPageHolder()
    val supportsFindBranch = content is ArtifactContent.Text || content is ArtifactContent.Zip
    if (active && !waiting && !supportsFindBranch) {
        DisablePreviewFind(find)
    }
    when {
        content is ArtifactContent.WebsiteCover -> {
            val cover = content.bitmap ?: return
            Image(
                remember(cover) { cover.asImageBitmap() },
                contentDescription = stringResource(R.string.artifact_website_cover_description),
                modifier =
                    Modifier.fillMaxWidth()
                        .aspectRatio(cover.width.toFloat() / cover.height)
                        .testTag("artifact_website_cover"),
                contentScale = ContentScale.Fit,
            )
        }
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
                wrapDocument = { body -> documentState.SaveableStateProvider("document", body) },
                active = active,
                find = find,
                selectionKey = preview.id,
                selectionModifier = textSelectionModifier,
            )
        content is ArtifactContent.Image ->
            Image(
                remember(content) { content.bitmap.asImageBitmap() },
                preview.item?.title,
                surface.aspectRatio(content.bitmap.width.toFloat() / content.bitmap.height),
                contentScale = ContentScale.Fit,
            )
        content is ArtifactContent.FilePreview && content != ArtifactContent.Unsupported -> {
            val archiveName =
                preview.item?.title?.takeIf { it.isNotBlank() }
                    ?: preview.access?.name?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.artifact_zip)
            FilePreviewBody(
                content = content,
                active = active,
                modifier = surface,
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
                    modifier = surface,
                )
            }
        !checkingLocalAudio && (problem != null || content == ArtifactContent.Unsupported) ->
            Box(surface) {
                PreviewStatus(
                    problem?.previewLabel() ?: MediaR.string.artifact_preview_unsupported,
                    ratio = preview.item?.kind != ArtifactKind.Audio,
                    onOpenWith =
                        onOpenWith.takeIf {
                            problem == ArtifactProblem.Unsupported ||
                                (problem == null && content == ArtifactContent.Unsupported)
                        },
                    openWithEnabled = openWithEnabled,
                    openWithFocusable = interactiveActive,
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

@Composable
fun FilePreviewBody(
    content: ArtifactContent.FilePreview,
    active: Boolean,
    onOpenEntry: (ArtifactContent.Zip, Int) -> Unit,
    onOpenObject: (ArtifactContent.Sqlite, SqliteSchemaObject) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    find: PreviewFindController?,
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    modifier: Modifier = Modifier,
    @StringRes unsafeLabel: Int = R.string.artifact_zip_invalid,
) {
    val settled = LocalPagerSettled.current
    val status =
        when (content) {
            is ArtifactContent.Zip -> {
                ArtifactZipArchiveBody(
                    index = content.index,
                    active = active,
                    onOpenEntry = { if (settled) onOpenEntry(content, it) },
                    modifier = modifier,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                    find = find,
                )
                return
            }
            is ArtifactContent.Sqlite -> {
                ArtifactSqliteOverviewBody(
                    index = content.index,
                    active = active,
                    onOpenObject = { if (settled) onOpenObject(content, it) },
                    modifier = modifier,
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
    Box(modifier) {
        PreviewStatus(
            status,
            onOpenWith = onOpenWith.takeIf { allowOpen },
            openWithEnabled = openWithEnabled,
            openWithFocusable = active && LocalDestinationInteractive.current,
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
            Text(
                text = artifactTextTruncationNotice(truncation, canExport),
                modifier = Modifier.fillMaxWidth().testTag("artifact_text_truncation_notice"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content(Modifier.fillMaxWidth())
        }
    }
}

private data class PlainTextFindState(val query: String, val matches: TextFindMatches)

@Composable
private fun ArtifactPlainTextPreview(
    text: String,
    style: TextStyle,
    active: Boolean,
    find: PreviewFindController?,
) {
    val colors = MaterialTheme.colorScheme
    BindPreviewFindMode(
        find = find,
        enabled = active && find != null && text.isNotEmpty(),
        mode = PreviewFindMode.NavigateMatches,
    )
    val activeFind = find?.takeIf { active && it.isOpen }
    val findOpen = activeFind != null
    val findQuery = activeFind?.debouncedQuery.orEmpty()
    var findState by
        remember(text) { mutableStateOf(PlainTextFindState("", TextFindMatches(emptyList()))) }
    LaunchedEffect(text, activeFind, findQuery) {
        if (activeFind == null || findQuery.isBlank()) {
            findState = PlainTextFindState("", TextFindMatches(emptyList()))
            activeFind?.updateStatus(PreviewFindStatus.Idle)
            return@LaunchedEffect
        }
        val found = withContext(Dispatchers.Default) { findTextMatchesSuspend(text, findQuery) }
        findState = PlainTextFindState(findQuery, found)
        val activeIdx =
            if (found.ranges.isEmpty()) 0
            else activeFind.activeMatchIndex.coerceIn(0, found.ranges.lastIndex)
        activeFind.updateStatus(
            PreviewFindStatus.Matches(
                activeIndex = activeIdx,
                count = found.ranges.size,
                hasMore = found.hasMore,
            ),
        )
    }
    val currentMatches =
        if (findOpen && findState.query == findQuery) findState.matches.ranges else emptyList()
    val activeMatchIndex = activeFind?.activeMatchIndex ?: 0
    val baseText = remember(text) { AnnotatedString(text) }
    val shownText =
        remember(baseText, currentMatches, activeMatchIndex, colors) {
            if (currentMatches.isEmpty()) {
                baseText
            } else {
                applyTextFindHighlights(
                    base = baseText,
                    matches = currentMatches,
                    activeIndex = activeMatchIndex,
                    matchBackground = colors.secondaryContainer,
                    matchForeground = colors.onSecondaryContainer,
                    activeBackground = colors.primary,
                    activeForeground = colors.onPrimary,
                )
            }
        }
    val bringIntoView = remember { BringIntoViewRequester() }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val activeRange =
        if (currentMatches.isNotEmpty()) {
            currentMatches.getOrNull(activeMatchIndex.coerceIn(0, currentMatches.lastIndex))
        } else null
    BringTextRangeIntoView(
        bringIntoView = bringIntoView,
        textLayout = textLayout,
        activeRange = activeRange,
        navigationKey = Triple(findQuery, activeMatchIndex, activeFind?.navigationEpoch ?: 0),
    )
    Text(
        text = shownText,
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
    Spacer(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
            .then(accessibility),
    )
}

@Composable
fun PreviewStatus(
    @StringRes label: Int,
    ratio: Boolean = true,
    onOpenWith: (() -> Unit)? = null,
    openWithEnabled: Boolean = true,
    openWithFocusable: Boolean = true,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = if (ratio) maxWidth / PreviewAspectRatio else AudioPreviewHeight
        val inset = if (maxWidth >= 600.dp) 32.dp else 16.dp
        Box(
            Modifier.fillMaxWidth().heightIn(min = height).padding(inset),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(label),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onOpenWith != null) {
                    OutlinedButton(
                        onClick = { if (openWithFocusable) onOpenWith() },
                        enabled = openWithEnabled,
                        modifier =
                            Modifier.focusProperties { if (!openWithFocusable) canFocus = false }
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("artifact_open_with_button"),
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        FlowRow(
                            horizontalArrangement =
                                Arrangement.spacedBy(ButtonDefaults.IconSpacing),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painterResource(UiR.drawable.okou_ic_open_in_new),
                                null,
                                Modifier.size(ButtonDefaults.IconSize),
                            )
                            Text(stringResource(MediaR.string.artifact_open_with))
                        }
                    }
                }
            }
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
) {
    val content = (source.preview?.content as? ArtifactContent.Media)?.takeIf { !it.video }
    val localFile: Any? =
        (source as? ViewerMediaSource.Local)?.file
            ?: (source as? ViewerMediaSource.Artifact)?.localFile
    val opened = mediaState?.opened ?: rememberArtifactMediaOpened()
    val position = mediaState?.position ?: rememberArtifactMediaPosition()
    val speed = mediaState?.speed ?: rememberArtifactMediaSpeed()
    val muted = mediaState?.muted ?: rememberArtifactMediaMuted()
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
            PreviewStatus(MediaR.string.artifact_preview_unavailable, ratio = false)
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
