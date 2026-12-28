package ai.okou.android.artifacts

import ai.okou.android.ContentReadFailure
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.core.media.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.restoreFocusIfKeyboard
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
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
import androidx.compose.ui.unit.sp
import java.text.NumberFormat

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
    Column(
        modifier.padding(bottom = LocalViewerCountHeight.current),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (feedback != null) {
            Surface(
                modifier = Modifier.padding(16.dp),
                color = OkouFloatingControlDefaults.containerColor,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = RoundedCornerShape(OkouRadius.control),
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

/** The height the item count takes at the bottom of the page, which feedback stays above. */
val LocalViewerCountHeight = compositionLocalOf { 0.dp }

internal val LocalViewerBottomControls = compositionLocalOf<MutableState<Dp>?> { null }

/**
 * Reports the [height] of the controls a page keeps at its bottom, so the item count clears them.
 */
@Composable
fun ViewerBottomControls(height: Dp) {
    val controls = LocalViewerBottomControls.current ?: return
    DisposableEffect(controls, height) {
        controls.value = height
        onDispose { controls.value = 0.dp }
    }
}

/** One caption line in its capsule, and the space under it. */
@Composable
internal fun viewerCountHeight(): Dp =
    with(LocalDensity.current) { CountLineHeight.toDp() } + OkouSpace.xs * 2 + OkouSpace.sm

private val CountLineHeight = 16.sp

@Composable
internal fun viewerCountLabel(index: Int, count: Int): String {
    val locale = LocalLocale.current.platformLocale
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    return "${numbers.format(index + 1)} / ${numbers.format(count)}"
}

/** Which of several items is open, as iOS draws it over the bottom of the picture. */
@Composable
internal fun ViewerCount(index: Int, count: Int, modifier: Modifier = Modifier) {
    Text(
        viewerCountLabel(index, count),
        modifier
            .testTag("artifact_preview_count")
            .okouFloatingContainer()
            .padding(horizontal = OkouSpace.md, vertical = OkouSpace.xs),
        color = MaterialTheme.colorScheme.onSurface,
        style =
            MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.sp,
                lineHeight = CountLineHeight,
                fontFeatureSettings = "tnum",
            ),
    )
}

/** A page that cannot show its file: the shared failure with the ways on that [recovery] has. */
@Composable
fun ViewerReadFailure(
    @StringRes message: Int,
    recovery: ViewerRecovery,
    modifier: Modifier = Modifier,
    canRetry: Boolean = true,
) {
    val retry = recovery.retry.takeIf { canRetry }
    val openWith = recovery.openWith
    ContentReadFailure(
        message,
        modifier,
        action =
            if (retry == null && openWith == null) null
            else {
                { ViewerRecoveryActions(retry, openWith, recovery.openWithEnabled) }
            },
    )
}

@Composable
fun ViewerRecoveryActions(
    retry: (() -> Unit)?,
    openWith: (() -> Unit)?,
    openWithEnabled: Boolean = true,
    focusable: Boolean = true,
) {
    val focus = Modifier.focusProperties { if (!focusable) canFocus = false }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        if (retry != null) {
            OkouActionButton(
                stringResource(UiR.string.okou_retry),
                onClick = { if (focusable) retry() },
                modifier = focus.testTag("artifact_retry_button"),
                treatment = OkouActionTreatment.Outline,
                isCompact = true,
                isCapsule = false,
            )
        }
        if (openWith != null) {
            OkouActionButton(
                stringResource(R.string.artifact_open_with),
                onClick = { if (focusable) openWith() },
                modifier = focus.testTag("artifact_open_with_button"),
                enabled = openWithEnabled,
                treatment = OkouActionTreatment.Outline,
                isCompact = true,
                isCapsule = false,
            )
        }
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
    val input = LocalInputModeManager.current
    val latestFocusOnEntry by rememberUpdatedState(focusOnEntry)
    val latestOnFocusRestored by rememberUpdatedState(onFocusRestored)
    if (focusOnEntry != null) {
        LaunchedWhenInteractive(focus, enabled = settled) {
            if (latestFocusOnEntry?.invoke() == true) focus.restoreFocusIfKeyboard(input)
        }
    }
    if (onFocusRestored != null) {
        LaunchedWhenInteractive(focus, enabled = settled) {
            if (focus.restoreFocusIfKeyboard(input)) latestOnFocusRestored?.invoke()
        }
    }
    if (focusOnCondition) {
        LaunchedWhenInteractive(focus, enabled = settled) { focus.restoreFocusIfKeyboard(input) }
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
                    bottomReservedHeight =
                        rememberVideoControlsLayout(constraints.maxWidth).videoHeight,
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
        ArtifactPreviewMode.HostedWeb ->
            ViewerStartupPlaceholder(
                loading = loading,
                ratio = HostedWebSkeletonAspectRatio,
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
