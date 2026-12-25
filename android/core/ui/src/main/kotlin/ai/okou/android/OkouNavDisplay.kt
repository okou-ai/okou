package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.state.rememberPageStateHolder
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.OverlayScene
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneDecoratorStrategy
import androidx.navigation3.scene.SceneDecoratorStrategyScope
import androidx.navigation3.scene.SceneInfo
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberSceneState
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.roundToInt
import kotlin.reflect.KClass
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private const val SlideOverUnderlayParallaxFraction = 0.25f
internal const val SlideOverScrimMaxAlpha = 0.12f
private val SlideOverEdgeShadowWidth = 16.dp
private const val SlideOverEdgeShadowMaxAlpha = 0.14f

/** The frames a new page gets to compose and draw, still off screen, before its slide starts. */
internal const val PageSettleFrames = 2

/**
 * Plays the transition to [target]. Composing a page can stall the main thread during its first
 * frames, so this places the page at its start, lets it compose and draw off screen for
 * [PageSettleFrames], and then hands off to Compose's standard wall-clock [animateTo].
 */
private suspend fun <S> SeekableTransitionState<S>.slideTo(target: S) {
    val scale = currentCoroutineContext()[MotionDurationScale]?.scaleFactor ?: 1f
    if (scale == 0f) return snapTo(target)
    seekTo(0f, target)
    repeat(PageSettleFrames) { withFrameNanos {} }
    animateTo(target)
}

/** One page over another, whole: every settled push and pop moves on this. */
private fun <T> pageSlide() = OkouMotion.page<T>()

enum class WorkspacePageMotion {
    /** The next page: it slides over the one it came from. */
    Standard,
    /**
     * A preview over the page that opened it, as an iOS sheet: it rises from the bottom, leaves the
     * same way and can be pulled down ([OkouPagePull]). A system back swipe still moves sideways.
     */
    Preview,
}

enum class WorkspacePageDirection(val sign: Float) {
    Push(1f),
    Pop(-1f),
}

data class WorkspacePageTransition(
    val direction: WorkspacePageDirection,
    val motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
)

fun NavigationEventTransitionState.workspaceBackEvent(): NavigationEvent? =
    (this as? NavigationEventTransitionState.InProgress)
        ?.takeIf { it.direction == NavigationEventTransitionState.TRANSITIONING_BACK }
        ?.latestEvent

const val OkouNavRouteMetadataKey = "ai.okou.android.OkouNavRoute"

inline fun <reified T : Any> NavEntry<T>.okouNavRoute(): T? =
    metadata[OkouNavRouteMetadataKey] as? T

@Immutable private data class OkouSceneKey(val sceneClass: KClass<*>, val key: Any)

internal val LocalOkouSceneLifecycleOwner = compositionLocalOf<LifecycleOwner?> { null }
private val LocalOkouParentInteractive = compositionLocalOf<() -> Boolean> { { true } }
private val LocalOkouSceneContentSuppressed = compositionLocalOf { false }
private val LocalOkouNavTransition = compositionLocalOf<Transition<EnterExitState>?> { null }

private fun <T : Any> Scene<T>.rawSceneKey(): OkouSceneKey =
    if (this is OkouDecoratedScene<T>) sceneKey else OkouSceneKey(this::class, key)

private fun <T : Any> Scene<T>.routeKey(backStack: List<T>): T? {
    val route = entries.lastOrNull()?.metadata?.get(OkouNavRouteMetadataKey) ?: return null
    return backStack.lastOrNull { it == route }
}

private class OkouNavLayerState<T : Any>(
    initialHostLifecycleOwner: LifecycleOwner,
    initialBackground: Color,
    initialLayoutDirection: LayoutDirection,
    initialAnimate: Boolean,
) {
    var currentSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var currentSceneEntryContentKeys by mutableStateOf<Set<Any>>(emptySet())
    var currentDelegate by mutableStateOf<Scene<T>?>(null, referentialEqualityPolicy())
    var previousSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var previousDelegate by mutableStateOf<Scene<T>?>(null, referentialEqualityPolicy())
    var lastSceneKey: OkouSceneKey? = null
    var settledSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var previewSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var previewTargetSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var previewCommitted by mutableStateOf(false)
    var previewCancelled by mutableStateOf(false)
    var previewDurationMillis by mutableIntStateOf(OkouMotion.pageMillis)
    var slideOverTopSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var slideOverUnderlaySceneKey by mutableStateOf<OkouSceneKey?>(null)
    var slideOverLeadingRightEdge by mutableStateOf(false)
    /** The slide-over is a preview rising from the bottom, which has no side edge to shade. */
    var slideOverRises by mutableStateOf(false)
    var transitionFromSceneKey by mutableStateOf<OkouSceneKey?>(null)
    var activeTransitionToKey: OkouSceneKey? = null
    var activeTransitionSpec: WorkspacePageTransition? = null
    var animateCurrentTransition by mutableStateOf(true)
    var lastEntryContentKeys: List<Any> = emptyList()
    var canSeekGesture: Boolean = true
    var interruptedGesture = false
    var hostLifecycleOwner by mutableStateOf(initialHostLifecycleOwner)
    var dragging by mutableStateOf(false)
    var dragProgress by mutableFloatStateOf(0f)
    var swipeEdge by mutableIntStateOf(NavigationEvent.EDGE_NONE)
    /** The interactive pop follows a finger pulling the page down, not a swipe from an edge. */
    var pulledDown by mutableStateOf(false)
    var pauseOnDrag by mutableStateOf(false)
    var animate by mutableStateOf(initialAnimate)
    var background by mutableStateOf(initialBackground)
    var layoutDirection by mutableStateOf(initialLayoutDirection)
    val routesBySceneKey = mutableMapOf<OkouSceneKey, T>()
    private val sceneZIndices = mutableMapOf<OkouSceneKey, Float>()

    fun liveDelegate(sceneKey: OkouSceneKey): Scene<T>? =
        when (sceneKey) {
            currentSceneKey -> currentDelegate
            previousSceneKey -> previousDelegate
            else -> null
        }

    fun zIndexFor(sceneKey: OkouSceneKey): Float = sceneZIndices.getOrPut(sceneKey) { 0f }

    fun recordSceneTransition(
        fromKey: OkouSceneKey?,
        toKey: OkouSceneKey,
        below: Boolean,
    ) {
        if (fromKey == null) {
            sceneZIndices.clear()
            sceneZIndices[toKey] = 0f
            return
        }
        val fromZ = zIndexFor(fromKey)
        val existing = sceneZIndices[toKey]
        val others = sceneZIndices.filterKeys { it != toKey }.values
        val satisfied =
            existing != null &&
                if (below) {
                    existing < fromZ && others.all { existing < it }
                } else {
                    existing > fromZ && others.all { existing > it }
                }
        if (satisfied) return
        val toZ =
            if (below) {
                (sceneZIndices.values.minOrNull() ?: fromZ) - 1f
            } else {
                (sceneZIndices.values.maxOrNull() ?: fromZ) + 1f
            }
        sceneZIndices[toKey] = toZ
    }

    fun retainSettledScene(settledKey: OkouSceneKey) {
        val settledZ = zIndexFor(settledKey)
        sceneZIndices.clear()
        sceneZIndices[settledKey] = settledZ
    }

    fun cancelBackGesture() {
        interruptedGesture = false
        previewCommitted = false
        previewCancelled = true
    }

    fun clearPreviewState() {
        previewSceneKey = null
        previewTargetSceneKey = null
        previewCommitted = false
        previewCancelled = false
        previewDurationMillis = OkouMotion.pageMillis
    }

    fun predictiveSlideSign(): Int =
        when (swipeEdge) {
            NavigationEvent.EDGE_LEFT -> 1
            NavigationEvent.EDGE_RIGHT -> -1
            else -> if (layoutDirection == LayoutDirection.Rtl) -1 else 1
        }
}

private fun Modifier.predictiveSlideOffset(
    progress: State<Float>?,
    layerState: OkouNavLayerState<*>,
): Modifier = this then PredictiveSlideOffsetElement(progress, layerState)

private data class PredictiveSlideOffsetElement(
    private val progress: State<Float>?,
    private val layerState: OkouNavLayerState<*>,
) : ModifierNodeElement<PredictiveSlideOffsetNode>() {
    override fun create(): PredictiveSlideOffsetNode =
        PredictiveSlideOffsetNode(progress, layerState)

    override fun update(node: PredictiveSlideOffsetNode) {
        node.update(progress, layerState)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "predictiveSlideOffset"
        properties["progress"] = progress
    }
}

private class PredictiveSlideOffsetNode(
    private var progress: State<Float>?,
    private var layerState: OkouNavLayerState<*>,
) : Modifier.Node(), LayoutModifierNode {
    override val shouldAutoInvalidate: Boolean = false

    fun update(progress: State<Float>?, layerState: OkouNavLayerState<*>) {
        if (this.progress === progress && this.layerState === layerState) return
        val wasActive = this.progress != null
        val isActive = progress != null
        this.progress = progress
        this.layerState = layerState
        if (wasActive || isActive) {
            invalidatePlacement()
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            val away = progress?.value ?: 0f
            if (layerState.pulledDown) {
                placeable.place(x = 0, y = (away * placeable.height).roundToInt())
            } else {
                val offsetX =
                    (away * placeable.width * layerState.predictiveSlideSign()).roundToInt()
                placeable.place(x = offsetX, y = 0)
            }
        }
    }
}

private class SlideOverEdgeShadowBrushes(val widthPx: Float, val right: Brush, val left: Brush)

private fun CacheDrawScope.slideOverEdgeShadowBrushes(): SlideOverEdgeShadowBrushes? {
    val widthPx = SlideOverEdgeShadowWidth.toPx()
    if (widthPx <= 0f) return null
    return SlideOverEdgeShadowBrushes(
        widthPx = widthPx,
        right =
            Brush.horizontalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startX = 0f,
                endX = widthPx,
            ),
        left =
            Brush.horizontalGradient(
                colors = listOf(Color.Transparent, Color.Black),
                startX = 0f,
                endX = widthPx,
            ),
    )
}

private fun DrawScope.drawSlideOverEdgeShadow(
    brushes: SlideOverEdgeShadowBrushes?,
    leadingRightEdge: Boolean,
    alpha: Float,
) {
    if (brushes == null || alpha <= 0f) return
    val brush = if (leadingRightEdge) brushes.right else brushes.left
    val left = if (leadingRightEdge) size.width else -brushes.widthPx
    translate(left = left) {
        drawRect(brush = brush, size = Size(brushes.widthPx, size.height), alpha = alpha)
    }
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
        val navTransition = checkNotNull(LocalOkouNavTransition.current)
        val isCurrent = sceneKey == layerState.currentSceneKey
        val isPrevious = !isCurrent && sceneKey == layerState.previousSceneKey
        val previewActive =
            layerState.dragging || layerState.previewSceneKey == layerState.currentSceneKey
        val isUnderlay = isPrevious && previewActive
        // SeekableTransitionState.snapTo(currentScene) invokes onTransitionEnd() before the
        // following composition updates the child transition target from PostExit back to Visible,
        // leaving navTransition at PostExit -> Visible while settled on currentScene.
        val snappedBackToSettled =
            navTransition.currentState == EnterExitState.PostExit &&
                layerState.settledSceneKey == sceneKey
        val transitionSettled =
            navTransition.currentState == EnterExitState.Visible || snappedBackToSettled
        if (
            isCurrent &&
                !layerState.dragging &&
                navTransition.targetState == EnterExitState.Visible &&
                transitionSettled
        ) {
            SideEffect {
                layerState.settledSceneKey = sceneKey
                layerState.retainSettledScene(sceneKey)
                layerState.clearPreviewState()
                layerState.slideOverTopSceneKey = null
                layerState.slideOverUnderlaySceneKey = null
                layerState.transitionFromSceneKey = null
                layerState.activeTransitionToKey = null
                layerState.activeTransitionSpec = null
                layerState.routesBySceneKey.keys.retainAll(
                    setOfNotNull(layerState.currentSceneKey, layerState.previousSceneKey),
                )
            }
        }
        val isSupersededExiting =
            !isCurrent &&
                !isUnderlay &&
                (!layerState.animateCurrentTransition ||
                    (sceneKey != layerState.transitionFromSceneKey &&
                        !(previewActive && sceneKey == layerState.previewTargetSceneKey)))
        val isExiting = !isCurrent && !isUnderlay && !isSupersededExiting
        // Drive predictive slide-over, underlay parallax, and scrim as eager transition animations
        // with edge-invariant targets so seeking never hits DeferredAnimation delay
        // desynchronization on edge changes or repeat drags after cancel. Gate on
        // targetState == PostExit so a post-snapTo PostExit -> Visible child transition never
        // seeds animateFloat at 1f before NavDisplay's seekTo/animateTo flips it to
        // Visible -> PostExit.
        val predictiveTop =
            layerState.animate &&
                layerState.previewSceneKey == sceneKey &&
                navTransition.targetState == EnterExitState.PostExit
        val predictiveUnderlay = layerState.animate && layerState.previewTargetSceneKey == sceneKey
        val standardSlideTop =
            !predictiveTop &&
                !predictiveUnderlay &&
                layerState.animate &&
                layerState.slideOverTopSceneKey == sceneKey
        val standardSlideUnderlay =
            !predictiveTop &&
                !predictiveUnderlay &&
                layerState.animate &&
                layerState.slideOverUnderlaySceneKey == sceneKey

        val predictiveTopProgress: State<Float>? =
            if (predictiveTop) {
                val durationMillis = layerState.previewDurationMillis
                navTransition.animateFloat(
                    transitionSpec = { tween(durationMillis, easing = LinearEasing) },
                    label = "predictiveBackTopProgress",
                ) { state ->
                    if (state == EnterExitState.PostExit) 1f else 0f
                }
            } else {
                null
            }
        val predictiveUnderlayAway: State<Float>? =
            if (predictiveUnderlay) {
                val durationMillis = layerState.previewDurationMillis
                navTransition.animateFloat(
                    transitionSpec = { tween(durationMillis, easing = LinearEasing) },
                    label = "predictiveBackUnderlayAway",
                ) { state ->
                    if (state == EnterExitState.PreEnter) 1f else 0f
                }
            } else {
                null
            }
        val standardSlideAway: State<Float>? =
            if (standardSlideTop || standardSlideUnderlay) {
                navTransition.animateFloat(
                    transitionSpec = { pageSlide() },
                    label = "standardSlideOverAway",
                ) { state ->
                    if (state == EnterExitState.Visible) 0f else 1f
                }
            } else {
                null
            }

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

        // Keep the slide LayoutModifierNode permanently attached as the outer coordinator so
        // clearing predictiveTopProgress places the wrapped coordinator back at (0, 0) instead of
        // detaching the outer coordinator and leaving RectManager's outerToInnerOffset stale.
        val motionEffectModifier =
            if (predictiveUnderlayAway != null && !layerState.pulledDown) {
                Modifier.graphicsLayer {
                    val sign = layerState.predictiveSlideSign()
                    translationX =
                        -(size.width *
                                SlideOverUnderlayParallaxFraction *
                                sign *
                                predictiveUnderlayAway.value)
                            .roundToInt()
                            .toFloat()
                }
            } else {
                Modifier
            }

        val layerModifier =
            when {
                // AnimatedContent retains older exiting scenes until the active transition settles;
                // suppress superseded scenes so a stale underlay or interrupted predictive top
                // never paints over the newly entering destination.
                isSupersededExiting -> Modifier.drawWithContent {}
                predictiveTopProgress != null ->
                    Modifier.drawWithCache {
                        val edgeShadow = slideOverEdgeShadowBrushes()
                        onDrawBehind {
                            if (!layerState.dragging || layerState.dragProgress > 0f) {
                                drawRect(layerState.background)
                                val progress = predictiveTopProgress.value
                                if (progress > 0f && progress < 1f && !layerState.pulledDown) {
                                    drawSlideOverEdgeShadow(
                                        brushes = edgeShadow,
                                        leadingRightEdge = layerState.predictiveSlideSign() < 0,
                                        alpha = SlideOverEdgeShadowMaxAlpha * (1f - progress),
                                    )
                                }
                            }
                        }
                    }
                predictiveUnderlayAway != null ->
                    Modifier.drawWithContent {
                        if (!layerState.dragging || layerState.dragProgress > 0f) {
                            drawContent()
                            val scrimAlpha = SlideOverScrimMaxAlpha * predictiveUnderlayAway.value
                            if (scrimAlpha > 0f) {
                                drawRect(Color.Black.copy(alpha = scrimAlpha))
                            }
                        }
                    }
                standardSlideTop && standardSlideAway != null ->
                    Modifier.drawWithCache {
                        val edgeShadow = slideOverEdgeShadowBrushes()
                        onDrawBehind {
                            drawRect(layerState.background)
                            val away = standardSlideAway.value
                            if (away > 0.001f && away < 0.999f && !layerState.slideOverRises) {
                                drawSlideOverEdgeShadow(
                                    brushes = edgeShadow,
                                    leadingRightEdge = layerState.slideOverLeadingRightEdge,
                                    alpha = SlideOverEdgeShadowMaxAlpha * (1f - away),
                                )
                            }
                        }
                    }
                standardSlideUnderlay && standardSlideAway != null ->
                    Modifier.drawWithContent {
                        drawContent()
                        val scrimAlpha = SlideOverScrimMaxAlpha * standardSlideAway.value
                        if (scrimAlpha > 0f) {
                            drawRect(Color.Black.copy(alpha = scrimAlpha))
                        }
                    }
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
        LiveTransitionLayer(
            active = isCurrent,
            maxLifecycle = maxLifecycle,
            modifier =
                Modifier.predictiveSlideOffset(predictiveTopProgress, layerState)
                    .then(motionEffectModifier)
                    .then(layerModifier)
                    .fillMaxSize(),
            contentAlignment = Alignment.Center,
            parentLifecycleOwner = layerState.hostLifecycleOwner,
        ) {
            val sceneLifecycleOwner = LocalLifecycleOwner.current
            CompositionLocalProvider(
                LocalOkouSceneLifecycleOwner provides sceneLifecycleOwner,
                LocalOkouParentInteractive provides sceneInteractiveCheck,
                LocalOkouSceneContentSuppressed provides isSupersededExiting,
                content = renderedDelegate.content,
            )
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

private fun isStrictPrefix(shorter: List<Any>, longer: List<Any>): Boolean =
    shorter.isNotEmpty() &&
        shorter.size < longer.size &&
        shorter.indices.all { index -> shorter[index] == longer[index] }

fun resolveStackDirection(
    oldKeys: List<Any>,
    newKeys: List<Any>,
): WorkspacePageDirection? =
    when {
        isStrictPrefix(newKeys, oldKeys) -> WorkspacePageDirection.Pop
        isStrictPrefix(oldKeys, newKeys) -> WorkspacePageDirection.Push
        else -> null
    }

private fun resolveStandardContentTransform(
    spec: WorkspacePageTransition?,
    layoutDirection: LayoutDirection,
    targetContentZIndex: Float,
): ContentTransform {
    if (spec == null) {
        return ContentTransform(
            targetContentEnter = EnterTransition.None,
            initialContentExit = ExitTransition.None,
            targetContentZIndex = targetContentZIndex,
        )
    }
    val rtlSign = if (layoutDirection == LayoutDirection.Rtl) -1 else 1
    val transform =
        when (spec.motion) {
            WorkspacePageMotion.Standard ->
                if (spec.direction == WorkspacePageDirection.Push) {
                    slideInHorizontally(
                        animationSpec = pageSlide(),
                    ) { fullWidth ->
                        fullWidth * rtlSign
                    } togetherWith
                        slideOutHorizontally(
                            animationSpec = pageSlide(),
                        ) { fullWidth ->
                            -(fullWidth * SlideOverUnderlayParallaxFraction).roundToInt() * rtlSign
                        }
                } else {
                    slideInHorizontally(
                        animationSpec = pageSlide(),
                    ) { fullWidth ->
                        -(fullWidth * SlideOverUnderlayParallaxFraction).roundToInt() * rtlSign
                    } togetherWith
                        slideOutHorizontally(
                            animationSpec = pageSlide(),
                        ) { fullWidth ->
                            fullWidth * rtlSign
                        }
                }
            WorkspacePageMotion.Preview -> {
                val slide = pageSlide<IntOffset>()
                if (spec.direction == WorkspacePageDirection.Push) {
                    slideInVertically(slide) { fullHeight -> fullHeight } togetherWith
                        ExitTransition.None
                } else {
                    EnterTransition.None togetherWith
                        slideOutVertically(slide) { fullHeight -> fullHeight }
                }
            }
        }
    return ContentTransform(
        targetContentEnter = transform.targetContentEnter,
        initialContentExit = transform.initialContentExit,
        targetContentZIndex = targetContentZIndex,
        sizeTransform = transform.sizeTransform,
    )
}

/**
 * Shows the last page of [backStack] and animates between pages, following a system back swipe or a
 * preview's pull down ([OkouPagePull]) while the finger is on the screen.
 *
 * Every page keeps its saveable state, such as a list's scroll position, while it is on
 * [backStack], so Back returns to the page as it was left; a popped page loses it. A host that
 * keeps a page longer wraps it in its own `SaveableStateHolder`. [entryDecorators] run inside that.
 */
@Composable
fun <T : Any> OkouNavDisplay(
    backStack: List<T>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentKey: (T) -> Any = { it },
    onBack: (() -> Unit)? = null,
    backVisitKey: Any? = null,
    pauseOnDrag: Boolean = false,
    sceneStrategies: List<SceneStrategy<T>> = emptyList(),
    entryDecorators: List<NavEntryDecorator<T>> = emptyList(),
    transition:
        (from: T, to: T, stackDirection: WorkspacePageDirection?) -> WorkspacePageTransition? =
        { _, _, stackDirection ->
            stackDirection?.let(::WorkspacePageTransition)
        },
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
    val animate = enabled && hostInteractive && !reducedMotion
    val imeVisible = WindowInsets.isImeVisible

    val layerState = remember {
        OkouNavLayerState<T>(hostLifecycleOwner, background, layoutDirection, animate)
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
    val pageStateDecorator =
        rememberSaveableStateHolderNavEntryDecorator<T>(rememberPageStateHolder())
    val effectiveDecorators =
        remember(entryDecorators, pageStateDecorator, sceneLifecycleDecorator) {
            listOf(pageStateDecorator, sceneLifecycleDecorator) + entryDecorators
        }
    val defaultSceneStrategies = remember { listOf(SinglePaneSceneStrategy<T>()) }
    val effectiveSceneStrategies =
        if (sceneStrategies.isEmpty()) defaultSceneStrategies else sceneStrategies
    val entries =
        rememberDecoratedNavEntries(
            backStack = backStack,
            entryDecorators = effectiveDecorators,
        ) { route ->
            val entryContentKey = contentKey(route)
            NavEntry(
                key = route,
                contentKey = entryContentKey,
                metadata = mapOf(OkouNavRouteMetadataKey to route),
            ) { entryRoute ->
                // Suppress superseded and snap-exiting scenes inside NavEntry (inside
                // SceneSetupNavEntryDecorator's movableContentOf) so shared SaveableStateHolder
                // keys dispose synchronously before the replacement scene mounts, while keeping
                // entries moving into currentScene (e.g. compact <-> wide resize) intact.
                if (
                    !LocalOkouSceneContentSuppressed.current ||
                        entryContentKey in layerState.currentSceneEntryContentKeys
                ) {
                    latestContent(entryRoute)
                }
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
    val currentRoute = currentScene.routeKey(backStack)
    val previousScene = sceneState.previousScenes.lastOrNull()
    val previousSceneKey = previousScene?.rawSceneKey()
    val previousRoute = previousScene?.routeKey(backStack)

    fun transitionSpec(
        from: T?,
        to: T?,
        stackDirection: WorkspacePageDirection?,
    ): WorkspacePageTransition? =
        if (from != null && to != null) latestTransition(from, to, stackDirection) else null

    val currentEntryContentKeys = entries.map(NavEntry<T>::contentKey)
    val previousSceneKeyBeforeChange = layerState.lastSceneKey
    if (previousSceneKeyBeforeChange == null) {
        layerState.settledSceneKey = currentSceneKey
        layerState.recordSceneTransition(fromKey = null, toKey = currentSceneKey, below = false)
    } else if (previousSceneKeyBeforeChange != currentSceneKey) {
        layerState.settledSceneKey = null
        layerState.transitionFromSceneKey = previousSceneKeyBeforeChange
        layerState.activeTransitionToKey = currentSceneKey
        val committingPreview =
            layerState.previewCommitted &&
                layerState.previewSceneKey == previousSceneKeyBeforeChange &&
                layerState.previewTargetSceneKey == currentSceneKey
        if (committingPreview) {
            layerState.activeTransitionSpec = null
            layerState.animateCurrentTransition = animate
            layerState.recordSceneTransition(
                fromKey = previousSceneKeyBeforeChange,
                toKey = currentSceneKey,
                below = true,
            )
            layerState.slideOverTopSceneKey = null
            layerState.slideOverUnderlaySceneKey = null
        } else {
            layerState.clearPreviewState()
            val stackDirection =
                resolveStackDirection(layerState.lastEntryContentKeys, currentEntryContentKeys)
            val resolvedSpec =
                if (animate) {
                    transitionSpec(
                        layerState.routesBySceneKey[previousSceneKeyBeforeChange],
                        currentRoute,
                        stackDirection,
                    )
                } else {
                    null
                }
            layerState.activeTransitionSpec = resolvedSpec
            layerState.animateCurrentTransition = animate && resolvedSpec != null
            val pop = resolvedSpec?.direction == WorkspacePageDirection.Pop
            layerState.recordSceneTransition(
                fromKey = previousSceneKeyBeforeChange,
                toKey = currentSceneKey,
                below = pop,
            )
            if (resolvedSpec != null) {
                layerState.slideOverRises = resolvedSpec.motion == WorkspacePageMotion.Preview
                val rtl = layoutDirection == LayoutDirection.Rtl
                if (!pop) {
                    layerState.slideOverTopSceneKey = currentSceneKey
                    layerState.slideOverUnderlaySceneKey = previousSceneKeyBeforeChange
                } else {
                    layerState.slideOverTopSceneKey = previousSceneKeyBeforeChange
                    layerState.slideOverUnderlaySceneKey = currentSceneKey
                }
                layerState.slideOverLeadingRightEdge = rtl
            } else {
                layerState.slideOverTopSceneKey = null
                layerState.slideOverUnderlaySceneKey = null
            }
        }
    }
    layerState.lastEntryContentKeys = currentEntryContentKeys
    layerState.lastSceneKey = currentSceneKey
    layerState.currentSceneKey = currentSceneKey
    val currentSceneContentKeys =
        currentScene.entries.mapTo(HashSet(currentScene.entries.size)) { it.contentKey }
    if (layerState.currentSceneEntryContentKeys != currentSceneContentKeys) {
        layerState.currentSceneEntryContentKeys = currentSceneContentKeys
    }
    layerState.currentDelegate = (currentScene as? OkouDecoratedScene<T>)?.delegate ?: currentScene
    layerState.previousSceneKey = previousSceneKey
    layerState.previousDelegate =
        (previousScene as? OkouDecoratedScene<T>)?.delegate ?: previousScene
    layerState.hostLifecycleOwner = hostLifecycleOwner
    layerState.pauseOnDrag = pauseOnDrag
    layerState.animate = animate
    if (!animate) {
        layerState.clearPreviewState()
        layerState.slideOverTopSceneKey = null
        layerState.slideOverUnderlaySceneKey = null
        layerState.activeTransitionSpec = null
        layerState.animateCurrentTransition = false
    }
    layerState.background = background
    layerState.layoutDirection = layoutDirection
    currentRoute?.let { layerState.routesBySceneKey[currentSceneKey] = it }
    if (previousSceneKey != null && previousRoute != null) {
        layerState.routesBySceneKey[previousSceneKey] = previousRoute
    }

    // Register a returning page's handlers parent first, then child. Keep that order across
    // an app pause so resuming the parent does not give it priority over a mounted child.
    val activeBackTarget =
        hostInteractive &&
            onBack != null &&
            previousSceneKey != null &&
            previousSceneKey != currentSceneKey
    val backEnabled = activeBackTarget && rememberDestinationResumed()
    val backRegistration =
        remember(
            currentSceneKey.takeIf { activeBackTarget },
            previousSceneKey.takeIf { activeBackTarget },
            backVisitKey.takeIf { activeBackTarget },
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
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher
    val previousTransition =
        remember(rawNavigationEventState, dispatcher, backEnabled) {
            if (!backEnabled) null else dispatcher?.transitionState?.value
        }

    val allowPreviewDrag = backEnabled && animate && !imeVisible
    val pageIsPreview =
        backEnabled &&
            transitionSpec(currentRoute, previousRoute, WorkspacePageDirection.Pop)?.motion ==
                WorkspacePageMotion.Preview
    val outerPull = LocalOkouPagePull.current
    val pagePull = remember(outerPull) { NavPagePull(outerPull) }
    pagePull.onRelease = { dismiss ->
        // The pop carries on from the pulled position only if that was drawn at least once.
        val drawn =
            layerState.previewSceneKey == layerState.currentSceneKey &&
                layerState.previewTargetSceneKey == layerState.previousSceneKey
        layerState.previewCommitted = dismiss && drawn
        layerState.previewCancelled = !dismiss
        if (dismiss) latestOnBack?.invoke()
    }
    val canPull =
        !imeVisible &&
            pageIsPreview &&
            rawNavigationEventState.transitionState.workspaceBackEvent() == null &&
            layerState.settledSceneKey == currentSceneKey
    SideEffect { pagePull.allow(canPull) }
    val rawBackEvent = rawNavigationEventState.transitionState.workspaceBackEvent()
    if (rawBackEvent == null) {
        layerState.interruptedGesture = false
        layerState.canSeekGesture =
            allowPreviewDrag && layerState.settledSceneKey == currentSceneKey
    } else if (!backEnabled) {
        // AndroidX still delivers this gesture's release to its original handler. Discard it
        // even if we resume first, without re-registering ahead of a mounted child.
        layerState.interruptedGesture = true
        layerState.canSeekGesture = false
    }
    val seekPreview = allowPreviewDrag && layerState.canSeekGesture
    // 3-button Back (and non-edge programmatic Back) reports EDGE_NONE, including with non-zero
    // progress when held on Android 16+. Only physical edge swipes drive predictive drag; edge-free
    // Back always runs standard slide-over Pop on release.
    val seekBackEvent = rawBackEvent?.takeIf { it.swipeEdge != NavigationEvent.EDGE_NONE }
    val backEvent = if (seekPreview) seekBackEvent else null

    key(backRegistration) {
        NavigationBackHandler(
            state = rawNavigationEventState,
            isBackEnabled = backEnabled,
            onBackCancelled = layerState::cancelBackGesture,
            onBackCompleted = {
                if (layerState.interruptedGesture)
                    return@NavigationBackHandler layerState.cancelBackGesture()

                // NavigationEventHandler publishes Idle to Compose state before invoking us,
                // while the dispatcher still holds the release event for short gestures that
                // started and completed between rendered frames.
                val releaseEvent =
                    if (layerState.canSeekGesture) {
                        dispatcher
                            ?.transitionState
                            ?.value
                            ?.takeUnless { it === previousTransition }
                            ?.workspaceBackEvent()
                    } else {
                        null
                    }
                val alreadySeeking =
                    !layerState.previewCancelled &&
                        layerState.previewSceneKey == layerState.currentSceneKey
                val validEdgeRelease =
                    releaseEvent != null &&
                        releaseEvent.progress > 0f &&
                        releaseEvent.swipeEdge != NavigationEvent.EDGE_NONE
                if (validEdgeRelease) {
                    layerState.previewCancelled = false
                    layerState.previewTargetSceneKey = layerState.previousSceneKey
                    layerState.pulledDown = false
                    layerState.swipeEdge = releaseEvent.swipeEdge
                    if (!alreadySeeking) {
                        layerState.previewSceneKey = layerState.currentSceneKey
                        val releaseProgress = releaseEvent.progress.coerceIn(0f, 1f)
                        layerState.previewDurationMillis =
                            (OkouMotion.pageMillis * (1f - releaseProgress))
                                .roundToInt()
                                .coerceAtLeast(1)
                    }
                }
                layerState.previewCommitted =
                    (alreadySeeking || validEdgeRelease) &&
                        layerState.previewSceneKey == layerState.currentSceneKey &&
                        layerState.previewTargetSceneKey == layerState.previousSceneKey
                latestOnBack?.invoke()
            },
        )
    }

    // One progress drives the interactive pop, whichever gesture moves it.
    val seekProgress =
        backEvent?.progress?.coerceIn(0f, 1f) ?: pagePull.progress.takeIf { animate && canPull }
    layerState.dragging = seekProgress != null
    layerState.dragProgress = seekProgress ?: 0f
    if (seekProgress != null) {
        if (previousSceneKey != null) {
            layerState.recordSceneTransition(
                fromKey = currentSceneKey,
                toKey = previousSceneKey,
                below = true,
            )
        }
        layerState.previewCommitted = false
        layerState.previewCancelled = false
        layerState.previewSceneKey = currentSceneKey
        layerState.previewTargetSceneKey = previousSceneKey
        layerState.previewDurationMillis = OkouMotion.pageMillis
        layerState.slideOverTopSceneKey = null
        layerState.slideOverUnderlaySceneKey = null
        layerState.pulledDown = backEvent == null
        if (backEvent != null) layerState.swipeEdge = backEvent.swipeEdge
    }

    val transitionState = remember { SeekableTransitionState(currentScene) }
    val sceneTransition = rememberTransition(transitionState, label = "OkouNavDisplay")
    if (seekProgress != null && previousScene != null) {
        LaunchedEffect(previousScene.rawSceneKey(), seekProgress) {
            transitionState.seekTo(seekProgress, previousScene)
        }
    } else {
        LaunchedEffect(currentSceneKey, animate, layerState.animateCurrentTransition) {
            if (!animate) {
                if (
                    transitionState.currentState != currentScene ||
                        transitionState.targetState != currentScene
                ) {
                    transitionState.snapTo(currentScene)
                }
            } else if (transitionState.currentState != currentScene) {
                if (layerState.animateCurrentTransition) {
                    if (transitionState.currentState == transitionState.targetState) {
                        transitionState.slideTo(currentScene)
                    } else {
                        transitionState.animateTo(currentScene)
                    }
                } else {
                    transitionState.snapTo(currentScene)
                }
            } else if (transitionState.targetState != currentScene) {
                // Rewind smoothly for both cancelled predictive drags and mid-flight reversals
                // back to the current scene (e.g. A -> B interrupted back to A); snap directly
                // when an animated transition is not active.
                if (!layerState.animateCurrentTransition && !layerState.previewCancelled) {
                    transitionState.snapTo(currentScene)
                } else {
                    val previousTarget = transitionState.targetState
                    val startFraction = transitionState.fraction
                    if (startFraction > 0f) {
                        val durationMillis =
                            (OkouMotion.pageMillis * startFraction).roundToInt().coerceAtLeast(1)
                        coroutineScope {
                            val fraction = Animatable(startFraction)
                            val rewind = launch {
                                snapshotFlow { fraction.value }
                                    .collectLatest { value ->
                                        transitionState.seekTo(value, previousTarget)
                                    }
                            }
                            fraction.animateTo(
                                targetValue = 0f,
                                animationSpec =
                                    tween(durationMillis, easing = OkouMotion.pageEasing),
                            )
                            rewind.cancelAndJoin()
                        }
                    }
                    transitionState.snapTo(currentScene)
                }
            }
        }
    }

    val resolveTransition: AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform = {
        val initialKey = initialState.rawSceneKey()
        val targetKey = targetState.rawSceneKey()
        val targetZ = layerState.zIndexFor(targetKey)
        if (!animate || initialKey == targetKey) {
            ContentTransform(
                targetContentEnter = EnterTransition.None,
                initialContentExit = ExitTransition.None,
                targetContentZIndex = targetZ,
            )
        } else {
            val predictiveTransition =
                layerState.previewSceneKey == initialKey &&
                    layerState.previewTargetSceneKey == targetKey &&
                    (layerState.dragging ||
                        layerState.previewCommitted ||
                        layerState.previewCancelled)
            if (predictiveTransition) {
                ContentTransform(
                    targetContentEnter = EnterTransition.None,
                    initialContentExit = ExitTransition.None,
                    targetContentZIndex = targetZ,
                )
            } else {
                val spec =
                    if (targetKey == layerState.activeTransitionToKey) {
                        layerState.activeTransitionSpec
                    } else {
                        null
                    }
                resolveStandardContentTransform(
                    spec = spec,
                    layoutDirection = layerState.layoutDirection,
                    targetContentZIndex = targetZ,
                )
            }
        }
    }

    Box(modifier = modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        sceneTransition.AnimatedContent(
            modifier = Modifier.fillMaxSize(),
            transitionSpec = resolveTransition,
            contentAlignment = Alignment.Center,
            contentKey = { it.rawSceneKey() },
        ) { targetScene ->
            CompositionLocalProvider(
                LocalOkouNavTransition provides this.transition,
                LocalOkouPagePull provides pagePull,
            ) {
                targetScene.content()
            }
        }
        sceneState.overlayScenes.forEach { overlay -> overlay.content() }
    }
}
