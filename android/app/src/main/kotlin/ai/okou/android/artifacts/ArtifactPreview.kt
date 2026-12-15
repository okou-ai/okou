package ai.okou.android.artifacts

import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneFeedbackResult
import ai.okou.android.R
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.workspaceSearchFocusOutline
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

internal const val PreviewAspectRatio = 16f / 9f
internal val AudioPreviewHeight = 96.dp

internal sealed interface LocalFileState {
    data object Loading : LocalFileState

    data class Ready(val file: File) : LocalFileState

    data object Unavailable : LocalFileState
}

internal data class ArtifactReadingPreviewHeader(
    @DrawableRes val icon: Int,
    val title: String,
    val metadata: String,
    val titleModifier: Modifier = Modifier,
)

@Composable
internal fun ArtifactReadingPreviewFrame(
    header: ArtifactReadingPreviewHeader?,
    wide: Boolean,
    saveResult: ArtifactSaveResult?,
    sharing: Boolean,
    shareSnackbar: SnackbarHostState?,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    scrollEnabled: Boolean = true,
    headerExtra: (@Composable ColumnScope.() -> Unit)? = null,
    afterHeader: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val horizontalInset = if (wide) 32.dp else 20.dp
    val feedback = saveResult?.toMessageRes()
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 768.dp)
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
                if (sharing) PreviewFeedback(R.string.artifact_share_preparing)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    content()
                    if (feedback != null) PreviewFeedback(feedback)
                }
            }
            if (shareSnackbar != null) {
                ArtifactActionFeedback(shareSnackbar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

/** Preview body shared by sequence pages and one-off artifact links. */
@Composable
internal fun ArtifactPreview(
    source: ViewerMediaSource,
    position: ScrollState,
    wide: Boolean,
    sourceChat: ConfirmedChat?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    onSource: (ConfirmedChat) -> Unit,
    chrome: ViewerPageChrome,
    onBrowserLaunchFailure: (() -> Unit)?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    paging: Boolean = false,
    documentActions: ArtifactDocumentActions? = null,
    mediaState: ArtifactPreviewMediaState? = null,
) {
    val preview = source.preview
    val dates = rememberLocalActivityDates()
    val context = LocalContext.current
    val sourceFocus = remember { FocusRequester() }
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
        if (active && sourceChat != null && restoreSourceFocus && sourceFocus.requestFocus()) {
            onSourceFocusRestored()
        }
    }
    val returnToBrowserAction = browserFocus.shouldRestore(browserUrl != null)
    LaunchedWhenInteractive(active, browserUrl, returnToBrowserAction) {
        if (active && returnToBrowserAction && browserFocusRequester.requestFocus()) {
            browserFocus.consume()
        }
    }
    // Keep a saved offset until the page has a reading range again.
    val atTop by remember(position) { derivedStateOf { position.value == 0 } }
    val scrollEnabled = preview?.content != null || preview?.problem != null || atTop
    val header =
        preview?.item?.let { item ->
            val kind = stringResource(item.kind.label())
            val baseMetadata =
                item.createdAt?.let {
                    stringResource(R.string.artifact_metadata, kind, dates.timestamp(it))
                } ?: kind
            val metadata =
                if (preview.access?.previewOnly == true) {
                    stringResource(
                        R.string.artifact_metadata,
                        baseMetadata,
                        stringResource(R.string.artifact_preview_only),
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
        headerExtra =
            sourceChat?.let { chat ->
                {
                    ArtifactSourceAction(chat, Modifier.focusRequester(sourceFocus), active) {
                        onSource(chat)
                    }
                }
            },
        afterHeader =
            browserUrl?.let { url ->
                {
                    ArtifactAction(
                        R.string.artifact_open_website,
                        R.drawable.ic_open_in_new,
                        modifier =
                            Modifier.focusRequester(browserFocusRequester).focusProperties {
                                canFocus = active
                            },
                    ) {
                        if (!active) return@ArtifactAction
                        browserFocus.launch(context, url, onBrowserLaunchFailure)
                    }
                }
            },
    ) {
        PreviewContent(
            source = source,
            active = active,
            paging = paging,
            documentActions =
                documentActions?.copy(
                    media =
                        documentActions.media.copy(
                            restoreReply = {
                                if (titleFocus.requestFocus()) {
                                    documentActions.media.restored()
                                    documentActions.code.returning?.let(
                                        documentActions.code.restored,
                                    )
                                }
                            },
                        ),
                ),
            startupLoading = chrome.startupLoading,
            mediaState = mediaState,
        )
        if (preview?.hasReadableContent == true) {
            preview.problem?.let { PreviewFeedback(it.previewLabel()) }
        }
    }
}

@Composable
private fun ArtifactSourceAction(
    source: ConfirmedChat,
    modifier: Modifier,
    active: Boolean,
    onClick: () -> Unit,
) {
    val name = source.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.composer_new)
    val label = stringResource(R.string.artifact_view_source)
    val description = stringResource(R.string.artifact_metadata, label, name)
    val accessibility =
        if (active) Modifier.semantics { contentDescription = description }
        else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    ConversationTextAction(
        onClick,
        modifier
            .focusProperties { canFocus = active }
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
                painterResource(R.drawable.ic_arrow_forward),
                null,
                Modifier.size(16.dp),
                tint = color,
            )
        }
    }
}

@Composable
internal fun ArtifactExportFeedback(
    snackbar: SnackbarHostState,
    failure: FeedbackReceipt<Int>?,
    dismissFailure: (FeedbackReceipt<Int>) -> Unit,
    saveResult: Pair<String, ArtifactSaveResult>?,
    dismissSaved: (Pair<String, ArtifactSaveResult>) -> Unit,
    copyResult: FeedbackReceipt<Int>? = null,
    dismissCopied: (FeedbackReceipt<Int>) -> Unit = {},
) {
    if (!LocalDestinationInteractive.current) return
    PaneFeedback(
        listOf(
            failure?.let {
                PaneFeedbackError(it.order) {
                    PaneFeedbackFailure(snackbar, it, stringResource(it.value)) {
                        dismissFailure(it)
                    }
                }
            },
        ),
    ) {
        if (saveResult?.second == ArtifactSaveResult.Saved) {
            PaneFeedbackResult(snackbar, saveResult, stringResource(R.string.artifact_saved)) {
                dismissSaved(saveResult)
            }
        } else if (copyResult != null) {
            PaneFeedbackResult(snackbar, copyResult, stringResource(copyResult.value)) {
                dismissCopied(copyResult)
            }
        }
    }
}

@Composable
internal fun ArtifactActionFeedback(state: SnackbarHostState, modifier: Modifier = Modifier) {
    Box(modifier) {
        WorkspaceFeedbackHost(
            state,
            Modifier.padding(bottom = 8.dp),
            surfaceModifier = Modifier.testTag("artifact_action_feedback"),
        )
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
private fun ArtifactAction(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier =
            modifier
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .workspaceSearchFocusOutline(ButtonDefaults.outlinedShape),
        enabled = enabled,
        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(ButtonDefaults.IconSpacing),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), null, Modifier.size(ButtonDefaults.IconSize))
            Text(stringResource(label))
        }
    }
}

@Composable
private fun PreviewContent(
    source: ViewerMediaSource,
    active: Boolean,
    paging: Boolean,
    documentActions: ArtifactDocumentActions?,
    startupLoading: Boolean?,
    mediaState: ArtifactPreviewMediaState?,
) {
    val preview = source.preview
    val content = preview?.content
    val problem = preview?.problem
    val isAudioCandidate =
        preview?.item?.kind == ArtifactKind.Audio ||
            (content is ArtifactContent.Media && !content.video)
    val hybridLocal = (source as? ViewerMediaSource.Hybrid)?.localFile?.takeIf { isAudioCandidate }
    val localReadability = rememberLocalFileReadability(hybridLocal)
    val readableLocalAudio =
        isAudioCandidate &&
            hybridLocal != null &&
            localReadability == LocalFileReadability.Readable &&
            !problem.isImageUnavailable
    val checkingLocalAudio =
        isAudioCandidate &&
            hybridLocal != null &&
            localReadability == LocalFileReadability.Checking &&
            !problem.isImageUnavailable
    val waiting = problem == null && content == null && !readableLocalAudio
    val waited =
        startupLoading ?: rememberContentReadSkeleton(preview?.readStartedAt.takeIf { waiting })
    var preparedNeighbor by remember { mutableStateOf(!active) }
    LaunchedEffect(active) { if (!active) preparedNeighbor = true }
    val showLoading = waiting && (!active || preparedNeighbor || waited)
    val interactiveActive = active && LocalDestinationInteractive.current
    val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
    // A page can briefly show a placeholder while leaving or reentering the pager's
    // prepared range. Keep block state until the document itself is composed again.
    val documentState = rememberArtifactPageHolder()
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
            SelectionContainer(surface) {
                val style = MaterialTheme.typography.bodyLarge
                val markup = content.markdown
                if (markup != null) {
                    documentState.SaveableStateProvider("markdown") {
                        CompositionLocalProvider(
                            LocalDestinationInteractive provides interactiveActive,
                        ) {
                            markup.Content(style, documentActions)
                        }
                    }
                } else Text(content.text, Modifier.fillMaxWidth(), style = style)
            }
        content is ArtifactContent.Image ->
            Image(
                remember(content) { content.bitmap.asImageBitmap() },
                preview.item?.title,
                surface.aspectRatio(content.bitmap.width.toFloat() / content.bitmap.height),
                contentScale = ContentScale.Fit,
            )
        checkingLocalAudio -> Unit
        (content is ArtifactContent.Media && !content.video) || readableLocalAudio ->
            key(preview.id) {
                val audioSource =
                    if (source is ViewerMediaSource.Hybrid && !readableLocalAudio) {
                        ViewerMediaSource.Remote(
                            preview = source.preview,
                            model = source.model,
                            thumbnail = source.thumbnail,
                            onRenewMediaAccess = source.onRenewMediaAccess,
                        )
                    } else source
                AudioMediaPreview(
                    source = audioSource,
                    content = content as? ArtifactContent.Media,
                    active = active,
                    paging = paging,
                    problem = problem,
                    mediaState = mediaState,
                    modifier = surface,
                )
            }
        problem != null || content == ArtifactContent.Unsupported ->
            Box(surface) {
                PreviewStatus(
                    problem?.previewLabel() ?: R.string.artifact_preview_unsupported,
                    ratio = preview.item?.kind != ArtifactKind.Audio,
                )
            }
        showLoading ->
            Box(surface) {
                PreviewLoading(
                    Modifier.fillMaxWidth()
                        .then(
                            if (preview?.item?.kind == ArtifactKind.Audio)
                                Modifier.height(AudioPreviewHeight)
                            else Modifier.aspectRatio(PreviewAspectRatio),
                        ),
                    announce = interactiveActive,
                )
            }
    }
}

@Composable
internal fun PreviewLoading(modifier: Modifier, announce: Boolean = true) {
    val accessibility =
        if (announce) {
            val label = stringResource(R.string.artifact_preview_loading)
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
internal fun PreviewStatus(@StringRes label: Int, ratio: Boolean = true) {
    PreviewStatusFrame(ratio) { PreviewStatusText(label) }
}

@Composable
private fun PreviewStatusFrame(ratio: Boolean, content: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = if (ratio) maxWidth / PreviewAspectRatio else AudioPreviewHeight
        val inset = if (maxWidth >= 600.dp) 32.dp else 16.dp
        Box(
            Modifier.fillMaxWidth().heightIn(min = height).padding(inset),
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}

@Composable
private fun PreviewStatusText(@StringRes label: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(label),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@StringRes
internal fun ArtifactProblem.previewLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> R.string.artifact_access_denied
        ArtifactProblem.Missing -> R.string.artifact_preview_source_unavailable
        ArtifactProblem.OriginalUnavailable -> R.string.artifact_image_original_unavailable
        ArtifactProblem.Unsupported -> R.string.artifact_preview_unsupported
        ArtifactProblem.Temporary,
        ArtifactProblem.Unavailable -> R.string.artifact_preview_unavailable
    }

@Composable
private fun AudioMediaPreview(
    source: ViewerMediaSource,
    content: ArtifactContent.Media?,
    active: Boolean,
    paging: Boolean,
    problem: ArtifactProblem?,
    mediaState: ArtifactPreviewMediaState?,
    modifier: Modifier,
) {
    val opened = mediaState?.opened ?: rememberArtifactMediaOpened()
    val position = mediaState?.position ?: rememberArtifactMediaPosition()
    val currentRead by rememberUpdatedState(content)
    var failedRead by remember { mutableStateOf<ArtifactContent.Media?>(null) }
    var failedWithoutRemote by remember { mutableStateOf(false) }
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
            PreviewStatus(R.string.artifact_preview_unavailable, ratio = false)
        } else {
            AudioArtifactPreview(
                source = source,
                active = active,
                playerOpened = opened,
                playbackPosition = position,
                failed = failed,
                onPlaybackFailure = onPlaybackFailure,
                paging = paging,
            )
        }
    }
    if (!failed) problem?.let { PreviewFeedback(it.previewLabel()) }
}
