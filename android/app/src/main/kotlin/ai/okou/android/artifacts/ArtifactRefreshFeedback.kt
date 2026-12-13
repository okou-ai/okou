package ai.okou.android.artifacts

import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadNotice
import ai.okou.android.R
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.rememberPaneReadFeedback
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun rememberArtifactRefreshFeedback(
    query: ArtifactQuery,
    state: ArtifactCatalogState?,
    announcements: PaneReadAnnouncements,
): SnackbarHostState {
    val failure = state?.takeIf { it.query == query }?.refreshFailure
    return rememberPaneReadFeedback(
        announcements,
        failure?.order,
        R.string.artifact_catalog_refresh_failed,
    )
}

@Composable
internal fun rememberResourcesRefreshFeedback(
    artifactFailure: ArtifactRefreshFailure?,
    workflowFailure: ArtifactRefreshFailure?,
    relatedFailure: ArtifactRefreshFailure?,
    announcements: PaneReadAnnouncements,
): SnackbarHostState =
    rememberPaneReadFeedback(
        announcements = announcements,
        notices =
            listOfNotNull(
                artifactFailure?.let {
                    PaneReadNotice(it.order, R.string.artifact_catalog_refresh_failed)
                },
                workflowFailure?.let {
                    PaneReadNotice(it.order, R.string.chat_resources_workflows_load_failed)
                },
                relatedFailure?.let {
                    PaneReadNotice(it.order, R.string.chat_resources_related_load_failed)
                },
            ),
    )

@Composable
internal fun ArtifactRefreshFeedback(state: SnackbarHostState, modifier: Modifier) {
    Box(modifier) {
        WorkspaceFeedbackHost(
            state,
            Modifier.padding(bottom = 8.dp),
            manageTimeout = false,
            surfaceModifier = Modifier.testTag("artifact_refresh_feedback"),
        )
    }
}
