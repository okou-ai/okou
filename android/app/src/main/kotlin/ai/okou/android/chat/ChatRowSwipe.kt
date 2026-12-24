package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitDragOrCancellation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/** An iOS swipe action: an icon-only capsule, 16 dp around its glyph, 8 dp from its neighbour. */
private val swipeCapsuleWidth = OkouIconSize.standard + OkouSpace.lg * 2
private val swipeActionGap = OkouSpace.sm
private const val SwipeHorizontalRatio = 1.5f
/** As an iOS full swipe: released past half the row, the side's first action commits. */
private const val FullSwipeShare = 0.5f
/** Large text makes the capsules taller and wider; a full swipe stays within the row's reach. */
private const val FullSwipeLimit = 0.8f
/** A release this fast opens or closes the row in the fling's direction, wherever it stands. */
private val swipeFlingSpeed = 400.dp
/**
 * Rows settle in the inbox's 250 ms, decelerating from the finger or from a reversed slot rather
 * than easing in, so a row that changes course mid-flight never stalls.
 */
private val swipeSettle = tween<Float>(OkouMotion.transitionMillis, easing = OkouMotion.standard)
private val swipeFeedback = OkouMotion.press<Float>()

/** A capsule is never narrower than the row is tall, so a taller row keeps a round end. */
private fun Density.swipeCapsule(height: Int): Float =
    maxOf(swipeCapsuleWidth.toPx(), height.toFloat())

/** Resolves a node's [LayoutCoordinates] lazily on gesture events without layout/scroll hooks. */
private class CoordinatesRef {
    var node: Modifier.Node? = null

    val coordinates: LayoutCoordinates?
        get() = node?.takeIf { it.isAttached }?.requireLayoutCoordinates()
}

private data class CoordinatesRefElement(private val ref: CoordinatesRef) :
    ModifierNodeElement<CoordinatesRefNode>() {
    override fun create(): CoordinatesRefNode = CoordinatesRefNode(ref)

    override fun update(node: CoordinatesRefNode) {
        node.update(ref)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "swipeCoordinatesRef"
    }
}

private class CoordinatesRefNode(private var ref: CoordinatesRef) : Modifier.Node() {
    override val shouldAutoInvalidate: Boolean = false

    override fun onAttach() {
        ref.node = this
    }

    override fun onDetach() {
        if (ref.node === this) ref.node = null
    }

    fun update(next: CoordinatesRef) {
        if (ref === next) return
        if (ref.node === this) ref.node = null
        ref = next
        if (isAttached) ref.node = this
    }
}

private fun Modifier.trackCoordinates(ref: CoordinatesRef): Modifier =
    this then CoordinatesRefElement(ref)

private fun View.isInSystemGestureEdge(windowX: Float): Boolean {
    val insets =
        ViewCompat.getRootWindowInsets(this)?.getInsets(WindowInsetsCompat.Type.systemGestures())
    val leftEdge = insets?.left ?: 0
    val rightEdge = insets?.right ?: 0
    return windowX < leftEdge || windowX >= width - rightEdge
}

private class SwipeRowInput<T : Any> {
    var startAction: T? = null
    var endAction: T? = null
    var secondaryEndAction: T? = null
    var direction: LayoutDirection = LayoutDirection.Ltr
    var view: View? = null
    var hapticFeedback: HapticFeedback? = null
    var reducedMotion: Boolean = false
    var group: SwipeRowGroup? = null
    var performAction: (T) -> Unit = {}
    var onCommit: ((T, Float, IntSize) -> Unit)? = null
    var lastSize: IntSize = IntSize.Zero
    val coordinates = CoordinatesRef()
}

internal class ChatSwipeTransition(
    val thread: ConfirmedChat,
    val action: ChatRowAction,
    val leavesFilter: Boolean,
    initialOffset: Float,
    val size: IntSize,
    val wasLastProjectChild: Boolean,
) {
    internal val fromStart = action == ChatRowAction.MarkRead || action == ChatRowAction.MarkUnread

    var offset by mutableFloatStateOf(initialOffset)
        private set

    var slotFraction by mutableFloatStateOf(1f)
        private set

    private var opacity by mutableFloatStateOf(1f)

    fun alpha(): Float = opacity

    fun keepVisibleSlot(): Boolean {
        val pixel = 1f / size.height
        if (slotFraction >= pixel) return false
        slotFraction = pixel
        return true
    }

    /** Moves the row, its slot and its fade on one 250 ms progress, as every inbox row moves. */
    suspend fun settle(exit: Boolean, onStep: (Boolean) -> Unit) {
        val offsetFrom = offset
        val offsetTo =
            when {
                !exit -> 0f
                fromStart -> size.width.toFloat()
                else -> -size.width.toFloat()
            }
        val slotFrom = slotFraction
        val slotTo = if (exit) 0f else 1f
        val opacityFrom = opacity
        val opacityTo = if (exit) 0f else 1f
        animate(0f, 1f, animationSpec = swipeSettle) { progress, _ ->
            offset = lerp(offsetFrom, offsetTo, progress)
            opacity = lerp(opacityFrom, opacityTo, progress)
            val slot = lerp(slotFrom, slotTo, progress)
            if (slot != slotFraction) {
                val growing = slot > slotFraction
                slotFraction = slot
                onStep(growing)
            }
        }
    }
}

/**
 * The open row of a list, as iOS keeps one: a row that opens or starts a swipe closes the one open
 * before it, and scrolling the list or touching it elsewhere closes it.
 */
@Stable
internal class SwipeRowGroup {
    private var currentOpen: Any? = null
    private var closeOpenRow: (() -> Unit)? = null

    var open: Any?
        get() = currentOpen
        set(value) {
            if (currentOpen === value) return
            val previousClose = closeOpenRow
            currentOpen = value
            if (value == null) {
                closeOpenRow = null
                openRow = null
            }
            previousClose?.invoke()
        }

    /** Where the open row stands, in the root. */
    var openRow: LayoutCoordinates? = null

    fun claim(token: Any, coordinates: LayoutCoordinates?, onClose: () -> Unit) {
        val previousClose = if (currentOpen !== token) closeOpenRow else null
        currentOpen = token
        openRow = coordinates
        closeOpenRow = onClose
        previousClose?.invoke()
    }

    fun release(token: Any) {
        if (currentOpen === token) {
            currentOpen = null
            closeOpenRow = null
            openRow = null
        }
    }
}

internal val LocalSwipeRowGroup = compositionLocalOf<SwipeRowGroup?> { null }

@Composable
internal fun ProvideSwipeRowGroup(listState: LazyListState, content: @Composable () -> Unit) {
    val group = remember(listState) { SwipeRowGroup() }
    LaunchedEffect(group) {
        snapshotFlow { listState.isScrollInProgress }.collect { if (it) group.open = null }
    }
    CompositionLocalProvider(LocalSwipeRowGroup provides group) {
        Box(Modifier.closeSwipeRowOnTouchElsewhere(group), propagateMinConstraints = true) {
            content()
        }
    }
}

/**
 * As on iOS, a touch beside the open row closes it, and a tap that does so opens nothing. A drag
 * goes on to scroll the list or swipe the row under it.
 */
@Composable
internal fun Modifier.closeSwipeRowOnTouchElsewhere(group: SwipeRowGroup): Modifier {
    val list = remember { CoordinatesRef() }
    return trackCoordinates(list).pointerInput(group) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (group.open == null) return@awaitEachGesture
            val touched = list.coordinates?.localToRoot(down.position)
            val row = group.openRow?.takeIf { it.isAttached }?.boundsInRoot()
            if (touched == null || row?.contains(touched) == true) return@awaitEachGesture
            group.open = null
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val moved =
                    event.changes.any {
                        (it.position - down.position).getDistance() > viewConfiguration.touchSlop
                    }
                if (moved) return@awaitEachGesture
                if (event.changes.all { it.changedToUpIgnoreConsumed() }) {
                    event.changes.forEach { it.consume() }
                    return@awaitEachGesture
                }
            }
        }
    }
}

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

/**
 * A chat's swipe actions, as the iOS sidebar lists them: read state from the start edge, Archive
 * and then Delete from the end edge. A full swipe commits read state or Archive.
 */
@Composable
internal fun ChatRowSwipe(
    readAction: ChatRowAction?,
    archiveAction: ChatRowAction?,
    performAction: (ChatRowAction) -> Unit,
    modifier: Modifier = Modifier,
    activeSwipe: ChatSwipeTransition? = null,
    commitSwipe: ((ChatRowAction, Float, IntSize) -> Unit)? = null,
    deleteAction: ChatRowAction? = null,
    reducedMotion: Boolean = rememberReducedMotion(),
    content: @Composable (Modifier) -> Unit,
) =
    ListRowSwipe(
        startAction = readAction,
        endAction = archiveAction,
        performAction = performAction,
        modifier = modifier,
        label = { it.label(short = true) },
        icon = ChatRowAction::icon,
        // As on iOS: read state in the running sky, archive in the brand's dark gray and Delete in
        // the system red.
        startTint = LocalOkouColors.current.swipeReadState,
        endTint = LocalOkouColors.current.swipeNeutral,
        secondaryEndAction = deleteAction,
        committedAction = activeSwipe?.action,
        committedOffset = activeSwipe?.let { it::offset },
        committedFromStart = activeSwipe?.fromStart == true,
        onCommit = commitSwipe,
        reducedMotion = reducedMotion,
        content = content,
    )

/**
 * A row that swipes open to its actions and rests there, as an iOS list row does. A tap on an
 * action performs it; a tap on the row, a scroll or another row's swipe closes it. Dragged past
 * half the row, the side's first action takes the whole reveal and commits on release. [onCommit]
 * takes over a committed row's motion; without it the row returns here.
 */
@Composable
internal fun <T : Any> ListRowSwipe(
    startAction: T?,
    endAction: T?,
    performAction: (T) -> Unit,
    label: (T) -> Int,
    icon: (T) -> Int,
    modifier: Modifier = Modifier,
    startTint: Color = LocalOkouColors.current.swipeNeutral,
    endTint: Color = LocalOkouColors.current.swipeNeutral,
    secondaryEndAction: T? = null,
    secondaryEndTint: Color = LocalOkouColors.current.swipeDestructive,
    committedAction: T? = null,
    committedOffset: (() -> Float)? = null,
    committedFromStart: Boolean = false,
    onCommit: ((T, Float, IntSize) -> Unit)? = null,
    reducedMotion: Boolean = rememberReducedMotion(),
    content: @Composable (Modifier) -> Unit,
) {
    val revealOffset = remember { mutableFloatStateOf(0f) }
    var revealDisplaced by remember { mutableStateOf(false) }
    var revealFromStart by remember { mutableStateOf(false) }
    var revealReady by remember { mutableStateOf(false) }
    // An action committed here, still drawn while the row returns.
    var settledAction by remember { mutableStateOf<T?>(null) }
    var settleTarget by remember { mutableStateOf<Float?>(null) }
    var dragging by remember { mutableStateOf(false) }
    val group = LocalSwipeRowGroup.current
    val token = remember { Any() }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val view = LocalView.current
    val hapticFeedback = LocalHapticFeedback.current
    val inputState = remember { SwipeRowInput<T>() }
    SideEffect {
        inputState.startAction = startAction
        inputState.endAction = endAction
        inputState.secondaryEndAction = secondaryEndAction
        inputState.direction = direction
        inputState.view = view
        inputState.hapticFeedback = hapticFeedback
        inputState.reducedMotion = reducedMotion
        inputState.group = group
        inputState.performAction = performAction
        inputState.onCommit = onCommit
    }

    fun setReveal(offset: Float, ready: Boolean = false) {
        revealOffset.floatValue = offset
        val displacedNow = offset.roundToInt() != 0
        if (revealDisplaced != displacedNow) revealDisplaced = displacedNow
        if (offset != 0f) {
            val start = offset > 0f
            if (revealFromStart != start) revealFromStart = start
        }
        if (revealReady != ready) revealReady = ready
    }

    fun close() {
        if (revealOffset.floatValue != 0f && settledAction == null) settleTarget = 0f
        inputState.group?.release(token)
    }

    fun claimOpen() {
        inputState.group?.claim(token, inputState.coordinates.coordinates) {
            if (!dragging) close()
        }
    }

    fun commitAction(committed: T) {
        val offset = revealOffset.floatValue
        val onRelease = inputState.onCommit
        val rowSize = inputState.coordinates.coordinates?.size ?: inputState.lastSize
        inputState.group?.release(token)
        if (onRelease == null) {
            if (inputState.reducedMotion) setReveal(0f)
            else {
                settledAction = committed
                setReveal(offset, ready = true)
                settleTarget = 0f
            }
            inputState.performAction(committed)
        } else {
            setReveal(0f)
            onRelease(committed, offset, rowSize)
        }
    }

    if (settleTarget != null) {
        LaunchedEffect(settleTarget, reducedMotion) {
            val target = settleTarget ?: return@LaunchedEffect
            val keepReady = settledAction != null
            if (!reducedMotion) {
                animate(revealOffset.floatValue, target, animationSpec = swipeSettle) { value, _ ->
                    setReveal(value, ready = keepReady)
                }
            }
            setReveal(target)
            if (target == 0f) settledAction = null
            settleTarget = null
        }
    }
    if (group != null && (revealDisplaced || dragging)) {
        DisposableEffect(group) { onDispose { group.release(token) } }
    }
    // A row whose actions went away (a pending change, an open menu) cannot stay open.
    val openSideGone =
        revealDisplaced &&
            settledAction == null &&
            !dragging &&
            settleTarget == null &&
            (if (revealFromStart) startAction == null else endAction == null)
    if (openSideGone) {
        LaunchedEffect(Unit) { close() }
    }

    val hasActions = startAction != null || endAction != null
    val input =
        if (!hasActions) Modifier.cancelClickOnRowSwipe()
        else
            Modifier.pointerInput(Unit) {
                val flingSpeed = swipeFlingSpeed.toPx()
                fun actionsOnSide(fromStart: Boolean): List<T> =
                    when {
                        fromStart -> listOfNotNull(inputState.startAction)
                        inputState.endAction == null -> emptyList()
                        else -> listOfNotNull(inputState.endAction, inputState.secondaryEndAction)
                    }

                fun openOffset(fromStart: Boolean): Float {
                    val count = actionsOnSide(fromStart).size
                    val width = count * (swipeCapsule(size.height) + swipeActionGap.toPx())
                    return if (fromStart) width else -width
                }

                fun fullSwipe(fromStart: Boolean): Float =
                    maxOf(
                        size.width * FullSwipeShare,
                        minOf(
                            abs(openOffset(fromStart)) + swipeCapsule(size.height),
                            size.width * FullSwipeLimit,
                        ),
                    )

                fun updateReveal(base: Float, drag: Offset, directionSign: Float) {
                    val raw = base + drag.x * directionSign
                    val fromStart = raw > 0f
                    val previousReady = revealReady
                    val previousFromStart = revealFromStart
                    if (raw == 0f || actionsOnSide(fromStart).isEmpty()) {
                        setReveal(0f, ready = false)
                        return
                    }
                    val width = size.width.toFloat()
                    val offset = raw.coerceIn(-width, width)
                    val nextReady =
                        abs(offset) >= fullSwipe(fromStart) &&
                            abs(drag.x) >= SwipeHorizontalRatio * abs(drag.y)
                    if (nextReady && (!previousReady || previousFromStart != fromStart)) {
                        inputState.hapticFeedback?.performHapticFeedback(
                            HapticFeedbackType.GestureThresholdActivate,
                        )
                    }
                    setReveal(offset, ready = nextReady)
                }

                fun release(velocity: Float) {
                    val offset = revealOffset.floatValue
                    val fromStart = offset > 0f
                    val first = actionsOnSide(fromStart).firstOrNull()
                    when {
                        first == null || offset == 0f -> close()
                        revealReady -> commitAction(first)
                        else -> {
                            val open = openOffset(fromStart)
                            val outward = if (fromStart) velocity else -velocity
                            val opens =
                                if (abs(velocity) >= flingSpeed) outward > 0f
                                else abs(offset) >= abs(open) / 2f
                            if (opens) {
                                claimOpen()
                                settleTarget = open
                            } else close()
                        }
                    }
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val hostView = inputState.view
                    val windowX =
                        (inputState.coordinates.coordinates?.positionInWindow()?.x ?: 0f) +
                            down.position.x
                    if (
                        down.type != PointerType.Touch ||
                            (hostView != null && hostView.isInSystemGestureEdge(windowX))
                    ) {
                        return@awaitEachGesture
                    }
                    val settling = settleTarget != null
                    val start = awaitRowSwipe(down) ?: return@awaitEachGesture
                    if (settling) return@awaitEachGesture
                    inputState.lastSize = size
                    val base = revealOffset.floatValue
                    val directionSign = if (inputState.direction == LayoutDirection.Ltr) 1f else -1f
                    claimOpen()
                    dragging = true
                    val velocity = VelocityTracker()
                    velocity.addPointerInputChange(down)
                    velocity.addPointerInputChange(start)
                    var released = false
                    try {
                        updateReveal(base, start.position - down.position, directionSign)
                        while (true) {
                            val change = awaitDragOrCancellation(down.id) ?: break
                            if (change.id != down.id) break
                            velocity.addPointerInputChange(change)
                            if (change.changedToUpIgnoreConsumed()) {
                                released = true
                                dragging = false
                                release(velocity.calculateVelocity().x * directionSign)
                                break
                            }
                            updateReveal(base, change.position - down.position, directionSign)
                            change.consume()
                        }
                    } finally {
                        dragging = false
                        if (!released) {
                            setReveal(revealOffset.floatValue, ready = false)
                            close()
                        }
                    }
                }
            }
    val displaced = committedOffset != null || revealDisplaced
    val fromStart = if (committedOffset != null) committedFromStart else revealFromStart
    val ready = committedOffset != null || revealReady
    val resting =
        committedOffset == null &&
            settledAction == null &&
            !dragging &&
            settleTarget == null &&
            revealDisplaced
    val currentOffsetPx: () -> Int =
        if (committedOffset != null) {
            { committedOffset().roundToInt() }
        } else {
            { revealOffset.floatValue.roundToInt() }
        }
    Box(
        modifier
            .trackCoordinates(inputState.coordinates)
            .then(input)
            .then(if (displaced) Modifier.clip(CircleShape) else Modifier),
    ) {
        val revealed: List<T> =
            (committedAction ?: settledAction)?.let { listOf(it) }
                ?: when {
                    fromStart -> listOfNotNull(startAction)
                    endAction == null -> emptyList()
                    else -> listOfNotNull(endAction, secondaryEndAction)
                }
        if (displaced && revealed.isNotEmpty()) {
            val rowHeight =
                inputState.coordinates.coordinates?.size?.height ?: inputState.lastSize.height
            key(fromStart) {
                SwipeActions(
                    revealed,
                    label,
                    icon,
                    tints = if (fromStart) listOf(startTint) else listOf(endTint, secondaryEndTint),
                    fromStart = fromStart,
                    ready = ready,
                    offsetPx = currentOffsetPx,
                    capsuleWidth = with(density) { swipeCapsule(rowHeight).toDp() },
                    resting = resting,
                    reducedMotion = reducedMotion,
                    onAction = { tapped ->
                        if (tapped == revealed.first()) commitAction(tapped)
                        else {
                            inputState.performAction(tapped)
                            close()
                        }
                    },
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        content(
            Modifier.offset { IntOffset(currentOffsetPx(), 0) }
                .then(if (displaced) Modifier.clip(CircleShape) else Modifier),
        )
        if (resting) {
            // As on iOS, a tap on an open row closes it rather than opening it.
            Box(
                Modifier.matchParentSize()
                    .offset { IntOffset(revealOffset.floatValue.roundToInt(), 0) }
                    .pointerInput(Unit) { detectTapGestures(onTap = { close() }) },
            )
        }
    }
}

@Composable
private fun <T : Any> SwipeActions(
    actions: List<T>,
    label: (T) -> Int,
    icon: (T) -> Int,
    tints: List<Color>,
    fromStart: Boolean,
    ready: Boolean,
    offsetPx: () -> Int,
    capsuleWidth: Dp,
    resting: Boolean,
    reducedMotion: Boolean,
    onAction: (T) -> Unit,
    modifier: Modifier,
) {
    // The first delivered drag sample can already clear the full-swipe threshold.
    val feedback = remember { Animatable(if (reducedMotion && ready) 1f else 0f) }
    LaunchedEffect(ready, reducedMotion) {
        val target = if (ready) 1f else 0f
        if (feedback.value != target) {
            if (reducedMotion) feedback.snapTo(target)
            else feedback.animateTo(target, swipeFeedback)
        }
    }
    val glyph = LocalOkouColors.current.tokens.onFilled
    val painters = actions.map { painterResource(icon(it)) }
    Box(
        modifier.drawBehind {
            val armed = if (reducedMotion) (if (ready) 1f else 0f) else feedback.value
            drawSwipeActions(painters, tints, glyph, fromStart, offsetPx(), armed)
        },
    ) {
        if (resting) {
            // The open row's capsules, in their drawn places; the first stays at the outer edge.
            Row(
                Modifier.align(if (fromStart) Alignment.CenterStart else Alignment.CenterEnd)
                    .fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(swipeActionGap),
            ) {
                for (action in if (fromStart) actions else actions.asReversed()) {
                    val name = stringResource(label(action))
                    Box(
                        Modifier.fillMaxHeight()
                            .width(capsuleWidth)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { onAction(action) }
                            .semantics { contentDescription = name },
                    )
                }
            }
        }
    }
}

/**
 * Draws a side's capsules in the revealed strip, the first at the outer edge. Short of the open
 * width they grow from dots with their gaps; past it they stretch; armed, the first covers the
 * strip and keeps its glyph beside the row, as an iOS full swipe does. Icons only, as iOS and
 * Messages draw them; each action keeps its label as its name.
 */
private fun DrawScope.drawSwipeActions(
    painters: List<Painter>,
    tints: List<Color>,
    glyph: Color,
    fromStart: Boolean,
    layoutOffset: Int,
    armed: Float,
) {
    // Use the same physical edge as the row's rounded, layout-relative offset.
    val revealed = abs(layoutOffset).toFloat().coerceAtMost(size.width)
    if (revealed <= 0f) return
    val count = painters.size
    val height = size.height
    val capsule = swipeCapsule(height.roundToInt())
    val open = count * (capsule + swipeActionGap.toPx())
    val gap = swipeActionGap.toPx() * (revealed / open).coerceAtMost(1f)
    val slot = revealed / count
    val fromLeft = fromStart == (layoutDirection == LayoutDirection.Ltr)
    val iconSize = OkouIconSize.standard.toPx()
    for (index in count - 1 downTo 0) {
        val outer = index * slot
        val length = (if (index == 0) lerp(slot, revealed, armed) else slot) - gap
        if (length <= 0f) continue
        val thickness = minOf(length, height)
        val left = if (fromLeft) outer else size.width - outer - length
        drawRoundRect(
            tints.getOrElse(index) { tints.last() },
            topLeft = Offset(left, (height - thickness) / 2f),
            size = Size(length, thickness),
            cornerRadius = CornerRadius(thickness / 2f),
        )
        val alpha = ((thickness - iconSize) / iconSize).coerceIn(0f, 1f)
        if (alpha > 0f) {
            val centered = outer + length / 2f
            val besideRow = maxOf(centered, outer + length - capsule / 2f)
            val center = if (index == 0) lerp(centered, besideRow, armed) else centered
            val x = if (fromLeft) center else size.width - center
            translate(x - iconSize / 2f, (height - iconSize) / 2f) {
                with(painters[index]) {
                    draw(Size(iconSize, iconSize), alpha, ColorFilter.tint(glyph))
                }
            }
        }
    }
}
