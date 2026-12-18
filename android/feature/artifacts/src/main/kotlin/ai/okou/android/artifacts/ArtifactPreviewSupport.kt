package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactImageViewerState
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactWebScroll
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

@Composable
fun ArtifactVisibilityLifecycle(model: ArtifactCatalogModel?) {
    if (model == null || !LocalDestinationInteractive.current) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.pause()
        onDispose {}
    }
    LifecycleResumeEffect(model) {
        model.resume()
        onPauseOrDispose { model.pause() }
    }
}

/** Register with the route so a document result can arrive after a preview closes. */
@Composable
fun rememberArtifactSaveLauncher(
    model: ArtifactCatalogModel,
    page: ArtifactPageState,
): ActivityResultLauncher<Intent> {
    val context = LocalContext.current
    return rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        result ->
        val id = page.pickerArtifactId ?: return@rememberLauncherForActivityResult
        page.pickerArtifactId = null
        val destination = extractDocumentResultUri(result)
        if (destination != null) {
            model.save(id) {
                context.contentResolver.openDocumentOutputStream(destination)
                    ?: throw IOException("Document provider did not open its destination")
            }
        }
    }
}

fun resolveArtifactPreviewMode(
    preview: ArtifactPreviewState?,
    fallbackMode: ArtifactPreviewMode,
    sourceId: String? = preview?.id,
): ArtifactPreviewMode {
    val kind =
        preview?.item?.kind ?: (preview?.id ?: sourceId)?.let { parsePreviewTarget(it).directKind }
    return when {
        kind == ArtifactKind.Image -> ArtifactPreviewMode.Image
        kind?.isVideoKind == true -> ArtifactPreviewMode.Video
        kind == ArtifactKind.Pdf -> ArtifactPreviewMode.Pdf
        preview?.isHosted == true -> ArtifactPreviewMode.Presentation
        preview?.item == null -> fallbackMode
        else -> ArtifactPreviewMode.Standard
    }
}

@Composable
fun artifactPreviewDescription(
    explicitDescription: String,
    preview: ArtifactPreviewState?,
    mode: ArtifactPreviewMode,
    fallbackKind: ArtifactKind? = null,
): String {
    if (explicitDescription.isNotBlank()) return explicitDescription
    val title = preview?.item?.title?.takeIf { it.isNotBlank() }
    if (title != null) return title
    val kind = preview?.item?.kind ?: fallbackKind
    return stringResource(
        when (mode) {
            ArtifactPreviewMode.Image -> R.string.artifact_image
            ArtifactPreviewMode.Video ->
                if (kind == ArtifactKind.Avatar) MediaR.string.artifact_avatar
                else MediaR.string.artifact_video
            ArtifactPreviewMode.Pdf -> R.string.artifact_pdf
            ArtifactPreviewMode.Presentation -> MediaR.string.artifact_presentation
            ArtifactPreviewMode.Standard -> R.string.artifact_file
        },
    )
}

@Composable
fun ArtifactPreviewViewportBody(
    mode: ArtifactPreviewMode,
    source: ViewerMediaSource,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    animationScale: Float,
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    zoom: ZoomState? = null,
    imageViewer: ArtifactImageViewerState? = null,
    paging: Boolean = false,
    autoPlay: Boolean = false,
    mediaState: ArtifactPreviewMediaState? = null,
    webScrollPosition: MutableIntState? = null,
    onPdfLockPagingChanged: (Boolean) -> Unit = {},
) {
    when (mode) {
        ArtifactPreviewMode.Image -> {
            val resolvedZoom = if (active) zoom ?: rememberZoomState() else null
            val resolvedViewer = resolvedZoom?.let {
                imageViewer ?: rememberArtifactImageViewerState(it.zoomable::viewpoint)
            }
            ImageViewerPage(
                source = source,
                description = description,
                zoom = resolvedZoom,
                viewer = resolvedViewer,
                modifier = modifier,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
            )
        }
        ArtifactPreviewMode.Video -> {
            val opened = mediaState?.opened ?: rememberArtifactMediaOpened()
            val position = mediaState?.position ?: rememberArtifactMediaPosition()
            VideoViewerPage(
                source = source,
                description = description,
                modifier = modifier,
                active = active,
                paging = paging,
                autoPlay = autoPlay,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
                playerOpened = opened,
                playbackPosition = position,
            )
        }
        ArtifactPreviewMode.Pdf -> {
            PdfViewerPage(
                source = source,
                description = description,
                modifier = modifier,
                active = active,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
                onLockPagingChanged = onPdfLockPagingChanged,
            )
        }
        ArtifactPreviewMode.Presentation -> {
            val scrollPosition = webScrollPosition ?: rememberArtifactWebScroll()
            PresentationViewerPage(
                preview = source.preview,
                description = description,
                modifier = modifier,
                active = active,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
                scrollPosition = scrollPosition,
            )
        }
        ArtifactPreviewMode.Standard -> Unit
    }
}

data class ArtifactExportControls(
    val enabled: Boolean,
    val sharing: Boolean,
    val opening: Boolean,
    val snackbar: SnackbarHostState,
    val result: ArtifactSaveResult?,
    val save: (ArtifactSave) -> Unit,
    val share: (() -> Unit)?,
    val openWith: (() -> Unit)?,
    val onLinkCopyFeedback: (CopyFeedbackNotice) -> Unit,
    val onBrowserLaunchFailure: () -> Unit,
    val leavePreview: () -> Unit,
)

@Composable
fun rememberArtifactExportControls(
    model: ArtifactCatalogModel,
    page: ArtifactPageState,
    id: String,
    saveLauncher: ActivityResultLauncher<Intent>,
    shareableOriginal: ArtifactSave?,
): ArtifactExportControls =
    key(id) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val interactive = LocalDestinationInteractive.current
        val currentInteractive by rememberUpdatedState(interactive)
        val snackbar = remember { SnackbarHostState() }
        val actionFailures = remember { mutableStateListOf<FeedbackReceipt<Int>>() }
        var copyResult by remember { mutableStateOf<FeedbackReceipt<Int>?>(null) }
        var sharing by remember { mutableStateOf(false) }
        var opening by remember { mutableStateOf(false) }
        var openingJob by remember { mutableStateOf<Job?>(null) }
        val activeSaveResult by model.saveResult.collectAsStateWithLifecycle()
        val saveResult = activeSaveResult?.takeIf { it.first == id }
        val saving = activeSaveResult?.second == ArtifactSaveResult.Saving
        fun cancelOpening() {
            val job = openingJob
            if (job != null || opening) {
                openingJob = null
                opening = false
                job?.cancel()
            }
        }
        LaunchedEffect(saveResult) {
            if (saveResult?.second?.toSaveFailureMessageRes() != null) copyResult = null
        }
        DisposableEffect(interactive) {
            if (!interactive && opening) {
                cancelOpening()
            }
            onDispose {}
        }

        ArtifactExportFeedback(
            snackbar = snackbar,
            failure = actionFailures.firstOrNull(),
            dismissFailure = { actionFailures.remove(it) },
            saveResult = saveResult,
            dismissSaveResult = model.previewStore::dismissSaveResult,
            copyResult = copyResult,
            dismissCopied = { if (copyResult === it) copyResult = null },
        )

        fun reportFailure(@StringRes message: Int) {
            copyResult = null
            model.saveResult.value
                ?.takeIf { it.first == id && it.second != ArtifactSaveResult.Saving }
                ?.let(model.previewStore::dismissSaveResult)
            actionFailures.add(FeedbackReceipt(message))
        }

        fun isBusyNow(): Boolean =
            model.saveResult.value?.second == ArtifactSaveResult.Saving ||
                sharing ||
                opening ||
                page.pickerArtifactId != null

        val share: (() -> Unit)? = shareableOriginal?.let { file ->
            {
                if (!isBusyNow()) {
                    model.previewStore.clearSaveResult()
                    sharing = true
                    scope.launch {
                        val outcome =
                            try {
                                executeExportShare {
                                    shareArtifactOriginal(context, model, id, file)
                                }
                            } finally {
                                sharing = false
                            }
                        outcome.toShareFailureMessageRes()?.let(::reportFailure)
                    }
                }
            }
        }
        val openWith: (() -> Unit)? =
            shareableOriginal
                ?.takeIf { canOpenOriginalExternally(it.contentType, it.filename) }
                ?.let { file ->
                    {
                        if (currentInteractive && !isBusyNow()) {
                            model.previewStore.clearSaveResult()
                            copyResult = null
                            actionFailures.clear()
                            opening = true
                            lateinit var launchedJob: Job
                            launchedJob =
                                scope.launch(start = CoroutineStart.LAZY) {
                                    var currentAttempt = false
                                    val outcome =
                                        try {
                                            executeExportOpen {
                                                openArtifactOriginal(context, model, id, file)
                                            }
                                        } finally {
                                            currentAttempt = openingJob === launchedJob
                                            if (currentAttempt) {
                                                openingJob = null
                                                opening = false
                                            }
                                        }
                                    if (currentAttempt && currentInteractive) {
                                        outcome.toOpenFailureMessageRes()?.let(::reportFailure)
                                    }
                                }
                            openingJob = launchedJob
                            launchedJob.start()
                        }
                    }
                }
        ArtifactExportControls(
            enabled = !saving && !sharing && !opening && page.pickerArtifactId == null,
            sharing = sharing,
            opening = opening,
            snackbar = snackbar,
            result = saveResult?.second,
            save = { file ->
                if (!isBusyNow()) {
                    model.previewStore.clearSaveResult()
                    page.pickerArtifactId = id
                    if (!launchDocumentPicker(saveLauncher, file.filename, file.contentType)) {
                        page.pickerArtifactId = null
                        reportFailure(MediaR.string.artifact_save_failed)
                    }
                }
            },
            share = share,
            openWith = openWith,
            onLinkCopyFeedback = { notice ->
                if (notice.isError) reportFailure(notice.message)
                else copyResult = FeedbackReceipt(notice.message)
            },
            onBrowserLaunchFailure = { reportFailure(UiR.string.browser_unavailable) },
            leavePreview = {
                model.previewStore.clearSaveResult()
                cancelOpening()
                scope.coroutineContext.cancelChildren()
                actionFailures.clear()
                copyResult = null
            },
        )
    }
