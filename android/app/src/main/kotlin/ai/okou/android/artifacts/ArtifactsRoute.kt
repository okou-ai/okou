package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ArtifactPageState
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ArtifactDetailPane(
    model: ArtifactCatalogModel?,
    page: ArtifactPageState,
    selectedId: String?,
    fromAllSearch: Boolean,
    openingMode: ArtifactPreviewMode,
    wide: Boolean,
    saveLauncher: ActivityResultLauncher<Intent>?,
    threads: List<ConfirmedChat>,
    onBack: () -> Unit,
    onSource: (ArtifactChatSourceRequest) -> Unit,
    modifier: Modifier = Modifier,
    startupRecovery: (@Composable () -> Unit)? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
) {
    val openingFullViewport = openingMode.isFullViewport
    val previewStartedDuringStartup = remember(selectedId) { selectedId != null && model == null }
    val startupBackFocus =
        if (previewStartedDuringStartup) remember(selectedId) { ArtifactPreviewBackFocus() }
        else null
    val currentPreview =
        if (model != null && selectedId != null) {
            remember(model, selectedId) { model.observePreview(selectedId) }
                .collectAsStateWithLifecycle()
                .value
        } else null
    val previewRecovery = startupRecovery.takeIf {
        selectedId != null && currentPreview?.hasReadResult != true
    }
    val startupPreviewLoading =
        if (
            previewStartedDuringStartup &&
                previewRecovery == null &&
                currentPreview?.problem == null
        ) {
            key(selectedId) {
                val readStartedAt =
                    rememberRetainedPreviewReadStart(
                        currentPreview,
                        currentPreview?.content.awaitsViewerPresentation(),
                    )
                rememberContentPresentationSkeleton(
                    readStartedAt,
                    preparing = model == null,
                )
            }
        } else null
    val gallery = model?.previewVisit?.takeIf { it.initialLink == selectedId }

    LaunchedWhenInteractive(model, selectedId, gallery) {
        if (gallery == null) model?.select(selectedId)
    }

    if (selectedId != null) {
        val openingFallback = model == null || saveLauncher == null || previewRecovery != null
        Column(
            modifier.fillMaxSize().let {
                if (openingFullViewport && openingFallback) {
                    it.background(MaterialTheme.colorScheme.surface)
                } else it
            },
        ) {
            val backLabel =
                if (!fromAllSearch) R.string.artifact_return_list
                else R.string.chat_search_close_artifact_preview
            val openingFilter =
                retainLivePageContent(
                    LocalDestinationInteractive.current,
                    gallery?.query?.filter
                        ?: page.catalogOpening?.query?.filter
                        ?: ArtifactFilter.All,
                )
            val scopeTitle =
                stringResource(
                    when {
                        fromAllSearch -> R.string.chat_search_preview_scope
                        openingFilter == ArtifactFilter.All -> ArtifactsR.string.artifact_title
                        else -> openingFilter.label()
                    },
                )
            if (model != null && saveLauncher != null && previewRecovery == null) {
                ArtifactSelectionPreview(
                    model,
                    page,
                    selectedId,
                    wide,
                    saveLauncher,
                    onBack = onBack,
                    backLabel = backLabel,
                    threads = threads,
                    onSource = onSource,
                    scopeTitle = scopeTitle,
                    startupLoading = startupPreviewLoading,
                    startupBackFocus = startupBackFocus,
                    openingMode = openingMode,
                    chatReturn = chatReturn,
                    quoteHandler = quoteHandler,
                )
            } else {
                ImageViewerToolbar(
                    backLabel,
                    onBack,
                    wide,
                    expanded = false,
                    onExpand = null,
                    saveEnabled = false,
                    onSave = null,
                    onShare = null,
                    onSource = null,
                    links = null,
                    scopeTitle = scopeTitle,
                    imageActions = openingMode == ArtifactPreviewMode.Image,
                    wideDetailInset = !openingFullViewport,
                    startupBackFocus = startupBackFocus,
                )
                if (previewRecovery != null) {
                    if (!wide) Box(Modifier.padding(horizontal = 16.dp)) { previewRecovery() }
                } else if (openingMode == ArtifactPreviewMode.Standard) {
                    ArtifactPreview(
                        source = ViewerMediaSource.Artifact(preview = null, model = null),
                        position = rememberScrollState(),
                        wide = wide,
                        sourceChat = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        chrome = ViewerPageChrome(startupLoading = startupPreviewLoading),
                        onBrowserLaunchFailure = null,
                    )
                } else {
                    ArtifactStartupPlaceholder(
                        mode = openingMode,
                        loading = startupPreviewLoading == true,
                        modifier = Modifier.weight(1f).fillMaxSize(),
                    )
                }
            }
        }
    } else if (wide) {
        WorkspaceDetailEmptyPlaceholder(R.string.artifact_select_prompt, modifier)
    }
}

private fun ArtifactContent?.awaitsViewerPresentation(): Boolean =
    when (this) {
        null,
        is ArtifactContent.PreparedImage,
        is ArtifactContent.OriginalImage,
        ArtifactContent.PreparedPdf,
        ArtifactContent.LocalPdf,
        is ArtifactContent.Pdf,
        ArtifactContent.PreparedZip,
        ArtifactContent.PreparedSqlite,
        is ArtifactContent.HostedPresentation -> true
        is ArtifactContent.Media -> video
        is ArtifactContent.Text,
        is ArtifactContent.Image,
        is ArtifactContent.LocalZip,
        is ArtifactContent.Zip,
        ArtifactContent.ZipEmpty,
        ArtifactContent.ZipOversized,
        ArtifactContent.ZipTooManyEntries,
        ArtifactContent.ZipUnsafe,
        ArtifactContent.ZipInvalid,
        is ArtifactContent.LocalSqlite,
        is ArtifactContent.Sqlite,
        ArtifactContent.SqliteEmpty,
        ArtifactContent.SqliteOversized,
        ArtifactContent.SqliteInvalid,
        is ArtifactContent.WebsiteCover,
        ArtifactContent.Unsupported -> false
    }

@Composable
internal fun ArtifactSelectionPreview(
    model: ArtifactCatalogModel,
    page: ArtifactPageState,
    selectedId: String,
    wide: Boolean,
    saveLauncher: ActivityResultLauncher<Intent>,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ArtifactChatSourceRequest) -> Unit)? = null,
    scopeTitle: String? = null,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    openingMode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
    chatReturn: ArtifactChatReturnChannel? = null,
    retainedPreviewVisit: ArtifactPreviewVisit? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
    forwardQuoteToDocumentOverlay: Boolean = false,
) {
    // Back clears the shared selection before the outgoing preview finishes drawing.
    val interactive = LocalDestinationInteractive.current
    val retainedGallery = retainLivePageContent(interactive, model.previewVisit)
    val gallery =
        (if (interactive) model.previewVisit else retainedPreviewVisit ?: retainedGallery)?.takeIf {
            it.initialLink == selectedId
        }
    if (gallery != null) {
        key(gallery) {
            ArtifactPreviewSequence(
                model = model,
                visit = gallery,
                wide = wide,
                onBack = onBack,
                backLabel = backLabel,
                page = page,
                saveLauncher = saveLauncher,
                threads = threads,
                onSource = onSource,
                scopeTitle = scopeTitle.takeIf { gallery.scopeTitleRes == null },
                chatReturn = chatReturn,
                quoteHandler = quoteHandler,
                forwardQuoteToDocumentOverlay = forwardQuoteToDocumentOverlay,
            )
        }
        return
    }
    key(selectedId) {
        val visit =
            remember(selectedId) {
                ArtifactPreviewVisit(
                    threadId = null,
                    entries = listOf(ArtifactPreviewEntry(selectedId, "")),
                    start = 0,
                )
            }
        ArtifactPreviewSequence(
            model = model,
            visit = visit,
            wide = wide,
            onBack = onBack,
            backLabel = backLabel,
            page = page,
            saveLauncher = saveLauncher,
            threads = threads,
            onSource = onSource,
            scopeTitle = scopeTitle,
            chatReturn = chatReturn,
            standalone =
                StandalonePreviewOptions(
                    fallbackMode = openingMode,
                    startupLoading = startupLoading,
                    startupBackFocus = startupBackFocus,
                ),
            quoteHandler = quoteHandler,
            forwardQuoteToDocumentOverlay = forwardQuoteToDocumentOverlay,
        )
    }
}
