package ai.okou.android

import android.graphics.Picture
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
}

private val ExitFraction = WorkspacePageExitMillis.toFloat() / OkouMotion.Medium1

internal enum class WorkspacePageDirection(val sign: Float) {
    Push(1f),
    Pop(-1f),
}

internal data class WorkspacePageTransition(
    val direction: WorkspacePageDirection,
    val motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
)

internal class WorkspacePageSegment<T : Any>(
    val from: T,
    val to: T,
    val direction: WorkspacePageDirection,
    val motion: WorkspacePageMotion,
) {
    val progress = Animatable(0f)
}

internal class WorkspacePageFrame<T : Any>(
    val target: T,
    val viewport: IntSize,
    val segment: WorkspacePageSegment<T>? = null,
    val pageKey: (T) -> Any = { it },
) {
    val outgoing: T? = segment?.let { if (pageKey(target) == pageKey(it.to)) it.from else it.to }
}

@Composable
internal fun <T : Any> Modifier.workspacePageLayer(
    frame: WorkspacePageFrame<T>,
    page: T,
): Modifier {
    val segment = frame.segment ?: return this
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val exits = frame.pageKey(page) == frame.pageKey(segment.from)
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
    direction: (from: T, to: T) -> WorkspacePageDirection?,
): WorkspacePageFrame<T> =
    rememberWorkspacePageFrame(
        target,
        viewport,
        enabled = enabled,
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
    transition: (from: T, to: T) -> WorkspacePageTransition?,
): WorkspacePageFrame<T> {
    val animate = enabled && !rememberReducedMotion()
    val targetKey = pageKey(target)
    var committed by remember {
        mutableStateOf(WorkspacePageFrame(target, viewport, pageKey = pageKey))
    }
    val frame =
        remember(committed, target, targetKey, viewport, animate) {
            val current = committed
            val inFlight = current.segment
            when {
                current.viewport == viewport &&
                    current.target == target &&
                    (animate || inFlight == null) -> current
                current.viewport != viewport || !animate ->
                    WorkspacePageFrame(target, viewport, pageKey = pageKey)
                // Keep the current segment when route inputs change within the same page.
                targetKey == pageKey(current.target) ->
                    WorkspacePageFrame(target, viewport, inFlight, pageKey)
                else -> {
                    val next = transition(current.target, target)
                    val segment =
                        when {
                            next == null -> null
                            inFlight != null &&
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
                                )
                        }
                    WorkspacePageFrame(target, viewport, segment, pageKey)
                }
            }
        }
    if (frame !== committed) SideEffect { committed = frame }
    val segment = frame.segment
    if (segment != null) {
        LaunchedEffect(segment, targetKey) {
            val end = if (targetKey == pageKey(segment.to)) 1f else 0f
            val remaining = abs(end - segment.progress.value)
            segment.progress.animateTo(
                end,
                tween(
                    (segment.motion.durationMillis * remaining).roundToInt(),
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
    content: @Composable () -> Unit,
) {
    WorkspacePageHost(
        target,
        viewport,
        modifier,
        transition = { from, to -> direction(from, to)?.let { WorkspacePageTransition(it) } },
        contentKey = contentKey,
        enabled = enabled,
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
    transition: (from: T, to: T) -> WorkspacePageTransition?,
    content: @Composable () -> Unit,
) {
    val frame =
        rememberWorkspacePageFrame(
            target,
            viewport,
            enabled,
            pageKey = contentKey,
            transition = transition,
        )
    val recordSnapshots = !rememberReducedMotion()
    val snapshots = rememberWorkspaceSnapshotState()
    val targetKey = contentKey(target)
    val outgoing = frame.outgoing
    val (liveSnapshot, outgoingSnapshot) =
        if (recordSnapshots) snapshots.sync(targetKey, outgoing?.let(contentKey))
        else snapshots.clear()
    SideEffect { snapshots.drainReleases() }
    val recordModifier =
        if (liveSnapshot != null) Modifier.drawWithContent { liveSnapshot.record(this) }
        else Modifier
    Box(modifier.clipToBounds()) {
        if (outgoing != null && outgoingSnapshot != null) {
            Box(
                Modifier.fillMaxSize().workspacePageLayer(frame, outgoing).drawBehind {
                    outgoingSnapshot.draw(this)
                },
            )
        }
        key(targetKey) {
            Box(
                Modifier.fillMaxSize().workspacePageLayer(frame, target).then(recordModifier),
                contentAlignment = Alignment.Center,
            ) {
                content()
            }
        }
    }
}

internal class WorkspacePageSnapshot(
    private val graphicsContext: GraphicsContext,
) {
    private var hardwareLayer: GraphicsLayer? = null
    private var softwarePicture: Picture? = null
    private var recording = false
    var hasContent: Boolean = false
        private set

    var recordedSize: IntSize = IntSize.Zero
        private set

    fun record(scope: ContentDrawScope) {
        val width = scope.size.width.roundToInt()
        val height = scope.size.height.roundToInt()
        if (width <= 0 || height <= 0) {
            scope.drawContent()
            return
        }
        val nativeCanvas = scope.drawContext.canvas.nativeCanvas
        if (nativeCanvas.isHardwareAccelerated) {
            softwarePicture = null
            val layer =
                hardwareLayer?.takeUnless { it.isReleased }
                    ?: graphicsContext.createGraphicsLayer().also { hardwareLayer = it }
            recording = true
            try {
                with(scope) {
                    layer.record(IntSize(width, height)) {
                        if (recording) {
                            scope.drawContent()
                        }
                    }
                }
            } finally {
                recording = false
            }
            recordedSize = IntSize(width, height)
            hasContent = true
            scope.drawLayer(layer)
        } else {
            releaseHardwareLayer()
            val picture = Picture()
            val recordingCanvas = picture.beginRecording(width, height)
            val drawContext = scope.drawContext
            val previousCanvas = drawContext.canvas
            val previousLayer = drawContext.graphicsLayer
            drawContext.canvas = Canvas(recordingCanvas)
            drawContext.graphicsLayer = null
            try {
                scope.drawContent()
            } finally {
                drawContext.canvas = previousCanvas
                drawContext.graphicsLayer = previousLayer
                picture.endRecording()
            }
            softwarePicture = picture
            recordedSize = IntSize(width, height)
            hasContent = true
            previousCanvas.nativeCanvas.drawPicture(picture)
        }
    }

    fun draw(scope: DrawScope, alignment: Alignment = Alignment.TopStart) {
        if (!hasContent) return
        val targetSize = IntSize(scope.size.width.roundToInt(), scope.size.height.roundToInt())
        val offset =
            if (recordedSize == targetSize || recordedSize == IntSize.Zero) IntOffset.Zero
            else alignment.align(recordedSize, targetSize, scope.layoutDirection)
        if (offset == IntOffset.Zero) {
            drawAtOrigin(scope)
        } else {
            scope.translate(offset.x.toFloat(), offset.y.toFloat()) { drawAtOrigin(this) }
        }
    }

    private fun drawAtOrigin(scope: DrawScope) {
        val nativeCanvas = scope.drawContext.canvas.nativeCanvas
        val layer = hardwareLayer
        if (nativeCanvas.isHardwareAccelerated && layer != null && !layer.isReleased) {
            scope.drawLayer(layer)
        } else {
            softwarePicture?.let { nativeCanvas.drawPicture(it) }
        }
    }

    fun release() {
        releaseHardwareLayer()
        softwarePicture = null
        hasContent = false
        recordedSize = IntSize.Zero
    }

    private fun releaseHardwareLayer() {
        val layer = hardwareLayer ?: return
        hardwareLayer = null
        if (!layer.isReleased) graphicsContext.releaseGraphicsLayer(layer)
    }
}

internal class WorkspaceSnapshotState(
    private val graphicsContext: GraphicsContext,
) {
    private var liveKey: Any? = null
    private var live: WorkspacePageSnapshot? = null
    private var outgoingKey: Any? = null
    private var outgoing: WorkspacePageSnapshot? = null
    private val pendingRelease = mutableListOf<WorkspacePageSnapshot>()

    fun sync(
        targetKey: Any,
        expectedOutgoingKey: Any?,
    ): Pair<WorkspacePageSnapshot, WorkspacePageSnapshot?> {
        val currentLive = live
        if (currentLive != null && liveKey == targetKey) {
            if (expectedOutgoingKey == null || outgoingKey != expectedOutgoingKey) {
                outgoing?.let { pendingRelease.add(it) }
                outgoing = null
                outgoingKey = null
            }
            return currentLive to outgoing
        }
        val previousLiveKey = liveKey
        val previousLive = live
        val previousOutgoingKey = outgoingKey
        val previousOutgoing = outgoing
        val nextOutgoing: WorkspacePageSnapshot?
        val nextOutgoingKey: Any?
        if (
            expectedOutgoingKey != null &&
                previousLive != null &&
                previousLiveKey == expectedOutgoingKey &&
                previousLive.hasContent
        ) {
            nextOutgoing = previousLive
            nextOutgoingKey = previousLiveKey
            if (previousOutgoing != null && previousOutgoing !== previousLive) {
                pendingRelease.add(previousOutgoing)
            }
        } else if (
            expectedOutgoingKey != null &&
                previousOutgoing != null &&
                previousOutgoingKey == expectedOutgoingKey &&
                previousOutgoing.hasContent
        ) {
            nextOutgoing = previousOutgoing
            nextOutgoingKey = previousOutgoingKey
            if (previousLive != null) pendingRelease.add(previousLive)
        } else {
            if (previousLive != null) pendingRelease.add(previousLive)
            if (previousOutgoing != null) pendingRelease.add(previousOutgoing)
            nextOutgoing = null
            nextOutgoingKey = null
        }
        val nextLive = WorkspacePageSnapshot(graphicsContext)
        liveKey = targetKey
        live = nextLive
        outgoingKey = nextOutgoingKey
        outgoing = nextOutgoing
        return nextLive to nextOutgoing
    }

    fun clear(): Pair<WorkspacePageSnapshot?, WorkspacePageSnapshot?> {
        live?.let { pendingRelease.add(it) }
        live = null
        liveKey = null
        outgoing?.let { pendingRelease.add(it) }
        outgoing = null
        outgoingKey = null
        return null to null
    }

    fun drainReleases() {
        if (pendingRelease.isEmpty()) return
        for (snapshot in pendingRelease) {
            snapshot.release()
        }
        pendingRelease.clear()
    }

    fun releaseAll() {
        drainReleases()
        live?.release()
        live = null
        liveKey = null
        outgoing?.release()
        outgoing = null
        outgoingKey = null
    }
}

@Composable
internal fun rememberWorkspaceSnapshotState(): WorkspaceSnapshotState {
    val graphicsContext = LocalGraphicsContext.current
    val state = remember(graphicsContext) { WorkspaceSnapshotState(graphicsContext) }
    DisposableEffect(state) { onDispose { state.releaseAll() } }
    return state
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
    content: @Composable (Boolean) -> Unit,
) {
    val target = transition.targetState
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
    val inFlight = transition.isRunning || transition.currentState != target
    val recordSnapshots = !rememberReducedMotion()
    val snapshots = rememberWorkspaceSnapshotState()
    val (liveSnapshot, outgoingSnapshot) =
        if (recordSnapshots) snapshots.sync(target, if (inFlight) !target else null)
        else snapshots.clear()
    SideEffect { snapshots.drainReleases() }
    val sizeModifier = if (fillMaxSize) Modifier.fillMaxSize() else Modifier
    val recordModifier =
        if (liveSnapshot != null) Modifier.drawWithContent { liveSnapshot.record(this) }
        else Modifier
    Box(modifier.clipToBounds(), contentAlignment = contentAlignment) {
        if (inFlight && outgoingSnapshot != null) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer { alpha = if (target) falseAlpha else trueAlpha }
                    .drawBehind { outgoingSnapshot.draw(this, contentAlignment) },
            )
        }
        key(target) {
            Box(
                sizeModifier
                    .graphicsLayer { alpha = if (target) trueAlpha else falseAlpha }
                    .then(recordModifier),
                contentAlignment = contentAlignment,
            ) {
                content(target)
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
    content: @Composable () -> Unit,
) {
    val targetVisible = visible(transition.targetState)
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
    val inFlight = transition.isRunning || transition.currentState != transition.targetState
    val recordSnapshots = !rememberReducedMotion()
    val snapshots = rememberWorkspaceSnapshotState()
    val (liveSnapshot, outgoingSnapshot) =
        if (recordSnapshots) {
            snapshots.sync(targetVisible, if (inFlight && !targetVisible) true else null)
        } else {
            snapshots.clear()
        }
    SideEffect { snapshots.drainReleases() }
    if (!targetVisible && (!inFlight || outgoingSnapshot == null)) return
    val density = LocalDensity.current
    val recordModifier =
        if (liveSnapshot != null) Modifier.drawWithContent { liveSnapshot.record(this) }
        else Modifier
    Box(modifier, contentAlignment = contentAlignment) {
        if (!targetVisible && outgoingSnapshot != null) {
            val snapshotSize = outgoingSnapshot.recordedSize
            Box(
                with(density) {
                        Modifier.size(snapshotSize.width.toDp(), snapshotSize.height.toDp())
                    }
                    .graphicsLayer { alpha = visibilityAlpha }
                    .drawBehind { outgoingSnapshot.draw(this) },
            )
        } else if (targetVisible) {
            Box(
                Modifier.graphicsLayer { alpha = visibilityAlpha }.then(recordModifier),
                contentAlignment = contentAlignment,
            ) {
                content()
            }
        }
    }
}
