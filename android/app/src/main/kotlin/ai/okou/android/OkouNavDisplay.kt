package ai.okou.android

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneDecoratorStrategy
import androidx.navigation3.scene.SceneDecoratorStrategyScope
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.NavigationBackHandler
import kotlin.math.roundToInt

private const val OkouNavRouteMetadataKey = "ai.okou.android.OkouNavRoute"
private const val OkouNavPredictiveScrim = 0.10f

@Immutable
private data class OkouNavRenderState(
    val hostLifecycleOwner: LifecycleOwner,
    val hostInteractive: Boolean,
    val currentSceneKey: Any,
    val predictiveUnderlayKey: Any?,
    val inPredictiveBack: Boolean,
    val predictiveProgress: () -> Float,
    val fadeOnlyPredictive: Boolean,
    val pauseOnDrag: Boolean,
    val onUnderlayDisposed: (Any) -> Unit,
)

private val LocalOkouNavRenderState = compositionLocalOf<OkouNavRenderState?> { null }

private class OkouDecoratedScene<T : Any>(
    private val delegate: Scene<T>,
) : Scene<T> by delegate {
    override val content: @Composable () -> Unit = {
        val render = checkNotNull(LocalOkouNavRenderState.current)
        val isCurrent = key == render.currentSceneKey
        val isUnderlay = !isCurrent && key == render.predictiveUnderlayKey
        if (isUnderlay) {
            DisposableEffect(key) {
                onDispose { render.onUnderlayDisposed(key) }
            }
        }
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
                isCurrent ->
                    Modifier.graphicsLayer {
                            val progress = render.predictiveProgress()
                            if (!render.fadeOnlyPredictive && progress > 0f) {
                                clip = true
                                val round = (progress * 2f).coerceAtMost(1f)
                                shape = RoundedCornerShape(24.dp * round)
                            }
                        }
                        .drawBehind {
                            if (render.predictiveProgress() > 0f) {
                                drawRect(background)
                            }
                        }
                isUnderlay ->
                    Modifier.drawWithContent {
                        drawContent()
                        val progress = render.predictiveProgress()
                        if (progress > 0f) {
                            drawRect(
                                Color.Black,
                                alpha =
                                    OkouNavPredictiveScrim *
                                        (1f - OkouMotion.Standard.transform(progress)),
                            )
                        }
                    }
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
                content = delegate.content,
            )
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is OkouDecoratedScene<*> && delegate == other.delegate)

    override fun hashCode(): Int = delegate.hashCode()
}

private class OkouNavSceneDecoratorStrategy<T : Any> : SceneDecoratorStrategy<T> {
    override fun SceneDecoratorStrategyScope<T>.decorateScene(scene: Scene<T>): Scene<T> =
        OkouDecoratedScene(scene)
}

@Suppress("UNCHECKED_CAST")
private fun <T : Any> Scene<T>.routeKey(): T? =
    entries.lastOrNull()?.metadata?.get(OkouNavRouteMetadataKey) as? T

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
                ExitTransition.KeepUntilTransitionsFinished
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
    val enterSlide =
        slideInHorizontally(tween(duration, easing = OkouMotion.Standard)) { offsetPx }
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
    if (viewportChanged) SideEffect { settledViewport = viewport }

    val sceneDecorators = remember { listOf(OkouNavSceneDecoratorStrategy<T>()) }
    val entries =
        rememberDecoratedNavEntries(
            backStack = backStack,
            entryDecorators = entryDecorators,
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

    val currentSceneKey = sceneState.currentScene.key
    val previousScene = sceneState.previousScenes.lastOrNull()
    val backEnabled = onBack != null && previousScene != null && destinationResumed
    val latestBackEnabled by rememberUpdatedState(backEnabled)
    val allowPredictiveDrag = backEnabled && enabled && !reducedMotion && !imeVisible

    // Disabling a handler only affects new gestures. Replace its registration when the active
    // route or guard changes so a stale in-flight gesture cannot fire onBack on a covered route.
    val backRegistration =
        remember(
            currentSceneKey.takeIf { backEnabled },
            previousScene?.key.takeIf { backEnabled },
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
                onBackCompleted = {
                    if (latestBackEnabled) latestOnBack?.invoke()
                },
            )
            state
        }
    val idleNavigationEventState = rememberNavigationEventState(sceneState)
    val displayNavigationEventState =
        if (allowPredictiveDrag) gestureNavigationEventState else idleNavigationEventState

    val gestureTransition = displayNavigationEventState.transitionState
    val inPredictiveBack =
        gestureTransition is NavigationEventTransitionState.InProgress && previousScene != null
    var retainedUnderlayKey by remember { mutableStateOf<Any?>(null) }
    val predictiveUnderlayKey =
        when {
            inPredictiveBack -> previousScene.key
            retainedUnderlayKey == currentSceneKey -> null
            else -> retainedUnderlayKey
        }
    SideEffect {
        if (inPredictiveBack) {
            retainedUnderlayKey = previousScene.key
        } else if (retainedUnderlayKey == currentSceneKey) {
            retainedUnderlayKey = null
        }
    }

    val currentRoute = sceneState.currentScene.routeKey()
    val previousRoute = previousScene?.routeKey()
    val fadeOnlyPredictive =
        currentRoute != null &&
            previousRoute != null &&
            latestTransition(currentRoute, previousRoute)?.motion ==
                WorkspacePageMotion.FadeThrough

    val progressProvider =
        remember(displayNavigationEventState) {
            {
                (displayNavigationEventState.transitionState as?
                        NavigationEventTransitionState.InProgress)
                    ?.latestEvent
                    ?.progress
                    ?.coerceIn(0f, 1f) ?: 0f
            }
        }
    val onUnderlayDisposed =
        remember {
            { disposedKey: Any ->
                if (retainedUnderlayKey == disposedKey) {
                    retainedUnderlayKey = null
                }
            }
        }
    val renderState =
        OkouNavRenderState(
            hostLifecycleOwner = hostLifecycleOwner,
            hostInteractive = hostInteractive,
            currentSceneKey = currentSceneKey,
            predictiveUnderlayKey = predictiveUnderlayKey,
            inPredictiveBack = inPredictiveBack,
            predictiveProgress = progressProvider,
            fadeOnlyPredictive = fadeOnlyPredictive,
            pauseOnDrag = pauseOnDrag,
            onUnderlayDisposed = onUnderlayDisposed,
        )
    val animate = enabled && hostInteractive && !reducedMotion && !viewportChanged

    CompositionLocalProvider(LocalOkouNavRenderState provides renderState) {
        NavDisplay(
            sceneState = sceneState,
            navigationEventState = displayNavigationEventState,
            modifier = modifier.clipToBounds(),
            contentAlignment = Alignment.Center,
            transitionSpec = {
                val from = initialState.routeKey()
                val to = targetState.routeKey()
                val spec =
                    if (!animate || from == null || to == null) null
                    else latestTransition(from, to)
                spec.toContentTransform(rtl, density)
            },
            popTransitionSpec = {
                val from = initialState.routeKey()
                val to = targetState.routeKey()
                val spec =
                    if (!animate || from == null || to == null) null
                    else latestTransition(from, to)
                spec.toContentTransform(rtl, density)
            },
            predictivePopTransitionSpec = { swipeEdge ->
                val from = initialState.routeKey()
                val to = targetState.routeKey()
                val fadeOnly =
                    from != null &&
                        to != null &&
                        latestTransition(from, to)?.motion == WorkspacePageMotion.FadeThrough
                predictiveBackContentTransform(swipeEdge, rtl, density, fadeOnly)
            },
        )
    }
}
