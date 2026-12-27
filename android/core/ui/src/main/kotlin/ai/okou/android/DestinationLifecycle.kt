package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Gates input and effects. A passive page is still drawn through the transition. Keep control
 * colors, opacity and layout tied to the underlying action's availability.
 */
val LocalDestinationInteractive = compositionLocalOf { true }

/** Only focus gained while a detail action is waiting can cancel its return. */
class ListPaneFocus {
    internal val gains = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val observer = Modifier.onFocusChanged { if (it.hasFocus) onFocusGained() }

    internal fun onFocusGained() {
        gains.tryEmit(Unit)
    }
}

// A focus group stays active when its children exchange focus. Observe inside scrollable lists
// and toolbar groups as well as at the pane boundary. Only the list provides this modifier.
val LocalListPaneFocusObserver = compositionLocalOf<Modifier> { Modifier }

val LocalListPaneFocus = compositionLocalOf<ListPaneFocus?> { null }

val LocalPagerSettled = compositionLocalOf { true }

private const val PagerSettledOffsetEpsilon = 0.005f

@Immutable data class PagerSettlement(val settledPage: Int, val isSettled: Boolean)

private class SettledPageHolder(var page: Int)

/**
 * Tracks a pager's truly at-rest page without flipping prematurely during >50% drag-to-snap
 * handoffs and without per-frame recomposition while scrolling.
 */
@Composable
fun rememberPagerSettlement(pager: PagerState): PagerSettlement {
    val isSettled by
        remember(pager) {
            derivedStateOf {
                !pager.isScrollInProgress &&
                    pager.currentPage == pager.settledPage &&
                    abs(pager.currentPageOffsetFraction) < PagerSettledOffsetEpsilon
            }
        }
    val lastSettled = remember(pager) { SettledPageHolder(pager.currentPage) }
    val pageCount = pager.pageCount
    val rawPage = if (isSettled) pager.currentPage else lastSettled.page
    val settledPage = if (pageCount > 0) rawPage.coerceIn(0, pageCount - 1) else 0
    if (lastSettled.page != settledPage) {
        SideEffect { lastSettled.page = settledPage }
    }
    return PagerSettlement(settledPage = settledPage, isSettled = isSettled)
}

private data class ScopedLifecycleState(val lifecycle: Lifecycle, val state: Lifecycle.State)

private val LocalScopedLifecycleState = compositionLocalOf<ScopedLifecycleState?> { null }

@Composable
internal fun rememberEffectiveLifecycleState(
    owner: LifecycleOwner = LocalLifecycleOwner.current,
): Lifecycle.State {
    val lifecycle = owner.lifecycle
    val scoped = LocalScopedLifecycleState.current
    return if (scoped != null && scoped.lifecycle === lifecycle) {
        scoped.state
    } else {
        lifecycle.currentStateAsState().value
    }
}

/**
 * True while this destination is both interactive and at least [Lifecycle.State.RESUMED]. Use this
 * to gate actions that require a resumed host, keeping their visual state independent.
 */
@Composable
fun rememberDestinationResumed(): Boolean =
    LocalDestinationInteractive.current &&
        rememberEffectiveLifecycleState().isAtLeast(Lifecycle.State.RESUMED)

/** Defer the first load during a Back preview, then keep the same resource through its exit. */
@Composable
fun rememberDestinationActivated(vararg keys: Any?, enabled: Boolean = true): Boolean {
    val interactive = enabled && rememberDestinationResumed()
    var activated by remember(*keys) { mutableStateOf(interactive) }
    if (interactive && !activated) SideEffect { activated = true }
    return interactive || activated
}

/**
 * Keep a pending user action only for the current interactive visit. Key its LaunchedEffect by the
 * request so losing input cancels the work without replaying the tap on return.
 */
@Composable
fun <T : Any> rememberPendingInteraction(key: Any): MutableState<T?> =
    remember(key, LocalDestinationInteractive.current) { mutableStateOf(null) }

@Composable
fun LiveDestinationBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    // A disabled callback can still receive the release of a gesture it started.
    if (enabled && rememberDestinationResumed()) BackHandler(onBack = onBack)
}

private class InteractiveEffectCompletion {
    var completed = false
}

/**
 * Runs [block] while [enabled] is true and this destination is interactive and resumed until it
 * completes once per [keys]. Disabling, losing interactivity, or leaving [Lifecycle.State.RESUMED]
 * cancels unfinished work while preserving completed status so aborted transitions do not replay.
 */
@Composable
fun LaunchedWhenInteractive(
    vararg keys: Any?,
    enabled: Boolean = true,
    block: suspend () -> Unit,
) {
    val completion = remember(*keys) { InteractiveEffectCompletion() }
    if (enabled && rememberDestinationResumed()) {
        LaunchedEffect(completion) {
            if (!completion.completed) {
                block()
                completion.completed = true
            }
        }
    }
}

/**
 * Runs [block] while this destination is interactive and resumed, cancelling immediately when it
 * becomes inactive or pauses and restarting when it becomes resumed and interactive again.
 */
@Composable
fun LaunchedWhileInteractive(
    vararg keys: Any?,
    block: suspend CoroutineScope.() -> Unit,
) {
    if (rememberDestinationResumed()) {
        LaunchedEffect(*keys, block = block)
    }
}

private class EntryLifecycleOwner(initialState: Lifecycle.State) : LifecycleOwner {
    override val lifecycle = LifecycleRegistry(this)

    init {
        if (
            initialState != Lifecycle.State.INITIALIZED && initialState != Lifecycle.State.DESTROYED
        ) {
            lifecycle.currentState = initialState
        }
    }

    fun moveTo(state: Lifecycle.State) {
        if (lifecycle.currentState == Lifecycle.State.DESTROYED) return
        if (
            state == Lifecycle.State.DESTROYED &&
                lifecycle.currentState == Lifecycle.State.INITIALIZED
        )
            return
        lifecycle.currentState = state
    }
}

@Composable
fun ScopedEntryLifecycleOwner(
    maxState: Lifecycle.State,
    parentOwner: LifecycleOwner = LocalLifecycleOwner.current,
    content: @Composable () -> Unit,
) {
    val parent = parentOwner.lifecycle
    val parentState = rememberEffectiveLifecycleState(parentOwner)
    val effectiveState = minOf(parentState, maxState)
    val owner = remember(parent) { EntryLifecycleOwner(effectiveState) }
    DisposableEffect(parent, owner) {
        onDispose { owner.moveTo(Lifecycle.State.DESTROYED) }
    }
    DisposableEffect(parent, owner, maxState) {
        val observer = LifecycleEventObserver { _, _ ->
            owner.moveTo(minOf(parent.currentState, maxState))
        }
        parent.addObserver(observer)
        owner.moveTo(minOf(parent.currentState, maxState))
        onDispose { parent.removeObserver(observer) }
    }
    val scopedState = ScopedLifecycleState(owner.lifecycle, effectiveState)
    if (LocalOkouSceneLifecycleOwner.current != null) {
        CompositionLocalProvider(
            LocalLifecycleOwner provides owner,
            LocalScopedLifecycleState provides scopedState,
            LocalOkouSceneLifecycleOwner provides owner,
            content = content,
        )
    } else {
        CompositionLocalProvider(
            LocalLifecycleOwner provides owner,
            LocalScopedLifecycleState provides scopedState,
            content = content,
        )
    }
}

/**
 * Keeps one stable [LifecycleOwner] per [scopeKey] while mirroring [sourceOwner]'s effective state,
 * so movable entries keep their lifecycle identity across scene handoffs without missing parent
 * updates or inner multi-pane lifecycle overrides.
 */
@Composable
internal fun MirrorEntryLifecycleOwner(
    sourceOwner: LifecycleOwner,
    scopeKey: Any = sourceOwner,
    content: @Composable () -> Unit,
) {
    val source = sourceOwner.lifecycle
    val sourceState = rememberEffectiveLifecycleState(sourceOwner)
    val owner = remember(scopeKey) { EntryLifecycleOwner(sourceState) }
    DisposableEffect(owner) {
        onDispose { owner.moveTo(Lifecycle.State.DESTROYED) }
    }
    DisposableEffect(owner, source) {
        fun sync() {
            val next = source.currentState
            if (next != Lifecycle.State.DESTROYED) owner.moveTo(next)
        }
        val observer = LifecycleEventObserver { _, _ -> sync() }
        source.addObserver(observer)
        sync()
        onDispose { source.removeObserver(observer) }
    }
    val scopedState = ScopedLifecycleState(owner.lifecycle, sourceState)
    CompositionLocalProvider(
        LocalLifecycleOwner provides owner,
        LocalScopedLifecycleState provides scopedState,
        content = content,
    )
}

private class FocusPresence {
    var hasFocus = false
}

private data object StopPagerBringIntoView : ModifierNodeElement<PagerBringIntoViewBoundaryNode>() {
    override fun create() = PagerBringIntoViewBoundaryNode()

    override fun update(node: PagerBringIntoViewBoundaryNode) = Unit
}

private class PagerBringIntoViewBoundaryNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(
        childCoordinates: LayoutCoordinates,
        boundsProvider: () -> Rect?,
    ) = Unit
}

/**
 * Full-viewport pager page container (pager sibling to [LiveTransitionLayer]): stops child
 * BringIntoView requests at the page boundary so descendants cannot cancel or reverse the parent
 * pager while inner scrollables stay functional, fences and clears focus on inactive pages, hides
 * inactive pages from accessibility, and scopes lifecycle and settlement state.
 */
@Composable
fun LivePagerPage(
    active: Boolean,
    settled: Boolean,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    parentLifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
    content: @Composable () -> Unit,
) {
    val interactive = active && LocalDestinationInteractive.current
    val focus = LocalFocusManager.current
    val focusPresence = remember { FocusPresence() }
    LaunchedEffect(interactive) {
        if (!interactive && focusPresence.hasFocus) focus.clearFocus(force = true)
    }
    val semantics =
        if (interactive) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    val maxLifecycle = if (active) Lifecycle.State.RESUMED else Lifecycle.State.STARTED
    Box(
        modifier
            .then(StopPagerBringIntoView)
            .then(semantics)
            .onFocusChanged { focusPresence.hasFocus = it.hasFocus }
            .focusProperties {
                canFocus = false
                if (!interactive) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
        contentAlignment = contentAlignment,
    ) {
        ScopedEntryLifecycleOwner(maxLifecycle, parentOwner = parentLifecycleOwner) {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive,
                LocalPagerSettled provides (active && settled),
                content = content,
            )
        }
    }
}

// An inert hit target. Detaching it cancels the entire pointer path below it, including
// long presses that could otherwise fire before the next pointer event.
private val LayerHitTarget = Modifier.pointerInput(Unit) {}

@Composable
fun LiveTransitionLayer(
    active: Boolean,
    maxLifecycle: Lifecycle.State,
    modifier: Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    parentLifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
    content: (@Composable () -> Unit)?,
) {
    val interactive = active && LocalDestinationInteractive.current
    InputLayer(interactive, modifier, contentAlignment) {
        if (content != null) {
            ScopedEntryLifecycleOwner(maxLifecycle, parentOwner = parentLifecycleOwner) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides interactive,
                    content = content,
                )
            }
        }
    }
}

/** Block input for a group of controls without changing their layout or enabled state. */
@Composable
fun InputLayer(
    interactive: Boolean,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable () -> Unit,
) {
    val focus = LocalFocusManager.current
    val focusPresence = remember { FocusPresence() }
    LaunchedEffect(interactive) {
        if (!interactive && focusPresence.hasFocus) focus.clearFocus(force = true)
    }
    val semantics =
        if (interactive) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    Box(
        modifier
            .then(if (interactive) LayerHitTarget else Modifier)
            .then(semantics)
            .onFocusChanged { focusPresence.hasFocus = it.hasFocus }
            .focusProperties {
                canFocus = false
                if (!interactive) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
        contentAlignment = contentAlignment,
    ) {
        content()
        // Stop hit testing at this layer's surface, before its controls, without consuming the hit.
        if (!interactive) Spacer(Modifier.matchParentSize().then(LayerHitTarget))
    }
}

private class LivePageContent<T>(var value: T)

// Route parameters can disappear on pop while the outgoing composition still draws.
@Composable
fun <T> retainLivePageContent(active: Boolean, content: T): T {
    val last = remember { LivePageContent(content) }
    if (active) SideEffect { last.value = content }
    return if (active) content else last.value
}

@Composable
fun LiveTransitionContent(
    transition: Transition<Boolean>,
    enterMillis: Int,
    enterDelayMillis: Int,
    exitMillis: Int,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    fillMaxSize: Boolean = true,
    liveState: Boolean = transition.targetState,
    enabled: Boolean = true,
    clip: Boolean = true,
    content: @Composable (Boolean) -> Unit,
) {
    val layer = if (fillMaxSize) Modifier.fillMaxSize() else Modifier
    val animate = !rememberReducedMotion() && enabled
    // Keep the editor mounted when sharing becomes available after the first send.
    val enter =
        if (animate) fadeIn(tween(enterMillis, enterDelayMillis, OkouMotion.decelerate))
        else EnterTransition.None
    val exit =
        if (animate) fadeOut(tween(exitMillis, easing = OkouMotion.accelerate))
        else ExitTransition.None
    val transitioning = transition.isRunning || transition.currentState != transition.targetState
    // Keep stationary wrap-sized overlays (such as the floating destination chip) unclipped.
    val container =
        if (clip && enabled && (fillMaxSize || transitioning)) modifier.clipToBounds() else modifier

    @Composable
    fun Layer(state: Boolean) {
        val active = state == liveState
        val maxLifecycle =
            when {
                active -> Lifecycle.State.RESUMED
                transition.targetState != liveState -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
        LiveTransitionLayer(active, maxLifecycle, layer, contentAlignment) { content(state) }
    }

    // A Back seek can target a preview. Keep the live layer on top until ownership changes.
    Box(container, contentAlignment = contentAlignment) {
        for (state in listOf(false, true)) {
            // Only the target sizes a wrap-content bar. The list restores its scroll offset
            // on this frame and would clamp it against the departing bar's viewport.
            val size =
                if (fillMaxSize || state == transition.targetState) Modifier
                else Modifier.matchParentSize().wrapContentSize(contentAlignment)
            transition.AnimatedVisibility(
                visible = { it == state },
                modifier = size.zIndex(if (state == liveState) 1f else 0f),
                enter = enter,
                exit = exit,
            ) {
                Layer(state)
            }
        }
    }
}

@Composable
fun LiveTransitionVisibility(
    transition: Transition<Boolean>,
    enterMillis: Int,
    enterDelayMillis: Int,
    exitMillis: Int,
    modifier: Modifier,
    liveVisible: Boolean,
    content: @Composable () -> Unit,
) {
    if (rememberReducedMotion()) {
        if (liveVisible) Box(modifier, contentAlignment = Alignment.Center) { content() }
        return
    }
    transition.AnimatedVisibility(
        visible = { !it },
        modifier = modifier,
        enter = fadeIn(tween(enterMillis, enterDelayMillis, OkouMotion.decelerate)),
        exit = fadeOut(tween(exitMillis, easing = OkouMotion.accelerate)),
    ) {
        val maxLifecycle =
            when {
                liveVisible -> Lifecycle.State.RESUMED
                !transition.targetState -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
        LiveTransitionLayer(
            liveVisible,
            maxLifecycle,
            Modifier,
            Alignment.Center,
            content = content,
        )
    }
}
