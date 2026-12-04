package ai.okou.android.artifacts

import ai.okou.android.PaneFeedback
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.R
import ai.okou.android.ReadFailureAnnouncement
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.paneReadError
import ai.okou.android.rememberReadFailureFeedback
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun rememberArtifactRefreshFeedback(
    model: ArtifactCatalogModel?,
    query: ArtifactQuery,
    state: ArtifactCatalogState?,
    announcement: ReadFailureAnnouncement,
): SnackbarHostState {
    val failure = state?.takeIf { it.query == query }?.refreshFailure
    return rememberReadFailureFeedback(
        scope = model to query,
        failureRound = failure,
        message = stringResource(R.string.artifact_catalog_refresh_failed),
        announcement = announcement,
    )
}

@Composable
internal fun rememberResourcesRefreshFeedback(
    artifactFailure: ArtifactRefreshFailure?,
    workflowFailure: ArtifactRefreshFailure?,
    relatedFailure: ArtifactRefreshFailure?,
    announcements: PaneReadAnnouncements,
): SnackbarHostState {
    val snackbar = remember(announcements) { SnackbarHostState() }
    val failures =
        listOfNotNull(
            artifactFailure?.let { it.order to R.string.artifact_catalog_refresh_failed },
            workflowFailure?.let { it.order to R.string.chat_resources_workflows_load_failed },
            relatedFailure?.let { it.order to R.string.chat_resources_related_load_failed },
        )
    SideEffect { announcements.retain(failures.map { it.first }) }
    val errors = failures.mapNotNull { (order, message) ->
        paneReadError(order, message, announcements, snackbar)
    }
    announcements.RetireOnExit(listOfNotNull(errors.minOfOrNull { it.order }))
    PaneFeedback(errors)
    WorkspaceFeedbackTimeout(snackbar)
    return snackbar
}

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
