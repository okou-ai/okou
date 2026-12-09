package ai.okou.android

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

internal const val WorkspaceSearchMotionMillis = OkouMotion.Medium1

internal fun workspaceSearchFadeIn(millis: Int, delay: Int) =
    fadeIn(tween(millis, delay, OkouMotion.Enter))

internal fun workspaceSearchFadeOut() =
    fadeOut(tween(WorkspacePageExitMillis, easing = OkouMotion.Exit))

@Composable
internal fun WorkspaceSearchPane(
    transition: Transition<Boolean>?,
    modifier: Modifier,
    toolbar: @Composable (Transition<Boolean>) -> Unit,
    content: @Composable (search: Boolean) -> Unit,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (transition == null) {
            content(false)
        } else {
            toolbar(transition)
            transition.AnimatedContent(
                modifier = Modifier.fillMaxSize(),
                transitionSpec = {
                    (workspaceSearchFadeIn(
                            WorkspaceSearchMotionMillis - WorkspacePageExitMillis,
                            WorkspacePageExitMillis,
                        ) togetherWith workspaceSearchFadeOut())
                        .using(null)
                },
            ) { search ->
                WorkspacePaneLayer(search == transition.targetState, Modifier.fillMaxSize()) {
                    content(search)
                }
            }
        }
    }
}
