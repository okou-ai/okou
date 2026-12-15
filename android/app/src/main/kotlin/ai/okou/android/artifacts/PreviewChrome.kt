package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
internal fun ArtifactSaveResult.toMessageRes(): Int? =
    when (this) {
        ArtifactSaveResult.Saving -> R.string.artifact_saving
        ArtifactSaveResult.Denied -> R.string.artifact_save_denied
        ArtifactSaveResult.Failed -> R.string.artifact_save_failed
        ArtifactSaveResult.Saved -> null
    }

@StringRes
internal fun resolveViewerActionFeedback(
    sharing: Boolean,
    saveResult: ArtifactSaveResult?,
    @StringRes fallbackMessage: Int? = null,
): Int? =
    if (sharing) R.string.artifact_share_preparing
    else saveResult?.toMessageRes() ?: fallbackMessage

@Composable
internal fun ViewerActionFeedbackOverlay(
    @StringRes feedback: Int?,
    snackbar: SnackbarHostState?,
    modifier: Modifier = Modifier,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (feedback != null) {
            Surface(
                modifier = Modifier.padding(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = RoundedCornerShape(4.dp),
            ) {
                Text(
                    stringResource(feedback),
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (snackbar != null) ArtifactActionFeedback(snackbar)
    }
}

@Composable
internal fun rememberEntryFocusPredicate(
    enabled: Boolean,
    key: Any?,
    preserveEntryFocus: () -> Boolean,
): (() -> Boolean)? =
    if (!enabled || remember(key) { preserveEntryFocus() }) null else ({ !preserveEntryFocus() })

@Composable
internal fun ViewportFocusEffects(
    focus: FocusRequester,
    focusOnEntry: (() -> Boolean)? = null,
    onFocusRestored: (() -> Unit)? = null,
    focusOnCondition: Boolean = false,
) {
    val latestFocusOnEntry by rememberUpdatedState(focusOnEntry)
    val latestOnFocusRestored by rememberUpdatedState(onFocusRestored)
    if (focusOnEntry != null) {
        LaunchedWhenInteractive(focus) {
            if (latestFocusOnEntry?.invoke() == true) focus.requestFocus()
        }
    }
    if (onFocusRestored != null) {
        LaunchedWhenInteractive(focus) {
            if (focus.requestFocus()) latestOnFocusRestored?.invoke()
        }
    }
    if (focusOnCondition) {
        LaunchedWhenInteractive(focus) { focus.requestFocus() }
    }
}

@Composable
internal fun rememberViewportPagingFocusModifier(
    enabled: Boolean,
    contentDescription: String?,
    pagingActions: List<CustomAccessibilityAction>,
    focusOnEntry: (() -> Boolean)? = null,
    onFocusRestored: (() -> Unit)? = null,
    focusOnCondition: Boolean = false,
    keepFocusAfterRestore: Boolean = false,
    active: Boolean = true,
    fallbackContentDescription: Boolean = false,
): Modifier {
    var keepFocus by remember { mutableStateOf(false) }
    if (keepFocusAfterRestore) {
        LaunchedEffect(active) { if (!active) keepFocus = false }
    }
    val restoring by rememberUpdatedState(onFocusRestored != null)
    val latestOnFocusRestored by rememberUpdatedState(onFocusRestored)
    val effectiveEnabled =
        if (keepFocusAfterRestore) active && (enabled || onFocusRestored != null || keepFocus)
        else enabled
    return if (effectiveEnabled) {
        val focus = remember { FocusRequester() }
        val restoreCallback: (() -> Unit)? =
            if (onFocusRestored != null) {
                {
                    if (keepFocusAfterRestore) keepFocus = true
                    latestOnFocusRestored?.invoke()
                }
            } else null
        ViewportFocusEffects(
            focus = focus,
            focusOnEntry = focusOnEntry,
            onFocusRestored = restoreCallback,
            focusOnCondition = focusOnCondition,
        )
        Modifier.focusRequester(focus)
            .then(
                if (keepFocusAfterRestore) {
                    Modifier.onFocusChanged { if (!it.hasFocus && !restoring) keepFocus = false }
                } else Modifier,
            )
            .focusable()
            .semantics {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
                if (pagingActions.isNotEmpty()) customActions = pagingActions
            }
    } else if (fallbackContentDescription && contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
}

@Composable
internal fun ViewerStartupPlaceholder(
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
    if (bottomReservedHeight != null) {
        Column(container) {
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                contentAlignment = Alignment.Center,
            ) {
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
            Spacer(Modifier.fillMaxWidth().heightIn(min = bottomReservedHeight))
        }
    } else {
        BoxWithConstraints(container, contentAlignment = Alignment.Center) {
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
}
