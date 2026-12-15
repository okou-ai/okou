package ai.okou.android

import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import java.util.concurrent.atomic.AtomicLong

private val feedbackOrder = AtomicLong()

internal fun nextPaneFeedbackOrder(): Long = feedbackOrder.incrementAndGet()

internal class FeedbackReceipt<out T>(val value: T) {
    val order = nextPaneFeedbackOrder()
}

internal class PaneFeedbackError(val order: Long, val present: @Composable () -> Unit)

internal class PaneReadAnnouncements {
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
internal fun paneReadError(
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

internal data class PaneReadNotice(val order: Long, @StringRes val message: Int)

@Composable
internal fun rememberPaneReadFeedback(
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
internal fun rememberPaneReadFeedback(
    announcements: PaneReadAnnouncements,
    notices: List<PaneReadNotice>,
    retainOrders: Collection<Long>? = notices.map { it.order },
    extraErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
): SnackbarHostState {
    val interactive = rememberDestinationResumed()
    val snackbar = remember(announcements) { SnackbarHostState() }
    if (retainOrders != null) {
        SideEffect { if (interactive) announcements.retain(retainOrders) }
    }
    announcements.RetireOnExit(notices.map { it.order })
    PaneFeedback(
        notices.mapNotNull { paneReadError(it.order, it.message, announcements, snackbar) } +
            extraErrors(snackbar),
    )
    WorkspaceFeedbackTimeout(snackbar)
    return snackbar
}

/** The caller owns pending feedback and decides when it belongs to the visible pane. */
@Composable
internal fun PaneFeedback(
    errors: List<PaneFeedbackError?>,
    undo: (@Composable () -> Unit)? = null,
    result: (@Composable () -> Unit)? = null,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val firstError = errors.filterNotNull().minByOrNull { it.order }
    when {
        firstError != null -> key(firstError.order) { firstError.present() }
        undo != null -> undo()
        else -> result?.invoke()
    }
}

@Composable
internal fun PaneFeedbackResult(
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
internal fun PaneFeedbackFailure(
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
