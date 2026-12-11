package ai.okou.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.roundToInt
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal const val WorkspaceSearchMotionMillis = OkouMotion.Medium1

internal class WorkspaceSearchPreviews(val body: WorkspaceBackPreview) {
    val leading = WorkspaceBackPreview()
    val entryField = WorkspaceBackPreview()
    val actions = WorkspaceBackPreview()

    val hasHome: Boolean
        get() = body.hasContent && leading.hasContent && entryField.hasContent
}

@Composable
internal fun rememberWorkspaceSearchPreviews(viewport: IntSize): WorkspaceSearchPreviews? {
    val body = rememberWorkspaceBackPreview(viewport) ?: return null
    return remember(body) { WorkspaceSearchPreviews(body) }
}

@Composable
internal fun rememberWorkspaceSearchTransition(
    searchActive: Boolean,
    ownsBack: Boolean,
    previews: WorkspaceSearchPreviews?,
    animateNavigation: Boolean = true,
    closeSearch: () -> Unit,
): Transition<Boolean> {
    val state = remember(previews) { SeekableTransitionState(searchActive) }
    val transition = rememberTransition(state, label = "Workspace search")
    val navigation = rememberNavigationEventState(NavigationEventInfo.None)
    val animate = animateNavigation && !rememberReducedMotion()
    val seek = animate && ownsBack && !WindowInsets.isImeVisible
    NavigationBackHandler(navigation, isBackEnabled = ownsBack, onBackCompleted = closeSearch)

    LaunchedEffect(state, searchActive, seek, animate) {
        snapshotFlow {
            // Let programmatic entry settle before seeking a Search-to-Home segment.
            if (seek && searchActive && state.currentState && previews?.hasHome == true) {
                navigation.transitionState.workspaceBackEvent()?.progress?.coerceIn(0f, 1f)
            } else null
        }
            .collectLatest { progress ->
                when {
                    !animate -> state.snapTo(searchActive)
                    progress != null -> state.seekTo(OkouMotion.Standard.transform(progress), false)
                    searchActive && state.currentState && !state.targetState ->
                        coroutineScope {
                            // Rewind the same segment. Changing its target would replace the
                            // fade-through timing curve and jump the toolbar during cancellation.
                            val fraction = Animatable(state.fraction)
                            val rewind = launch {
                                snapshotFlow { fraction.value }
                                    .collectLatest { state.seekTo(it, false) }
                            }
                            fraction.animateTo(
                                0f,
                                animationSpec =
                                    tween(
                                        (WorkspaceSearchMotionMillis * fraction.value).roundToInt(),
                                        easing = OkouMotion.Standard,
                                    ),
                            )
                            rewind.cancelAndJoin()
                            state.snapTo(true)
                        }
                    else -> state.animateTo(searchActive)
                }
            }
    }
    return transition
}

@Composable
internal fun WorkspaceSearchPane(
    transition: Transition<Boolean>?,
    modifier: Modifier,
    toolbar: @Composable (Transition<Boolean>) -> Unit,
    liveSearch: Boolean = transition?.targetState == true,
    homePreview: WorkspaceBackPreview? = null,
    content: @Composable (search: Boolean) -> Unit,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (transition == null) {
            content(false)
        } else {
            toolbar(transition)
            WorkspaceTransitionSnapshotHost(
                transition = transition,
                enterMillis = WorkspaceSearchMotionMillis - WorkspacePageExitMillis,
                enterDelayMillis = WorkspacePageExitMillis,
                exitMillis = WorkspacePageExitMillis,
                modifier = Modifier.fillMaxSize(),
                liveState = liveSearch,
                homePreview = homePreview,
                content = content,
            )
        }
    }
}
