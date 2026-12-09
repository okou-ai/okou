package ai.okou.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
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
}

private val ExitFraction = WorkspacePageExitMillis.toFloat() / OkouMotion.Medium1

internal enum class WorkspacePageDirection(val sign: Float) {
    Push(1f),
    Pop(-1f),
}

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
) {
    val outgoing: T? = segment?.let { if (target == it.to) it.from else it.to }
}

@Composable
internal fun <T : Any> Modifier.workspacePageLayer(
    frame: WorkspacePageFrame<T>,
    page: T,
): Modifier {
    val segment = frame.segment ?: return this
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return graphicsLayer {
        val progress = segment.progress.value
        val offset =
            segment.motion.distanceDp.dp.toPx() * segment.direction.sign * if (rtl) -1 else 1
        val translation = OkouMotion.Standard.transform(progress)
        if (page == segment.from) {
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
): WorkspacePageFrame<T> {
    val animate = enabled && !rememberReducedMotion()
    var committed by remember { mutableStateOf(WorkspacePageFrame(target, viewport)) }
    val frame =
        remember(committed, target, viewport, animate, motion) {
            val current = committed
            val inFlight = current.segment
            when {
                current.viewport == viewport &&
                    current.target == target &&
                    (animate || inFlight == null) -> current
                current.viewport != viewport || !animate -> WorkspacePageFrame(target, viewport)
                // Reversing the same segment keeps the exact fade and position on both pages.
                target == current.outgoing -> WorkspacePageFrame(target, viewport, inFlight)
                else ->
                    WorkspacePageFrame(
                        target,
                        viewport,
                        direction(current.target, target)?.let {
                            WorkspacePageSegment(current.target, target, it, motion)
                        },
                    )
            }
        }
    LaunchedEffect(frame) {
        if (frame !== committed) {
            committed = frame
            frame.segment?.let { segment ->
                val end = if (frame.target == segment.to) 1f else 0f
                val remaining = abs(end - segment.progress.value)
                segment.progress.animateTo(
                    end,
                    tween(
                        (segment.motion.durationMillis * remaining).roundToInt(),
                        easing = LinearEasing,
                    ),
                )
                committed = WorkspacePageFrame(target, viewport)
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
    content: @Composable () -> Unit,
) {
    val frame = rememberWorkspacePageFrame(target, viewport, direction = direction)
    Box(modifier.clipToBounds()) {
        for (page in listOfNotNull(frame.outgoing, target)) {
            key(contentKey(page)) {
                val active = page == target
                val render = retainWorkspacePageValue(active, content)
                WorkspacePaneLayer(
                    active,
                    Modifier.fillMaxSize().workspacePageLayer(frame, page),
                    render,
                )
            }
        }
    }
}

// Create the composable body outside the caller's composer. A memoized composable lambda
// can replace its backing block in place when its captures change.
internal fun <T> captureWorkspacePageContent(create: () -> T): T = create()

private class WorkspacePageValue<T>(var value: T)

@Composable
internal fun <T> retainWorkspacePageValue(active: Boolean, value: T): T {
    val last = remember { WorkspacePageValue(value) }
    if (active) SideEffect { last.value = value }
    return if (active) value else last.value
}

internal val LocalWorkspacePaneInteractive = staticCompositionLocalOf { true }

@Composable
internal fun WorkspacePaneBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    BackHandler(enabled && LocalWorkspacePaneInteractive.current, onBack)
}

@Composable
internal fun WorkspacePaneLayer(
    interactive: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val active = interactive && LocalWorkspacePaneInteractive.current
    val current = rememberUpdatedState(active)
    val focus = LocalFocusManager.current
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (!active && hasFocus) focus.clearFocus(force = true)
    }
    val semantics =
        if (active) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    Box(
        modifier
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (!current.value) event.changes.forEach { it.consume() }
                    }
                }
            }
            .then(semantics)
            .onFocusChanged { hasFocus = it.hasFocus }
            .focusProperties {
                canFocus = false
                if (!active) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            LocalWorkspacePaneInteractive provides active,
            content = content,
        )
    }
}
