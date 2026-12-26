package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneFeedbackResult
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.imageVersion
import ai.okou.android.core.media.R
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.dp
import coil3.memory.MemoryCache
import java.io.File
import kotlin.time.TimeMark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

const val MAX_IMAGE_BYTES = 16L * 1024 * 1024
val AudioPreviewHeight = 96.dp
const val PdfSkeletonAspectRatio = 3f / 4f

enum class ArtifactKind {
    File,
    Pdf,
    /** On-device inspectable archive (ZIP, TAR, TAR.GZ / TGZ). */
    Zip,
    /** On-device read-only SQLite database (.sqlite, .sqlite3, .db). */
    Database,
    Website,
    Image,
    Presentation,
    PresentationFile,
    Video,
    Audio,
    Avatar,
    SharedConversation,
    Unavailable,
}

enum class ArtifactPreviewMode {
    Standard,
    Image,
    Video,
    Pdf,
    HostedWeb;

    val isFullScreenMedia: Boolean
        get() = this == Image || this == Video || this == Pdf

    val isFullViewport: Boolean
        get() = isFullScreenMedia || this == HostedWeb
}

fun ArtifactKind.previewMode(): ArtifactPreviewMode =
    when (this) {
        ArtifactKind.Image -> ArtifactPreviewMode.Image
        ArtifactKind.Video,
        ArtifactKind.Avatar -> ArtifactPreviewMode.Video
        ArtifactKind.Pdf -> ArtifactPreviewMode.Pdf
        ArtifactKind.Presentation,
        ArtifactKind.Website -> ArtifactPreviewMode.HostedWeb
        ArtifactKind.File,
        ArtifactKind.Zip,
        ArtifactKind.Database,
        ArtifactKind.PresentationFile,
        ArtifactKind.Audio,
        ArtifactKind.SharedConversation,
        ArtifactKind.Unavailable -> ArtifactPreviewMode.Standard
    }

val ArtifactKind.isVideoKind: Boolean
    get() = this == ArtifactKind.Video || this == ArtifactKind.Avatar

val ArtifactKind.isHostedWebKind: Boolean
    get() = this == ArtifactKind.Presentation || this == ArtifactKind.Website

enum class ArtifactProblem {
    Denied,
    Missing,
    Temporary,
    Unavailable,
    Unsupported,
}

fun artifactHttpProblem(status: Int): ArtifactProblem =
    when (status) {
        401,
        402,
        403 -> ArtifactProblem.Denied
        404,
        410 -> ArtifactProblem.Missing
        408,
        429,
        in 500..599 -> ArtifactProblem.Temporary
        else -> ArtifactProblem.Unavailable
    }

@StringRes
fun ArtifactProblem.previewLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> R.string.artifact_access_denied
        ArtifactProblem.Missing -> R.string.artifact_preview_source_unavailable
        ArtifactProblem.Unsupported -> R.string.artifact_preview_unsupported
        ArtifactProblem.Temporary,
        ArtifactProblem.Unavailable -> R.string.artifact_preview_unavailable
    }

enum class ArtifactSaveResult {
    Saving,
    Saved,
    Denied,
    Failed,
}

sealed interface LocalFileState {
    data object Loading : LocalFileState

    data class Ready(val file: File) : LocalFileState

    data object Unavailable : LocalFileState
}

/**
 * Identity-bearing remote media stream read; a fresh authorization can reuse a cached media URL.
 */
class MediaStream(
    val url: HttpUrl,
    val video: Boolean,
    val cacheKey: String = imageVersion("url", url),
    val posterUrl: String? = null,
)

/**
 * Identity-bearing hosted HTML document read; a successful authorization can return the same URL as
 * the previous read.
 */
class HostedWebDocument(val url: HttpUrl, val remainingRetries: Int)

@Stable
data class ViewerPageChrome(
    val saveResult: ArtifactSaveResult? = null,
    val sharing: Boolean = false,
    val opening: Boolean = false,
    val shareSnackbar: SnackbarHostState? = null,
    val startupLoading: Boolean? = null,
    val edgeOverlay: (@Composable BoxScope.() -> Unit)? = null,
    val onFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
    val onRetryImage: (() -> Unit)? = null,
    val recovery: ViewerRecovery = ViewerRecovery.None,
)

/** What a page that cannot show its file offers instead: read it again, or hand the file on. */
@Stable
data class ViewerRecovery(
    val retry: (() -> Unit)? = null,
    val openWith: (() -> Unit)? = null,
    val openWithEnabled: Boolean = true,
) {
    companion object {
        val None = ViewerRecovery()
    }
}

/** Whether reading again could help; a file that was refused or deleted stays that way. */
val ArtifactProblem?.canRetry: Boolean
    get() =
        when (this) {
            null,
            ArtifactProblem.Temporary,
            ArtifactProblem.Unavailable -> true
            ArtifactProblem.Denied,
            ArtifactProblem.Missing,
            ArtifactProblem.Unsupported -> false
        }

@Immutable
data class ViewerPagingFocus(
    val actions: List<CustomAccessibilityAction> = emptyList(),
    val focusForPaging: Boolean = actions.isNotEmpty(),
    val preserveEntryFocus: () -> Boolean = { false },
    val onViewportFocusRestored: (() -> Unit)? = null,
)

@Composable
fun rememberReadableFileState(file: File?): LocalFileState? {
    var state by
        remember(file) {
            mutableStateOf<LocalFileState?>(if (file == null) null else LocalFileState.Loading)
        }
    if (file != null) {
        LaunchedEffect(file) {
            state =
                if (withContext(Dispatchers.IO) { file.isFile && file.canRead() }) {
                    LocalFileState.Ready(file)
                } else {
                    LocalFileState.Unavailable
                }
        }
    }
    return state
}

/** Keep the same Back target when a restored preview replaces its toolbar. */
class ArtifactPreviewBackFocus {
    var isFocused = false
        private set

    @Composable
    fun Modifier.restoreOnMount(): Modifier {
        // Capture the outgoing button's focus before its Compose node detaches.
        val restore = remember { isFocused }
        val latestInteractive by rememberUpdatedState(LocalDestinationInteractive.current)
        val requester = remember { FocusRequester() }
        val input = LocalInputModeManager.current
        LaunchedWhenInteractive(requester) {
            if (restore) {
                // An inactive toolbar may have missed the outgoing button's focus loss.
                isFocused = false
                requester.restoreFocusIfKeyboard(input)
            }
        }
        return focusRequester(requester).onFocusChanged {
            if (latestInteractive) isFocused = it.isFocused
        }
    }
}

@Composable
fun ArtifactExportFeedback(
    snackbar: SnackbarHostState,
    failure: FeedbackReceipt<Int>?,
    dismissFailure: (FeedbackReceipt<Int>) -> Unit,
    saveResult: Pair<String, ArtifactSaveResult>?,
    dismissSaveResult: (Pair<String, ArtifactSaveResult>) -> Unit,
    copyResult: FeedbackReceipt<Int>? = null,
    dismissCopied: (FeedbackReceipt<Int>) -> Unit = {},
) {
    if (!LocalDestinationInteractive.current) return
    val saveFailureMessage = saveResult?.second?.toSaveFailureMessageRes()
    val saveFailureOrder = remember(saveResult) { nextPaneFeedbackOrder() }
    PaneFeedback(
        listOf(
            failure?.let {
                PaneFeedbackError(it.order) {
                    PaneFeedbackFailure(snackbar, it, stringResource(it.value)) {
                        dismissFailure(it)
                    }
                }
            },
            if (saveResult != null && saveFailureMessage != null) {
                PaneFeedbackError(saveFailureOrder) {
                    PaneFeedbackFailure(snackbar, saveResult, stringResource(saveFailureMessage)) {
                        dismissSaveResult(saveResult)
                    }
                }
            } else null,
        ),
        snackbar = snackbar,
    ) {
        if (saveResult?.second == ArtifactSaveResult.Saved) {
            PaneFeedbackResult(snackbar, saveResult, stringResource(R.string.artifact_saved)) {
                dismissSaveResult(saveResult)
            }
        } else if (copyResult != null) {
            PaneFeedbackResult(snackbar, copyResult, stringResource(copyResult.value)) {
                dismissCopied(copyResult)
            }
        }
    }
}

@Composable
fun ArtifactActionFeedback(state: SnackbarHostState, modifier: Modifier = Modifier) {
    Box(modifier) {
        WorkspaceFeedbackHost(
            state,
            Modifier.padding(bottom = 8.dp),
            surfaceModifier = Modifier.testTag("artifact_action_feedback"),
        )
    }
}

@Composable
fun rememberRetainedPreviewReadStart(readStartedAt: TimeMark?, waiting: Boolean): TimeMark? {
    val activeReadStart = readStartedAt.takeIf { waiting }
    return retainLivePageContent(
        LocalDestinationInteractive.current || activeReadStart != null || !waiting,
        activeReadStart,
    )
}

@Stable
data class MediaImageSource(
    val sourceFile: PinnedDiskFile? = null,
    val fallbackBitmap: Bitmap? = null,
    val thumbnail: Bitmap? = null,
    val localFileState: LocalFileState? = null,
    val isLocalSource: Boolean = false,
    val hasCatalog: Boolean = false,
    val problem: ArtifactProblem? = null,
    val unsupported: Boolean = false,
    val previewOnly: Boolean = false,
    val readStartedAt: TimeMark? = null,
    val rememberFallbackThumbnail: (@Composable () -> Bitmap?)? = null,
    val onDiscardUnreadable: (suspend (PinnedDiskFile) -> Unit)? = null,
    val onRetainDecoded: ((Bitmap, MemoryCache.Key?) -> Unit)? = null,
    val originalName: String? = null,
    val originalSize: Long? =
        null, // The SVG reader may supply only a rendered cover, with no pinned original.
    val svgPreview: Boolean = false,
)

@Stable
data class MediaVideoSource(
    val stream: MediaStream? = null,
    val localFileState: LocalFileState? = null,
    val isLocalSource: Boolean = false,
    val hasCatalog: Boolean = false,
    val thumbnail: Bitmap? = null,
    val problem: ArtifactProblem? = null,
    val unsupported: Boolean = false,
    val isAvatar: Boolean = false,
    val readStartedAt: TimeMark? = null,
    val onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
    val rememberFallbackPoster: (@Composable (cacheOnly: Boolean) -> Bitmap?)? = null,
)

@Stable
data class MediaAudioSource(
    val stream: MediaStream? = null,
    val localFile: File? = null,
    val onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
)

@Stable
data class MediaHostedWebSource(
    val document: HostedWebDocument? = null,
    val problem: ArtifactProblem? = null,
    val unsupported: Boolean = false,
    val hasContent: Boolean = document != null || unsupported,
    val readStartedAt: TimeMark? = null,
)

@Stable
data class ViewerOverflowActions(
    val hasActions: Boolean = false,
    val panelOpen: Boolean = false,
    val onOpen: () -> Unit = {},
    val menuItems: @Composable () -> List<WorkspaceMenuItem> = { emptyList() },
) {
    companion object {
        val None = ViewerOverflowActions()
    }
}
