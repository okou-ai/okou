package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.roundToInt
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

const val WorkspacePageExitMillis = 90
const val WorkspaceSearchMotionMillis = OkouMotion.transitionMillis

@Composable
fun rememberWorkspaceSearchTransition(
    searchActive: Boolean,
    ownsBack: Boolean,
    animateNavigation: Boolean = true,
    closeSearch: () -> Unit,
): Transition<Boolean> {
    val state = remember { SeekableTransitionState(searchActive) }
    val transition = rememberTransition(state, label = "Workspace search")
    val navigation = rememberNavigationEventState(NavigationEventInfo.None)
    val animate = animateNavigation && !rememberReducedMotion()
    val backEnabled = ownsBack && rememberDestinationResumed()
    val seek = animate && backEnabled && !WindowInsets.isImeVisible
    val hasBackOwner by rememberUpdatedState(backEnabled)
    val seekEnabled by rememberUpdatedState(seek)
    if (backEnabled) NavigationBackHandler(navigation, onBackCompleted = closeSearch)

    LaunchedEffect(state, searchActive, animate) {
        snapshotFlow {
            // Let programmatic entry settle before seeking a Search-to-Home segment.
            val ready = searchActive && state.currentState
            val progress =
                if (ready && seekEnabled) {
                    navigation.transitionState.workspaceBackEvent()?.progress?.coerceIn(0f, 1f)
                } else null
            (ready && !hasBackOwner) to progress
        }
            .collectLatest { (retired, progress) ->
                when {
                    !animate -> state.snapTo(searchActive)
                    progress != null -> state.seekTo(OkouMotion.standard.transform(progress), false)
                    // Ownership can change during a rewind, when progress is already absent.
                    retired && !state.targetState -> state.snapTo(searchActive)
                    searchActive == state.currentState && searchActive != state.targetState ->
                        coroutineScope {
                            // Rewind the current segment for gesture cancellation or Back
                            // during entry, keeping the toolbar and both fades in sync.
                            val destination = state.targetState
                            val fraction = Animatable(state.fraction)
                            val rewind = launch {
                                snapshotFlow { fraction.value }
                                    .collectLatest { state.seekTo(it, destination) }
                            }
                            fraction.animateTo(
                                0f,
                                animationSpec =
                                    tween(
                                        (WorkspaceSearchMotionMillis * fraction.value).roundToInt(),
                                        easing = OkouMotion.standard,
                                    ),
                            )
                            rewind.cancelAndJoin()
                            state.snapTo(searchActive)
                        }
                    else -> state.animateTo(searchActive)
                }
            }
    }
    return transition
}

@Composable
fun WorkspaceSearchPane(
    transition: Transition<Boolean>?,
    modifier: Modifier,
    toolbar: @Composable (Transition<Boolean>) -> Unit,
    liveSearch: Boolean = transition?.targetState == true,
    content: @Composable (search: Boolean) -> Unit,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (transition == null) {
            content(false)
        } else {
            // The list runs on behind the header, which keeps its own touches.
            Box(Modifier.pointerInput(Unit) {}) { toolbar(transition) }
            LiveTransitionContent(
                transition = transition,
                enterMillis = WorkspaceSearchMotionMillis - WorkspacePageExitMillis,
                enterDelayMillis = WorkspacePageExitMillis,
                exitMillis = WorkspacePageExitMillis,
                modifier = Modifier.zIndex(-1f).fillMaxSize(),
                liveState = liveSearch,
                clip = false,
                content = content,
            )
        }
    }
}
