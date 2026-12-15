package ai.okou.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.scene.OverlayScene
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneDecoratorStrategy
import androidx.navigation3.scene.SceneDecoratorStrategyScope
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.compose.NavigationBackHandler
import kotlin.math.roundToInt
import kotlin.reflect.KClass
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val OkouNavRouteMetadataKey = "ai.okou.android.OkouNavRoute"
private const val OkouNavPredictiveScrim = 0.10f

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> NavEntry<T>.okouNavRoute(): T? = metadata[OkouNavRouteMetadataKey] as? T

@Immutable private data class OkouSceneKey(val sceneClass: KClass<*>, val key: Any)

@Immutable
private data class OkouPredictiveSession(
    val fromKey: OkouSceneKey,
    val toKey: OkouSceneKey,
    val swipeEdge: Int,
    val fadeOnly: Boolean,
    val registration: Any,
)

@Immutable
private data class OkouTransitionSegment(
    val transform: ContentTransform,
    val pageTransition: WorkspacePageTransition?,
    val durationMillis: Int,
    val isPredictive: Boolean,
) {
    companion object {
        val None =
            OkouTransitionSegment(
                transform = EnterTransition.None togetherWith ExitTransition.None,
                pageTransition = null,
                durationMillis = 0,
                isPredictive = false,
            )
    }
}

@Immutable
private data class OkouNavRenderState(
    val hostLifecycleOwner: LifecycleOwner,
    val hostInteractive: Boolean,
    val currentSceneKey: OkouSceneKey,
    val predictiveUnderlayKey: OkouSceneKey?,
    val predictiveForegroundKey: OkouSceneKey?,
    val predictiveCommitExitKey: OkouSceneKey?,
    val inPredictiveBack: Boolean,
    val predictiveProgress: () -> Float,
    val fadeOnlyPredictive: Boolean,
    val pauseOnDrag: Boolean,
)

private val LocalOkouNavRenderState = compositionLocalOf<OkouNavRenderState?> { null }
private val LocalOkouSceneLifecycleOwner = compositionLocalOf<LifecycleOwner?> { null }

private class OkouDecoratedScene<T : Any>(
    private val delegate: Scene<T>,
) : Scene<T> by delegate {
    val sceneType: KClass<*>
        get() = delegate::class

    override val content: @Composable () -> Unit = {
        val render = checkNotNull(LocalOkouNavRenderState.current)
        val sceneKey = OkouSceneKey(sceneType, key)
        val isCurrent = sceneKey == render.currentSceneKey
        val isPredictiveForeground =
            (isCurrent && sceneKey == render.predictiveForegroundKey) ||
                (!isCurrent && sceneKey == render.predictiveCommitExitKey)
        val isUnderlay = !isPredictiveForeground && sceneKey == render.predictiveUnderlayKey
        val maxLifecycle =
            when {
                // Media must pause immediately. Other pages must not restart foreground
                // work (such as checking conversation cards) on a cancelled gesture.
                isCurrent && !(render.pauseOnDrag && render.inPredictiveBack) ->
                    Lifecycle.State.RESUMED
                isCurrent || isUnderlay -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
        val background = MaterialTheme.colorScheme.background
        val layerModifier =
            when {
                isPredictiveForeground ->
                    Modifier.graphicsLayer {
                            val progress = render.predictiveProgress()
                            if (!render.fadeOnlyPredictive && progress > 0f) {
                                clip = true
                                val round = (progress * 2f).coerceAtMost(1f)
                                shape = RoundedCornerShape(24.dp * round)
                            }
                        }
                        .drawBehind {
                            if (!isCurrent || render.predictiveProgress() > 0f) {
                                drawRect(background)
                            }
                        }
                isUnderlay ->
                    Modifier.drawWithContent {
                        val progress = render.predictiveProgress()
                        if (isCurrent || progress > 0f) {
                            drawContent()
                            if (progress > 0f) {
                                drawRect(
                                    Color.Black,
                                    alpha =
                                        OkouNavPredictiveScrim *
                                            (1f - OkouMotion.Standard.transform(progress)),
                                )
                            }
                        }
                    }
                !isCurrent -> Modifier.drawBehind { drawRect(background) }
                else -> Modifier
            }
        CompositionLocalProvider(
            LocalLifecycleOwner provides render.hostLifecycleOwner,
            LocalDestinationInteractive provides render.hostInteractive,
        ) {
            LiveTransitionLayer(
                active = isCurrent,
                maxLifecycle = maxLifecycle,
                modifier = layerModifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                val sceneLifecycleOwner = LocalLifecycleOwner.current
                CompositionLocalProvider(
                    LocalOkouSceneLifecycleOwner provides sceneLifecycleOwner,
                    content = delegate.content,
                )
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is OkouDecoratedScene<*> && delegate == other.delegate)

    override fun hashCode(): Int = delegate.hashCode()
}

private class OkouNavSceneDecoratorStrategy<T : Any> : SceneDecoratorStrategy<T> {
    override fun SceneDecoratorStrategyScope<T>.decorateScene(scene: Scene<T>): Scene<T> =
        if (scene is OverlayScene<T>) scene else OkouDecoratedScene(scene)
}

private fun <T : Any> Scene<T>.sceneKey(): OkouSceneKey =
    OkouSceneKey(if (this is OkouDecoratedScene<*>) sceneType else this::class, key)

private fun <T : Any> Scene<T>.routeKey(): T? = entries.lastOrNull()?.okouNavRoute()

private fun WorkspacePageTransition?.toContentTransform(
    rtl: Boolean,
    density: Density,
): ContentTransform {
    val transition = this ?: return EnterTransition.None togetherWith ExitTransition.None
    val motion = transition.motion
    if (motion == WorkspacePageMotion.ImageViewer) {
        val spec = tween<Float>(motion.durationMillis, easing = OkouMotion.Standard)
        return if (transition.direction == WorkspacePageDirection.Push) {
            (fadeIn(spec) + scaleIn(spec, initialScale = 0.98f)) togetherWith
                fadeOut(snap(delayMillis = motion.durationMillis))
        } else {
            EnterTransition.None togetherWith (fadeOut(spec) + scaleOut(spec, targetScale = 0.98f))
        }
    }
    val duration = motion.durationMillis
    val exitMillis = WorkspacePageExitMillis.coerceAtMost(duration)
    val enterMillis = (duration - exitMillis).coerceAtLeast(1)
    val enterFade = fadeIn(tween(enterMillis, delayMillis = exitMillis, easing = OkouMotion.Enter))
    val exitFade = fadeOut(tween(exitMillis, easing = OkouMotion.Exit))
    if (motion.distanceDp == 0) {
        return enterFade togetherWith exitFade
    }
    val directionSign = if (transition.direction == WorkspacePageDirection.Push) 1 else -1
    val layoutSign = if (rtl) -1 else 1
    val offsetPx = with(density) { motion.distanceDp.dp.roundToPx() } * directionSign * layoutSign
    val enterSlide = slideInHorizontally(tween(duration, easing = OkouMotion.Standard)) { offsetPx }
    val exitSlide =
        slideOutHorizontally(tween(duration, easing = OkouMotion.Standard)) { -offsetPx }
    return (enterSlide + enterFade) togetherWith (exitSlide + exitFade)
}

private fun predictiveBackContentTransform(
    swipeEdge: Int,
    rtl: Boolean,
    density: Density,
    fadeOnly: Boolean,
): ContentTransform {
    if (fadeOnly) {
        return EnterTransition.None togetherWith
            fadeOut(tween(OkouMotion.Medium1, easing = OkouMotion.Standard))
    }
    val sign =
        when (swipeEdge) {
            NavigationEvent.EDGE_LEFT -> 1
            NavigationEvent.EDGE_RIGHT -> -1
            else -> if (rtl) -1 else 1
        }
    val gapPx = with(density) { 8.dp.toPx() }
    val tailDuration = OkouMotion.Medium1 / 5
    val tailDelay = OkouMotion.Medium1 - tailDuration
    return EnterTransition.None togetherWith
        (scaleOut(
            animationSpec = tween(OkouMotion.Medium1, easing = OkouMotion.Standard),
            targetScale = 0.86f,
        ) +
            slideOutHorizontally(
                animationSpec = tween(OkouMotion.Medium1, easing = OkouMotion.Standard),
            ) { width ->
                val shift = (width * (1f - 0.86f) / 2f - gapPx).coerceAtLeast(0f)
                (sign * shift).roundToInt()
            } +
            fadeOut(
                animationSpec =
                    tween(
                        durationMillis = tailDuration,
                        delayMillis = tailDelay,
                        easing = OkouMotion.Exit,
                    ),
            ))
}

@Composable
internal fun <T : Any> OkouNavDisplay(
    backStack: List<T>,
    modifier: Modifier = Modifier,
    viewport: IntSize = currentWindowSizeDp(),
    enabled: Boolean = true,
    contentKey: (T) -> Any = { it },
    onBack: (() -> Unit)? = null,
    backVisitKey: Any? = null,
    pauseOnDrag: Boolean = false,
    sceneStrategies: List<SceneStrategy<T>> = listOf(SinglePaneSceneStrategy()),
    entryDecorators: List<NavEntryDecorator<T>> = emptyList(),
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable (T) -> Unit,
) {
    require(backStack.isNotEmpty()) { "OkouNavDisplay backStack cannot be empty" }

    val hostLifecycleOwner = LocalLifecycleOwner.current
    val hostInteractive = LocalDestinationInteractive.current
    val destinationResumed = rememberDestinationResumed()
    val reducedMotion = rememberReducedMotion()
    val imeVisible = WindowInsets.isImeVisible
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    val latestContent by rememberUpdatedState(content)
    val latestTransition by rememberUpdatedState(transition)
    val latestOnBack by rememberUpdatedState(onBack)

    var settledViewport by remember { mutableStateOf(viewport) }
    val viewportChanged = settledViewport != viewport

    // rememberSceneState wraps entries with BackStackAwareLifecycleNavEntryDecorator, whose
    // rememberLifecycleOwner starts at INITIALIZED until a LaunchedEffect runs. Restore the
    // scene's synchronous ScopedEntryLifecycleOwner immediately inside it so Frame-1 effects
    // (such as focus restoration via LaunchedWhenInteractive) see RESUMED immediately.
    val sceneLifecycleDecorator = remember {
        NavEntryDecorator<T> { entry ->
            val owner = LocalOkouSceneLifecycleOwner.current
            if (owner != null) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) { entry.Content() }
            } else {
                entry.Content()
            }
        }
    }
    val effectiveDecorators =
        remember(entryDecorators, sceneLifecycleDecorator) {
            listOf(sceneLifecycleDecorator) + entryDecorators
        }
    val sceneDecorators = remember { listOf(OkouNavSceneDecoratorStrategy<T>()) }
    val entries =
        rememberDecoratedNavEntries(
            backStack = backStack,
            entryDecorators = effectiveDecorators,
        ) { route ->
            NavEntry(
                key = route,
                contentKey = contentKey(route),
                metadata = mapOf(OkouNavRouteMetadataKey to route),
            ) { entryRoute ->
                latestContent(entryRoute)
            }
        }
    val sceneState =
        rememberSceneState(
            entries = entries,
            sceneStrategies = sceneStrategies,
            sceneDecoratorStrategies = sceneDecorators,
            onBack = { latestOnBack?.invoke() },
        )

    val currentScene = sceneState.currentScene
    val currentSceneKey = currentScene.sceneKey()
    val previousScene = sceneState.previousScenes.lastOrNull()
    val previousSceneKey = previousScene?.sceneKey()
    val backEnabled = onBack != null && previousScene != null && destinationResumed
    val latestBackEnabled by rememberUpdatedState(backEnabled)
    val allowPredictiveDrag =
        backEnabled &&
            enabled &&
            !reducedMotion &&
            !imeVisible &&
            !viewportChanged &&
            previousSceneKey != currentSceneKey

    // Disabling a handler only affects new gestures. Replace its registration when the active
    // route or guard changes so a stale in-flight gesture cannot fire onBack on a covered route.
    val backRegistration =
        remember(
            currentSceneKey.takeIf { backEnabled },
            previousSceneKey.takeIf { backEnabled },
            backVisitKey.takeIf { backEnabled },
        ) {
            Any()
        }
    val gestureNavigationEventState =
        key(backRegistration) {
            val state = rememberNavigationEventState(sceneState)
            NavigationBackHandler(
                state = state,
                isBackEnabled = backEnabled,
                onBackCompleted = { if (latestBackEnabled) latestOnBack?.invoke() },
            )
            state
        }
    val idleNavigationEventState = rememberNavigationEventState(sceneState)
    val displayNavigationEventState =
        if (allowPredictiveDrag) gestureNavigationEventState else idleNavigationEventState

    val gestureTransition = displayNavigationEventState.transitionState
    val inProgressEvent = gestureTransition.workspaceBackEvent()
    val inPredictiveBack =
        inProgressEvent != null && previousSceneKey != null && previousSceneKey != currentSceneKey
    val gestureProgress = inProgressEvent?.progress?.coerceIn(0f, 1f) ?: 0f
    val gestureSwipeEdge = inProgressEvent?.swipeEdge ?: NavigationEvent.EDGE_NONE

    val transitionState = remember { SeekableTransitionState(currentSceneKey) }
    val sceneTransition = rememberTransition(transitionState, label = "OkouNavScene")

    val scenes = remember { mutableMapOf<OkouSceneKey, Scene<T>>() }
    scenes[currentSceneKey] = currentScene
    if (previousScene != null && previousSceneKey != null) {
        scenes[previousSceneKey] = previousScene
    }

    val currentRoute = currentScene.routeKey()
    val previousRoute = previousScene?.routeKey()
    val fadeOnlyPredictive =
        currentRoute != null &&
            previousRoute != null &&
            latestTransition(currentRoute, previousRoute)?.motion == WorkspacePageMotion.FadeThrough

    var retainedPredictiveSession by remember { mutableStateOf<OkouPredictiveSession?>(null) }
    val activeGestureSession =
        if (inPredictiveBack) {
            OkouPredictiveSession(
                fromKey = currentSceneKey,
                toKey = previousSceneKey,
                swipeEdge = gestureSwipeEdge,
                fadeOnly = fadeOnlyPredictive,
                registration = backRegistration,
            )
        } else {
            null
        }
    val effectivePredictiveSession =
        activeGestureSession
            ?: retainedPredictiveSession?.takeIf { session ->
                sceneTransition.currentState == session.fromKey &&
                    sceneTransition.targetState == session.toKey
            }
    SideEffect {
        if (activeGestureSession != null) {
            retainedPredictiveSession = activeGestureSession
        } else {
            val retained = retainedPredictiveSession
            if (
                retained != null &&
                    (sceneTransition.currentState != retained.fromKey ||
                        sceneTransition.targetState != retained.toKey)
            ) {
                retainedPredictiveSession = null
            }
        }
    }

    val animate = enabled && hostInteractive && !reducedMotion && !viewportChanged
    val transitionSegment =
        remember(
            sceneTransition.currentState,
            sceneTransition.targetState,
            effectivePredictiveSession,
            animate,
            rtl,
            density,
        ) {
            val fromKey = sceneTransition.currentState
            val toKey = sceneTransition.targetState
            if (fromKey == toKey) {
                OkouTransitionSegment.None
            } else if (
                effectivePredictiveSession != null &&
                    effectivePredictiveSession.fromKey == fromKey &&
                    effectivePredictiveSession.toKey == toKey
            ) {
                OkouTransitionSegment(
                    transform =
                        predictiveBackContentTransform(
                            swipeEdge = effectivePredictiveSession.swipeEdge,
                            rtl = rtl,
                            density = density,
                            fadeOnly = effectivePredictiveSession.fadeOnly,
                        ),
                    pageTransition = null,
                    durationMillis = OkouMotion.Medium1,
                    isPredictive = true,
                )
            } else if (!animate) {
                OkouTransitionSegment.None
            } else {
                val fromRoute = scenes[fromKey]?.routeKey()
                val toRoute = scenes[toKey]?.routeKey()
                val spec =
                    if (fromRoute != null && toRoute != null) latestTransition(fromRoute, toRoute)
                    else null
                if (spec == null) {
                    OkouTransitionSegment.None
                } else {
                    OkouTransitionSegment(
                        transform = spec.toContentTransform(rtl, density),
                        pageTransition = spec,
                        durationMillis = spec.motion.durationMillis,
                        isPredictive = false,
                    )
                }
            }
        }

    if (inPredictiveBack) {
        LaunchedEffect(currentSceneKey, previousSceneKey, gestureProgress) {
            if (transitionState.currentState != currentSceneKey) {
                transitionState.snapTo(currentSceneKey)
            }
            transitionState.seekTo(gestureProgress, previousSceneKey)
        }
    } else {
        LaunchedEffect(currentSceneKey, animate, viewport, backRegistration) {
            if (transitionState.currentState != currentSceneKey) {
                val continuePredictive =
                    effectivePredictiveSession != null &&
                        effectivePredictiveSession.fromKey == transitionState.currentState &&
                        effectivePredictiveSession.toKey == currentSceneKey &&
                        transitionState.targetState == currentSceneKey
                if (effectivePredictiveSession != null && !continuePredictive) {
                    transitionState.snapTo(effectivePredictiveSession.fromKey)
                }
                val fromKey = transitionState.currentState
                val fromRoute = scenes[fromKey]?.routeKey()
                val toRoute = scenes[currentSceneKey]?.routeKey()
                val shouldAnimate =
                    animate &&
                        (continuePredictive ||
                            (fromRoute != null &&
                                toRoute != null &&
                                latestTransition(fromRoute, toRoute) != null))
                if (shouldAnimate) {
                    transitionState.animateTo(currentSceneKey)
                } else {
                    transitionState.snapTo(currentSceneKey)
                }
            } else if (transitionState.targetState != currentSceneKey) {
                val retiredPredictive =
                    effectivePredictiveSession != null &&
                        effectivePredictiveSession.registration !== backRegistration
                if (!animate || retiredPredictive) {
                    transitionState.snapTo(currentSceneKey)
                } else {
                    val remainingMs =
                        (transitionState.fraction * transitionSegment.durationMillis).toInt()
                    if (remainingMs <= 0) {
                        transitionState.snapTo(currentSceneKey)
                    } else {
                        var seekJob: Job? = null
                        try {
                            animate(
                                initialValue = transitionState.fraction,
                                targetValue = 0f,
                                animationSpec =
                                    tween(
                                        durationMillis = remainingMs,
                                        easing = OkouMotion.Standard,
                                    ),
                            ) { value, _ ->
                                if (value > 0f) {
                                    seekJob?.cancel()
                                    seekJob = launch { transitionState.seekTo(value) }
                                }
                            }
                        } finally {
                            seekJob?.cancel()
                        }
                        seekJob?.join()
                        transitionState.snapTo(currentSceneKey)
                    }
                }
            }
            if (settledViewport != viewport) {
                settledViewport = viewport
            }
        }
    }

    val isPredictiveCommit =
        transitionSegment.isPredictive &&
            !inPredictiveBack &&
            currentSceneKey == sceneTransition.targetState
    val isPredictiveDragOrRewind =
        inPredictiveBack ||
            (transitionSegment.isPredictive && currentSceneKey == sceneTransition.currentState)
    val pageTransition = transitionSegment.pageTransition
    val isImageViewerExit =
        pageTransition?.motion == WorkspacePageMotion.ImageViewer &&
            ((pageTransition.direction == WorkspacePageDirection.Pop &&
                currentSceneKey == sceneTransition.targetState) ||
                (pageTransition.direction == WorkspacePageDirection.Push &&
                    currentSceneKey == sceneTransition.currentState))
    val exitOnTop = isPredictiveCommit || isImageViewerExit

    var heldExitKey by remember(currentSceneKey) { mutableStateOf<OkouSceneKey?>(null) }
    val renderKeys = buildList {
        if (sceneTransition.currentState != sceneTransition.targetState) {
            add(sceneTransition.currentState)
        }
        add(sceneTransition.targetState)
        val held = heldExitKey
        if (held != null && held !in this) {
            add(held)
        }
    }

    SideEffect {
        val retainedKeys = buildSet {
            add(currentSceneKey)
            if (previousSceneKey != null) add(previousSceneKey)
            add(sceneTransition.currentState)
            add(sceneTransition.targetState)
        }
        scenes.keys.retainAll(retainedKeys)
    }

    val progressProvider =
        remember(displayNavigationEventState, transitionState) {
            {
                val inProgress = displayNavigationEventState.transitionState.workspaceBackEvent()
                if (inProgress != null) {
                    inProgress.progress.coerceIn(0f, 1f)
                } else {
                    transitionState.fraction.coerceIn(0f, 1f)
                }
            }
        }
    val renderState =
        OkouNavRenderState(
            hostLifecycleOwner = hostLifecycleOwner,
            hostInteractive = hostInteractive,
            currentSceneKey = currentSceneKey,
            predictiveUnderlayKey =
                if (isPredictiveDragOrRewind || isPredictiveCommit) {
                    effectivePredictiveSession?.toKey
                } else {
                    null
                },
            predictiveForegroundKey =
                if (isPredictiveDragOrRewind) {
                    effectivePredictiveSession?.fromKey
                } else {
                    null
                },
            predictiveCommitExitKey =
                if (isPredictiveCommit) {
                    effectivePredictiveSession?.fromKey
                } else {
                    null
                },
            inPredictiveBack = inPredictiveBack,
            predictiveProgress = progressProvider,
            fadeOnlyPredictive = effectivePredictiveSession?.fadeOnly ?: fadeOnlyPredictive,
            pauseOnDrag = pauseOnDrag,
        )

    val overlayScenes = sceneState.overlayScenes

    CompositionLocalProvider(LocalOkouNavRenderState provides renderState) {
        Box(
            modifier = if (renderKeys.size > 1) modifier.clipToBounds() else modifier,
            contentAlignment = Alignment.Center,
        ) {
            for (sceneKey in renderKeys) {
                key(sceneKey) {
                    val isActive = sceneKey == currentSceneKey
                    val isHeldGhost =
                        sceneKey == heldExitKey &&
                            sceneKey != sceneTransition.currentState &&
                            sceneKey != sceneTransition.targetState
                    val layerZIndex =
                        when {
                            isHeldGhost -> 1f
                            isActive -> if (exitOnTop) 0f else 1f
                            else -> if (exitOnTop) 1f else 0f
                        }
                    val shareHits =
                        if (!isActive && (exitOnTop || isHeldGhost)) {
                            ShareLayerHits { pressed ->
                                heldExitKey = if (pressed) sceneKey else null
                            }
                        } else {
                            Modifier
                        }
                    Box(
                        modifier = Modifier.zIndex(layerZIndex).then(shareHits).fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val scene = scenes[sceneKey]
                        if (!isHeldGhost && scene != null) {
                            sceneTransition.AnimatedVisibility(
                                visible = { it == sceneKey },
                                modifier = Modifier.fillMaxSize(),
                                enter = transitionSegment.transform.targetContentEnter,
                                exit = transitionSegment.transform.initialContentExit,
                            ) {
                                scene.content()
                            }
                        }
                        if (!isActive && (exitOnTop || isHeldGhost)) {
                            Spacer(Modifier.matchParentSize().pointerInput(Unit) {})
                        }
                    }
                }
            }
            for (overlayScene in overlayScenes) {
                key(overlayScene.sceneKey()) { overlayScene.content() }
            }
        }
    }
}
