package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.lerp
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * One message on its way from the composer to its bubble, as iOS `ConversationSendTransition`.
 *
 * The flying text, the transcript moving up under it and the composer folding behind it all read
 * [fraction], so they leave and land together whatever a frame costs. The conversation page owns
 * one instance; editors outside a conversation have none and send without a flight.
 */
@Stable
internal class SendMotion {
    /** The message in flight, from the tap on Send until it rests in the transcript. */
    var flight: SendFlight? by mutableStateOf(null)
        private set

    /** The one progress of a send, eased: 0 in the composer and 1 in the bubble. */
    var fraction by mutableFloatStateOf(1f)
        private set

    /** Counts departures, so a new send restarts the clock and a landing does not. */
    var departures by mutableIntStateOf(0)
        private set

    /** The transcript is on its way to the message, so it counts as being at its end. */
    var movesList by mutableStateOf(false)
        private set

    private var activityAlpha by mutableFloatStateOf(1f)
    private var follow: ((Float) -> Unit)? = null

    /** The editor's text as it is laid out and placed now, for [takeOff]. */
    internal var source: LayoutCoordinates? = null
    internal var sourceText: () -> TextLayoutResult? = { null }
    internal var sourceExpansion: () -> Float = { 0f }

    /** The newest local message the transcript shows; the next one to appear is the one sent. */
    internal var shownMessageId: String? = null

    /** How far the transcript still has to move up; the bubble will rest this much higher. */
    internal var remainingScroll = 0f
        private set

    /** The activity line waits for the message above it to land, then fades in. */
    val activityRow =
        object : RowEntrance {
            override val entered
                get() = activityAlpha
        }

    /**
     * Call right before the draft becomes a message. Only a message that is [plainText] flies; one
     * with files, quotes or mentions looks different in its bubble. A send that [opensConversation]
     * waits for the page its first message creates.
     */
    fun takeOff(plainText: Boolean, opensConversation: Boolean) {
        flight =
            SendFlight(
                if (plainText) departure() else null,
                composerExpansion(false),
                opensConversation,
                shownMessageId,
            )
        fraction = 0f
        release()
        departures++
    }

    private fun departure(): Departure? {
        val editor = source?.takeIf { it.isAttached } ?: return null
        val text = sourceText() ?: return null
        val content = text.layoutInput.text
        if (content.isBlank() || content.length > LongestFlyingText) return null
        val left = (0 until text.lineCount).minOf(text::getLineLeft)
        val right = (0 until text.lineCount).maxOf(text::getLineRight)
        val height = minOf(text.size.height, editor.size.height)
        return Departure(
            text,
            Rect(
                editor.localToWindow(Offset(left, 0f)),
                Size(right - left, height.toFloat()),
            ),
        )
    }

    /** Whether this send brings [messageId] in, so that no other entrance should. */
    fun carries(messageId: String?): Boolean {
        val current = flight ?: return false
        return messageId != null &&
            if (current.messageId == null) messageId != current.previousMessageId
            else messageId == current.messageId
    }

    /** A message with no text to fly (files, a voice clip, a very long draft) fades in instead. */
    fun entrance(messageId: String): RowEntrance? =
        if (!carries(messageId)) null
        else
            object : RowEntrance {
                override val entered: Float
                    get() {
                        val current = flight ?: return 1f
                        val fades = current.messageId == messageId && current.departure == null
                        return if (fades) fraction else 1f
                    }
            }

    /** Names the message the flight is for, before its bubble is laid out. True the first time. */
    fun claim(messageId: String): Boolean {
        val current = flight?.takeIf { it.messageId == null } ?: return false
        current.messageId = messageId
        movesList = true
        activityAlpha = 0f
        return true
    }

    /** The transcript holds its old position and is ready to move with the flight. */
    internal fun begin(distance: Float, move: (Float) -> Unit) {
        remainingScroll = distance
        follow = { fraction ->
            remainingScroll = distance * (1f - fraction)
            move(remainingScroll)
        }
        flight?.ready?.complete(true)
    }

    /** A reader's own scroll takes the transcript back; the text still finds its bubble. */
    internal fun release() {
        movesList = false
        follow = null
        remainingScroll = 0f
    }

    /**
     * How open the composer is: a send folds it with the text, and otherwise it moves by itself.
     */
    fun composerExpansion(open: Boolean): Float =
        flight?.let { lerp(it.expansion, if (open) 1f else 0f, fraction) } ?: sourceExpansion()

    /** The empty editor's hint waits until the text has cleared it. */
    fun hintAlpha(): Float =
        if (flight?.departure == null) 1f else (fraction * 2f - 1f).coerceIn(0f, 1f)

    /** The bubble stays empty until the text reaches it. */
    fun holdsBubble(messageId: String): Boolean =
        flight?.let { it.messageId == messageId && it.departure != null } == true

    internal suspend fun run() {
        val current = flight ?: return
        try {
            try {
                current.awaitReady()
                animate(
                    0f,
                    1f,
                    animationSpec =
                        if (current.departure != null) OkouMotion.send() else OkouMotion.composer(),
                ) { value, _ ->
                    fraction = value
                    follow?.invoke(value)
                }
            } finally {
                current.landed.complete(Unit)
                // A second send takes over the clock before the first has landed.
                if (flight === current) {
                    fraction = 1f
                    flight = null
                    release()
                }
            }
            // Input that joined the queue left the activity line alone.
            animate(
                activityAlpha,
                1f,
                animationSpec = tween(OkouMotion.activityMillis, easing = OkouMotion.pressEasing),
            ) { value, _ ->
                activityAlpha = value
            }
        } finally {
            if (flight == null) activityAlpha = 1f
        }
    }

    /** Input that only joins the queue never gets a bubble here, but its composer still folds. */
    private suspend fun SendFlight.awaitReady() = coroutineScope {
        val patience = launch {
            repeat(if (opensConversation) NewPageFrames else SamePageFrames) { withFrameNanos {} }
            ready.complete(false)
        }
        ready.await()
        patience.cancel()
    }

    private companion object {
        /** Beyond this the text would take longer to lay out than to fly. */
        const val LongestFlyingText = 1_000
        const val SamePageFrames = 6
        const val NewPageFrames = 45
    }
}

/** The editor's text and where it stood, in window pixels. */
internal class Departure(val text: TextLayoutResult, val bounds: Rect)

@Stable
internal class SendFlight(
    val departure: Departure?,
    val expansion: Float,
    val opensConversation: Boolean,
    val previousMessageId: String?,
) {
    var messageId: String? by mutableStateOf(null)
    internal var bubble: LayoutCoordinates? = null
    internal val ready = CompletableDeferred<Boolean>()
    internal val landed = CompletableDeferred<Unit>()
}

internal val LocalSendMotion = staticCompositionLocalOf<SendMotion?> { null }

/** The identity a sent message keeps from the tap until its confirmed copy replaces it. */
internal val HistoryMessage.sendIdentity: String
    get() = inputOriginId ?: id

/**
 * Marks the editor's [text] itself, without its padding, as where a sent message starts, in a
 * composer whose own animation is at [expansion]. Once the text has left, the editor stops drawing
 * it before the draft is cleared.
 */
internal fun Modifier.sendSource(
    motion: SendMotion?,
    expansion: () -> Float,
    text: () -> TextLayoutResult?,
): Modifier =
    if (motion == null) this
    else
        onPlaced {
            motion.source = it
            motion.sourceText = text
            motion.sourceExpansion = expansion
        }
            .graphicsLayer {
                val left = motion.flight?.departure?.text?.layoutInput?.text
                alpha = if (left != null && left == text()?.layoutInput?.text) 0f else 1f
            }

/** The empty editor's hint, which waits until the text on its way out has cleared it. */
internal fun Modifier.sendHint(motion: SendMotion?): Modifier =
    if (motion == null) this else graphicsLayer { alpha = motion.hintAlpha() }

/** Marks a sent message's bubble as where its text lands. */
internal fun Modifier.sendDestination(motion: SendMotion?, messageId: String): Modifier =
    if (motion == null) this
    else
        onPlaced { bubble ->
            motion.flight?.let { if (it.messageId == messageId) it.bubble = bubble }
        }
            .graphicsLayer { alpha = if (motion.holdsBubble(messageId)) 0f else 1f }

/**
 * Draws the text in flight over the page and runs its clock. Place it after everything the text
 * crosses; it takes no room.
 */
@Composable
internal fun SendFlightOverlay(motion: SendMotion) {
    LaunchedEffect(motion, motion.departures) { motion.run() }
    val flight = motion.flight ?: return
    val departure = flight.departure ?: return
    val measurer = rememberTextMeasurer(cacheSize = 1)
    val landingStyle = MaterialTheme.typography.userMessageBody
    val ink = MaterialTheme.colorScheme.onSurface
    val fill = LocalOkouColors.current.tokens.gray200
    var page by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Box(
        Modifier.size(0.dp)
            .onPlaced { page = it }
            .clearAndSetSemantics {}
            .drawBehind {
                val origin = page?.takeIf { it.isAttached } ?: return@drawBehind
                val fraction = motion.fraction
                val inset = UserBubbleInset.toPx()
                val start =
                    departure.bounds.translate(origin.windowToLocal(Offset.Zero)).inflate(inset)
                val end =
                    flight.bubble
                        ?.takeIf { it.isAttached }
                        ?.let { origin.localBoundingBoxOf(it, clipBounds = false) }
                        ?.translate(0f, -motion.remainingScroll)
                val frame = if (end == null) start else lerp(start, end, fraction)
                val text =
                    measurer.measure(
                        departure.text.layoutInput.text,
                        lerp(departure.text.layoutInput.style, landingStyle, fraction)
                            .copy(color = ink),
                        constraints =
                            Constraints(
                                maxWidth = ceil(frame.width - 2 * inset).toInt().coerceAtLeast(1),
                            ),
                    )
                val early = (fraction * 2f).coerceAtMost(1f)
                if (end != null)
                    drawRoundRect(
                        fill,
                        frame.topLeft,
                        frame.size,
                        CornerRadius(OkouRadius.chat.toPx()),
                        alpha = early,
                    )
                clipRect(frame.left, frame.top, frame.right, frame.bottom) {
                    drawText(
                        text,
                        topLeft = frame.topLeft + Offset(inset, inset),
                        // Without a bubble to reach, the text leaves where it stood.
                        alpha = if (end == null) 1f - early else 1f,
                    )
                }
            },
    )
}

/**
 * Keeps the rows above an arriving message where they are, before the list is next measured. The
 * message starts under the lower edge, and [moveWithSend] then brings it up.
 */
internal fun LazyListState.holdRowsAbove(index: Int, key: Any, restingOffset: Int) {
    val offset = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.offset
    requestScrollToItem(index, -(offset ?: restingOffset))
}

/** Moves the transcript to its end on the send's own progress, until the message lands. */
internal suspend fun LazyListState.moveWithSend(motion: SendMotion) {
    val flight = motion.flight ?: return scrollToItem(0)
    try {
        scroll {
            var rest = -measureScrollTo(this@moveWithSend, 0)
            motion.begin(rest) { remaining ->
                scrollBy(remaining - rest)
                rest = remaining
            }
            flight.landed.await()
        }
    } finally {
        // After a gesture or on a new page the flight must not wait for this list.
        motion.release()
        flight.ready.complete(true)
    }
}

/**
 * Glides to the row at [index], which then rests on the lower edge. From far back it starts close
 * to the row, so that a long conversation does not rush past.
 */
internal suspend fun LazyListState.glideTo(index: Int) {
    if (abs(firstVisibleItemIndex - index) > GlidingRows)
        scrollToItem(index, layoutInfo.viewportSize.height)
    scroll {
        val distance = measureScrollTo(this@glideTo, index)
        var travelled = 0f
        animate(0f, distance, animationSpec = OkouMotion.transition()) { value, _ ->
            travelled += scrollBy(value - travelled)
        }
    }
    // A reply that grew on the way has moved the row.
    if (firstVisibleItemIndex != index || firstVisibleItemScrollOffset != 0) scrollToItem(index)
}

private const val GlidingRows = 8

/**
 * How far to scroll until the row at [index] rests on the lower edge. The rows on the way have to
 * be laid out to know, so this goes there and back between two frames; nothing of it is drawn.
 */
private fun ScrollScope.measureScrollTo(list: LazyListState, index: Int): Float {
    val viewport = list.layoutInfo.viewportSize.height.toFloat()
    var distance = 0f
    while (viewport > 0f) {
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
        val step =
            when {
                row != null -> row.offset.toFloat()
                list.firstVisibleItemIndex > index -> -viewport
                else -> viewport
            }
        val moved = scrollBy(step)
        distance += moved
        if (row != null || moved == 0f) break
    }
    scrollBy(-distance)
    return distance
}
