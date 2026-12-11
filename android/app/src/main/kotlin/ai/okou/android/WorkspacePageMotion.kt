package ai.okou.android

import android.graphics.Picture
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.zIndex
import androidx.core.os.ConfigurationCompat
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
): WorkspacePredictiveBackState {
    // A modal child can be replaced by a directory refresh during a gesture.
    val guardedPage = currentKey.takeIf { spec?.confirmNavigation != null }
    val navigation = key(guardedPage) { rememberNavigationEventState(NavigationEventInfo.None) }
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher
    val previousTransition =
        remember(navigation, dispatcher) {
            if (guardedPage == null) null else dispatcher?.transitionState?.value
        }
    val seek = spec != null && enabled && !rememberReducedMotion() && !WindowInsets.isImeVisible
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
        )
    }

    NavigationBackHandler(
        navigation,
        isBackEnabled = spec != null,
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

    val completion = pending
    // An accepted modal pop can recompose its source subcomposition before the caller
    // delivers the new page key. Preserve the release until that handoff.
    val waitingForParent =
        completion?.awaitParent == true &&
            seek &&
            currentKey == completion.fromKey &&
            spec.previousKey == completion.toKey
    if (completion != null && !waitingForParent) {
        SideEffect {
            if (seek && currentKey == completion.fromKey && completion.startProgress > 0f) {
                rebound = WorkspaceBackRebound(completion)
            }
            pending = null
        }
    }

    val returning = rebound
    if (returning != null) {
        if (
            !seek ||
                dragging ||
                returning.release.fromKey != currentKey ||
                returning.release.toKey != spec.previousKey
        ) {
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

    fun WorkspacePredictiveBackCommit.matchesPage(): Boolean =
        seek && fromKey == currentKey && toKey == spec.previousKey

    fun returningOnPage() = rebound?.takeIf { it.release.matchesPage() }
    fun completedOnPage() = pending?.takeIf { it.matchesPage() }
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
    val animate = enabled && !rememberReducedMotion()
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
internal fun <T : Any> WorkspacePageHost(
    target: T,
    viewport: IntSize,
    modifier: Modifier,
    direction: (from: T, to: T) -> WorkspacePageDirection?,
    contentKey: (T) -> Any = { it },
    enabled: Boolean = true,
    retainBackPreviews: Boolean = false,
    captureBackPreview: Boolean = true,
    backPreview: WorkspaceBackPreview? = null,
    predictiveBack: WorkspacePredictiveBackSpec? = null,
    content: @Composable () -> Unit,
) {
    WorkspacePageHost(
        target,
        viewport,
        modifier,
        transition = { from, to -> direction(from, to)?.let { WorkspacePageTransition(it) } },
        contentKey = contentKey,
        enabled = enabled,
        retainBackPreviews = retainBackPreviews,
        captureBackPreview = captureBackPreview,
        backPreview = backPreview,
        predictiveBack = predictiveBack,
        content = content,
    )
}

@Composable
internal fun <T : Any> WorkspacePageHost(
    target: T,
    viewport: IntSize,
    modifier: Modifier,
    contentKey: (T) -> Any = { it },
    enabled: Boolean = true,
    retainBackPreviews: Boolean = false,
    captureBackPreview: Boolean = true,
    backPreview: WorkspaceBackPreview? = null,
    predictiveBack: WorkspacePredictiveBackSpec? = null,
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable () -> Unit,
) {
    val targetKey = contentKey(target)
    val gesture =
        if (retainBackPreviews || predictiveBack != null) {
            rememberWorkspacePredictiveBack(targetKey, enabled, predictiveBack)
        } else null
    val frame =
        rememberWorkspacePageFrame(
            target,
            viewport,
            enabled,
            pageKey = contentKey,
            predictiveBack = gesture,
            transition = transition,
        )
    val snapshots =
        rememberWorkspaceSnapshots(
            targetKey,
            frame.outgoing?.let(contentKey),
            enabled = enabled,
            viewport = viewport,
            retainBackPreviews = retainBackPreviews,
            captureBackPreview = captureBackPreview && backPreview == null,
            sharedBackPreview = backPreview.takeIf { captureBackPreview },
            direction = frame.direction,
            underlayKey = gesture?.previousKey,
        )
    Box(modifier.clipToBounds().workspaceBackUnderlay(gesture, snapshots.underlay)) {
        WorkspacePageExit(frame, snapshots.outgoing)
        key(targetKey) {
            Box(
                Modifier.fillMaxSize()
                    .workspaceLivePageLayer(frame, gesture, snapshots.outgoing != null)
                    .then(snapshots.recordModifier),
                contentAlignment = Alignment.Center,
            ) {
                content()
            }
        }
    }
}

@Composable
internal fun Modifier.workspaceBackUnderlay(
    gesture: WorkspacePredictiveBackState?,
    underlay: WorkspacePageSnapshot?,
): Modifier {
    if (gesture?.previousKey == null) return this
    val background = MaterialTheme.colorScheme.background
    return drawBehind {
        val progress = gesture.progress()
        if (progress > 0f) {
            drawRect(background)
            val viewport = IntSize(size.width.roundToInt(), size.height.roundToInt())
            if (underlay?.recordedSize == viewport) underlay.draw(this, usePreview = true)
            drawRect(Color.Black, alpha = predictiveScrim(progress))
        }
    }
}

@Composable
internal fun <T : Any> Modifier.workspaceLivePageLayer(
    frame: WorkspacePageFrame<T>,
    gesture: WorkspacePredictiveBackState?,
    hasOutgoingSnapshot: Boolean,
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
        if (segment.motion == WorkspacePageMotion.ImageViewer && !hasOutgoingSnapshot) return this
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

@Composable
internal fun <T : Any> WorkspacePageExit(
    frame: WorkspacePageFrame<T>,
    snapshot: WorkspacePageSnapshot?,
) {
    val outgoing = frame.outgoing ?: return
    if (snapshot == null) return
    val predictive = frame.segment?.predictiveCommit != null
    val viewerOnTop =
        frame.segment?.motion == WorkspacePageMotion.ImageViewer &&
            frame.direction == WorkspacePageDirection.Pop
    val background = MaterialTheme.colorScheme.background
    Box(
        Modifier.fillMaxSize()
            .zIndex(if (predictive || viewerOnTop) 1f else 0f)
            .workspacePageLayer(frame, outgoing)
            .drawBehind {
                if (predictive) drawRect(background)
                snapshot.draw(this, usePreview = predictive && snapshot.hasBackPreview)
            },
    )
}

// Child hosts reached by a hardware recording can capture their preview during the
// subsequent software pass. Replay those same pixels into the parent's Picture.
private enum class WorkspacePreviewPass {
    Hardware,
    Software,
}

private val RecordingWorkspacePreview = ThreadLocal<WorkspacePreviewPass>()

internal class WorkspaceBackPreview {
    private var picture: Picture? = null
    val size: IntSize
        get() = picture?.let { IntSize(it.width, it.height) } ?: IntSize.Zero

    val hasContent: Boolean
        get() = picture != null

    fun record(scope: ContentDrawScope, width: Int, height: Int): Picture {
        // A Picture can play back after Compose detaches the source layout nodes.
        val recording = Picture()
        val drawContext = scope.drawContext
        val previousCanvas = drawContext.canvas
        val previousLayer = drawContext.graphicsLayer
        drawContext.canvas = Canvas(recording.beginRecording(width, height))
        drawContext.graphicsLayer = null
        try {
            scope.drawContent()
        } finally {
            drawContext.canvas = previousCanvas
            drawContext.graphicsLayer = previousLayer
            recording.endRecording()
        }
        picture = recording
        return recording
    }

    fun draw(scope: DrawScope, alignment: Alignment = Alignment.TopStart) {
        val recorded = picture ?: return
        scope.drawAligned(size, alignment) {
            drawContext.canvas.nativeCanvas.drawPicture(recorded)
        }
    }

    fun clear() {
        picture = null
    }
}

private inline fun DrawScope.drawAligned(
    recordedSize: IntSize,
    alignment: Alignment,
    draw: DrawScope.() -> Unit,
) {
    val targetSize = IntSize(size.width.roundToInt(), size.height.roundToInt())
    val offset =
        if (recordedSize == targetSize) IntOffset.Zero
        else alignment.align(recordedSize, targetSize, layoutDirection)
    if (offset == IntOffset.Zero) draw()
    else translate(offset.x.toFloat(), offset.y.toFloat(), block = draw)
}

internal class WorkspacePageSnapshot(
    private val graphicsContext: GraphicsContext,
    val captureBackPreview: Boolean = false,
    val sharedBackPreview: WorkspaceBackPreview? = null,
) {
    private var hardwareLayer: GraphicsLayer? = null
    private val software =
        sharedBackPreview?.takeIf { captureBackPreview } ?: WorkspaceBackPreview()
    private val backPreview = sharedBackPreview ?: software.takeIf { captureBackPreview }
    val hasBackPreview: Boolean
        get() = backPreview?.hasContent == true

    private var recording = false
    var hasContent: Boolean = false
        private set

    var recordedSize: IntSize = IntSize.Zero
        private set

    val recordModifier: Modifier = Modifier.drawWithContent { record(this) }

    fun record(scope: ContentDrawScope) {
        val pass = RecordingWorkspacePreview.get()
        if (pass == WorkspacePreviewPass.Software && !captureBackPreview) {
            scope.drawContent()
            return
        }
        val width = scope.size.width.roundToInt()
        val height = scope.size.height.roundToInt()
        if (width <= 0 || height <= 0) {
            if (captureBackPreview) software.clear()
            release()
            scope.drawContent()
            return
        }
        val nativeCanvas = scope.drawContext.canvas.nativeCanvas
        if (pass == WorkspacePreviewPass.Software) {
            // Preserve the child's hardware layer for its ordinary exit animation.
            nativeCanvas.drawPicture(software.record(scope, width, height))
        } else if (nativeCanvas.isHardwareAccelerated) {
            val layer =
                hardwareLayer?.takeUnless { it.isReleased }
                    ?: graphicsContext.createGraphicsLayer().also { hardwareLayer = it }
            val startsPreviewPass = captureBackPreview && pass == null
            if (startsPreviewPass) RecordingWorkspacePreview.set(WorkspacePreviewPass.Hardware)
            recording = true
            try {
                with(scope) {
                    layer.record(IntSize(width, height)) {
                        if (recording) {
                            scope.drawContent()
                        }
                    }
                }
                scope.drawLayer(layer)
            } finally {
                recording = false
                if (startsPreviewPass) RecordingWorkspacePreview.remove()
            }
            if (startsPreviewPass) {
                RecordingWorkspacePreview.set(WorkspacePreviewPass.Software)
                try {
                    software.record(scope, width, height)
                } finally {
                    RecordingWorkspacePreview.remove()
                }
            }
        } else {
            releaseHardwareLayer()
            nativeCanvas.drawPicture(software.record(scope, width, height))
        }
        recordedSize = IntSize(width, height)
        hasContent = true
    }

    fun draw(
        scope: DrawScope,
        alignment: Alignment = Alignment.TopStart,
        usePreview: Boolean = false,
    ) {
        if (!hasContent) return
        val nativeCanvas = scope.drawContext.canvas.nativeCanvas
        val layer = hardwareLayer
        if (
            !usePreview && nativeCanvas.isHardwareAccelerated && layer != null && !layer.isReleased
        ) {
            scope.drawAligned(recordedSize, alignment) { drawLayer(layer) }
        } else {
            (if (usePreview) backPreview else software)?.draw(scope, alignment)
        }
    }

    fun release() {
        releaseHardwareLayer()
        if (software !== sharedBackPreview) software.clear()
        hasContent = false
        recordedSize = IntSize.Zero
    }

    private fun releaseHardwareLayer() {
        val layer = hardwareLayer ?: return
        hardwareLayer = null
        if (!layer.isReleased) graphicsContext.releaseGraphicsLayer(layer)
    }
}

private data class WorkspaceSnapshotPlan(
    val liveKey: Any? = null,
    val live: WorkspacePageSnapshot? = null,
    val outgoingKey: Any? = null,
    val outgoing: WorkspacePageSnapshot? = null,
    // A null entry still marks an ancestor's position when it has no retained Picture.
    val underlays: Map<Any, WorkspacePageSnapshot?> = emptyMap(),
) {
    // Each layer has identity equality, including a Push's shared exit and underlay layer.
    fun layers(): Set<WorkspacePageSnapshot> = buildSet {
        live?.let(::add)
        outgoing?.let(::add)
        underlays.values.filterNotNullTo(this)
    }
}

private const val MaxUnderlaySnapshots = 4

private data class WorkspaceSnapshotConfig(
    val viewport: IntSize,
    val density: Float,
    val fontScale: Float,
    val layoutDirection: LayoutDirection,
    val background: Color,
    val primary: Color,
    val locales: String,
)

@Composable
private fun workspaceSnapshotConfig(viewport: IntSize): WorkspaceSnapshotConfig {
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    return WorkspaceSnapshotConfig(
        viewport,
        density.density,
        density.fontScale,
        LocalLayoutDirection.current,
        colors.background,
        colors.primary,
        ConfigurationCompat.getLocales(LocalConfiguration.current).toLanguageTags(),
    )
}

@Composable
internal fun rememberWorkspaceBackPreview(viewport: IntSize): WorkspaceBackPreview? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || rememberReducedMotion())
        return null
    val config = workspaceSnapshotConfig(viewport)
    return remember(LocalGraphicsContext.current, config) { WorkspaceBackPreview() }
}

private class WorkspaceSnapshotState(
    private val graphicsContext: GraphicsContext,
) {
    private var current = WorkspaceSnapshotPlan()

    fun plan(
        targetKey: Any,
        expectedOutgoingKey: Any?,
        retainBackPreviews: Boolean,
        direction: WorkspacePageDirection?,
        captureBackPreview: Boolean,
        sharedBackPreview: WorkspaceBackPreview?,
    ): WorkspaceSnapshotPlan {
        val previousKey = current.liveKey
        val samePage = targetKey == previousKey
        val previous = current.live?.takeIf { it.hasContent }
        val previousPreview = previous?.takeIf { it.hasBackPreview }
        val underlays =
            when {
                !retainBackPreviews -> emptyMap()
                samePage -> current.underlays
                direction == WorkspacePageDirection.Push && previousKey != null -> {
                    val retained = LinkedHashMap(current.underlays)
                    retained.remove(targetKey)
                    retained[previousKey] = previousPreview
                    if (retained.values.count { it != null } > MaxUnderlaySnapshots) {
                        val oldest = retained.entries.first { it.value != null }.key
                        retained[oldest] = null
                    }
                    retained
                }
                direction == WorkspacePageDirection.Pop && targetKey in current.underlays ->
                    current.underlays.entries
                        .takeWhile { it.key != targetKey }
                        .associate { it.key to it.value }
                else -> emptyMap()
            }
        val nextOutgoing = expectedOutgoingKey?.let { key ->
            when {
                !samePage && key == previousKey -> previous
                key == current.outgoingKey -> current.outgoing
                else -> null
            }
        }
        return WorkspaceSnapshotPlan(
            liveKey = targetKey,
            live =
                current.live?.takeIf {
                    samePage &&
                        it.captureBackPreview == captureBackPreview &&
                        it.sharedBackPreview === sharedBackPreview
                } ?: WorkspacePageSnapshot(graphicsContext, captureBackPreview, sharedBackPreview),
            outgoingKey = expectedOutgoingKey.takeIf { nextOutgoing != null },
            outgoing = nextOutgoing,
            underlays = underlays,
        )
    }

    fun commit(plan: WorkspaceSnapshotPlan) {
        if (current === plan) return
        val retained = plan.layers()
        current.layers().forEach { if (it !in retained) it.release() }
        current = plan
    }

    fun releaseAll() {
        commit(WorkspaceSnapshotPlan())
    }
}

internal data class WorkspaceSnapshots(
    val live: WorkspacePageSnapshot?,
    val outgoing: WorkspacePageSnapshot?,
    val underlay: WorkspacePageSnapshot? = null,
) {
    val recordModifier: Modifier
        get() = live?.recordModifier ?: Modifier
}

@Composable
internal fun rememberWorkspaceSnapshots(
    targetKey: Any,
    outgoingKey: Any?,
    enabled: Boolean = true,
    viewport: IntSize? = null,
    retainBackPreviews: Boolean = false,
    captureBackPreview: Boolean = true,
    direction: WorkspacePageDirection? = null,
    underlayKey: Any? = null,
    sharedBackPreview: WorkspaceBackPreview? = null,
): WorkspaceSnapshots {
    if (!enabled || rememberReducedMotion()) return WorkspaceSnapshots(null, null)
    val config = workspaceSnapshotConfig(viewport ?: currentWindowSizeDp())
    val canPreview = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val retainStack = canPreview && retainBackPreviews
    val sharedPreview = sharedBackPreview.takeIf { canPreview }
    val recordPreview = captureBackPreview && (retainStack || sharedPreview != null)
    val graphicsContext = LocalGraphicsContext.current
    val state = remember(graphicsContext, config) { WorkspaceSnapshotState(graphicsContext) }
    DisposableEffect(state) { onDispose { state.releaseAll() } }
    val plan =
        remember(
            state,
            targetKey,
            outgoingKey,
            retainStack,
            direction,
            sharedPreview,
            recordPreview,
        ) {
            state.plan(
                targetKey,
                outgoingKey,
                retainStack,
                direction,
                recordPreview,
                sharedPreview,
            )
        }
    SideEffect { state.commit(plan) }
    return WorkspaceSnapshots(
        plan.live,
        plan.outgoing,
        plan.underlays[underlayKey],
    )
}

@Composable
internal fun WorkspaceTransitionSnapshotHost(
    transition: Transition<Boolean>,
    enterMillis: Int,
    enterDelayMillis: Int,
    exitMillis: Int,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    fillMaxSize: Boolean = true,
    liveState: Boolean = transition.targetState,
    homePreview: WorkspaceBackPreview? = null,
    enabled: Boolean = true,
    content: @Composable (Boolean) -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val trueAlpha by
        transition.animateFloat(
            transitionSpec = {
                if (targetState) tween(enterMillis, enterDelayMillis, OkouMotion.Enter)
                else tween(exitMillis, easing = OkouMotion.Exit)
            },
            label = "workspaceTransitionTrueAlpha",
        ) {
            if (it) 1f else 0f
        }
    val falseAlpha by
        transition.animateFloat(
            transitionSpec = {
                if (!targetState) tween(enterMillis, enterDelayMillis, OkouMotion.Enter)
                else tween(exitMillis, easing = OkouMotion.Exit)
            },
            label = "workspaceTransitionFalseAlpha",
        ) {
            if (it) 0f else 1f
        }
    val inFlight =
        enabled &&
            !reducedMotion &&
            (transition.isRunning ||
                transition.currentState != transition.targetState ||
                liveState != transition.currentState)
    val snapshots =
        rememberWorkspaceSnapshots(
            liveState,
            if (inFlight) !liveState else null,
            enabled = enabled,
            sharedBackPreview = homePreview.takeUnless { liveState },
        )
    val outgoingPreview = homePreview?.takeIf { liveState && it.hasContent }
    val sizeModifier = if (fillMaxSize) Modifier.fillMaxSize() else Modifier
    // Inactive share motion must leave room for the new-chat destination editor above its footer.
    val viewportModifier = if (enabled) modifier.clipToBounds() else modifier
    Box(viewportModifier, contentAlignment = contentAlignment) {
        val outgoingSnapshot = snapshots.outgoing
        if (inFlight && (outgoingPreview != null || outgoingSnapshot != null)) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer { alpha = if (liveState) falseAlpha else trueAlpha }
                    .drawBehind {
                        if (outgoingPreview != null) outgoingPreview.draw(this, contentAlignment)
                        else outgoingSnapshot?.draw(this, contentAlignment)
                    },
            )
        }
        key(liveState) {
            val liveLayer =
                if (enabled) {
                    sizeModifier.graphicsLayer {
                        alpha = if (!inFlight) 1f else if (liveState) trueAlpha else falseAlpha
                    }
                } else sizeModifier
            Box(
                liveLayer.then(snapshots.recordModifier),
                contentAlignment = contentAlignment,
            ) {
                content(liveState)
            }
        }
    }
}

@Composable
internal fun WorkspaceTransitionVisibilitySnapshotHost(
    transition: Transition<Boolean>,
    visible: (Boolean) -> Boolean,
    enterMillis: Int,
    enterDelayMillis: Int,
    exitMillis: Int,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.Center,
    liveVisible: Boolean = visible(transition.targetState),
    homePreview: WorkspaceBackPreview? = null,
    content: @Composable () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val visibilityAlpha by
        transition.animateFloat(
            transitionSpec = {
                if (visible(targetState)) tween(enterMillis, enterDelayMillis, OkouMotion.Enter)
                else tween(exitMillis, easing = OkouMotion.Exit)
            },
            label = "workspaceTransitionVisibilityAlpha",
        ) {
            if (visible(it)) 1f else 0f
        }
    val inFlight =
        !reducedMotion &&
            (transition.isRunning ||
                transition.currentState != transition.targetState ||
                liveVisible != visible(transition.currentState))
    val snapshots =
        rememberWorkspaceSnapshots(
            liveVisible,
            if (inFlight && !liveVisible) true else null,
            enabled = liveVisible || inFlight,
            sharedBackPreview = homePreview.takeIf { liveVisible },
        )
    val outgoingPreview = homePreview?.takeIf { !liveVisible && it.hasContent }
    val outgoingSnapshot = snapshots.outgoing
    if (!liveVisible && (!inFlight || outgoingPreview == null && outgoingSnapshot == null)) return
    val density = LocalDensity.current
    Box(modifier, contentAlignment = contentAlignment) {
        if (!liveVisible) {
            val snapshotSize = outgoingPreview?.size ?: checkNotNull(outgoingSnapshot).recordedSize
            Box(
                with(density) {
                        Modifier.size(snapshotSize.width.toDp(), snapshotSize.height.toDp())
                    }
                    .graphicsLayer { alpha = visibilityAlpha }
                    .drawBehind {
                        if (outgoingPreview != null) outgoingPreview.draw(this)
                        else outgoingSnapshot?.draw(this)
                    },
            )
        } else {
            Box(
                Modifier.graphicsLayer { alpha = if (inFlight) visibilityAlpha else 1f }
                    .then(snapshots.recordModifier),
                contentAlignment = contentAlignment,
            ) {
                content()
            }
        }
    }
}
