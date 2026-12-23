package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.core.media.R
import ai.okou.android.rememberSystemAnimationScale
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@StringRes
fun ArtifactSaveResult.toMessageRes(): Int? =
    when (this) {
        ArtifactSaveResult.Saving -> R.string.artifact_saving
        ArtifactSaveResult.Denied,
        ArtifactSaveResult.Failed,
        ArtifactSaveResult.Saved -> null
    }

@StringRes
fun ArtifactSaveResult.toSaveFailureMessageRes(): Int? =
    when (this) {
        ArtifactSaveResult.Denied -> R.string.artifact_save_denied
        ArtifactSaveResult.Failed -> R.string.artifact_save_failed
        ArtifactSaveResult.Saving,
        ArtifactSaveResult.Saved -> null
    }

@StringRes
fun resolveViewerActionFeedback(
    sharing: Boolean,
    saveResult: ArtifactSaveResult?,
    @StringRes fallbackMessage: Int? = null,
    opening: Boolean = false,
): Int? =
    when {
        opening -> R.string.artifact_open_preparing
        sharing -> R.string.artifact_share_preparing
        else -> saveResult?.toMessageRes() ?: fallbackMessage
    }

@Composable
fun ViewerActionFeedbackOverlay(
    @StringRes feedback: Int?,
    snackbar: SnackbarHostState?,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (feedback != null) {
            Surface(
                modifier = Modifier.padding(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = RoundedCornerShape(4.dp),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(feedback),
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics {
                            liveRegion = LiveRegionMode.Polite
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    action?.invoke()
                }
            }
        }
        if (snackbar != null) ArtifactActionFeedback(snackbar)
    }
}

@Composable
fun rememberEntryFocusPredicate(
    enabled: Boolean,
    key: Any?,
    preserveEntryFocus: () -> Boolean,
): (() -> Boolean)? =
    if (!enabled || remember(key) { preserveEntryFocus() }) null else ({ !preserveEntryFocus() })

@Composable
fun ViewportFocusEffects(
    focus: FocusRequester,
    focusOnEntry: (() -> Boolean)? = null,
    onFocusRestored: (() -> Unit)? = null,
    focusOnCondition: Boolean = false,
) {
    val settled = LocalPagerSettled.current
    val latestFocusOnEntry by rememberUpdatedState(focusOnEntry)
    val latestOnFocusRestored by rememberUpdatedState(onFocusRestored)
    if (focusOnEntry != null) {
        LaunchedWhenInteractive(focus, enabled = settled) {
            if (latestFocusOnEntry?.invoke() == true) focus.requestFocus()
        }
    }
    if (onFocusRestored != null) {
        LaunchedWhenInteractive(focus, enabled = settled) {
            if (focus.requestFocus()) latestOnFocusRestored?.invoke()
        }
    }
    if (focusOnCondition) {
        LaunchedWhenInteractive(focus, enabled = settled) { focus.requestFocus() }
    }
}

@Composable
fun Modifier.viewportPagingFocus(
    enabled: Boolean,
    contentDescription: String?,
    pagingActions: List<CustomAccessibilityAction>,
    focusOnEntry: (() -> Boolean)? = null,
    onFocusRestored: (() -> Unit)? = null,
    focusOnCondition: Boolean = false,
): Modifier {
    if (!enabled) return this
    val focus = remember { FocusRequester() }
    ViewportFocusEffects(
        focus = focus,
        focusOnEntry = focusOnEntry,
        onFocusRestored = onFocusRestored,
        focusOnCondition = focusOnCondition,
    )
    return focusRequester(focus).focusable().semantics {
        if (contentDescription != null) {
            this.contentDescription = contentDescription
        }
        if (pagingActions.isNotEmpty()) customActions = pagingActions
    }
}

@Composable
fun ArtifactStartupPlaceholder(
    mode: ArtifactPreviewMode,
    loading: Boolean,
    modifier: Modifier = Modifier,
) {
    when (mode) {
        ArtifactPreviewMode.Image ->
            ViewerStartupPlaceholder(
                loading = loading,
                ratio = 4f / 3f,
                loadingLabel = R.string.artifact_image_loading,
                tag = "artifact_image_loading_skeleton",
                modifier = modifier,
            )
        ArtifactPreviewMode.Video ->
            BoxWithConstraints(modifier) {
                ViewerStartupPlaceholder(
                    loading = loading,
                    ratio = 16f / 9f,
                    loadingLabel = R.string.inline_video_loading,
                    tag = "artifact_video_loading_skeleton",
                    modifier = Modifier.matchParentSize(),
                    bottomReservedHeight = videoControlsReservedHeight(maxWidth),
                )
            }
        ArtifactPreviewMode.Pdf ->
            ViewerStartupPlaceholder(
                loading = loading,
                ratio = PdfSkeletonAspectRatio,
                loadingLabel = R.string.artifact_pdf_loading,
                tag = "artifact_pdf_loading_skeleton",
                modifier = modifier,
            )
        ArtifactPreviewMode.Presentation ->
            ViewerStartupPlaceholder(
                loading = loading,
                ratio = PresentationSkeletonAspectRatio,
                loadingLabel = R.string.artifact_preview_loading,
                tag = "artifact_preview_loading",
                modifier = modifier,
            )
        ArtifactPreviewMode.Standard -> Unit
    }
}

@Composable
fun ViewerStartupPlaceholder(
    loading: Boolean,
    ratio: Float,
    @StringRes loadingLabel: Int,
    tag: String,
    modifier: Modifier = Modifier,
    announce: Boolean = LocalDestinationInteractive.current,
    bottomReservedHeight: Dp? = null,
) {
    val animationScale = rememberSystemAnimationScale()
    val container = modifier.background(MaterialTheme.colorScheme.surface)
    val viewport: @Composable (Modifier) -> Unit = { boxModifier ->
        BoxWithConstraints(boxModifier, contentAlignment = Alignment.Center) {
            if (loading) {
                ViewerLoadingSkeleton(
                    ratio = ratio,
                    animationScale = animationScale,
                    announce = announce,
                    loadingLabel = loadingLabel,
                    tag = tag,
                )
            }
        }
    }
    if (bottomReservedHeight != null) {
        Column(container) {
            viewport(Modifier.weight(1f).fillMaxWidth().clipToBounds())
            Spacer(Modifier.fillMaxWidth().heightIn(min = bottomReservedHeight))
        }
    } else {
        viewport(container)
    }
}
