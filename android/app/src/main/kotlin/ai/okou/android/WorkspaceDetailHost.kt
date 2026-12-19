package ai.okou.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

internal fun workspaceDetailContent(
    backStack: List<WorkspaceDetailRoute>,
    animate: Boolean,
    onBack: (() -> Unit)?,
    content: @Composable ColumnScope.(WorkspaceDetailRoute) -> Unit,
): @Composable (Modifier) -> Unit = { modifier ->
    OkouNavDisplay(
        backStack = backStack,
        modifier = modifier,
        enabled = animate,
        contentKey = WorkspaceDetailRoute::key,
        onBack = onBack,
        pauseOnDrag =
            backStack.last().page.let {
                it is WorkspaceDetailPage.InlineArtifact || it is WorkspaceDetailPage.DraftPreview
            },
        transition = ::workspaceDetailTransition,
    ) { entry ->
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            content(entry)
        }
    }
}

@Composable
internal fun WorkspaceOuterHost(
    backStack: List<WorkspaceScreen>,
    modifier: Modifier,
    animate: Boolean,
    onBack: (() -> Unit)?,
    content: @Composable (WorkspaceScreen) -> Unit,
) {
    OkouNavDisplay(
        backStack = backStack,
        modifier = modifier,
        enabled = animate,
        contentKey = WorkspaceScreen::key,
        onBack = onBack,
        pauseOnDrag = backStack.lastOrNull() is WorkspaceScreen.AuthenticatedWeb,
        transition = { from, to, stackDirection ->
            (stackDirection ?: workspaceScreenDirection(from, to))?.let(::WorkspacePageTransition)
        },
        content = content,
    )
}
