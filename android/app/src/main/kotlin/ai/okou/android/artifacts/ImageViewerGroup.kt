package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.rememberArtifactImageViewerState
import ai.okou.android.state.rememberImageViewerExpanded
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import kotlinx.coroutines.launch

@Composable
internal fun ImageViewerGroup(
    pager: PagerState,
    wide: Boolean,
    back: () -> Unit,
    activeUnavailable: Boolean,
    overlayStart: Dp? = null,
    mixedTypes: Boolean = false,
    keepNeighbors: Boolean = false,
    lockPaging: Boolean = false,
    activeKey: Any = pager.settledPage,
    expandedState: MutableState<Boolean> = rememberImageViewerExpanded(),
    toolbar: @Composable (Boolean, () -> Unit) -> Unit,
    content:
        @Composable
        (
            Int,
            ZoomState?,
            ArtifactImageViewerState?,
            List<CustomAccessibilityAction>,
            Modifier,
            Float,
        ) -> Unit,
) {
    var expanded by expandedState
    val count = pager.pageCount
    val selected = pager.settledPage
    val zoom = key(activeKey, activeUnavailable) { rememberZoomState() }
    val viewer =
        key(activeKey, activeUnavailable) {
            rememberArtifactImageViewerState(zoom.zoomable::viewpoint)
        }
    val scope = rememberCoroutineScope()
    val animationScale = rememberSystemAnimationScale()
    val previous =
        stringResource(
            if (mixedTypes) R.string.artifact_previous_item
            else R.string.artifact_image_previous_page,
        )
    val next =
        stringResource(
            if (mixedTypes) R.string.artifact_next_item else R.string.artifact_image_next_page,
        )
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun move(offset: Int): Boolean {
        val destination = selected + offset
        if (destination !in 0 until count || pager.isScrollInProgress) return false
        scope.launch {
            if (animationScale == 0f) pager.scrollToPage(destination)
            else pager.animateScrollToPage(destination)
        }
        return true
    }
    fun pageKey(event: KeyEvent): Boolean =
        when {
            event.type != KeyEventType.KeyDown -> false
            lockPaging -> false
            !activeUnavailable && zoom.zoomable.isZoomed -> false
            event.key == Key.DirectionLeft -> move(if (rtl) 1 else -1)
            event.key == Key.DirectionRight -> move(if (rtl) -1 else 1)
            else -> false
        }
    ImageViewerSurface(
        wide,
        expanded,
        { expanded = it },
        back,
        overlayStart,
        toolbar = toolbar,
    ) { modifier ->
        if (count == 1 && !keepNeighbors) {
            content(0, zoom, viewer, emptyList(), modifier, animationScale)
        } else {
            val pagingActions = buildList {
                if (selected > 0) add(CustomAccessibilityAction(previous) { move(-1) })
                if (selected + 1 < count) add(CustomAccessibilityAction(next) { move(1) })
            }
            HorizontalPager(
                state = pager,
                beyondViewportPageCount = if (keepNeighbors) 1 else 0,
                userScrollEnabled = !lockPaging && (activeUnavailable || !zoom.zoomable.isZoomed),
                modifier =
                    modifier
                        .fillMaxSize()
                        .testTag("image_viewer_pager")
                        .then(
                            if (mixedTypes) Modifier.onKeyEvent(::pageKey)
                            else Modifier.onPreviewKeyEvent(::pageKey),
                        ),
            ) { index ->
                val active = index == selected
                val semantics =
                    if (active) Modifier
                    else Modifier.clearAndSetSemantics { hideFromAccessibility() }
                val interactive = active && LocalDestinationInteractive.current
                val maxLifecycle = if (active) Lifecycle.State.RESUMED else Lifecycle.State.STARTED
                ScopedEntryLifecycleOwner(maxLifecycle) {
                    CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                        Box(Modifier.fillMaxSize().then(semantics)) {
                            content(
                                index,
                                zoom.takeIf { active },
                                viewer.takeIf { active },
                                pagingActions.takeIf { active }.orEmpty(),
                                Modifier.fillMaxSize(),
                                animationScale,
                            )
                        }
                    }
                }
            }
        }
    }
}
