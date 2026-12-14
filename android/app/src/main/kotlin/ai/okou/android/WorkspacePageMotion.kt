package ai.okou.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val WorkspacePageExitMillis = 90

internal enum class WorkspacePageMotion(
    val durationMillis: Int,
    val distanceDp: Int,
) {
    Standard(OkouMotion.Medium1, 30),
    Compact(OkouMotion.Short4, 20),
    FadeThrough(OkouMotion.Medium1, 0),
    ImageViewer(OkouMotion.Short4, 0),
}

private val ExitFraction = WorkspacePageExitMillis.toFloat() / OkouMotion.Medium1
private const val PredictiveBackScrim = 0.10f

internal enum class WorkspacePageDirection(val sign: Float) {
    Push(1f),
    Pop(-1f),
}

internal data class WorkspacePageTransition(
    val direction: WorkspacePageDirection,
    val motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
)

internal data class WorkspacePredictiveBackSpec(
    val previousKey: Any,
    val onBack: () -> Unit,
    val fadeOnly: Boolean = false,
    // A confirmed action hands off to previousKey, possibly in a later composition.
    val confirmNavigation: (() -> Boolean)? = null,
)

internal data class WorkspacePredictiveBackCommit(
    val fromKey: Any,
    val toKey: Any,
    val startProgress: Float,
    val swipeEdge: Int,
    val fadeOnly: Boolean,
    val registration: Any,
    val awaitParent: Boolean = false,
)

private class WorkspaceBackRebound(val release: WorkspacePredictiveBackCommit) {
    val progress = Animatable(release.startProgress)
}

internal class WorkspacePredictiveBackState(
    val previousKey: Any?,
    val dragging: Boolean,
    val commit: WorkspacePredictiveBackCommit?,
    val progress: () -> Float,
    val swipeEdge: () -> Int,
    val fadeOnly: Boolean,
)

internal fun NavigationEventTransitionState.workspaceBackEvent(): NavigationEvent? =
    (this as? NavigationEventTransitionState.InProgress)
        ?.takeIf { it.direction == NavigationEventTransitionState.TRANSITIONING_BACK }
        ?.latestEvent

@Composable
internal fun rememberWorkspacePredictiveBack(
    currentKey: Any,
    enabled: Boolean,
    spec: WorkspacePredictiveBackSpec?,
    durationMillis: Int = OkouMotion.Medium1,
    routeVisitKey: Any? = null,
): WorkspacePredictiveBackState {
    val backEnabled = spec != null && LocalDestinationInteractive.current
    // Disabling a handler only affects new gestures. Replace its registration when the route
    // changes or the page is covered, and retain accepted releases for the page animation.
    val source = currentKey.takeIf { backEnabled }
    val backRegistration =
        remember(
            source,
            spec?.previousKey.takeIf { backEnabled },
            routeVisitKey.takeIf { backEnabled },
        ) {
            Any()
        }
    val navigation =
        key(backRegistration) { rememberNavigationEventState(NavigationEventInfo.None) }
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher
    val previousTransition =
        remember(navigation, dispatcher) {
            if (source == null) null else dispatcher?.transitionState?.value
        }
    val seek = backEnabled && enabled && !rememberReducedMotion() && !WindowInsets.isImeVisible
    val dragging by
        remember(navigation, seek) {
            derivedStateOf { seek && navigation.transitionState.workspaceBackEvent() != null }
        }
    var pending by remember { mutableStateOf<WorkspacePredictiveBackCommit?>(null) }
    var rebound by remember { mutableStateOf<WorkspaceBackRebound?>(null) }

    fun release(): WorkspacePredictiveBackCommit? {
        if (spec == null) return null
        // The Compose handler publishes Idle before calling us. The dispatcher still holds
        // the last event during its callback, even if it arrived between rendered frames.
        // The dispatcher can still hold progress from a handler retired by a page change.
        val event =
            if (seek) {
                dispatcher
                    ?.transitionState
                    ?.value
                    ?.takeUnless { it === previousTransition }
                    ?.workspaceBackEvent()
            } else null
        return WorkspacePredictiveBackCommit(
            currentKey,
            spec.previousKey,
            event?.progress?.coerceIn(0f, 1f) ?: 0f,
            event?.swipeEdge ?: NavigationEvent.EDGE_NONE,
            spec.fadeOnly,
            backRegistration,
        )
    }

    NavigationBackHandler(
        navigation,
        isBackEnabled = backEnabled,
        onBackCancelled = {
            rebound = release()?.takeIf { it.startProgress > 0f }?.let(::WorkspaceBackRebound)
        },
        onBackCompleted = {
            // Android dispatches Back to the IME first. Insets can outlive its window.
            if (spec != null && pending == null) {
                val commit = release()
                val confirm = spec.confirmNavigation
                val confirmed = confirm?.invoke() != false
                pending =
                    if (confirmed && confirm != null) {
                        commit?.copy(awaitParent = commit.startProgress > 0f)
                    } else commit
                rebound = null
                if (confirmed) spec.onBack()
            }
        },
    )

    fun WorkspacePredictiveBackCommit.matchesRegistration(): Boolean =
        seek && registration === backRegistration

    val completion = pending
    // An accepted modal pop can recompose its source subcomposition before the caller
    // delivers the new page key. Preserve the release until that handoff.
    val waitingForParent = completion?.awaitParent == true && completion.matchesRegistration()
    if (completion != null && !waitingForParent) {
        SideEffect {
            if (completion.matchesRegistration() && completion.startProgress > 0f) {
                rebound = WorkspaceBackRebound(completion)
            }
            pending = null
        }
    }

    val returning = rebound
    if (returning != null) {
        if (dragging || !returning.release.matchesRegistration()) {
            SideEffect { if (rebound === returning) rebound = null }
        } else {
            LaunchedEffect(returning) {
                returning.progress.animateTo(
                    0f,
                    tween(
                        (durationMillis * returning.release.startProgress).roundToInt(),
                        easing = OkouMotion.Standard,
                    ),
                )
                if (rebound === returning) rebound = null
            }
        }
    }

    fun returningOnPage() = rebound?.takeIf { it.release.matchesRegistration() }
    fun completedOnPage() = pending?.takeIf { it.matchesRegistration() }
    val drawingPreview = dragging || returningOnPage() != null || completedOnPage() != null
    return WorkspacePredictiveBackState(
        previousKey = spec?.previousKey?.takeIf { drawingPreview },
        dragging = dragging,
        commit = completion,
        fadeOnly = spec?.fadeOnly == true,
        // Read the current handoff inside the draw phase. Idle can invalidate a layer
        // before recomposition has installed a modifier for the rebound or the pop.
        progress = {
            navigation.transitionState.workspaceBackEvent()?.progress?.coerceIn(0f, 1f)
                ?: completedOnPage()?.startProgress
                ?: returningOnPage()?.progress?.value
                ?: 0f
        },
        swipeEdge = {
            navigation.transitionState.workspaceBackEvent()?.swipeEdge
                ?: completedOnPage()?.swipeEdge
                ?: returningOnPage()?.release?.swipeEdge
                ?: NavigationEvent.EDGE_NONE
        },
    )
}

private fun predictiveShift(
    width: Float,
    scale: Float,
    gap: Float,
    edge: Int,
    rtl: Boolean,
): Float {
    val sign =
        when (edge) {
            NavigationEvent.EDGE_LEFT -> 1f
            NavigationEvent.EDGE_RIGHT -> -1f
            else -> if (rtl) -1f else 1f
        }
    return sign * (width * (1f - scale) / 2f - gap).coerceAtLeast(0f)
}

private fun Modifier.workspacePredictiveBackLayer(
    rtl: Boolean,
    start: () -> Float,
    edge: () -> Int,
    fadeOnly: Boolean,
    exit: (() -> Float)? = null,
): Modifier = graphicsLayer {
    val drag = OkouMotion.Standard.transform(start())
    val finishing = exit?.let { OkouMotion.Exit.transform(it()) } ?: 0f
    if (fadeOnly) {
        alpha = lerp(lerp(1f, 0.55f, drag), 0f, finishing)
        return@graphicsLayer
    }
    val draggedScale = lerp(1f, 0.9f, drag)
    val exitScale = 0.86f
    scaleX = lerp(draggedScale, exitScale, finishing)
    scaleY = scaleX
    val gap = 8.dp.toPx()
    val swipeEdge = edge()
    translationX =
        lerp(
            predictiveShift(size.width, draggedScale, gap, swipeEdge, rtl) * drag,
            predictiveShift(size.width, exitScale, gap, swipeEdge, rtl),
            finishing,
        )
    alpha = 1f - finishing
    clip = drag > 0f || finishing > 0f
    if (clip) {
        val round = lerp((drag * 2f).coerceAtMost(1f), 1f, finishing)
        shape = RoundedCornerShape(24.dp * round)
    }
}

private fun predictiveScrim(progress: Float) =
    PredictiveBackScrim * (1f - OkouMotion.Standard.transform(progress))

internal fun Modifier.predictiveBackUnderlay(progress: () -> Float): Modifier = drawWithContent {
    val current = progress()
    if (current > 0f) {
        drawContent()
        drawRect(Color.Black, alpha = predictiveScrim(current))
    }
}

internal class WorkspacePageSegment<T : Any>(
    val from: T,
    val to: T,
    val direction: WorkspacePageDirection,
    val motion: WorkspacePageMotion,
    val predictiveCommit: WorkspacePredictiveBackCommit? = null,
) {
    val progress = Animatable(0f)
}

internal class WorkspacePageFrame<T : Any>(
    val target: T,
    val viewport: IntSize,
    val segment: WorkspacePageSegment<T>? = null,
    val pageKey: (T) -> Any = { it },
    val outgoing: T? = null,
) {
    val direction: WorkspacePageDirection?
        get() = segment?.let {
            if (pageKey(target) == pageKey(it.to)) it.direction
            else if (it.direction == WorkspacePageDirection.Push) WorkspacePageDirection.Pop
            else WorkspacePageDirection.Push
        }
}

@Composable
internal fun <T : Any> Modifier.workspacePageLayer(
    frame: WorkspacePageFrame<T>,
    page: T,
    usePredictiveBack: Boolean = true,
): Modifier {
    val segment = frame.segment ?: return this
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val exits = frame.pageKey(page) == frame.pageKey(segment.from)
    val commit = segment.predictiveCommit.takeIf { usePredictiveBack }
    if (commit != null) {
        return if (exits) {
            workspacePredictiveBackLayer(
                rtl,
                { commit.startProgress },
                { commit.swipeEdge },
                fadeOnly = commit.fadeOnly,
                exit = { segment.progress.value },
            )
        } else this
    }
    if (segment.motion == WorkspacePageMotion.ImageViewer) {
        val opening = segment.direction == WorkspacePageDirection.Push
        if (exits == opening) return this
        return graphicsLayer {
            val progress = segment.progress.value
            val visible = OkouMotion.Standard.transform(if (opening) progress else 1f - progress)
            alpha = visible
            scaleX = 0.98f + 0.02f * visible
            scaleY = scaleX
        }
    }
    return graphicsLayer {
        val progress = segment.progress.value
        val offset =
            segment.motion.distanceDp.dp.toPx() * segment.direction.sign * if (rtl) -1 else 1
        val translation = OkouMotion.Standard.transform(progress)
        if (exits) {
            translationX = -offset * translation
            alpha =
                1f -
                    OkouMotion.Exit.transform(
                        (progress / ExitFraction).coerceAtMost(1f),
                    )
        } else {
            translationX = offset * (1f - translation)
            alpha =
                OkouMotion.Enter.transform(
                    ((progress - ExitFraction) / (1f - ExitFraction)).coerceAtLeast(0f),
                )
        }
    }
}

@Composable
internal fun <T : Any> rememberWorkspacePageFrame(
    target: T,
    viewport: IntSize,
    enabled: Boolean = true,
    motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
    predictiveBack: WorkspacePredictiveBackState? = null,
    direction: (from: T, to: T) -> WorkspacePageDirection?,
): WorkspacePageFrame<T> =
    rememberWorkspacePageFrame(
        target,
        viewport,
        enabled = enabled,
        predictiveBack = predictiveBack,
        transition = { from, to ->
            direction(from, to)?.let { WorkspacePageTransition(it, motion) }
        },
    )

@Composable
internal fun <T : Any> rememberWorkspacePageFrame(
    target: T,
    viewport: IntSize,
    enabled: Boolean = true,
    pageKey: (T) -> Any = { it },
    predictiveBack: WorkspacePredictiveBackState? = null,
    transition: (from: T, to: T) -> WorkspacePageTransition?,
): WorkspacePageFrame<T> {
    val animate = enabled && LocalDestinationInteractive.current && !rememberReducedMotion()
    val targetKey = pageKey(target)
    var committed by remember {
        mutableStateOf(WorkspacePageFrame(target, viewport, pageKey = pageKey))
    }
    val dragging = predictiveBack?.dragging == true
    val release = predictiveBack?.commit
    val frame =
        remember(committed, target, targetKey, viewport, animate, dragging, release) {
            val current = committed
            val inFlight = current.segment
            when {
                current.viewport == viewport &&
                    current.target == target &&
                    (inFlight == null || animate && !dragging) -> current
                current.viewport != viewport || !animate || dragging ->
                    WorkspacePageFrame(target, viewport, pageKey = pageKey)
                // Keep the current segment when route inputs change within the same page.
                targetKey == pageKey(current.target) ->
                    WorkspacePageFrame(target, viewport, inFlight, pageKey, current.outgoing)
                else -> {
                    val next = transition(current.target, target)
                    val commit = release?.takeIf {
                        next?.direction == WorkspacePageDirection.Pop &&
                            it.fromKey == pageKey(current.target) &&
                            it.toKey == targetKey &&
                            it.startProgress > 0f
                    }
                    val segment =
                        when {
                            next == null -> null
                            commit == null &&
                                inFlight != null &&
                                inFlight.predictiveCommit == null &&
                                targetKey == current.outgoing?.let(pageKey) &&
                                next.motion == inFlight.motion &&
                                (next.motion == WorkspacePageMotion.FadeThrough ||
                                    (next.direction == inFlight.direction) ==
                                        (targetKey == pageKey(inFlight.to))) -> inFlight
                            else ->
                                WorkspacePageSegment(
                                    current.target,
                                    target,
                                    next.direction,
                                    next.motion,
                                    commit,
                                )
                        }
                    // A reversal reuses the motion endpoints, but the outgoing page is the
                    // latest active value. Its title can have changed since the push began.
                    WorkspacePageFrame(
                        target,
                        viewport,
                        segment,
                        pageKey,
                        outgoing = if (segment == null) null else current.target,
                    )
                }
            }
        }
    if (frame !== committed) SideEffect { committed = frame }
    val segment = frame.segment
    if (segment != null) {
        LaunchedEffect(segment, targetKey) {
            val end = if (targetKey == pageKey(segment.to)) 1f else 0f
            val remaining = abs(end - segment.progress.value)
            val commit = segment.predictiveCommit
            // The shorter image transition applies to ordinary opens and closes.
            val duration =
                if (commit != null && segment.motion == WorkspacePageMotion.ImageViewer)
                    OkouMotion.Medium1
                else segment.motion.durationMillis
            segment.progress.animateTo(
                end,
                tween(
                    if (commit == null) (duration * remaining).roundToInt()
                    else
                        ((1f - commit.startProgress) * duration)
                            .roundToInt()
                            .coerceIn(120, duration),
                    easing = LinearEasing,
                ),
            )
            val latest = committed
            if (latest.segment === segment && pageKey(latest.target) == targetKey) {
                committed = WorkspacePageFrame(latest.target, viewport, pageKey = pageKey)
            }
        }
    }
    return frame
}

@Composable
internal fun <T : Any> Modifier.workspaceLivePageLayer(
    frame: WorkspacePageFrame<T>,
    gesture: WorkspacePredictiveBackState?,
    hasOutgoingLayer: Boolean,
): Modifier {
    if (gesture?.previousKey != null) {
        val background = MaterialTheme.colorScheme.background
        return workspacePredictiveBackLayer(
                LocalLayoutDirection.current == LayoutDirection.Rtl,
                gesture.progress,
                gesture.swipeEdge,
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
            alpha = predictiveScrim(commit.startProgress) * (1f - segment.progress.value),
        )
    }
}
