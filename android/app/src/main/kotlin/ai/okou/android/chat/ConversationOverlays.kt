package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Marker for a single active conversation overlay. Each opening uses a distinct instance so
 * identity comparison (`===`) tracks replacement, cancellation, and keyboard focus return.
 */
internal interface ConversationOverlay {
    /**
     * Returns true when [next] may temporarily stack above this overlay, suspending it until [next]
     * closes (for example, an account reconnect sheet over a mail review panel).
     */
    fun canSuspendFor(next: ConversationOverlay): Boolean = false

    /** Whether this overlay visually covers the transcript or composer as an open panel. */
    val countsAsOpenPanel: Boolean
        get() = false

    /** Called when this overlay closes via [ConversationOverlayCoordinator.close]. */
    fun onClosed() {}

    /** Called when this overlay is dismissed by navigation, thread switch, or teardown. */
    fun onDismissed() {}
}

/** A sheet or dialog overlay coordinated by [ConversationOverlayCoordinator]. */
internal interface ConversationReviewOverlay : ConversationOverlay {
    override val countsAsOpenPanel: Boolean
        get() = true

    /** Synchronously prepares and validates the overlay immediately after acquiring the slot. */
    fun open(): Boolean = true

    /**
     * Suspends while this overlay remains valid. Returning `true` closes the overlay; returning
     * `false` leaves it open without invalidation observation.
     */
    suspend fun awaitInvalidation(): Boolean = false

    @Composable fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit)
}

internal data class ConversationOverlayState(
    val active: ConversationOverlay? = null,
    val focusReturnTarget: ConversationOverlay? = null,
    val suspended: ConversationOverlay? = null,
) {
    fun isActiveOrSuspended(target: ConversationOverlay): Boolean =
        active === target || suspended === target
}

/** Single atomic active-overlay slot supporting one suspendable child overlay when allowed. */
internal class ConversationOverlaySlot {
    private val mutable = MutableStateFlow(ConversationOverlayState())
    val state: StateFlow<ConversationOverlayState> = mutable.asStateFlow()
    val active: ConversationOverlay?
        get() = mutable.value.active

    fun isActiveOrSuspended(target: ConversationOverlay): Boolean =
        mutable.value.isActiveOrSuspended(target)

    fun show(target: ConversationOverlay): Boolean {
        while (true) {
            val current = mutable.value
            val next =
                when {
                    current.active == null -> ConversationOverlayState(active = target)
                    current.suspended == null && current.active.canSuspendFor(target) ->
                        ConversationOverlayState(active = target, suspended = current.active)
                    else -> return false
                }
            if (mutable.compareAndSet(current, next)) return true
        }
    }

    fun close(target: ConversationOverlay, returnFocus: Boolean = false): Boolean {
        while (true) {
            val current = mutable.value
            val next =
                when {
                    current.active === target -> {
                        val restored = current.suspended?.takeIf { it.canSuspendFor(target) }
                        ConversationOverlayState(
                            active = restored,
                            focusReturnTarget = if (returnFocus) target else null,
                        )
                    }
                    current.suspended === target -> current.copy(suspended = null)
                    else -> return false
                }
            if (mutable.compareAndSet(current, next)) return true
        }
    }

    fun clear() {
        mutable.update { ConversationOverlayState() }
    }
}

/**
 * Hook allowing an app host to mediate lifecycle for host-owned overlays without mutable fields.
 */
internal interface ConversationOverlayLifecycle {
    fun open(target: ConversationReviewOverlay): Boolean = target.open()

    suspend fun awaitInvalidation(target: ConversationReviewOverlay): Boolean =
        target.awaitInvalidation()

    fun onReviewClosed(target: ConversationReviewOverlay) = target.onClosed()

    fun onOverlayClosed(target: ConversationOverlay) = target.onClosed()

    fun onOverlayDismissed(target: ConversationOverlay) = target.onDismissed()
}

private object DirectConversationOverlayLifecycle : ConversationOverlayLifecycle

/**
 * Single owner of the active conversation overlay, its invalidation watcher, and dismissal on
 * thread switch or workspace retirement.
 */
@Stable
internal class ConversationOverlayCoordinator(
    scope: CoroutineScope,
    val slot: ConversationOverlaySlot = ConversationOverlaySlot(),
    private val lifecycle: ConversationOverlayLifecycle = DirectConversationOverlayLifecycle,
    private val extraOpenPanel: () -> Boolean = { false },
    private val onDismissExtra: () -> Unit = {},
) {
    private val validatedOverlays = MutableStateFlow<List<ConversationReviewOverlay>>(emptyList())
    private var conversationId: String? = null

    init {
        scope.launch {
            combine(
                    slot.state.map { it.active as? ConversationReviewOverlay },
                    validatedOverlays,
                ) { active, validated ->
                    active?.takeIf { candidate -> validated.any { it === candidate } }
                }
                .distinctUntilChanged { old, new -> old === new }
                .collectLatest { target ->
                    if (target != null && lifecycle.awaitInvalidation(target)) {
                        closeOverlay(target)
                    }
                }
        }
    }

    val overlayState: StateFlow<ConversationOverlayState> = slot.state
    val activeOverlay: ConversationOverlay?
        get() = slot.active

    val hasOpenPanel: Boolean
        get() {
            val state = overlayState.value
            return state.active?.countsAsOpenPanel == true ||
                state.suspended?.countsAsOpenPanel == true ||
                extraOpenPanel()
        }

    fun showOverlay(target: ConversationReviewOverlay): Boolean {
        if (!slot.show(target)) return false
        if (!lifecycle.open(target)) {
            slot.close(target)
            return false
        }
        validatedOverlays.update { current ->
            if (current.any { it === target }) current else current + target
        }
        return true
    }

    fun closeOverlay(target: ConversationReviewOverlay): Boolean {
        validatedOverlays.update { current -> current.filterNot { it === target } }
        val closed = slot.close(target, returnFocus = true)
        if (closed) lifecycle.onReviewClosed(target)
        return closed
    }

    fun show(target: ConversationOverlay): Boolean = slot.show(target)

    fun close(target: ConversationOverlay, returnFocus: Boolean = false): Boolean {
        val closed = slot.close(target, returnFocus = returnFocus)
        if (closed) lifecycle.onOverlayClosed(target)
        return closed
    }

    fun isActiveOrSuspended(target: ConversationOverlay): Boolean = slot.isActiveOrSuspended(target)

    fun onConversationChanged(id: String?) {
        if (conversationId != null && conversationId != id) dismissOverlays()
        conversationId = id
    }

    fun dismissOverlays() {
        val state = slot.state.value
        onDismissExtra()
        state.suspended?.let(lifecycle::onOverlayDismissed)
        state.active?.let(lifecycle::onOverlayDismissed)
        validatedOverlays.update { emptyList() }
        slot.clear()
    }

    fun clear() {
        validatedOverlays.update { emptyList() }
        slot.clear()
    }
}

internal class ConversationFormOverlay(
    val request: ElicitationActionRequest,
    private val model: ElicitationActionModel,
) : ConversationReviewOverlay {
    override fun open(): Boolean = model.open(request)

    override suspend fun awaitInvalidation(): Boolean {
        model.observe(request).first { it.editor == null }
        model.closeEditor(request)
        return true
    }

    override fun onDismissed() {
        model.closeEditor(request)
    }

    @Composable
    override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) {
        val state = model.activeCard(request)
        val editor = state.editor ?: return
        ElicitationActionSheet(state.entry, editor, model) {
            if (model.dismiss(request)) onDismiss()
        }
    }
}

internal class ConversationOptionsOverlay(
    val request: OptionsActionRequest,
    private val model: OptionsActionModel,
) : ConversationReviewOverlay {
    override fun open(): Boolean =
        request.payload.options.size > 1 && !model.currentCard(request).controlsDisabled

    override suspend fun awaitInvalidation(): Boolean {
        if (request.payload.options.size <= 1) return true
        model.observe(request).first { it.controlsDisabled }
        return true
    }

    @Composable
    override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) {
        val state = model.activeCard(request)
        if (!state.controlsDisabled && request.payload.options.size > 1) {
            OptionsPickerSheet(
                request = request,
                selectedOptionId = state.selectedOption.id,
                onSelect = { optionId ->
                    model.selectOption(request, optionId)
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }
    }
}

/** Narrow host presentation hooks for connector/mail-specific UI inside built-in approval cards. */
@Stable
internal interface ConversationApprovalPresentation {
    @Composable
    fun GrantDurationPicker(
        selectedWireValue: String,
        enabled: Boolean,
        onSelect: (String) -> Unit,
    )

    @Composable fun GmailProviderLogo()
}

/** Built-in conversation card models and single-owner overlay coordinator. */
@Stable
internal class ConversationBuiltInCards(
    val overlays: ConversationOverlayCoordinator,
    val elicitationActions: ElicitationActionModel? = null,
    val optionsActions: OptionsActionModel? = null,
    val approvalPresentation: ConversationApprovalPresentation? = null,
)

internal val LocalConversationBuiltInCards =
    staticCompositionLocalOf<ConversationBuiltInCards?> { null }

@Composable
internal fun ConversationOverlayContentHost(
    overlays: ConversationOverlayCoordinator,
    onBrowserUnavailable: ((String) -> Unit)? = null,
) {
    val overlayState by overlays.overlayState.collectAsStateWithLifecycle()
    val target = overlayState.active as? ConversationReviewOverlay ?: return
    key(target) { target.Content(onBrowserUnavailable) { overlays.closeOverlay(target) } }
}

internal class CardOverlayFocus(
    val requester: FocusRequester,
    val focusTracker: Modifier,
    private val openReview: (ConversationReviewOverlay) -> Unit,
    private val trackOverlay: (ConversationOverlay, () -> Boolean) -> Unit,
) {
    val modifier: Modifier = Modifier.focusRequester(requester).then(focusTracker)

    fun open(target: ConversationReviewOverlay) = openReview(target)

    fun track(target: ConversationOverlay, open: () -> Boolean) = trackOverlay(target, open)
}

/** Keep the requester local to the initiating button, never in workspace state. */
@Composable
internal fun rememberCardOverlayFocus(
    overlays: ConversationOverlayCoordinator,
    key: Any,
    busy: Boolean,
    enabled: Boolean,
    hasFocus: (() -> Boolean)? = null,
): CardOverlayFocus {
    val requester = remember(overlays, key) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val input = LocalInputModeManager.current
    var triggerFocused by remember(requester) { mutableStateOf(false) }
    val latestHasFocus by rememberUpdatedState(hasFocus)
    fun currentHasFocus() = latestHasFocus?.invoke() ?: triggerFocused
    var pending by remember(requester) { mutableStateOf<ConversationOverlay?>(null) }
    pending?.let { target ->
        val overlayState by overlays.overlayState.collectAsStateWithLifecycle()
        val currentMode = input.inputMode
        LaunchedWhenInteractive(target, overlayState, busy, enabled, currentMode) {
            if (overlayState.isActiveOrSuspended(target)) return@LaunchedWhenInteractive
            if (overlayState.active != null || overlayState.focusReturnTarget !== target) {
                pending = null
                return@LaunchedWhenInteractive
            }
            if (busy) {
                if (input.inputMode == InputMode.Touch && currentHasFocus()) {
                    focusManager.clearFocus()
                }
                return@LaunchedWhenInteractive
            }
            pending = null
            if (input.inputMode == InputMode.Touch) {
                if (currentHasFocus()) focusManager.clearFocus()
            } else if (enabled) {
                requester.restoreFocusIfKeyboard(input)
            }
        }
    }
    val focusTracker =
        remember(requester) { Modifier.onFocusChanged { triggerFocused = it.hasFocus } }
    return CardOverlayFocus(
        requester = requester,
        focusTracker = focusTracker,
        openReview = { target -> if (overlays.showOverlay(target)) pending = target },
        trackOverlay = { target, open -> if (open()) pending = target },
    )
}
