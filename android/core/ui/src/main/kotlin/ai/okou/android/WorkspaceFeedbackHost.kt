package ai.okou.android

import ai.okou.android.core.ui.R
import android.os.SystemClock
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private val feedbackActionGap = 4.dp
private val feedbackTouchTarget = 48.dp
private val feedbackSideInset = 12.dp
private val feedbackMaxWidth = 480.dp
private val feedbackStartPadding = 16.dp
private val feedbackEndPadding = 8.dp
private val feedbackVerticalPadding = 14.dp
private const val feedbackDurationMillis = 5_000L

enum class WorkspaceFeedbackLayer {
    Pane,
    Sheet,
    Overlay,
}

val LocalWorkspaceFeedbackLayer = compositionLocalOf { WorkspaceFeedbackLayer.Pane }

/** One workspace error, bound once to a visible pane even if its host moves into a sheet. */
class WorkspaceFeedbackRequest(private val message: String, private val dismiss: () -> Unit) {
    private class Host(val state: SnackbarHostState, val layer: WorkspaceFeedbackLayer)

    private class Origin(val state: SnackbarHostState, val page: Any?, val queued: Boolean)

    private val order = nextPaneFeedbackOrder()
    private val hosts = mutableStateListOf<Host>()
    private val queues = mutableStateListOf<SnackbarHostState>()
    private var origin by mutableStateOf<Origin?>(null)

    @Composable
    internal fun Observe(
        state: SnackbarHostState,
        layer: WorkspaceFeedbackLayer = LocalWorkspaceFeedbackLayer.current,
    ) {
        if (!LocalDestinationInteractive.current) return
        DisposableEffect(this, state, layer) {
            val host = Host(state, layer)
            hosts.add(host)
            onDispose { hosts.remove(host) }
        }
    }

    @Composable
    internal fun queuedError(state: SnackbarHostState): PaneFeedbackError? {
        DisposableEffect(this, state) {
            queues.add(state)
            onDispose { queues.remove(state) }
        }
        val bound = origin ?: return null
        if (bound.state !== state || !bound.queued) return null
        return PaneFeedbackError(order) { PaneFeedbackFailure(state, order, message, dismiss) }
    }

    @Composable
    fun Present(
        conversation: SnackbarHostState,
        workspace: SnackbarHostState,
        page: (SnackbarHostState) -> Any?,
    ) {
        val bound = origin
        if (bound == null) {
            val active =
                hosts.lastOrNull { it.layer == WorkspaceFeedbackLayer.Overlay }?.state
                    ?: hosts.lastOrNull { it.layer == WorkspaceFeedbackLayer.Sheet }?.state
                    ?: hosts.firstOrNull { it.state === conversation }?.state
                    ?: hosts.lastOrNull { it.state !== workspace }?.state
                    ?: hosts.firstOrNull()?.state
                    ?: return
            // The cached inbox can gain a queue during authorization. Keep the original timer.
            val selected = Origin(active, page(active), queued = active in queues)
            SideEffect { origin = selected }
            return
        }
        val attached =
            if (bound.queued) bound.state in queues else hosts.any { it.state === bound.state }
        if (!attached || bound.page != page(bound.state)) {
            LaunchedEffect(this) { dismiss() }
        } else if (!bound.queued) {
            PaneFeedbackFailure(bound.state, order, message, dismiss)
        }
    }
}

val LocalWorkspaceFeedbackRequest = compositionLocalOf<WorkspaceFeedbackRequest?> { null }

data class ChatFeedbackContent(
    val message: String,
    val actionLabel: String?,
    val enabled: Boolean,
    val showDismiss: Boolean,
)

class UndoSnackbarTime {
    var remainingMillis: Long? = null
}

class ChatFeedbackSnackbar(
    val content: State<ChatFeedbackContent>,
    val undoTime: UndoSnackbarTime? = null,
    val undoThreadId: String? = null,
    val onAction: ((keyboardFocused: Boolean) -> Boolean)? = null,
) : SnackbarVisuals {
    override val duration = SnackbarDuration.Indefinite

    override val message
        get() = content.value.message

    override val actionLabel
        get() = content.value.actionLabel

    override val withDismissAction
        get() = content.value.showDismiss
}

@Composable
fun WorkspaceFeedbackTimeout(state: SnackbarHostState) {
    if (!rememberDestinationResumed()) return
    val accessibility = LocalAccessibilityManager.current
    val current = state.currentSnackbarData
    val undoTime = (current?.visuals as? ChatFeedbackSnackbar)?.undoTime
    val timed = undoTime != null || current?.visuals?.withDismissAction == false
    LaunchedEffect(current, timed, accessibility) {
        if (current != null && timed) {
            val duration =
                undoTime?.remainingMillis
                    ?: accessibility?.calculateRecommendedTimeoutMillis(
                        feedbackDurationMillis,
                        containsText = true,
                        containsControls =
                            current.visuals.actionLabel != null ||
                                current.visuals.withDismissAction,
                    )
                    ?: feedbackDurationMillis
            val shownAt = if (undoTime == null) 0L else SystemClock.uptimeMillis()
            try {
                delay(duration)
                current.dismiss()
            } finally {
                if (undoTime != null) {
                    val shownFor = SystemClock.uptimeMillis() - shownAt
                    undoTime.remainingMillis = (duration - shownFor).coerceAtLeast(0L)
                }
            }
        }
    }
}

@Composable
fun WorkspaceFeedbackHost(
    state: SnackbarHostState,
    modifier: Modifier,
    manageTimeout: Boolean = true,
    surfaceModifier: Modifier = Modifier,
    restorePaneFocus: ((String?) -> Unit)? = null,
) {
    LocalWorkspaceFeedbackRequest.current?.Observe(state)
    if (manageTimeout) WorkspaceFeedbackTimeout(state)
    val input = LocalInputModeManager.current
    val focused = remember(state) { mutableStateOf<SnackbarData?>(null) }
    val current = state.currentSnackbarData
    LaunchedWhenInteractive(current) {
        val previous = focused.value
        if (previous != null && previous !== current) {
            focused.value = null
            if (input.inputMode == InputMode.Keyboard) {
                restorePaneFocus?.invoke(
                    (previous.visuals as? ChatFeedbackSnackbar)?.undoThreadId,
                )
            }
        }
    }
    SnackbarHost(state) { data ->
        val visuals = data.visuals
        val dismissible = visuals.withDismissAction
        val style = MaterialTheme.typography.bodyMedium
        Surface(
            modifier =
                modifier
                    .padding(horizontal = feedbackSideInset)
                    .widthIn(max = feedbackMaxWidth)
                    .fillMaxWidth()
                    .then(surfaceModifier),
            shape = SnackbarDefaults.shape,
            color = SnackbarDefaults.color,
            contentColor = SnackbarDefaults.contentColor,
            shadowElevation = 6.dp,
        ) {
            FeedbackLayout(
                modifier =
                    Modifier.okouAnimateContentSize()
                        .padding(
                            start = feedbackStartPadding,
                            end = if (dismissible) 0.dp else feedbackEndPadding,
                        ),
                textSize = style.fontSize,
                message = {
                    Text(
                        visuals.message,
                        Modifier.padding(vertical = feedbackVerticalPadding),
                        style = style,
                    )
                },
                actions = {
                    FeedbackActions(
                        data = data,
                        dismissible = dismissible,
                        modifier =
                            Modifier.onFocusChanged {
                                if (it.hasFocus) focused.value = data
                                else if (
                                    focused.value === data && state.currentSnackbarData === data
                                ) {
                                    focused.value = null
                                }
                            },
                        onFocusHandled = {
                            if (focused.value === data) focused.value = null
                        },
                    ) {
                        focused.value === data && input.inputMode == InputMode.Keyboard
                    }
                },
            )
        }
    }
}

@Composable
private fun FeedbackActions(
    data: SnackbarData,
    dismissible: Boolean,
    modifier: Modifier,
    onFocusHandled: () -> Unit,
    keyboardFocused: () -> Boolean,
) {
    val visuals = data.visuals
    val action = visuals as? ChatFeedbackSnackbar
    val label = visuals.actionLabel
    if (label == null && !dismissible) return
    val accent = SnackbarDefaults.actionContentColor
    WithButtonFocusOutline(accent) {
        Row(
            modifier = modifier.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(feedbackActionGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (label != null) {
                TextButton(
                    onClick = {
                        val handled = action?.onAction?.invoke(keyboardFocused())
                        if (handled == true) onFocusHandled()
                        else if (handled == null) data.performAction()
                    },
                    modifier =
                        Modifier.weight(1f, fill = false)
                            .sizeIn(
                                minWidth = feedbackTouchTarget,
                                minHeight = feedbackTouchTarget,
                            ),
                    enabled = action?.content?.value?.enabled ?: true,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = accent,
                            disabledContentColor =
                                MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = 0.38f),
                        ),
                ) {
                    Text(label)
                }
            }
            if (dismissible) {
                IconButton(
                    data::dismiss,
                    Modifier.size(feedbackTouchTarget),
                ) {
                    Icon(
                        painterResource(R.drawable.okou_ic_close),
                        stringResource(R.string.chat_feedback_dismiss),
                        Modifier.size(24.dp),
                        tint = SnackbarDefaults.dismissActionContentColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedbackLayout(
    modifier: Modifier,
    textSize: TextUnit,
    message: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    Layout(
        content = {
            message()
            actions()
        },
        modifier = modifier.heightIn(min = feedbackTouchTarget),
    ) { children, bounds ->
        val loose = bounds.copy(minWidth = 0, minHeight = 0)
        val buttons = children.getOrNull(1)?.measure(loose)
        val width = bounds.maxWidth
        val maxTextWidth = width - (buttons?.width ?: 0) - 8.dp.roundToPx()
        val inline = buttons != null && maxTextWidth >= (textSize.toDp() * 8).roundToPx()
        val stackedHeight = if (inline) 0 else buttons?.height ?: 0
        val text =
            children[0].measure(
                loose
                    .offset(vertical = -stackedHeight)
                    .copy(maxWidth = if (inline) maxTextWidth else width),
            )
        val height =
            bounds.constrainHeight(maxOf(text.height + stackedHeight, buttons?.height ?: 0))
        layout(width, height) {
            text.placeRelative(0, if (inline || buttons == null) (height - text.height) / 2 else 0)
            if (buttons != null) {
                val top = if (inline) (height - buttons.height) / 2 else height - buttons.height
                buttons.placeRelative(width - buttons.width, top)
            }
        }
    }
}

private class FeedbackResult(
    override val message: String,
    override val actionLabel: String? = null,
) : SnackbarVisuals {
    override val withDismissAction = false
    override val duration = SnackbarDuration.Indefinite
}

private suspend fun SnackbarHostState.showResult(result: FeedbackResult): SnackbarResult {
    // Keep waiting results out of Material's FIFO so a later error can go first.
    if (currentSnackbarData != null) snapshotFlow { currentSnackbarData }.first { it == null }
    return showSnackbar(result)
}

suspend fun SnackbarHostState.showFeedbackResult(message: String) {
    showResult(FeedbackResult(message))
}

suspend fun SnackbarHostState.showFeedbackFailure(message: String) {
    currentSnackbarData?.takeIf { it.visuals is FeedbackResult }?.dismiss()
    showSnackbar(message, duration = SnackbarDuration.Indefinite)
}

suspend fun SnackbarHostState.showFeedbackAction(
    message: String,
    actionLabel: String,
): SnackbarResult = showResult(FeedbackResult(message, actionLabel))

suspend fun SnackbarHostState.showFeedbackVisuals(visuals: SnackbarVisuals): SnackbarResult {
    require(visuals.duration == SnackbarDuration.Indefinite) {
        "Workspace feedback visuals must use SnackbarDuration.Indefinite so WorkspaceFeedbackTimeout owns the deadline."
    }
    return showSnackbar(visuals)
}
