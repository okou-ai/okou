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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LifecycleStartStopEffectScope
import androidx.lifecycle.compose.LifecycleStopOrDisposeEffectResult
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope

internal val LocalDestinationInteractive = compositionLocalOf { true }

/** Defer the first load during a Back preview, then keep the same resource through its exit. */
@Composable
internal fun rememberDestinationActivated(vararg keys: Any?): Boolean {
    val interactive = LocalDestinationInteractive.current
    var activated by remember(*keys) { mutableStateOf(interactive) }
    if (interactive && !activated) SideEffect { activated = true }
    return interactive || activated
}

@Composable
internal fun LiveDestinationBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    // A disabled callback can still receive the release of a gesture it started.
    if (enabled && LocalDestinationInteractive.current) BackHandler(onBack = onBack)
}

private class InteractiveEffectCompletion {
    var completed = false
}

/**
 * Runs [block] while this destination is interactive until it completes once per [keys]. Losing
 * interactivity cancels unfinished work and lets it retry when the destination becomes active.
 */
@Composable
internal fun LaunchedWhenInteractive(vararg keys: Any?, block: suspend () -> Unit) {
    val completion = remember(*keys) { InteractiveEffectCompletion() }
    if (LocalDestinationInteractive.current) {
        LaunchedEffect(completion) {
            if (!completion.completed) {
                block()
                completion.completed = true
            }
        }
    }
}

/**
 * Runs [block] while this destination is interactive, cancelling immediately when it becomes
 * inactive and restarting if interactivity returns.
 */
@Composable
internal fun LaunchedWhileInteractive(
    vararg keys: Any?,
    block: suspend CoroutineScope.() -> Unit,
) {
    if (LocalDestinationInteractive.current) {
        LaunchedEffect(*keys, block = block)
    }
}

/**
 * Runs a [LifecycleStartEffect] only while this destination is interactive so
 * [Lifecycle.State.STARTED] predictive-back underlays do not claim shared model ownership.
 */
@Composable
internal fun InteractiveLifecycleStartEffect(
    vararg keys: Any?,
    effects: LifecycleStartStopEffectScope.() -> LifecycleStopOrDisposeEffectResult,
) {
    if (LocalDestinationInteractive.current) {
        LifecycleStartEffect(*keys, effects = effects)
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
    val owner = remember(parent) { EntryLifecycleOwner(minOf(parent.currentState, maxState)) }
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
    CompositionLocalProvider(LocalLifecycleOwner provides owner, content = content)
}

private class FocusPresence {
    var hasFocus = false
}

@Composable
private fun LiveTransitionLayer(
    active: Boolean,
    maxLifecycle: Lifecycle.State,
    modifier: Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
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
    val inputOwner = remember(interactive) { if (interactive) Any() else null }
    val currentInputOwner by rememberUpdatedState(inputOwner)
    Box(
        modifier
            // The pointer hit path is fixed on down. Keep this node attached so a press
            // that began before navigation cannot finish on a departing or restored page.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var pressOwner: Any? = null
                    while (true) {
                        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                        val owner = currentInputOwner
                        if (changes.none { it.previousPressed }) pressOwner = owner
                        if (owner == null || pressOwner !== owner) changes.forEach { it.consume() }
                    }
                }
            }
            .then(semantics)
            .onFocusChanged { focusPresence.hasFocus = it.hasFocus }
            .focusProperties {
                canFocus = false
                if (!interactive) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
        contentAlignment = contentAlignment,
    ) {
        ScopedEntryLifecycleOwner(maxLifecycle) {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive,
                content = content,
            )
        }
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
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable (T) -> Unit,
) {
    val targetKey = contentKey(target)
    val back = predictiveBack?.let {
        WorkspacePredictiveBackSpec(contentKey(it.previous), it.onBack)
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
    val shown = listOfNotNull(underlay ?: outgoing, target)
    val inMotion = shown.size > 1
    Box(if (inMotion) modifier.clipToBounds() else modifier) {
        for (page in shown) {
            val pageKey = contentKey(page)
            key(pageKey) {
                val active = pageKey == targetKey
                val layer =
                    when {
                        !inMotion -> Modifier
                        active ->
                            Modifier.zIndex(if (underlay != null || !exitOnTop) 1f else 0f)
                                .workspaceLivePageLayer(frame, gesture, outgoing != null)
                        underlay != null -> Modifier.predictiveBackUnderlay(gesture.progress)
                        else ->
                            Modifier.zIndex(if (exitOnTop) 1f else 0f)
                                .workspacePageLayer(frame, page)
                                .background(background)
                    }
                val maxLifecycle =
                    when {
                        active -> Lifecycle.State.RESUMED
                        underlay != null -> Lifecycle.State.STARTED
                        else -> Lifecycle.State.CREATED
                    }
                LiveTransitionLayer(active, maxLifecycle, layer.fillMaxSize(), Alignment.Center) {
                    content(page)
                }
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
    // The larger departing footer must not keep a shorter destination at its old height.
    val sizeTransform = if (fillMaxSize) null else SizeTransform(clip = false) { _, _ -> snap() }
    transition.AnimatedContent(
        if (enabled) modifier.clipToBounds() else modifier,
        transitionSpec = {
            // Keep the editor mounted when sharing becomes available after the first send.
            val enter =
                if (animate) fadeIn(tween(enterMillis, enterDelayMillis, OkouMotion.Enter))
                else EnterTransition.None
            val exit =
                if (animate) fadeOut(tween(exitMillis, easing = OkouMotion.Exit))
                else ExitTransition.None
            (enter togetherWith exit).using(sizeTransform)
        },
        contentAlignment = contentAlignment,
    ) { state ->
        val active = state == liveState
        val maxLifecycle =
            when {
                active -> Lifecycle.State.RESUMED
                transition.targetState != liveState -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
        LiveTransitionLayer(active, maxLifecycle, layer, contentAlignment) { content(state) }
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
