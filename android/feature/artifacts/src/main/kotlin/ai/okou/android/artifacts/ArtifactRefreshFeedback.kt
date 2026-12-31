package ai.okou.android.artifacts

import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadFeedbackHost
import ai.okou.android.PaneReadNotice
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberPaneReadFeedback
import ai.okou.android.workflowLabel
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
fun rememberArtifactRefreshFeedback(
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
fun ResourcesRefreshFeedbackHost(
    artifactFailure: ArtifactRefreshFailure?,
    workflowFailure: ArtifactRefreshFailure?,
    relatedFailure: ArtifactRefreshFailure?,
    announcements: PaneReadAnnouncements,
    modifier: Modifier = Modifier,
    favoriteFailure: PaneReadNotice? = null,
) {
    PaneReadFeedbackHost(
        notices =
            listOfNotNull(
                favoriteFailure,
                artifactFailure?.let {
                    PaneReadNotice(it.order, R.string.artifact_catalog_refresh_failed)
                },
                workflowFailure?.let {
                    PaneReadNotice(
                        it.order,
                        workflowLabel(
                            R.string.chat_resources_workflows_load_failed,
                            R.string.chat_resources_skills_load_failed,
                        ),
                    )
                },
                relatedFailure?.let {
                    PaneReadNotice(it.order, R.string.chat_resources_related_load_failed)
                },
            ),
        announcements = announcements,
        modifier = modifier,
        hostModifier = Modifier.padding(bottom = 8.dp),
        surfaceModifier = Modifier.testTag("artifact_refresh_feedback"),
    )
}

@Composable
fun ArtifactRefreshFeedback(state: SnackbarHostState, modifier: Modifier) {
    PaneReadSnackbarHost(
        snackbar = state,
        modifier = modifier,
        hostModifier = Modifier.padding(bottom = 8.dp),
        surfaceModifier = Modifier.testTag("artifact_refresh_feedback"),
    )
}
