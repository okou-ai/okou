package ai.okou.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CoroutineScope

internal val LocalDestinationInteractive = compositionLocalOf { true }

private data class ScopedLifecycleState(val lifecycle: Lifecycle, val state: Lifecycle.State)

private val LocalScopedLifecycleState = compositionLocalOf<ScopedLifecycleState?> { null }

@Composable
private fun rememberEffectiveLifecycleState(): Lifecycle.State {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scoped = LocalScopedLifecycleState.current
    return if (scoped != null && scoped.lifecycle === lifecycle) {
        scoped.state
    } else {
        lifecycle.currentStateAsState().value
    }
}

/** True while this destination is both interactive and at least [Lifecycle.State.RESUMED]. */
@Composable
internal fun rememberDestinationResumed(): Boolean =
    LocalDestinationInteractive.current &&
        rememberEffectiveLifecycleState().isAtLeast(Lifecycle.State.RESUMED)

/** Defer the first load during a Back preview, then keep the same resource through its exit. */
@Composable
internal fun rememberDestinationActivated(vararg keys: Any?, enabled: Boolean = true): Boolean {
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
internal fun <T : Any> rememberPendingInteraction(key: Any): MutableState<T?> =
    remember(key, LocalDestinationInteractive.current) { mutableStateOf(null) }

@Composable
internal fun LiveDestinationBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    // A disabled callback can still receive the release of a gesture it started.
    if (enabled && rememberDestinationResumed()) BackHandler(onBack = onBack)
}

private class InteractiveEffectCompletion {
    var completed = false
}

/**
 * Runs [block] while this destination is interactive and resumed until it completes once per
 * [keys]. Losing interactivity or leaving [Lifecycle.State.RESUMED] cancels unfinished work and
 * lets it retry when the destination becomes resumed and interactive again.
 */
@Composable
internal fun LaunchedWhenInteractive(vararg keys: Any?, block: suspend () -> Unit) {
    val completion = remember(*keys) { InteractiveEffectCompletion() }
    if (rememberDestinationResumed()) {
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
internal fun LaunchedWhileInteractive(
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
internal fun ScopedEntryLifecycleOwner(maxState: Lifecycle.State, content: @Composable () -> Unit) {
    val parent = LocalLifecycleOwner.current.lifecycle
    val parentState = rememberEffectiveLifecycleState()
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
    CompositionLocalProvider(
        LocalLifecycleOwner provides owner,
        LocalScopedLifecycleState provides ScopedLifecycleState(owner.lifecycle, effectiveState),
        content = content,
    )
}

private class FocusPresence {
    var hasFocus = false
}

// An inert hit target. Detaching it cancels the entire pointer path below it, including
// long presses that could otherwise fire before the next pointer event.
private val LayerHitTarget = Modifier.pointerInput(Unit) {}

// Compose tracks a shared hit as one path. Removing the exit's hit surface mid-press
// would cancel the gesture on the destination too. Keep only the surface until release.
internal data class ShareLayerHits(val onPressedChange: (Boolean) -> Unit) :
    ModifierNodeElement<ShareLayerHitsNode>() {
    override fun create() = ShareLayerHitsNode(onPressedChange)

    override fun update(node: ShareLayerHitsNode) {
        node.onPressedChange = onPressedChange
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "shareLayerHits"
    }
}

internal class ShareLayerHitsNode(var onPressedChange: (Boolean) -> Unit) :
    Modifier.Node(), PointerInputModifierNode {
    override fun sharePointerInputWithSiblings() = true

    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) {
        if (pass != PointerEventPass.Initial) return
        if (pointerEvent.changes.any { it.pressed != it.previousPressed }) {
            onPressedChange(pointerEvent.changes.any { it.pressed })
        }
    }

    override fun onCancelPointerInput() {
        onPressedChange(false)
    }
}

@Composable
internal fun LiveTransitionLayer(
    active: Boolean,
    maxLifecycle: Lifecycle.State,
    modifier: Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    content: (@Composable () -> Unit)?,
) {
    val interactive = active && LocalDestinationInteractive.current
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
        if (content != null) {
            ScopedEntryLifecycleOwner(maxLifecycle) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides interactive,
                    content = content,
                )
            }
        }
        // Stop hit testing at this layer's surface, before its controls, without consuming the hit.
        if (!interactive) Spacer(Modifier.matchParentSize().then(LayerHitTarget))
    }
}

internal data class LivePredictiveBackSpec<T : Any>(val previous: T, val onBack: () -> Unit)

private class LivePageContent<T>(var value: T)

// Route parameters can disappear on pop while the outgoing composition still draws.
@Composable
internal fun <T> retainLivePageContent(active: Boolean, content: T): T {
    val last = remember { LivePageContent(content) }
    if (active) SideEffect { last.value = content }
    return if (active) content else last.value
}

@Composable
internal fun <T : Any> LivePageHost(
    target: T,
    viewport: IntSize,
    modifier: Modifier,
    enabled: Boolean = true,
    contentKey: (T) -> Any = { it },
    predictiveBack: LivePredictiveBackSpec<T>? = null,
    backVisitKey: Any? = null,
    pauseOnDrag: Boolean = false,
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable (T) -> Unit,
) {
    val targetKey = contentKey(target)
    val back = predictiveBack?.let {
        WorkspacePredictiveBackSpec(
            contentKey(it.previous),
            it.onBack,
            fadeOnly = transition(target, it.previous)?.motion == WorkspacePageMotion.FadeThrough,
        )
    }
    val gesture =
        rememberWorkspacePredictiveBack(targetKey, enabled, back, routeVisitKey = backVisitKey)
    val frame =
        rememberWorkspacePageFrame(
            target,
            viewport,
            enabled = enabled,
            pageKey = contentKey,
            predictiveBack = gesture,
            transition = transition,
        )
    val underlay =
        predictiveBack?.previous?.takeIf {
            val previousKey = contentKey(it)
            previousKey == gesture.previousKey && previousKey != targetKey
        }
    val outgoing = frame.outgoing?.takeIf { underlay == null && contentKey(it) != targetKey }
    val commit = frame.segment?.predictiveCommit
    val exitOnTop =
        commit != null ||
            frame.segment?.motion == WorkspacePageMotion.ImageViewer &&
                frame.direction == WorkspacePageDirection.Pop
    val background = MaterialTheme.colorScheme.background
    var heldExitKey by remember(targetKey) { mutableStateOf<Any?>(null) }
    val other = underlay ?: outgoing
    val otherKey = other?.let(contentKey) ?: heldExitKey
    Box(if (other != null) modifier.clipToBounds() else modifier) {
        for (pageKey in listOfNotNull(otherKey, targetKey)) {
            key(pageKey) {
                val active = pageKey == targetKey
                val page = if (active) target else other
                val layer =
                    when {
                        other == null -> Modifier
                        active ->
                            Modifier.zIndex(if (underlay != null || !exitOnTop) 1f else 0f)
                                .workspaceLivePageLayer(frame, gesture, outgoing != null)
                        underlay != null -> Modifier.predictiveBackUnderlay(gesture.progress)
                        else ->
                            Modifier.zIndex(if (exitOnTop) 1f else 0f)
                                .workspacePageLayer(frame, other)
                                .background(background)
                    }
                val input =
                    if (!active && (exitOnTop || page == null)) {
                        ShareLayerHits { pressed -> heldExitKey = if (pressed) pageKey else null }
                    } else Modifier
                val maxLifecycle =
                    when {
                        // Media must pause immediately. Other pages must not restart foreground
                        // work (such as checking conversation cards) on a cancelled gesture.
                        active && !(pauseOnDrag && gesture.dragging) -> Lifecycle.State.RESUMED
                        underlay != null -> Lifecycle.State.STARTED
                        else -> Lifecycle.State.CREATED
                    }
                LiveTransitionLayer(
                    active,
                    maxLifecycle,
                    layer.then(input).fillMaxSize(),
                    Alignment.Center,
                    content = page?.let { entry -> @Composable { content(entry) } },
                )
            }
        }
    }
}

@Composable
internal fun LiveTransitionContent(
    transition: Transition<Boolean>,
    enterMillis: Int,
    enterDelayMillis: Int,
    exitMillis: Int,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    fillMaxSize: Boolean = true,
    liveState: Boolean = transition.targetState,
    enabled: Boolean = true,
    content: @Composable (Boolean) -> Unit,
) {
    val layer = if (fillMaxSize) Modifier.fillMaxSize() else Modifier
    val animate = !rememberReducedMotion() && enabled
    // Keep the editor mounted when sharing becomes available after the first send.
    val enter =
        if (animate) fadeIn(tween(enterMillis, enterDelayMillis, OkouMotion.Enter))
        else EnterTransition.None
    val exit =
        if (animate) fadeOut(tween(exitMillis, easing = OkouMotion.Exit)) else ExitTransition.None
    val transitioning = transition.isRunning || transition.currentState != transition.targetState
    // Keep stationary wrap-sized overlays (such as the floating destination chip) unclipped.
    val container =
        if (enabled && (fillMaxSize || transitioning)) modifier.clipToBounds() else modifier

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

    if (fillMaxSize) {
        // A Back seek or rewind can target a preview. Keep the live wrapper on top for hit
        // testing until ownership actually changes, including the first frame after release.
        Box(container, contentAlignment = contentAlignment) {
            for (state in listOf(false, true)) {
                transition.AnimatedVisibility(
                    visible = { it == state },
                    modifier = Modifier.zIndex(if (state == liveState) 1f else 0f),
                    enter = enter,
                    exit = exit,
                ) {
                    Layer(state)
                }
            }
        }
    } else {
        // The larger departing footer must not keep a shorter destination at its old height.
        transition.AnimatedContent(
            container,
            transitionSpec = {
                (enter togetherWith exit).using(SizeTransform(clip = false) { _, _ -> snap() })
            },
            contentAlignment = contentAlignment,
        ) {
            Layer(it)
        }
    }
}

@Composable
internal fun LiveTransitionVisibility(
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
        enter = fadeIn(tween(enterMillis, enterDelayMillis, OkouMotion.Enter)),
        exit = fadeOut(tween(exitMillis, easing = OkouMotion.Exit)),
    ) {
        val maxLifecycle =
            when {
                liveVisible -> Lifecycle.State.RESUMED
                !transition.targetState -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
        LiveTransitionLayer(liveVisible, maxLifecycle, Modifier, Alignment.Center, content)
    }
}
