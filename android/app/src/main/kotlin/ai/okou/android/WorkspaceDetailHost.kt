package ai.okou.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize

// Plain classes keep referential equality so updated local function references (such as `::back`)
// cannot compare equal across recompositions and skip back-handler updates.
internal class WorkspaceDetailBack(val previous: WorkspaceDetailRoute, val onBack: () -> Unit)

internal class WorkspaceScreenBack(val previous: WorkspaceScreen, val onBack: () -> Unit)

internal fun workspaceDetailContent(
    route: WorkspaceDetailRoute,
    viewport: IntSize,
    animate: Boolean,
    predictiveBack: WorkspaceDetailBack?,
    content: @Composable ColumnScope.(WorkspaceDetailPage) -> Unit,
): @Composable (Modifier) -> Unit = { modifier ->
    OkouNavDisplay(
        backStack = routeBackStack(route, predictiveBack?.previous, WorkspaceDetailRoute::key),
        modifier = modifier,
        viewport = viewport,
        enabled = animate,
        contentKey = WorkspaceDetailRoute::key,
        onBack = predictiveBack?.onBack,
        pauseOnDrag = route.page is WorkspaceDetailPage.InlineArtifact,
        transition = ::workspaceDetailTransition,
    ) { entry ->
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            content(entry.page)
        }
    }
}

@Composable
internal fun WorkspaceOuterHost(
    screen: WorkspaceScreen,
    viewport: IntSize,
    modifier: Modifier,
    animate: Boolean,
    predictiveBack: WorkspaceScreenBack?,
    content: @Composable (WorkspaceScreen) -> Unit,
) {
    OkouNavDisplay(
        backStack = routeBackStack(screen, predictiveBack?.previous, WorkspaceScreen::key),
        modifier = modifier,
        viewport = viewport,
        enabled = animate,
        contentKey = WorkspaceScreen::key,
        onBack = predictiveBack?.onBack,
        transition = { from, to ->
            workspaceScreenDirection(from, to)?.let(::WorkspacePageTransition)
        },
        content = content,
    )
}
