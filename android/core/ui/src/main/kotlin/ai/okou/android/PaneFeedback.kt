package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import java.util.concurrent.atomic.AtomicLong

private val feedbackOrder = AtomicLong()

fun nextPaneFeedbackOrder(): Long = feedbackOrder.incrementAndGet()

class FeedbackReceipt<out T>(val value: T) {
    val order = nextPaneFeedbackOrder()
}

class PaneFeedbackError(val order: Long, val present: @Composable () -> Unit)

class PaneReadAnnouncements {
    private val dismissed = mutableStateOf(emptySet<Long>())

    fun contains(order: Long): Boolean = order in dismissed.value

    fun dismiss(order: Long) {
        dismissed.value += order
    }

    fun retain(active: Collection<Long>) {
        dismissed.value = dismissed.value.intersect(active)
    }

    @Composable
    fun RetireOnExit(orders: List<Long>) {
        if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
        val current = rememberUpdatedState(orders)
        DisposableEffect(this) { onDispose { dismissed.value += current.value } }
    }
}

@Composable
fun paneReadError(
    order: Long,
    @StringRes message: Int,
    announcements: PaneReadAnnouncements,
    snackbar: SnackbarHostState,
): PaneFeedbackError? {
    if (announcements.contains(order)) return null
    val text = stringResource(message)
    return PaneFeedbackError(order) {
        PaneFeedbackFailure(snackbar, order, text) { announcements.dismiss(order) }
    }
}

data class PaneReadNotice(val order: Long, @StringRes val message: Int)

@Composable
fun rememberPaneReadFeedback(
    announcements: PaneReadAnnouncements,
    order: Long?,
    @StringRes message: Int,
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
): SnackbarHostState =
    rememberPaneReadFeedback(
        announcements = announcements,
        notices = listOfNotNull(order?.let { PaneReadNotice(it, message) }),
        extraErrors = extraErrors,
    )

@Composable
fun rememberPaneReadFeedback(
    announcements: PaneReadAnnouncements,
    notices: List<PaneReadNotice>,
    retainOrders: Collection<Long>? = notices.map { it.order },
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
): SnackbarHostState {
    val interactive = rememberDestinationResumed()
    // A pane can receive its model's read announcements after a switch error is already visible.
    val snackbar = remember { SnackbarHostState() }
    if (retainOrders != null) {
        SideEffect { if (interactive) announcements.retain(retainOrders) }
    }
    PaneReadFeedback(snackbar, announcements, notices, extraErrors)
    WorkspaceFeedbackTimeout(snackbar)
    return snackbar
}

/** Present read errors on a pane whose host and timeout outlive its loaded content. */
@Composable
fun PaneReadFeedback(
    snackbar: SnackbarHostState,
    announcements: PaneReadAnnouncements,
    notices: List<PaneReadNotice>,
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?>,
) {
    announcements.RetireOnExit(notices.map { it.order })
    PaneFeedback(
        notices.mapNotNull { paneReadError(it.order, it.message, announcements, snackbar) } +
            extraErrors(snackbar),
        snackbar = snackbar,
    )
}

@Composable
fun PaneReadFeedbackHost(
    notices: List<PaneReadNotice>,
    announcements: PaneReadAnnouncements,
    modifier: Modifier = Modifier,
    hostModifier: Modifier = Modifier,
    surfaceModifier: Modifier = Modifier,
    retainOrders: Collection<Long>? = notices.map { it.order },
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
) {
    val snackbar =
        rememberPaneReadFeedback(
            announcements = announcements,
            notices = notices,
            retainOrders = retainOrders,
            extraErrors = extraErrors,
        )
    PaneReadSnackbarHost(
        snackbar = snackbar,
        modifier = modifier,
        hostModifier = hostModifier,
        surfaceModifier = surfaceModifier,
        manageTimeout = false,
    )
}

@Composable
fun PaneReadSnackbarHost(
    snackbar: SnackbarHostState,
    modifier: Modifier = Modifier,
    hostModifier: Modifier = Modifier,
    surfaceModifier: Modifier = Modifier,
    manageTimeout: Boolean = false,
) {
    Box(modifier) {
        WorkspaceFeedbackHost(
            snackbar,
            hostModifier,
            manageTimeout = manageTimeout,
            surfaceModifier = surfaceModifier,
        )
    }
}

/** The caller owns pending feedback and decides when it belongs to the visible pane. */
@Composable
fun PaneFeedback(
    errors: List<PaneFeedbackError?>,
    snackbar: SnackbarHostState? = null,
    undo: (@Composable () -> Unit)? = null,
    result: (@Composable () -> Unit)? = null,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val workspaceError = snackbar?.let { LocalWorkspaceFeedbackRequest.current?.queuedError(it) }
    val firstError =
        errors.fold(workspaceError) { first, error ->
            if (error != null && (first == null || error.order < first.order)) error else first
        }
    when {
        firstError != null -> key(firstError.order) { firstError.present() }
        undo != null -> undo()
        else -> result?.invoke()
    }
}

@Composable
fun PaneFeedbackResult(
    snackbar: SnackbarHostState,
    receipt: Any,
    message: String,
    onDismissed: () -> Unit,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    key(receipt) {
        val acknowledge = rememberUpdatedState(onDismissed)
        LaunchedEffect(snackbar, message) {
            try {
                snackbar.showFeedbackResult(message)
            } finally {
                // A result that yields to an error or Undo has no remaining action to offer.
                acknowledge.value()
            }
        }
    }
}

@Composable
fun PaneFeedbackFailure(
    snackbar: SnackbarHostState,
    receipt: Any,
    message: String,
    onDismissed: () -> Unit,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val acknowledge = rememberUpdatedState(onDismissed)
    LaunchedEffect(snackbar, receipt, message) {
        snackbar.showFeedbackFailure(message)
        acknowledge.value()
    }
}

/**
 * A read that keeps failing under content that stays on screen. The notice waits for the reader: it
 * offers [retry] and a close button rather than timing out, and stays up behind a dialog.
 */
@Composable
fun PaneFeedbackRetry(
    snackbar: SnackbarHostState,
    receipt: Any,
    message: String,
    retry: () -> Unit,
    onDismissed: () -> Unit,
) {
    val content =
        rememberUpdatedState(
            ChatFeedbackContent(
                message,
                actionLabel = stringResource(UiR.string.recovery_retry),
                enabled = true,
                showDismiss = true,
                icon = UiR.drawable.okou_ic_circle_alert,
            ),
        )
    val latestRetry = rememberUpdatedState(retry)
    val acknowledge = rememberUpdatedState(onDismissed)
    LaunchedEffect(snackbar, receipt) {
        // A filter can temporarily hide this offer. Its owner retires it on success or exit.
        val result = snackbar.showFeedbackVisuals(ChatFeedbackSnackbar(content))
        if (result == SnackbarResult.ActionPerformed) latestRetry.value()
        acknowledge.value()
    }
}
