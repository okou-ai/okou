package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.rememberReducedMotion
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitDragOrCancellation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.withSign
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val swipeResistanceStart = 40.dp
private val swipeRevealLimit = 112.dp
private const val SwipeHorizontalRatio = 1.5f
private val swipeReturn = tween<Float>(OkouMotion.chromeMillis, easing = OkouMotion.standard)
private val swipeFeedback = tween<Float>(OkouMotion.pressMillis, easing = OkouMotion.standard)
private val swipeExit = tween<Float>(OkouMotion.pressMillis, easing = OkouMotion.accelerate)

internal class ChatSwipeTransition(
    val thread: ConfirmedChat,
    val action: ChatRowAction,
    val leavesFilter: Boolean,
    initialOffset: Float,
    val size: IntSize,
    val wasLastProjectChild: Boolean,
) {
    private val fromStart = action == ChatRowAction.MarkRead || action == ChatRowAction.MarkUnread
    val replacesProjectChat = wasLastProjectChild && action == ChatRowAction.Archive

    var offset by mutableFloatStateOf(initialOffset)
        private set

    var slotFraction by mutableFloatStateOf(1f)
        private set

    var handoffFraction by mutableFloatStateOf(1f)
        private set

    private var opacity by mutableFloatStateOf(1f)

    fun alpha(): Float = opacity

    fun keepVisibleSlot(): Boolean {
        val pixel = 1f / size.height
        if (replacesProjectChat) {
            if (handoffFraction >= pixel) return false
            handoffFraction = pixel
            return true
        }
        if (slotFraction >= pixel) return false
        slotFraction = pixel
        return true
    }

    suspend fun settle(exit: Boolean, keepAction: Boolean, onStep: (Boolean) -> Unit) =
        coroutineScope {
            launch {
                val exitOffset = if (fromStart) size.width.toFloat() else -size.width.toFloat()
                animate(
                    offset,
                    if (exit) exitOffset else 0f,
                    animationSpec = if (exit) swipeExit else swipeReturn,
                ) { value, _ ->
                    offset = value
                }
            }
            launch {
                animate(slotFraction, if (exit) 0f else 1f, animationSpec = swipeReturn) { value, _
                    ->
                    val previous = slotFraction
                    slotFraction = value
                    if (value != previous) onStep(value > previous)
                }
            }
            // If a sibling returns, give it back the space reserved for the Project action.
            val target = if (exit && !keepAction) 0f else 1f
            if (replacesProjectChat && handoffFraction != target)
                launch {
                    animate(handoffFraction, target, animationSpec = swipeReturn) { value, _ ->
                        val previous = handoffFraction
                        handoffFraction = value
                        if (value != previous) onStep(value > previous)
                    }
                }
            launch {
                animate(
                    opacity,
                    if (exit) 0f else 1f,
                    animationSpec = if (exit) swipeExit else swipeReturn,
                ) { value, _ ->
                    opacity = value
                }
            }
        }
}

internal data class SwipeReveal(val offset: Float = 0f, val ready: Boolean = false) {
    val layoutOffset = offset.roundToInt()

    val fromStart: Boolean
        get() = offset > 0f
}

private fun Offset.reachesSwipeThreshold(threshold: Float): Boolean =
    abs(x) >= maxOf(threshold, SwipeHorizontalRatio * abs(y))

// Consume the horizontal drag at touch slop so a ListItem cannot treat its release as a tap.
private suspend fun AwaitPointerEventScope.awaitRowSwipe(down: PointerInputChange) =
    awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
        if (change.id != down.id) return@awaitHorizontalTouchSlopOrCancellation
        val delta = change.position - down.position
        if (abs(delta.x) >= SwipeHorizontalRatio * abs(delta.y)) change.consume()
    }

internal fun Modifier.cancelClickOnRowSwipe(): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.type == PointerType.Touch) awaitRowSwipe(down)
        }
    }

private fun resistedSwipeOffset(drag: Float, start: Float, limit: Float): Float {
    val extra = abs(drag) - start
    if (extra <= 0f) return drag
    val remainingReveal = limit - start
    return (limit - remainingReveal * exp(-extra / remainingReveal)).withSign(drag)
}

@Composable
internal fun ChatRowSwipe(
    readAction: ChatRowAction?,
    archiveAction: ChatRowAction?,
    performAction: (ChatRowAction) -> Unit,
    modifier: Modifier = Modifier,
    activeSwipe: ChatSwipeTransition? = null,
    commitSwipe: ((ChatRowAction, Float, IntSize) -> Unit)? = null,
    content: @Composable (Modifier) -> Unit,
) =
    ListRowSwipe(
        startAction = readAction,
        endAction = archiveAction,
        performAction = performAction,
        modifier = modifier,
        label = { it.label(short = true) },
        icon = ChatRowAction::icon,
        committedAction = activeSwipe?.action,
        committedReveal = activeSwipe?.let { SwipeReveal(it.offset, ready = true) },
        onCommit = commitSwipe,
        content = content,
    )

@Composable
internal fun <T : Any> ListRowSwipe(
    startAction: T?,
    endAction: T?,
    performAction: (T) -> Unit,
    label: (T) -> Int,
    icon: (T) -> Int,
    modifier: Modifier = Modifier,
    committedAction: T? = null,
    committedReveal: SwipeReveal? = null,
    onCommit: ((T, Float, IntSize) -> Unit)? = null,
    content: @Composable (Modifier) -> Unit,
) {
    val action by rememberUpdatedState(performAction)
    val commit by rememberUpdatedState(onCommit)
    val hapticFeedback by rememberUpdatedState(LocalHapticFeedback.current)
    var reveal by remember { mutableStateOf(SwipeReveal()) }
    var settledAction by remember { mutableStateOf<T?>(null) }
    var returning by remember { mutableStateOf(false) }
    var windowX by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val view = LocalView.current
    val gestures = WindowInsets.systemGestures
    val leftEdge = gestures.getLeft(density, direction)
    val rightEdge = gestures.getRight(density, direction)
    val reducedMotion = rememberReducedMotion()
    val reducedMotionState by rememberUpdatedState(reducedMotion)
    LaunchedEffect(returning, reducedMotion) {
        if (returning) {
            if (reducedMotion) {
                settledAction = null
                reveal = SwipeReveal()
            } else {
                val keepReady = settledAction != null
                try {
                    animate(reveal.offset, 0f, animationSpec = swipeReturn) { value, _ ->
                        reveal = SwipeReveal(offset = value, ready = keepReady)
                    }
                } finally {
                    settledAction = null
                    reveal = SwipeReveal()
                }
            }
            returning = false
        }
    }
    val input =
        if (startAction == null && endAction == null) Modifier.cancelClickOnRowSwipe()
        else
            Modifier.pointerInput(startAction, endAction, direction, leftEdge, rightEdge) {
                val directionSign = if (direction == LayoutDirection.Ltr) 1f else -1f
                val threshold = 72.dp.toPx()
                val resistanceStart = swipeResistanceStart.toPx()
                val limit = swipeRevealLimit.toPx()
                fun actionOnSide(fromStart: Boolean): T? = if (fromStart) startAction else endAction

                fun updateReveal(delta: Offset) {
                    val logicalX = delta.x * directionSign
                    val next =
                        if (actionOnSide(logicalX > 0f) == null) SwipeReveal()
                        else
                            SwipeReveal(
                                resistedSwipeOffset(logicalX, resistanceStart, limit),
                                delta.reachesSwipeThreshold(threshold),
                            )
                    if (next.ready && (!reveal.ready || reveal.fromStart != next.fromStart)) {
                        hapticFeedback.performHapticFeedback(
                            HapticFeedbackType.GestureThresholdActivate,
                        )
                    }
                    reveal = next
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val x = windowX + down.position.x
                    if (
                        down.type != PointerType.Touch ||
                            x < leftEdge ||
                            x >= view.width - rightEdge
                    )
                        return@awaitEachGesture
                    val settling = returning
                    val start = awaitRowSwipe(down) ?: return@awaitEachGesture
                    if (settling) return@awaitEachGesture
                    try {
                        var lastDrag = start.position - down.position
                        updateReveal(lastDrag)
                        while (true) {
                            val change = awaitDragOrCancellation(down.id) ?: break
                            if (change.id != down.id) break
                            val delta = change.position - down.position
                            if (change.changedToUpIgnoreConsumed()) {
                                val releasedAction = actionOnSide(delta.x * directionSign > 0f)
                                val sameSide = delta.x * lastDrag.x > 0f
                                if (
                                    releasedAction != null &&
                                        sameSide &&
                                        delta.reachesSwipeThreshold(threshold)
                                ) {
                                    val offset = reveal.offset
                                    val onRelease = commit
                                    if (onRelease == null) {
                                        if (reducedMotionState) reveal = SwipeReveal()
                                        else settledAction = releasedAction
                                        action(releasedAction)
                                    } else {
                                        reveal = SwipeReveal()
                                        onRelease(releasedAction, offset, size)
                                    }
                                }
                                break
                            }
                            lastDrag = delta
                            updateReveal(lastDrag)
                            change.consume()
                        }
                    } finally {
                        if (reducedMotionState) {
                            settledAction = null
                            reveal = SwipeReveal()
                            returning = false
                        } else {
                            if (settledAction == null) reveal = reveal.copy(ready = false)
                            returning = reveal.offset != 0f
                        }
                    }
                }
            }
    val currentReveal = committedReveal ?: reveal
    val displaced = currentReveal.layoutOffset != 0
    Box(
        modifier
            .graphicsLayer {
                shape = CircleShape
                clip = displaced
            }
            .onGloballyPositioned { windowX = it.positionInWindow().x }
            .then(input),
    ) {
        val revealed =
            committedAction
                ?: settledAction
                ?: if (currentReveal.fromStart) startAction else endAction
        if (displaced && revealed != null) {
            key(currentReveal.fromStart) {
                SwipeActionReveal(
                    label(revealed),
                    icon(revealed),
                    currentReveal,
                    Modifier.matchParentSize(),
                )
            }
        }
        content(
            Modifier.offset { IntOffset(currentReveal.layoutOffset, 0) }
                .then(if (displaced) Modifier.clip(CircleShape) else Modifier),
        )
    }
}

@Composable
private fun SwipeActionReveal(
    @StringRes labelId: Int,
    @DrawableRes iconId: Int,
    reveal: SwipeReveal,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    // The first delivered drag sample can already clear the action threshold.
    val feedback = remember { Animatable(if (reducedMotion && reveal.ready) 1f else 0f) }
    LaunchedEffect(reveal.ready, reducedMotion) {
        val target = if (reveal.ready) 1f else 0f
        if (feedback.value != target) {
            if (reducedMotion) feedback.snapTo(target)
            else feedback.animateTo(target, swipeFeedback)
        }
    }
    val progress = if (reducedMotion) (if (reveal.ready) 1f else 0f) else feedback.value
    val foreground = lerp(colors.onSecondaryContainer, colors.onPrimary, progress)
    val label = stringResource(labelId)
    val icon: @Composable () -> Unit = {
        Icon(
            painterResource(iconId),
            contentDescription = null,
            tint = foreground,
            modifier =
                Modifier.size(ChatListLeadingIconSize).graphicsLayer {
                    val scale = 1f + .12f * progress
                    scaleX = scale
                    scaleY = scale
                },
        )
    }
    Row(
        modifier
            .drawWithContent {
                // Use the same physical edge as the row's rounded, layout-relative offset.
                val width = abs(reveal.layoutOffset).toFloat().coerceAtMost(size.width)
                val fromLeft = reveal.fromStart == (layoutDirection == LayoutDirection.Ltr)
                val left = if (fromLeft) 0f else size.width - width
                // Paint through the moving cap without tinting the opposite antialiased edge.
                val fillWidth = (width + size.minDimension / 2f).coerceAtMost(size.width)
                drawRect(
                    color = lerp(colors.secondaryContainer, colors.primary, progress),
                    topLeft = Offset(if (fromLeft) 0f else size.width - fillWidth, 0f),
                    size = Size(fillWidth, size.height),
                )
                clipRect(left = left, right = left + width) { this@drawWithContent.drawContent() }
            }
            .padding(ListItemDefaults.ContentPadding)
            // Measure the entire label so even a very long one cannot displace the end icon.
            .wrapContentWidth(
                align = if (reveal.fromStart) Alignment.Start else Alignment.End,
                unbounded = true,
            )
            .clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(ChatListLeadingIconGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (reveal.fromStart) icon()
        Text(
            label,
            color = foreground,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            softWrap = false,
        )
        if (!reveal.fromStart) icon()
    }
}
