package ai.okou.android

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.scene.OverlayScene
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneDecoratorStrategy
import androidx.navigation3.scene.SceneDecoratorStrategyScope
import androidx.navigation3.scene.SceneInfo
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.roundToInt
import kotlin.reflect.KClass

internal const val WorkspacePageExitMillis = 90
private const val SharedAxisTravelFraction = 0.12f
private const val SharedAxisExitTravelFraction = 0.08f
private const val ImageViewerScale = 0.98f
private const val PredictivePopScale = 0.88f
private const val PredictivePopShiftFraction = 0.04f

internal enum class WorkspacePageMotion {
    Standard,
    FadeThrough,
    ImageViewer,
}

internal enum class WorkspacePageDirection(val sign: Float) {
    Push(1f),
    Pop(-1f),
}

internal data class WorkspacePageTransition(
    val direction: WorkspacePageDirection,
    val motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
)

internal fun NavigationEventTransitionState.workspaceBackEvent(): NavigationEvent? =
    (this as? NavigationEventTransitionState.InProgress)
        ?.takeIf { it.direction == NavigationEventTransitionState.TRANSITIONING_BACK }
        ?.latestEvent

internal const val OkouNavRouteMetadataKey = "ai.okou.android.OkouNavRoute"

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> NavEntry<T>.okouNavRoute(): T? = metadata[OkouNavRouteMetadataKey] as? T

@Immutable private data class OkouSceneKey(val sceneClass: KClass<*>, val key: Any)

private val LocalOkouSceneLifecycleOwner = compositionLocalOf<LifecycleOwner?> { null }
private val LocalOkouParentInteractive = compositionLocalOf<() -> Boolean> { { true } }

internal fun isNavDisplayPop(oldKeys: List<Any>, newKeys: List<Any>): Boolean {
    if (oldKeys.isEmpty() || newKeys.isEmpty()) return false
    if (oldKeys.first() != newKeys.first() || newKeys.size >= oldKeys.size) return false
    return newKeys.indices.all { index -> newKeys[index] == oldKeys[index] }
}

private class OkouNavTransitionTracker<T : Any> {
    var displayEpoch: Int = 0
    var lastSceneKey: OkouSceneKey? = null
    var lastRoute: T? = null
    var lastEntryKeys: List<Any> = emptyList()
    var lastBackVisitKey: Any? = null
    var wasDragging: Boolean = false
}

private fun <T : Any> Scene<T>.rawSceneKey(): OkouSceneKey =
    if (this is OkouDecoratedScene<T>) sceneKey else OkouSceneKey(this::class, key)

private fun <T : Any> Scene<T>.routeKey(): T? = entries.lastOrNull()?.okouNavRoute()

private class OkouNavLayerState<T : Any>(
    initialHostLifecycleOwner: LifecycleOwner,
    initialBackground: Color,
    initialLayoutDirection: LayoutDirection,
) {
    var currentSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var currentDelegate by mutableStateOf<Scene<T>?>(null, referentialEqualityPolicy())
    var previousSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var previousDelegate by mutableStateOf<Scene<T>?>(null, referentialEqualityPolicy())
    var settledSceneKey: OkouSceneKey? = null
    var hostLifecycleOwner by mutableStateOf(initialHostLifecycleOwner)
    var dragging by mutableStateOf(false)
    var dragProgress by mutableFloatStateOf(0f)
    var dragReleaseProgress: Float = 0f
    var dragSeekedSceneKey: OkouSceneKey? = null
    var lastSceneChangeWasPop: Boolean = false
    var hadDragProgress by mutableStateOf(false)
    var dragCommitted: Boolean = false
    var dragOriginSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var dragTargetSceneKey: OkouSceneKey? = null
    var swipeEdge by mutableIntStateOf(NavigationEvent.EDGE_NONE)
    var allowPreviewDrag: Boolean = false
    var pauseOnDrag by mutableStateOf(false)
    var background by mutableStateOf(initialBackground)
    var layoutDirection by mutableStateOf(initialLayoutDirection)
    val routesBySceneKey = mutableMapOf<OkouSceneKey, T>()

    fun clearDragState() {
        hadDragProgress = false
        dragCommitted = false
        dragSeekedSceneKey = null
        dragReleaseProgress = 0f
        dragOriginSceneKey = null
        dragTargetSceneKey = null
        swipeEdge = NavigationEvent.EDGE_NONE
    }

    fun liveDelegate(sceneKey: OkouSceneKey): Scene<T>? =
        when (sceneKey) {
            currentSceneKey -> currentDelegate
            previousSceneKey -> previousDelegate
            else -> null
        }

    fun routeFor(scene: Scene<T>): T? = routesBySceneKey[scene.rawSceneKey()] ?: scene.routeKey()
}

private class OkouDecoratedScene<T : Any>(
    val sceneKey: OkouSceneKey,
    val delegate: Scene<T>,
    private val layerState: OkouNavLayerState<T>,
) : Scene<T> {
    override val key: Any = sceneKey
    override val entries: List<NavEntry<T>>
        get() = delegate.entries

    override val previousEntries: List<NavEntry<T>>
        get() = delegate.previousEntries

    override val metadata: Map<String, Any>
        get() = delegate.metadata

    override val content: @Composable () -> Unit = {
        val navDisplayLifecycle = LocalLifecycleOwner.current.lifecycle
        val navDisplayState by navDisplayLifecycle.currentStateAsState()
        val isCurrent = sceneKey == layerState.currentSceneKey
        val isPrevious = !isCurrent && sceneKey == layerState.previousSceneKey
        if (isCurrent && navDisplayState == Lifecycle.State.RESUMED && !layerState.dragging) {
            SideEffect {
                layerState.settledSceneKey = sceneKey
                layerState.lastSceneChangeWasPop = false
                layerState.clearDragState()
                layerState.routesBySceneKey.keys.retainAll(
                    setOfNotNull(layerState.currentSceneKey, layerState.previousSceneKey),
                )
            }
        }
        val previewActive =
            layerState.dragging ||
                (layerState.hadDragProgress &&
                    layerState.currentSceneKey == layerState.dragOriginSceneKey)
        val isUnderlay = isPrevious && previewActive
        if (isUnderlay && layerState.dragging) {
            SideEffect { layerState.dragSeekedSceneKey = sceneKey }
        }
        val isExiting = !isCurrent && !isUnderlay
        val live = layerState.liveDelegate(sceneKey)
        val renderedDelegate = retainLivePageContent(live != null, live ?: delegate)
        val maxLifecycle =
            when {
                isCurrent && layerState.pauseOnDrag && layerState.dragging ->
                    Lifecycle.State.STARTED
                isCurrent -> Lifecycle.State.RESUMED
                isUnderlay -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
        val layerModifier =
            when {
                isCurrent && previewActive ->
                    Modifier.drawBehind {
                        if (!layerState.dragging || layerState.dragProgress > 0f) {
                            drawRect(layerState.background)
                        }
                    }
                isUnderlay ->
                    Modifier.drawWithContent {
                        if (!layerState.dragging || layerState.dragProgress > 0f) {
                            drawContent()
                        }
                    }
                isExiting -> Modifier.drawBehind { drawRect(layerState.background) }
                else -> Modifier
            }
        val parentInteractive = LocalOkouParentInteractive.current
        val sceneInteractiveCheck =
            remember(sceneKey, layerState, parentInteractive) {
                { parentInteractive() && sceneKey == layerState.currentSceneKey }
            }
        PassThroughExitingLayer(passThrough = isExiting, modifier = Modifier.fillMaxSize()) {
            LiveTransitionLayer(
                active = isCurrent,
                maxLifecycle = maxLifecycle,
                modifier = layerModifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
                parentLifecycleOwner = layerState.hostLifecycleOwner,
            ) {
                val sceneLifecycleOwner = LocalLifecycleOwner.current
                CompositionLocalProvider(
                    LocalOkouSceneLifecycleOwner provides sceneLifecycleOwner,
                    LocalOkouParentInteractive provides sceneInteractiveCheck,
                    content = renderedDelegate.content,
                )
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        other is OkouDecoratedScene<*> && sceneKey == other.sceneKey

    override fun hashCode(): Int = sceneKey.hashCode()
}

private class OkouNavSceneDecoratorStrategy<T : Any>(
    private val layerState: OkouNavLayerState<T>,
) : SceneDecoratorStrategy<T> {
    override fun SceneDecoratorStrategyScope<T>.decorateScene(scene: Scene<T>): Scene<T> =
        if (scene is OverlayScene<T> || scene is OkouDecoratedScene<T>) {
            scene
        } else {
            OkouDecoratedScene(scene.rawSceneKey(), scene, layerState)
        }
}

// Local function references (such as `::back`) compare equal across recompositions even when
// captured locals change, so rememberUpdatedState's structural equality would drop updates.
@Composable
private fun <T> rememberReferentiallyUpdatedState(newValue: T): State<T> {
    val state = remember { mutableStateOf(newValue, referentialEqualityPolicy()) }
    state.value = newValue
    return state
}

private fun resolveStandardContentTransform(
    spec: WorkspacePageTransition?,
    layoutDirection: LayoutDirection,
): ContentTransform {
    if (spec == null) return EnterTransition.None togetherWith ExitTransition.None
    val rtlSign = if (layoutDirection == LayoutDirection.Rtl) -1 else 1
    val dirSign = if (spec.direction == WorkspacePageDirection.Push) 1 else -1
    val travelSign = dirSign * rtlSign
    val enterDuration = OkouMotion.Medium1 - WorkspacePageExitMillis
    return when (spec.motion) {
        WorkspacePageMotion.Standard ->
            (slideInHorizontally(
                animationSpec = tween(OkouMotion.Medium1, easing = OkouMotion.Standard),
            ) { fullWidth ->
                (fullWidth * SharedAxisTravelFraction * travelSign).roundToInt()
            } +
                fadeIn(
                    animationSpec =
                        tween(
                            durationMillis = enterDuration,
                            delayMillis = WorkspacePageExitMillis,
                            easing = OkouMotion.Enter,
                        ),
                )) togetherWith
                (slideOutHorizontally(
                    animationSpec = tween(WorkspacePageExitMillis, easing = OkouMotion.Standard),
                ) { fullWidth ->
                    (-fullWidth * SharedAxisExitTravelFraction * travelSign).roundToInt()
                } +
                    fadeOut(
                        animationSpec =
                            tween(
                                durationMillis = WorkspacePageExitMillis,
                                easing = OkouMotion.Exit,
                            ),
                    ))
        WorkspacePageMotion.FadeThrough ->
            fadeIn(
                animationSpec =
                    tween(
                        durationMillis = enterDuration,
                        delayMillis = WorkspacePageExitMillis,
                        easing = OkouMotion.Enter,
                    ),
            ) togetherWith
                fadeOut(
                    animationSpec =
                        tween(durationMillis = WorkspacePageExitMillis, easing = OkouMotion.Exit),
                )
        WorkspacePageMotion.ImageViewer ->
            if (spec.direction == WorkspacePageDirection.Push) {
                (scaleIn(
                    animationSpec = tween(OkouMotion.Short4, easing = OkouMotion.Standard),
                    initialScale = ImageViewerScale,
                ) +
                    fadeIn(
                        animationSpec = tween(OkouMotion.Short4, easing = OkouMotion.Standard),
                    )) togetherWith ExitTransition.None
            } else {
                EnterTransition.None togetherWith
                    (scaleOut(
                        animationSpec = tween(OkouMotion.Short4, easing = OkouMotion.Standard),
                        targetScale = ImageViewerScale,
                    ) +
                        fadeOut(
                            animationSpec = tween(OkouMotion.Short4, easing = OkouMotion.Standard),
                        ))
            }
    }
}

private fun <T : Any> resolvePredictivePopContentTransform(
    spec: WorkspacePageTransition?,
    swipeEdge: Int,
    layerState: OkouNavLayerState<T>,
    durationMillis: Int = OkouMotion.Medium1,
): ContentTransform {
    if (spec?.motion == WorkspacePageMotion.FadeThrough) {
        return EnterTransition.None togetherWith
            fadeOut(animationSpec = tween(durationMillis, easing = LinearEasing))
    }
    return EnterTransition.None togetherWith
        (scaleOut(
            animationSpec = tween(durationMillis, easing = OkouMotion.Standard),
            targetScale = PredictivePopScale,
        ) +
            slideOutHorizontally(
                animationSpec = tween(durationMillis, easing = OkouMotion.Standard),
            ) { fullWidth ->
                val activeEdge = if (layerState.dragging) layerState.swipeEdge else swipeEdge
                val sign =
                    when (activeEdge) {
                        NavigationEvent.EDGE_LEFT -> 1
                        NavigationEvent.EDGE_RIGHT -> -1
                        else -> if (layerState.layoutDirection == LayoutDirection.Rtl) -1 else 1
                    }
                (fullWidth * PredictivePopShiftFraction * sign).roundToInt()
            })
}

@Composable
internal fun <T : Any> OkouNavDisplay(
    backStack: List<T>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentKey: (T) -> Any = { it },
    onBack: (() -> Unit)? = null,
    backVisitKey: Any? = null,
    pauseOnDrag: Boolean = false,
    sceneStrategies: List<SceneStrategy<T>> = emptyList(),
    entryDecorators: List<NavEntryDecorator<T>> = emptyList(),
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable (T) -> Unit,
) {
    require(backStack.isNotEmpty()) { "OkouNavDisplay backStack cannot be empty" }

    val latestContent by rememberReferentiallyUpdatedState(content)
    val latestOnBack by rememberReferentiallyUpdatedState(onBack)
    val latestTransition by rememberReferentiallyUpdatedState(transition)

    val hostLifecycleOwner = LocalLifecycleOwner.current
    val hostInteractive =
        LocalDestinationInteractive.current && LocalOkouParentInteractive.current()
    val background = MaterialTheme.colorScheme.background
    val layoutDirection = LocalLayoutDirection.current
    val reducedMotion = rememberReducedMotion()
    val imeVisible = WindowInsets.isImeVisible

    val layerState = remember {
        OkouNavLayerState<T>(hostLifecycleOwner, background, layoutDirection)
    }
    val sceneDecoratorStrategies =
        remember(layerState) { listOf(OkouNavSceneDecoratorStrategy(layerState)) }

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
    val defaultSceneStrategies = remember { listOf(SinglePaneSceneStrategy<T>()) }
    val effectiveSceneStrategies =
        if (sceneStrategies.isEmpty()) defaultSceneStrategies else sceneStrategies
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
            sceneStrategies = effectiveSceneStrategies,
            sceneDecoratorStrategies = sceneDecoratorStrategies,
            onBack = { latestOnBack?.invoke() },
        )

    val currentScene = sceneState.currentScene
    val currentSceneKey = currentScene.rawSceneKey()
    val currentRoute = currentScene.routeKey()
    val previousScene = sceneState.previousScenes.lastOrNull()
    val previousSceneKey = previousScene?.rawSceneKey()

    layerState.currentSceneKey = currentSceneKey
    layerState.currentDelegate = (currentScene as? OkouDecoratedScene<T>)?.delegate ?: currentScene
    layerState.previousSceneKey = previousSceneKey
    layerState.previousDelegate =
        (previousScene as? OkouDecoratedScene<T>)?.delegate ?: previousScene
    layerState.hostLifecycleOwner = hostLifecycleOwner
    layerState.pauseOnDrag = pauseOnDrag
    layerState.background = background
    layerState.layoutDirection = layoutDirection
    currentRoute?.let { layerState.routesBySceneKey[currentSceneKey] = it }
    if (previousScene != null && previousSceneKey != null) {
        previousScene.routeKey()?.let { layerState.routesBySceneKey[previousSceneKey] = it }
    }

    val backEnabled =
        onBack != null &&
            previousSceneKey != null &&
            previousSceneKey != currentSceneKey &&
            rememberDestinationResumed()
    // Disabling a handler only affects new gestures. Replace its registration when either active
    // scene changes or the page loses RESUMED so an in-progress drag is retired cleanly.
    val backRegistration =
        remember(
            currentSceneKey.takeIf { backEnabled },
            previousSceneKey.takeIf { backEnabled },
            backVisitKey.takeIf { backEnabled },
        ) {
            Any()
        }
    val rawNavigationEventState =
        key(backRegistration) {
            rememberNavigationEventState(
                currentInfo = SceneInfo(currentScene),
                backInfo = sceneState.previousScenes.map(::SceneInfo),
            )
        }
    val idleNavigationEventState =
        rememberNavigationEventState(currentInfo = SceneInfo(currentScene))
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher
    val previousTransition =
        remember(rawNavigationEventState, dispatcher) {
            if (!backEnabled) null else dispatcher?.transitionState?.value
        }
    val allowPreviewDrag = backEnabled && enabled && !imeVisible && !reducedMotion
    layerState.allowPreviewDrag = allowPreviewDrag

    key(backRegistration) {
        NavigationBackHandler(
            state = rawNavigationEventState,
            isBackEnabled = backEnabled,
            onBackCancelled = { layerState.dragCommitted = false },
            onBackCompleted = {
                // NavigationEventHandler publishes Idle to Compose state before invoking us,
                // while the dispatcher still holds the release event for gestures that started
                // and completed between rendered frames.
                val releaseEvent =
                    if (layerState.allowPreviewDrag) {
                        dispatcher
                            ?.transitionState
                            ?.value
                            ?.takeUnless { it === previousTransition }
                            ?.workspaceBackEvent()
                    } else {
                        null
                    }
                if (releaseEvent != null && releaseEvent.progress > 0f) {
                    layerState.dragOriginSceneKey = layerState.currentSceneKey
                    layerState.dragTargetSceneKey = layerState.previousSceneKey
                    layerState.swipeEdge = releaseEvent.swipeEdge
                    layerState.dragReleaseProgress = releaseEvent.progress.coerceIn(0f, 1f)
                    layerState.hadDragProgress = true
                }
                if (layerState.allowPreviewDrag && layerState.hadDragProgress) {
                    layerState.dragCommitted = true
                }
                latestOnBack?.invoke()
            },
        )
    }

    val backEvent =
        if (allowPreviewDrag) rawNavigationEventState.transitionState.workspaceBackEvent() else null
    val animate = enabled && hostInteractive && !reducedMotion

    val tracker = remember { OkouNavTransitionTracker<T>() }
    val currentEntryKeys = sceneState.entries.map(NavEntry<T>::contentKey)
    if (tracker.lastSceneKey == null) {
        layerState.settledSceneKey = currentSceneKey
    } else if (currentEntryKeys != tracker.lastEntryKeys) {
        layerState.lastSceneChangeWasPop = isNavDisplayPop(tracker.lastEntryKeys, currentEntryKeys)
    }
    val sceneChanged = tracker.lastSceneKey != null && tracker.lastSceneKey != currentSceneKey
    if (sceneChanged) {
        layerState.settledSceneKey = null
    }
    val isPredictiveCommit =
        sceneChanged &&
            layerState.dragCommitted &&
            layerState.hadDragProgress &&
            layerState.dragOriginSceneKey == tracker.lastSceneKey &&
            layerState.dragTargetSceneKey == currentSceneKey
    val previousRoute = tracker.lastRoute
    val plannedTransition =
        if (
            sceneChanged &&
                animate &&
                !isPredictiveCommit &&
                previousRoute != null &&
                currentRoute != null
        ) {
            latestTransition(previousRoute, currentRoute)
        } else {
            null
        }
    val instantSceneChange =
        sceneChanged &&
            (!animate ||
                (!isPredictiveCommit &&
                    previousRoute != null &&
                    currentRoute != null &&
                    plannedTransition == null))
    val nonPopToSeekedTarget =
        sceneChanged &&
            animate &&
            !isPredictiveCommit &&
            layerState.dragSeekedSceneKey == currentSceneKey &&
            layerState.dragOriginSceneKey == tracker.lastSceneKey &&
            plannedTransition?.direction != WorkspacePageDirection.Pop
    val visitChangedDuringRewind =
        !sceneChanged &&
            tracker.lastBackVisitKey != backVisitKey &&
            backEvent == null &&
            layerState.hadDragProgress &&
            layerState.dragOriginSceneKey == currentSceneKey
    val dragInterruptedTransition =
        backEvent != null &&
            !tracker.wasDragging &&
            layerState.settledSceneKey != currentSceneKey &&
            layerState.dragOriginSceneKey != currentSceneKey
    val resetNavDisplay =
        instantSceneChange ||
            nonPopToSeekedTarget ||
            visitChangedDuringRewind ||
            dragInterruptedTransition
    val displayEpoch = if (resetNavDisplay) tracker.displayEpoch + 1 else tracker.displayEpoch
    var primedDisplayEpoch by remember { mutableIntStateOf(0) }
    val navDisplayPrimed = primedDisplayEpoch == displayEpoch

    if (resetNavDisplay) {
        layerState.settledSceneKey = currentSceneKey
        layerState.lastSceneChangeWasPop = false
        layerState.clearDragState()
    } else if (sceneChanged && !isPredictiveCommit) {
        layerState.clearDragState()
    }
    layerState.dragging = backEvent != null
    layerState.dragProgress = backEvent?.progress?.coerceIn(0f, 1f) ?: 0f
    if (backEvent != null) {
        layerState.dragCommitted = false
        layerState.dragOriginSceneKey = currentSceneKey
        layerState.dragTargetSceneKey = previousSceneKey
        layerState.swipeEdge = backEvent.swipeEdge
        if (layerState.dragProgress > 0f) {
            layerState.dragReleaseProgress = layerState.dragProgress
            layerState.hadDragProgress = true
        }
    }
    SideEffect {
        tracker.displayEpoch = displayEpoch
        tracker.lastSceneKey = currentSceneKey
        tracker.lastRoute = currentRoute
        tracker.lastEntryKeys = currentEntryKeys
        tracker.lastBackVisitKey = backVisitKey
        tracker.wasDragging = backEvent != null
    }

    val resolveTransition: AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform = {
        if (!animate || initialState.rawSceneKey() == targetState.rawSceneKey()) {
            EnterTransition.None togetherWith ExitTransition.None
        } else {
            val fromRoute = layerState.routeFor(initialState)
            val toRoute = layerState.routeFor(targetState)
            val spec =
                if (fromRoute != null && toRoute != null) {
                    latestTransition(fromRoute, toRoute)
                } else {
                    null
                }
            val commitFromDrag =
                layerState.dragCommitted &&
                    layerState.hadDragProgress &&
                    layerState.dragOriginSceneKey == initialState.rawSceneKey() &&
                    layerState.dragTargetSceneKey == targetState.rawSceneKey()
            val targetWasSeeked = layerState.dragSeekedSceneKey == targetState.rawSceneKey()
            // NavDisplay only places the target below the exiting scene when the target was
            // already seeked into zIndices or the back stack changed by strict prefix pop.
            if (commitFromDrag && (targetWasSeeked || layerState.lastSceneChangeWasPop)) {
                val durationMillis =
                    if (targetWasSeeked) {
                        OkouMotion.Medium1
                    } else {
                        (OkouMotion.Medium1 * (1f - layerState.dragReleaseProgress))
                            .roundToInt()
                            .coerceAtLeast(1)
                    }
                resolvePredictivePopContentTransform(
                    spec = spec,
                    swipeEdge = layerState.swipeEdge,
                    layerState = layerState,
                    durationMillis = durationMillis,
                )
            } else {
                resolveStandardContentTransform(spec, layerState.layoutDirection)
            }
        }
    }

    key(displayEpoch) {
        NavDisplay(
            sceneState = sceneState,
            navigationEventState =
                if (allowPreviewDrag && navDisplayPrimed) {
                    rawNavigationEventState
                } else {
                    idleNavigationEventState
                },
            modifier = modifier,
            contentAlignment = Alignment.Center,
            transitionSpec = resolveTransition,
            popTransitionSpec = resolveTransition,
            predictivePopTransitionSpec = { swipeEdge ->
                if (!animate || initialState.rawSceneKey() == targetState.rawSceneKey()) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    val fromRoute = layerState.routeFor(initialState)
                    val toRoute = layerState.routeFor(targetState)
                    val spec =
                        if (fromRoute != null && toRoute != null) {
                            latestTransition(fromRoute, toRoute)
                        } else {
                            null
                        }
                    resolvePredictivePopContentTransform(spec, swipeEdge, layerState)
                }
            },
        )
        // Wait until NavDisplay's own LaunchedEffect(transition) collects its initial settled
        // state before passing an active drag into a newly remounted NavDisplay.
        LaunchedEffect(displayEpoch) { primedDisplayEpoch = displayEpoch }
    }
}
