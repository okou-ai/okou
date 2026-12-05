package ai.okou.android.connectors

import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.FeedbackReceipt
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.R
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.chat.ContentReadFeedback
import ai.okou.android.paneReadError
import ai.okou.android.showFeedbackFailure
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal data class ConnectorReadNotice(val round: Long, @StringRes val message: Int)

internal fun ConnectorRead<*>.notice(@StringRes message: Int = R.string.connector_refresh_failed) =
    failureRound?.let {
        ConnectorReadNotice(it, message)
    }

@Composable
internal fun rememberConnectorReadFeedback(
    notice: ConnectorReadNotice?,
    announcements: PaneReadAnnouncements,
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
): SnackbarHostState =
    rememberConnectorReadFeedback(listOfNotNull(notice), announcements, extraErrors)

@Composable
internal fun rememberConnectorReadFeedback(
    notices: List<ConnectorReadNotice>,
    announcements: PaneReadAnnouncements,
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
): SnackbarHostState {
    val snackbar = remember { SnackbarHostState() }
    announcements.RetireOnExit(notices.map { it.round })
    PaneFeedback(
        notices.mapNotNull { paneReadError(it.round, it.message, announcements, snackbar) } +
            extraErrors(snackbar),
    )
    return snackbar
}

@Composable
internal fun ConnectorReadFeedbackHost(
    notices: List<ConnectorReadNotice>,
    announcements: PaneReadAnnouncements,
    modifier: Modifier = Modifier,
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
) {
    val snackbar = rememberConnectorReadFeedback(notices, announcements, extraErrors)
    Box(modifier) { WorkspaceFeedbackHost(snackbar, Modifier) }
}

internal class ShownPolicyFailures(
    private val onDismiss: (FeedbackReceipt<ConnectorPolicyFailure>) -> Unit,
) {
    private val shown = LinkedHashSet<FeedbackReceipt<ConnectorPolicyFailure>>()

    fun markShown(receipt: FeedbackReceipt<ConnectorPolicyFailure>) {
        shown.add(receipt)
    }

    fun dismiss(receipt: FeedbackReceipt<ConnectorPolicyFailure>) {
        shown.remove(receipt)
        onDismiss(receipt)
    }

    fun retireShown() {
        val pending = shown.toList()
        shown.clear()
        pending.forEach(onDismiss)
    }
}

@Composable
internal fun rememberShownPolicyFailures(
    onDismiss: (FeedbackReceipt<ConnectorPolicyFailure>) -> Unit,
): ShownPolicyFailures {
    val latestDismiss = rememberUpdatedState(onDismiss)
    val tracker = remember { ShownPolicyFailures { latestDismiss.value(it) } }
    DisposableEffect(tracker) { onDispose { tracker.retireShown() } }
    return tracker
}

@Composable
internal fun connectorPolicyFailureError(
    receipt: FeedbackReceipt<ConnectorPolicyFailure>?,
    snackbar: SnackbarHostState,
    shown: ShownPolicyFailures,
): PaneFeedbackError? {
    receipt ?: return null
    val message = stringResource(R.string.chat_connector_save_failed)
    return PaneFeedbackError(receipt.order) {
        val currentShown = rememberUpdatedState(shown)
        LaunchedEffect(snackbar, receipt, message) {
            currentShown.value.markShown(receipt)
            snackbar.showFeedbackFailure(message)
            currentShown.value.dismiss(receipt)
        }
    }
}

@Composable
internal fun ConnectorReadFailureContent(
    failure: ConnectorReadFailure,
    @StringRes unavailable: Int,
    modifier: Modifier,
    failureLayout: ContentIllustrationLayout = ContentIllustrationLayout.Viewport,
) {
    if (failure == ConnectorReadFailure.Unavailable) {
        ConnectorReadError(unavailable, modifier)
    } else {
        ContentReadFailure(
            R.string.chat_list_first_load_failed,
            modifier.fillMaxWidth(),
            failureLayout = failureLayout,
        )
    }
}

@Composable
internal fun ConnectorReadError(@StringRes message: Int, modifier: Modifier = Modifier) {
    ContentReadFeedback(
        message,
        modifier.fillMaxWidth().padding(start = 12.dp, top = 24.dp, end = 12.dp),
    )
}
