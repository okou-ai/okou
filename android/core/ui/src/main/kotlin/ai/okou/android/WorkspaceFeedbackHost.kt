package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.components.statusandfeedback.OkouStatusType
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** The card stands on the 16 dp edge of the cards and the bar around it. */
val FeedbackSideInset = 16.dp
private val feedbackMaxWidth = 480.dp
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

/**
 * Snackbar visuals that carry iOS `ChatFeedbackSurface`'s leading 16 dp glyph (circle-check for a
 * finished action, circle-alert for a failure).
 */
interface FeedbackGlyph {
    @get:DrawableRes val icon: Int?
}

/** A plain feedback line with a leading glyph, timed by [WorkspaceFeedbackTimeout]. */
class WorkspaceFeedbackVisuals(
    override val message: String,
    @param:DrawableRes override val icon: Int?,
) : SnackbarVisuals, FeedbackGlyph {
    override val actionLabel: String? = null
    override val withDismissAction = false
    override val duration = SnackbarDuration.Indefinite
}

data class ChatFeedbackContent(
    val message: String,
    val actionLabel: String?,
    val enabled: Boolean,
    val showDismiss: Boolean,
    @param:DrawableRes val icon: Int? = null,
)

class UndoSnackbarTime {
    var remainingMillis: Long? = null
}

class ChatFeedbackSnackbar(
    val content: State<ChatFeedbackContent>,
    val undoTime: UndoSnackbarTime? = null,
    val undoThreadId: String? = null,
    val onAction: ((keyboardFocused: Boolean) -> Boolean)? = null,
) : SnackbarVisuals, FeedbackGlyph {
    override val duration = SnackbarDuration.Indefinite
    override val icon
        get() = content.value.icon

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
                restorePaneFocus?.invoke((previous.visuals as? ChatFeedbackSnackbar)?.undoThreadId)
            }
        }
    }
    SnackbarHost(state) { data ->
        key(data) {
            // A horizontal swipe in either direction dismisses it, as iOS, with Material's own
            // swipe-to-dismiss; the ✕ and the timeout stay.
            val swipe = rememberSwipeToDismissBoxState()
            SwipeToDismissBox(
                state = swipe,
                backgroundContent = {},
                modifier =
                    modifier
                        .padding(horizontal = FeedbackSideInset)
                        .widthIn(max = feedbackMaxWidth)
                        .fillMaxWidth(),
                onDismiss = { data.dismiss() },
            ) {
                FeedbackSurface(
                    data = data,
                    modifier = surfaceModifier,
                    onFocusChanged = { hasFocus ->
                        if (hasFocus) focused.value = data
                        else if (focused.value === data && state.currentSnackbarData === data) {
                            focused.value = null
                        }
                    },
                    onFocusHandled = { if (focused.value === data) focused.value = null },
                    keyboardFocused = {
                        focused.value === data && input.inputMode == InputMode.Keyboard
                    },
                )
            }
        }
    }
}

/**
 * Material's snackbar, themed as iOS `ChatFeedbackSurface`: an opaque card in the floating
 * controls' fill at the card radius (20), flat and with no line; a 16 dp muted glyph centred on the
 * first line, one 15 sp medium line, an optional semibold ink action and a 16 dp ✕ in 48 dp
 * targets. 12 dp leading; 2 dp trailing where a control takes the edge for its own target, else 12;
 * at least 48 dp tall.
 */
@Composable
private fun FeedbackSurface(
    data: SnackbarData,
    modifier: Modifier,
    onFocusChanged: (Boolean) -> Unit,
    onFocusHandled: () -> Unit,
    keyboardFocused: () -> Boolean,
) {
    val visuals = data.visuals
    val dismissible = visuals.withDismissAction
    val hasTrailingControl = dismissible || visuals.actionLabel != null
    val style = OkouStatusType.subheadline.copy(fontWeight = FontWeight.Medium)
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().then(modifier),
        shape = RoundedCornerShape(OkouRadius.card),
        color = OkouFloatingControlDefaults.containerColor,
        contentColor = colors.onSurface,
    ) {
        FeedbackLayout(
            modifier =
                Modifier.okouAnimateContentSize()
                    .padding(
                        start = OkouSpace.md,
                        end = if (hasTrailingControl) OkouSpace.two else OkouSpace.md,
                    ),
            textSize = style.fontSize,
            message = { FeedbackMessage(visuals, style) },
            actions = {
                FeedbackActions(
                    data = data,
                    dismissible = dismissible,
                    modifier = Modifier.onFocusChanged { onFocusChanged(it.hasFocus) },
                    onFocusHandled = onFocusHandled,
                    keyboardFocused = keyboardFocused,
                )
            },
        )
    }
}

@Composable
private fun FeedbackMessage(visuals: SnackbarVisuals, style: TextStyle) {
    val icon = (visuals as? FeedbackGlyph)?.icon
    Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        if (icon != null) {
            // Centred on the message's first line, as iOS `OkouLineIcon`.
            val line = with(LocalDensity.current) { style.lineHeight.toDp() }
            Box(Modifier.width(OkouIconSize.inline).height(line), Alignment.Center) {
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.inline),
                    tint = LocalOkouColors.current.tokens.mutedForeground,
                )
            }
        }
        Text(visuals.message, style = style)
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
    val accent = MaterialTheme.colorScheme.onSurface
    WithButtonFocusOutline(accent) {
        Row(
            modifier = modifier.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (label != null) {
                // Semibold ink, as `OkouBanner`'s actions: the weight, not a brand color, marks it.
                TextButton(
                    onClick = {
                        val handled = action?.onAction?.invoke(keyboardFocused())
                        if (handled == true) onFocusHandled()
                        else if (handled == null) data.performAction()
                    },
                    modifier =
                        Modifier.weight(1f, fill = false)
                            .sizeIn(
                                minWidth = OkouControl.minimumTarget,
                                minHeight = OkouControl.minimumTarget,
                            ),
                    enabled = action?.content?.value?.enabled ?: true,
                    contentPadding = PaddingValues(horizontal = OkouSpace.six),
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = accent,
                            disabledContentColor = accent.copy(alpha = 0.38f),
                        ),
                ) {
                    Text(
                        label,
                        style = OkouStatusType.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }
            if (dismissible) {
                IconButton(data::dismiss, Modifier.size(OkouControl.minimumTarget)) {
                    Icon(
                        painterResource(R.drawable.okou_ic_close),
                        stringResource(R.string.chat_feedback_dismiss),
                        Modifier.size(OkouIconSize.inline),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * The message and its controls on one row (iOS's 8 dp spacing), the controls wrapping under the
 * text when the row leaves it too little room, as iOS does at accessibility sizes. A one-line
 * message centres in the 48 dp row; longer text keeps iOS's 2 dp vertical inset, 10 dp when
 * stacked.
 */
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
        modifier = modifier.heightIn(min = OkouControl.listRow),
    ) { children, bounds ->
        val loose = bounds.copy(minWidth = 0, minHeight = 0)
        val buttons = children.getOrNull(1)?.measure(loose)
        val width = bounds.maxWidth
        val maxTextWidth = width - (buttons?.width ?: 0) - OkouSpace.sm.roundToPx()
        val inline = buttons != null && maxTextWidth >= (textSize.toDp() * 8).roundToPx()
        val stackedHeight = if (inline) 0 else buttons?.height ?: 0
        val inset = (if (inline || buttons == null) OkouSpace.two else OkouSpace.ten).roundToPx()
        val text =
            children[0].measure(
                loose
                    .offset(vertical = -stackedHeight - 2 * inset)
                    .copy(maxWidth = if (inline) maxTextWidth else width),
            )
        val height =
            bounds.constrainHeight(
                maxOf(text.height + 2 * inset + stackedHeight, buttons?.height ?: 0),
            )
        layout(width, height) {
            val textTop = if (inline || buttons == null) (height - text.height) / 2 else inset
            text.placeRelative(0, textTop)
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
    override val icon: Int? = null,
) : SnackbarVisuals, FeedbackGlyph {
    override val withDismissAction = false
    override val duration = SnackbarDuration.Indefinite
}

private suspend fun SnackbarHostState.showResult(result: FeedbackResult): SnackbarResult {
    // Keep waiting results out of Material's FIFO so a later error can go first.
    if (currentSnackbarData != null) snapshotFlow { currentSnackbarData }.first { it == null }
    return showSnackbar(result)
}

/** A finished action; [icon] is its leading glyph (iOS: circle-check). */
suspend fun SnackbarHostState.showFeedbackResult(message: String, @DrawableRes icon: Int? = null) {
    showResult(FeedbackResult(message, icon = icon))
}

/** A failure; [icon] is its leading glyph (iOS: circle-alert). */
suspend fun SnackbarHostState.showFeedbackFailure(message: String, @DrawableRes icon: Int? = null) {
    currentSnackbarData?.takeIf { it.visuals is FeedbackResult }?.dismiss()
    // The workspace timeout owns the deadline once the notice is current.
    if (icon == null) showSnackbar(message, duration = SnackbarDuration.Indefinite)
    else showSnackbar(WorkspaceFeedbackVisuals(message, icon))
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
