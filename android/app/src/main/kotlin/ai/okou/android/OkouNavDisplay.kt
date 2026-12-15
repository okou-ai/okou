package ai.okou.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberSceneState
import kotlin.reflect.KClass

internal const val OkouNavRouteMetadataKey = "ai.okou.android.OkouNavRoute"
private const val OkouNavPredictiveScrim = 0.10f

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> NavEntry<T>.okouNavRoute(): T? = metadata[OkouNavRouteMetadataKey] as? T

@Immutable private data class OkouSceneKey(val sceneClass: KClass<*>, val key: Any)

private data class OkouSceneTarget<T : Any>(
    val key: OkouSceneKey,
    val scene: Scene<T>,
    val route: T?,
)

private val LocalOkouSceneLifecycleOwner = compositionLocalOf<LifecycleOwner?> { null }

private fun <T : Any> Scene<T>.sceneKey(): OkouSceneKey = OkouSceneKey(this::class, key)

private fun <T : Any> Scene<T>.routeKey(): T? = entries.lastOrNull()?.okouNavRoute()

private fun okouPredictiveScrim(progress: Float): Float =
    OkouNavPredictiveScrim * (1f - OkouMotion.Standard.transform(progress))

@Composable
private fun <T : Any> Modifier.okouNavActiveLayer(
    frame: WorkspacePageFrame<T>,
    gesture: WorkspacePredictiveBackState,
    hasOutgoingLayer: Boolean,
): Modifier {
    if (gesture.previousKey != null) {
        val background = MaterialTheme.colorScheme.background
        return workspacePredictiveBackLayer(
                rtl = LocalLayoutDirection.current == LayoutDirection.Rtl,
                start = gesture.progress,
                edge = gesture.swipeEdge,
                fadeOnly = gesture.fadeOnly,
            )
            .drawBehind { if (gesture.progress() > 0f) drawRect(background) }
    }
    val segment = frame.segment ?: return this
    val commit = segment.predictiveCommit
    if (commit == null) {
        // An image fades over the source. Show it directly when the source hasn't drawn.
        if (segment.motion == WorkspacePageMotion.ImageViewer && !hasOutgoingLayer) return this
        return workspacePageLayer(frame, frame.target)
    }
    return drawWithContent {
        drawContent()
        drawRect(
            Color.Black,
            alpha = okouPredictiveScrim(commit.startProgress) * (1f - segment.progress.value),
        )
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
    sceneStrategies: List<SceneStrategy<T>> = emptyList(),
    entryDecorators: List<NavEntryDecorator<T>> = emptyList(),
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable (T) -> Unit,
) {
    require(backStack.isNotEmpty()) { "OkouNavDisplay backStack cannot be empty" }

    val latestContent by rememberReferentiallyUpdatedState(content)
    val latestOnBack by rememberReferentiallyUpdatedState(onBack)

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
            onBack = { latestOnBack?.invoke() },
        )

    val currentScene = sceneState.currentScene
    val currentSceneKey = currentScene.sceneKey()
    val currentRoute = currentScene.routeKey()
    val previousScene = sceneState.previousScenes.lastOrNull()
    val previousSceneKey = previousScene?.sceneKey()
    val previousRoute = previousScene?.routeKey()
    val target = OkouSceneTarget(currentSceneKey, currentScene, currentRoute)

    val back =
        if (onBack != null && previousSceneKey != null && previousSceneKey != currentSceneKey) {
            WorkspacePredictiveBackSpec(
                previousKey = previousSceneKey,
                onBack = { latestOnBack?.invoke() },
                fadeOnly =
                    currentRoute != null &&
                        previousRoute != null &&
                        transition(currentRoute, previousRoute)?.motion ==
                            WorkspacePageMotion.FadeThrough,
            )
        } else {
            null
        }
    val gesture =
        rememberWorkspacePredictiveBack(
            currentKey = currentSceneKey,
            enabled = enabled,
            spec = back,
            routeVisitKey = backVisitKey,
        )
    val frame =
        rememberWorkspacePageFrame(
            target = target,
            viewport = viewport,
            enabled = enabled,
            pageKey = OkouSceneTarget<T>::key,
            predictiveBack = gesture,
            transition = { from, to ->
                val fromRoute = from.route
                val toRoute = to.route
                if (fromRoute != null && toRoute != null) {
                    transition(fromRoute, toRoute)
                } else {
                    null
                }
            },
        )
    val underlay = previousScene?.takeIf {
        previousSceneKey == gesture.previousKey && previousSceneKey != currentSceneKey
    }
    val outgoing = frame.outgoing?.takeIf { underlay == null && it.key != currentSceneKey }
    val commit = frame.segment?.predictiveCommit
    val exitOnTop =
        commit != null ||
            (frame.segment?.motion == WorkspacePageMotion.ImageViewer &&
                frame.direction == WorkspacePageDirection.Pop)
    val background = MaterialTheme.colorScheme.background
    var heldExitKey by remember(currentSceneKey) { mutableStateOf<OkouSceneKey?>(null) }
    val otherScene = underlay ?: outgoing?.scene
    val otherKey =
        when {
            underlay != null -> previousSceneKey
            outgoing != null -> outgoing.key
            else -> heldExitKey
        }

    Box(if (otherScene != null) modifier.clipToBounds() else modifier) {
        for (sceneKey in listOfNotNull(otherKey, currentSceneKey)) {
            key(sceneKey) {
                val active = sceneKey == currentSceneKey
                val scene = if (active) currentScene else otherScene
                val layer =
                    when {
                        otherScene == null -> Modifier
                        active ->
                            Modifier.zIndex(if (underlay != null || !exitOnTop) 1f else 0f)
                                .okouNavActiveLayer(frame, gesture, outgoing != null)
                        underlay != null ->
                            Modifier.drawWithContent {
                                val current = gesture.progress()
                                if (current > 0f) {
                                    drawContent()
                                    drawRect(Color.Black, alpha = okouPredictiveScrim(current))
                                }
                            }
                        outgoing != null ->
                            Modifier.zIndex(if (exitOnTop) 1f else 0f)
                                .workspacePageLayer(frame, outgoing)
                                .background(background)
                        else -> Modifier
                    }
                val input =
                    if (!active && (exitOnTop || scene == null)) {
                        ShareLayerHits { pressed ->
                            heldExitKey = if (pressed) sceneKey else null
                        }
                    } else {
                        Modifier
                    }
                val maxLifecycle =
                    when {
                        // Media must pause immediately. Other pages must not restart foreground
                        // work (such as checking conversation cards) on a cancelled gesture.
                        active && !(pauseOnDrag && gesture.dragging) -> Lifecycle.State.RESUMED
                        active || underlay != null -> Lifecycle.State.STARTED
                        else -> Lifecycle.State.CREATED
                    }
                LiveTransitionLayer(
                    active = active,
                    maxLifecycle = maxLifecycle,
                    modifier = layer.then(input).fillMaxSize(),
                    contentAlignment = Alignment.Center,
                    content =
                        scene?.let { targetScene ->
                            @Composable {
                                val sceneLifecycleOwner = LocalLifecycleOwner.current
                                CompositionLocalProvider(
                                    LocalOkouSceneLifecycleOwner provides sceneLifecycleOwner,
                                    content = targetScene.content,
                                )
                            }
                        },
                )
            }
        }
        for (overlayScene in sceneState.overlayScenes) {
            key(overlayScene.sceneKey()) {
                val owner = LocalLifecycleOwner.current
                CompositionLocalProvider(
                    LocalOkouSceneLifecycleOwner provides owner,
                    content = overlayScene.content,
                )
            }
        }
    }
}
