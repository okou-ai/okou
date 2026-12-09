package ai.okou.android

import androidx.compose.animation.core.Transition
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

internal const val WorkspaceSearchMotionMillis = OkouMotion.Medium1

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
            WorkspaceTransitionSnapshotHost(
                transition = transition,
                enterMillis = WorkspaceSearchMotionMillis - WorkspacePageExitMillis,
                enterDelayMillis = WorkspacePageExitMillis,
                exitMillis = WorkspacePageExitMillis,
                modifier = Modifier.fillMaxSize(),
                content = content,
            )
        }
    }
}
