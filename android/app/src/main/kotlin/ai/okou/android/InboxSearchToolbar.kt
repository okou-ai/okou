package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The inbox header with the search field at rest between the workspace avatar and the actions. */
@Composable
internal fun InboxSearchToolbar(
    widthDp: Int,
    listWidth: Int?,
    transition: Transition<Boolean>,
    avatar: (@Composable () -> Unit)?,
    searchBack: @Composable () -> Unit,
    field: @Composable (Modifier, Boolean) -> Unit,
    actions: @Composable () -> Unit,
    liveSearch: Boolean = transition.targetState,
) {
    val reducedMotion = rememberReducedMotion()
    val expansion =
        transition.animateFloat(
            transitionSpec = { tween(WorkspaceSearchMotionMillis, easing = OkouMotion.standard) },
            label = "Search field width",
        ) { search ->
            if (search) 1f else 0f
        }
    WorkspaceSearchToolbar(
        widthDp = widthDp,
        listWidth = listWidth,
        expansion = { if (reducedMotion) (if (liveSearch) 1f else 0f) else expansion.value },
        leading = {
            LiveTransitionContent(
                transition = transition,
                enterMillis = 150,
                enterDelayMillis = 60,
                exitMillis = WorkspacePageExitMillis,
                modifier =
                    Modifier.size(workspaceSearchControlHeight())
                        .testTag("workspace_search_leading"),
                contentAlignment = Alignment.Center,
                liveState = liveSearch,
            ) { search ->
                if (search) searchBack()
                else if (avatar != null) avatar()
                else
                    Box(
                        Modifier.fillMaxSize()
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                                CircleShape,
                            ),
                    )
            }
        },
        field = { modifier ->
            LiveTransitionContent(
                transition = transition,
                enterMillis = 150,
                enterDelayMillis = 60,
                exitMillis = WorkspacePageExitMillis,
                modifier =
                    modifier
                        .height(workspaceSearchControlHeight())
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                contentAlignment = Alignment.CenterStart,
                liveState = liveSearch,
            ) { search ->
                field(Modifier.fillMaxWidth(), search)
            }
        },
        actions = { modifier ->
            LiveTransitionVisibility(
                transition = transition,
                enterMillis = 150,
                enterDelayMillis = 100,
                exitMillis = WorkspacePageExitMillis,
                modifier = modifier,
                liveVisible = !liveSearch,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actions()
                }
            }
        },
    )
}
