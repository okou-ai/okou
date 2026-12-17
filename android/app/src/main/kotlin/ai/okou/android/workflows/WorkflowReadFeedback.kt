package ai.okou.android.workflows

import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadFeedbackHost
import ai.okou.android.PaneReadNotice
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.R
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.paneReadError
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal fun PaneReadAnnouncements.retainWorkflowReads(vararg failures: WorkflowReadFailure?) {
    retain(failures.mapNotNull { (it as? WorkflowReadFailure.Failed)?.feedbackOrder })
}

internal fun WorkflowReadFailure?.notice(
    @StringRes message: Int = R.string.workflow_refresh_failed,
): PaneReadNotice? =
    (this as? WorkflowReadFailure.Failed)?.let { PaneReadNotice(it.feedbackOrder, message) }

internal fun WorkflowState.connectionReadNotice(): PaneReadNotice? =
    connectionsFailure.notice(
        if (connections == null) ConnectorsR.string.connector_accounts_failed
        else R.string.workflow_refresh_failed,
    )

@Composable
internal fun WorkflowReadFeedbackHost(
    notices: List<PaneReadNotice>,
    announced: PaneReadAnnouncements,
    modifier: Modifier = Modifier,
) {
    PaneReadFeedbackHost(
        notices = notices,
        announcements = announced,
        modifier = modifier,
        hostModifier = Modifier.padding(bottom = 8.dp),
        surfaceModifier = Modifier.testTag("workflow_read_snackbar"),
        retainOrders = null,
    )
}

@Composable
internal fun workflowReadErrors(
    notices: List<PaneReadNotice>,
    announced: PaneReadAnnouncements,
    snackbar: SnackbarHostState,
): List<PaneFeedbackError> = notices.mapNotNull {
    paneReadError(it.order, it.message, announced, snackbar)
}

@Composable
internal fun WorkflowSnackbarHost(snackbar: SnackbarHostState, manageTimeout: Boolean = true) {
    PaneReadSnackbarHost(
        snackbar = snackbar,
        hostModifier = Modifier.padding(bottom = 8.dp),
        surfaceModifier = Modifier.testTag("workflow_read_snackbar"),
        manageTimeout = manageTimeout,
    )
}
