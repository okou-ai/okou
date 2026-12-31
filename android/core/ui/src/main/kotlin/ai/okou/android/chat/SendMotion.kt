package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** How far a row has come in, from 0 to 1, read as it is drawn. */
interface RowEntrance {
    val entered: Float
}

val UserBubbleInset = 14.dp

/**
 * One message on its way from the composer to its bubble, as iOS `ConversationSendTransition`.
 *
 * The flying text, the transcript moving up under it and the composer folding behind it all read
 * [fraction] until editing resumes and the composer opens independently. The conversation page owns
 * one instance; editors outside a conversation have none and send without a flight.
 */
@Stable
class SendMotion {
    /** The message in flight, from the tap on Send until it rests in the transcript. */
    var flight: SendFlight? by mutableStateOf(null)
        private set

    /** The one progress of a send, eased: 0 in the composer and 1 in the bubble. */
    val fraction: Float
        get() = flight?.fraction ?: 1f

    /** Counts departures, so a new send restarts the clock and a landing does not. */
    var departures by mutableIntStateOf(0)
        private set

    /** The transcript is on its way to the message, so it counts as being at its end. */
    var movesList by mutableStateOf(false)
        private set

    private var activityAlpha by mutableFloatStateOf(1f)
    private var follow: ((Float) -> Unit)? = null

    /** The unpadded text of a plain draft at [takeOff]. */
    internal var source: LayoutCoordinates? = null
    internal lateinit var sourceRevision: IntState
    internal var sourceScroll: ScrollState? = null
    internal var sourceText: (() -> TextLayoutResult?)? = null
    internal var composerCard: LayoutCoordinates? = null
        private set

    private var sourceExpansion = 0f
    private var sourceHeight = 0

    /** Record what was placed, before clearing a multiline draft or replacing a quoted editor. */
    fun placeComposer(expansion: Float, height: Int) {
        sourceExpansion = expansion
        sourceHeight = height
    }

    fun composerTransition(progress: FloatState) =
        ComposerTransition(sourceExpansion, sourceHeight, progress)

    /** The newest local message the transcript shows; the next one to appear is the one sent. */
    var shownMessageId: String? = null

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
     * waits for the page its first message creates. A short window shows line breaks as spaces, so
     * keep the original [singleLineDraft] for the bubble.
     */
    fun takeOff(plainText: Boolean, opensConversation: Boolean, singleLineDraft: String? = null) {
        flight =
            SendFlight(
                if (plainText) departure(singleLineDraft) else null,
                sourceExpansion,
                sourceHeight,
                opensConversation,
                shownMessageId,
            )
        release()
        departures++
    }

    /** The card folds from the top. Its bottom edge follows the keyboard independently. */
    fun placeComposerCard(card: LayoutCoordinates) {
        composerCard = card
    }

    private fun departure(singleLineDraft: String?): Departure? {
        val editor = source?.takeIf { it.isAttached } ?: return null
        val text = sourceText?.invoke() ?: return null
        val content = text.layoutInput.text
        if (content.isBlank() || content.length > LongestFlyingText) return null
        val scroll = sourceScroll?.value ?: 0
        // A single-line field places its unwrapped paragraph relative to the reading edge.
        val overflow = text.size.width - editor.size.width
        val scrollX =
            when {
                text.layoutInput.softWrap || overflow <= 0 -> null
                text.layoutInput.layoutDirection == LayoutDirection.Rtl -> overflow - scroll
                else -> scroll
            }
        val left = if (scrollX != null) 0f else (0 until text.lineCount).minOf(text::getLineLeft)
        val right =
            if (scrollX != null) editor.size.width.toFloat()
            else (0 until text.lineCount).maxOf(text::getLineRight)
        val height = minOf(text.size.height, editor.size.height)
        return Departure(
            text,
            Rect(
                editor.localToWindow(Offset(left, 0f)),
                Size(right - left, height.toFloat()),
            ),
            sourceRevision,
            composerCard
                ?.takeIf { it.isAttached }
                ?.let { it.positionInWindow().y + it.size.height },
            scrollY = if (scrollX == null) scroll.coerceAtMost(text.size.height - height) else 0,
            scrollX = scrollX,
            message =
                if (singleLineDraft != null && singleLineDraft != content.text)
                    AnnotatedString(singleLineDraft)
                else content,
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
    internal fun begin(distance: Float, move: (Float) -> Float) {
        remainingScroll = distance
        follow = { fraction -> remainingScroll = move(fraction) }
        flight?.ready?.complete(true)
    }

    /** A reader's own scroll takes the transcript back; the text still finds its bubble. */
    internal fun release() {
        movesList = false
        follow = null
        remainingScroll = 0f
    }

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
                    current.fraction = value
                    follow?.invoke(value)
                }
            } finally {
                // A second send takes over the clock before the first has landed.
                if (flight === current) {
                    current.fraction = 1f
                    flight = null
                    release()
                }
                current.landed.complete(Unit)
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
internal class Departure(
    val text: TextLayoutResult,
    val bounds: Rect,
    private val revision: IntState,
    val composerBottom: Float? = null,
    val scrollY: Int = 0,
    /** Distance from the paragraph's left edge to a horizontally clipped viewport. */
    val scrollX: Int? = null,
    /** The sent text keeps line breaks that a single-line editor displays as spaces. */
    val message: AnnotatedString = text.layoutInput.text,
) {
    private val sentRevision = revision.intValue

    fun fits(width: Int): Boolean {
        if (text.hasVisualOverflow) return false
        val fullWidth = if (scrollX == null) bounds.width else text.size.width.toFloat()
        return text.lineCount == 1 && fullWidth <= width ||
            text.layoutInput.constraints.maxWidth == width
    }

    // Clearing advances the editor revision even if the next draft has identical text.
    fun hidesSource(current: IntState) = current === revision && current.intValue == sentRevision
}

@Stable
class SendFlight
internal constructor(
    internal val departure: Departure?,
    expansion: Float,
    height: Int,
    val opensConversation: Boolean,
    val previousMessageId: String?,
) {
    private val progress = mutableFloatStateOf(0f)
    internal var fraction by progress
    val composer = ComposerTransition(expansion, height, progress)

    var messageId: String? by mutableStateOf(null)
    internal var bubble: LayoutCoordinates? = null
    internal var bubbleWidthPx by mutableIntStateOf(0)
    internal val ready = CompletableDeferred<Boolean>()
    internal val landed = CompletableDeferred<Unit>()
}

/** Interpolate from the placed card on either the send clock or the editor's own clock. */
class ComposerTransition internal constructor(expansion: Float, height: Int, progress: FloatState) {
    private val fraction by progress
    private var startExpansion = expansion
    private var startFraction = 0f
    private var targetExpansion = 0f
    private var startHeight = height.toFloat()
    private var targetHeight = height

    val expansion: Float
        get() =
            startExpansion + progressStep(targetExpansion - startExpansion, startFraction, fraction)

    /**
     * Clearing a draft or typing another line changes its measured height at the same expansion.
     * Continue from the current position over the remaining progress.
     */
    fun measure(open: Boolean, targetPx: Int): Int {
        val height = startHeight + progressStep(targetHeight - startHeight, startFraction, fraction)
        val target = if (open) 1f else 0f
        if (target != targetExpansion || targetPx != targetHeight) {
            startExpansion = expansion
            startHeight = height
            startFraction = fraction
            targetExpansion = target
            targetHeight = targetPx
        }
        return height.roundToInt()
    }
}

val LocalSendMotion = staticCompositionLocalOf<SendMotion?> { null }

/**
 * Mark the plain editor's [text] without its padding. Adopting the cleared draft advances
 * [revision], releasing the editor even if the new text matches the departing message.
 */
fun Modifier.sendSource(
    motion: SendMotion?,
    revision: IntState,
    scroll: ScrollState? = null,
    text: () -> TextLayoutResult?,
): Modifier =
    if (motion == null) this
    else
        onPlaced {
            motion.source = it
            motion.sourceRevision = revision
            motion.sourceScroll = scroll
            motion.sourceText = text
        }
            .graphicsLayer {
                alpha = if (motion.flight?.departure?.hidesSource(revision) == true) 0f else 1f
            }

/** The empty editor's hint, which waits until the text on its way out has cleared it. */
fun Modifier.sendHint(motion: SendMotion?): Modifier =
    if (motion == null) this else graphicsLayer { alpha = motion.hintAlpha() }

/** Marks a sent message's bubble as where its text lands. */
fun Modifier.sendDestination(motion: SendMotion?, messageId: String): Modifier =
    if (motion == null) this
    else
        onPlaced { bubble ->
            motion.flight?.let {
                if (it.messageId == messageId) {
                    it.bubble = bubble
                    it.bubbleWidthPx = bubble.size.width
                }
            }
        }
            .graphicsLayer { alpha = if (motion.holdsBubble(messageId)) 0f else 1f }

private class CoordinatesHolder(var value: LayoutCoordinates? = null)

/** Decide once how the editor's visible lines become the message at the measured width. */
internal class FlightLanding(
    val departure: Departure,
    val width: Int,
    style: TextStyle,
    measurer: TextMeasurer,
) {
    enum class Lines {
        Keep,
        Reveal,
        Reflow,
    }

    val text: TextLayoutResult
    val lines: Lines
    val grows: Boolean

    init {
        val editor = departure.text
        val sameContentAndStyle =
            departure.message == editor.layoutInput.text && editor.matchesLayoutStyle(style)
        text =
            if (sameContentAndStyle && departure.fits(width)) editor
            else
                measurer.measure(
                    departure.message,
                    style,
                    constraints = Constraints(maxWidth = width),
                )
        grows = text.size.height > departure.bounds.height
        lines =
            when {
                text === editor || sameContentAndStyle && editor.hasSameLineBreaks(text) ->
                    Lines.Keep
                // Intermediate widths would add extra rows that do not fit the opening bubble.
                departure.scrollX != null && width >= departure.bounds.width -> Lines.Reveal
                else -> Lines.Reflow
            }
    }
}

@Composable
private fun rememberLanding(flight: SendFlight?, inset: Int, style: TextStyle): FlightLanding? {
    val departure = flight?.departure ?: return null
    if (flight.bubbleWidthPx == 0) return null
    val width = (flight.bubbleWidthPx - 2 * inset).coerceAtLeast(1)
    val measurer = rememberTextMeasurer(cacheSize = 1)
    return remember(departure, width, style, measurer) {
        FlightLanding(departure, width, style, measurer)
    }
}

/**
 * Draws the text in flight over the page and runs its clock. Place it after everything the text
 * crosses; it takes no room.
 */
@Composable
fun SendFlightOverlay(motion: SendMotion) {
    LaunchedEffect(motion, motion.departures) { motion.run() }
    val landingStyle = MaterialTheme.typography.userMessageBody
    val ink = MaterialTheme.colorScheme.onSurface
    val fill = LocalOkouColors.current.tokens.gray200
    val insetPx = with(LocalDensity.current) { UserBubbleInset.roundToPx() }
    val measured = rememberLanding(motion.flight, insetPx, landingStyle)
    val reflow = measured?.takeIf { it.lines == FlightLanding.Lines.Reflow }
    val page = remember { CoordinatesHolder() }
    val path = remember { Path() }
    Layout(
        content = {
            if (reflow != null) {
                Text(
                    text = reflow.departure.message.text,
                    modifier = Modifier.clearAndSetSemantics {},
                    color = ink,
                    style = landingStyle,
                )
            }
        },
        modifier =
            Modifier.size(0.dp)
                .onPlaced { page.value = it }
                .clearAndSetSemantics {}
                .drawWithContent {
                    // The source layer hides on the first draw, before recomposition can prepare
                    // a landing. Read the same flight here, including when a second send takes
                    // over.
                    val flight = motion.flight ?: return@drawWithContent
                    val departure = flight.departure ?: return@drawWithContent
                    val origin = page.value?.takeIf { it.isAttached } ?: return@drawWithContent
                    val fraction = motion.fraction
                    val inset = insetPx.toFloat()
                    val offset = origin.windowToLocal(Offset.Zero)
                    val card =
                        motion.composerCard
                            ?.takeIf { it.isAttached }
                            ?.let { origin.localBoundingBoxOf(it, clipBounds = false) }
                    val start =
                        sendStart(departure.bounds, offset, inset, departure.composerBottom, card)
                    val end =
                        flight.bubble
                            ?.takeIf { it.isAttached }
                            ?.let { origin.localBoundingBoxOf(it, clipBounds = false) }
                            ?.translate(0f, -motion.remainingScroll)
                    val landing = measured?.takeIf { end != null && it.departure === departure }
                    val grows = landing?.grows == true
                    // The compact editor shares its row with the controls.
                    val openCard = card?.takeIf {
                        start.bottom <= it.bottom - OkouControl.minimumTarget.toPx() + 1.dp.toPx()
                    }
                    val moving = if (end == null) start else sendFrame(start, end, fraction, grows)
                    val frame = aboveSendToolbar(moving, openCard, fraction)
                    if (frame.isEmpty) return@drawWithContent
                    if (end != null) drawSendBubble(fill, frame, start, openCard, fraction, path)

                    // Lift the actual editor pixels before switching to the message's lines.
                    val travel = if (end == null) 0f else sendWidthFraction(fraction, grows)
                    val target = landing?.takeIf { travel > 0f }
                    val lines = target?.lines ?: FlightLanding.Lines.Keep
                    val cropX = if (departure.scrollX == null) 0f else inset
                    val x = frame.left + inset
                    val scrollY = sendScroll(departure.scrollY, start, moving, end, fraction)
                    val y = frame.top + inset - scrollY
                    val cropY =
                        if (departure.text.size.height > departure.bounds.height) inset else 0f
                    val clipBottom = minOf(moving.bottom - cropY, frame.bottom)
                    clipRect(
                        frame.left + cropX,
                        frame.top + cropY,
                        frame.right - cropX,
                        clipBottom,
                    ) {
                        if (lines == FlightLanding.Lines.Reflow) {
                            translate(x, y) { this@drawWithContent.drawContent() }
                        } else {
                            val text = target?.text ?: departure.text
                            val left =
                                when {
                                    // Only the original line can carry the editor's scroll.
                                    lines == FlightLanding.Lines.Keep &&
                                        departure.scrollX != null ->
                                        x - departure.scrollX * (1f - travel)
                                    text.layoutInput.layoutDirection == LayoutDirection.Rtl ->
                                        frame.right - inset - text.size.width
                                    else -> x
                                }
                            drawText(
                                text,
                                color = ink,
                                topLeft = Offset(left, y),
                                alpha =
                                    if (end == null) 1f - (fraction * 2f).coerceAtMost(1f) else 1f,
                            )
                        }
                    }
                },
    ) { measurables, _ ->
        // Cached glyphs only read progress during drawing. A changing wrap needs new constraints
        // only when the paragraph width changes, never for the moving fill or its height.
        val text =
            if (reflow != null) {
                val width =
                    lerp(
                        reflow.departure.bounds.width,
                        reflow.width.toFloat(),
                        sendWidthFraction(motion.fraction, reflow.grows),
                    )
                // Rounding up would keep RTL lines one pixel too far right until handoff.
                measurables
                    .single()
                    .measure(Constraints.fixedWidth(width.roundToInt().coerceAtLeast(1)))
            } else null
        layout(0, 0) { text?.place(0, 0) }
    }
}

private fun TextLayoutResult.matchesLayoutStyle(target: TextStyle): Boolean {
    val source = layoutInput.style
    return source.fontSize == target.fontSize &&
        source.lineHeight == target.lineHeight &&
        (source.fontWeight ?: FontWeight.Normal) == (target.fontWeight ?: FontWeight.Normal) &&
        (source.fontStyle ?: FontStyle.Normal) == (target.fontStyle ?: FontStyle.Normal) &&
        source.fontFamily == target.fontFamily &&
        source.letterSpacing.orZeroSp() == target.letterSpacing.orZeroSp() &&
        source.lineHeightStyle == target.lineHeightStyle
}

private fun TextUnit.orZeroSp(): TextUnit = if (isUnspecified) 0.sp else this

private fun TextLayoutResult.hasSameLineBreaks(other: TextLayoutResult): Boolean {
    if (lineCount != other.lineCount) return false
    for (line in 0 until lineCount) {
        if (
            getLineStart(line) != other.getLineStart(line) ||
                getLineEnd(line) != other.getLineEnd(line)
        ) {
            return false
        }
    }
    return true
}

/**
 * Keeps the rows above an arriving message where they are, before the list is next measured. The
 * message starts under the lower edge, and [moveWithSend] then brings it up.
 */
fun LazyListState.holdRowsAbove(index: Int, key: Any, restingOffset: Int) {
    val offset = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.offset
    requestScrollToItem(index, -(offset ?: restingOffset))
}

/** Moves the transcript to its end on the send's own progress, until the message lands. */
suspend fun LazyListState.moveWithSend(
    motion: SendMotion,
    itemHeight: (Int) -> Int? = { null },
) {
    val flight = motion.flight ?: return scrollToItem(0)
    try {
        scroll {
            var previous = 0f
            var carry = 0f
            val initial = (-estimateScrollTo(0, itemHeight)).coerceAtLeast(0f)
            motion.begin(initial) { fraction ->
                val remaining = (-estimateScrollTo(0, itemHeight)).coerceAtLeast(0f)
                val step = progressStep(remaining, previous, fraction)
                previous = fraction
                val desired = step + carry
                val moved = if (desired > 0f) -scrollBy(-desired) else 0f
                val after = (-estimateScrollTo(0, itemHeight)).coerceAtLeast(0f)
                carry = if (after == 0f || (moved == 0f && desired >= 1f)) 0f else desired - moved
                after
            }
            flight.landed.await()
        }
        if (
            motion.flight == null &&
                (firstVisibleItemIndex != 0 || firstVisibleItemScrollOffset != 0)
        ) {
            scrollToItem(0)
        }
    } finally {
        // After a gesture or on a new page the flight must not wait for this list.
        if (motion.flight === flight) motion.release()
        flight.ready.complete(true)
    }
}

// A row can leave composition in the middle of a resize or with a provisional layout.
// Keep the height for estimates and button visibility, but remeasure it for jumps.
class RowHeightReuse {
    var allowed = true
        private set

    fun invalidate() {
        allowed = false
    }
}

val LocalRowHeightReuse = compositionLocalOf<RowHeightReuse?> { null }

/** The displayed content can change height without a new timeline row. */
@Composable
fun RemeasureRowOnJump() {
    val reuse = LocalRowHeightReuse.current ?: return
    SideEffect { reuse.invalidate() }
}

/**
 * Glides to the row at [index], which then rests on the lower edge. From far back it starts close
 * to the row, so that a long conversation does not rush past. Only [startHeight] can replace a
 * measurement. The animation can use a recent [itemHeight] as an estimate even for a changing row.
 */
suspend fun LazyListState.glideTo(
    index: Int,
    startHeight: (Int) -> Int? = { null },
    itemHeight: (Int) -> Int? = startHeight,
) {
    var jumpRemaining: Float? = null
    if (abs(firstVisibleItemIndex - index) > GlidingRows) {
        // Skip hidden rows but let LazyColumn measure the one nearest the viewport.
        // Otherwise that row can need composition and layout on the first moving frame.
        val info = layoutInfo
        val spacing = info.mainAxisItemSpacing
        var start = index
        var offset = info.viewportSize.height
        var height = startHeight(start)
        while (height != null && start < info.totalItemsCount - 1) {
            val nextHeight = startHeight(start + 1) ?: break
            val remaining = offset - height - spacing
            if (remaining - nextHeight - spacing < info.beforeContentPadding) break
            offset = remaining
            height = nextHeight
            start++
        }
        scrollToItem(start, offset)
        // Unless the list hit its far edge, the distance is known even if a visible reply
        // resizes and changes the average height of the rows on screen.
        if (canScrollForward) jumpRemaining = -info.viewportSize.height.toFloat()
    }
    scroll {
        if (estimateScrollTo(index, itemHeight, jumpRemaining) == 0f) return@scroll
        var hiddenStride: Float? = null
        var anchor = jumpRemaining?.let { layoutInfo.visibleItemsInfo.firstOrNull() }
        var previous = 0f
        var carry = 0f
        animate(0f, 1f, animationSpec = OkouMotion.transition()) { value, _ ->
            val prior = anchor
            val budget = jumpRemaining
            if (prior != null && budget != null) {
                val first = layoutInfo.visibleItemsInfo.firstOrNull()
                if (first?.index != prior.index && first?.key == prior.key) {
                    // Growth can already have consumed the gap before the row moved.
                    val stride =
                        prior.hiddenStride(
                            index,
                            itemHeight(index),
                            layoutInfo.mainAxisItemSpacing,
                            budget,
                        )
                    if (stride > 0f) {
                        hiddenStride = stride
                        jumpRemaining = null
                    }
                }
                anchor = first
            }
            val remaining = estimateScrollTo(index, itemHeight, jumpRemaining, hiddenStride)
            val step = progressStep(remaining, previous, value)
            previous = value
            val desired = step + carry
            if (desired == 0f) return@animate
            val moved = scrollBy(desired)
            jumpRemaining?.let {
                jumpRemaining = it - moved
                anchor = layoutInfo.visibleItemsInfo.firstOrNull()
            }
            val after = estimateScrollTo(index, itemHeight)
            carry =
                if (after == 0f || after * desired < 0f || (moved == 0f && abs(desired) >= 1f)) {
                    0f
                } else {
                    desired - moved
                }
        }
    }
    // A reply that grew on the way has moved the row.
    if (
        (firstVisibleItemIndex != index || firstVisibleItemScrollOffset != 0) &&
            estimateScrollTo(index, itemHeight) != 0f
    ) {
        scrollToItem(index)
    }
}

private const val GlidingRows = 8

// When messages arrive or disappear, the same visible row can move to another index between
// frames. Estimate unseen rows from the old gap, excluding the known end spacer.
private fun LazyListItemInfo.hiddenStride(
    target: Int,
    targetHeight: Int?,
    spacing: Int,
    remaining: Float,
): Float {
    val rows = index - target
    val pixels = offset - remaining.roundToInt()
    return when {
        rows <= 0 -> 0f
        targetHeight != null && rows > 1 -> (pixels - targetHeight - spacing).toFloat() / (rows - 1)
        else -> pixels.toFloat() / rows
    }
}

/**
 * Estimates the signed pixel distance to bring the row at [index] to the lower viewport edge
 * without scrolling or composing off-viewport rows. Exact once [index] is visible or every row
 * between the viewport and [index] has a known height from [itemHeight].
 */
internal fun LazyListState.estimateScrollTo(
    index: Int,
    itemHeight: (Int) -> Int? = { null },
    jumpRemaining: Float? = null,
    hiddenStride: Float? = null,
): Float {
    val info = layoutInfo
    val visible = info.visibleItemsInfo
    if (visible.isEmpty()) return 0f
    val row = visible.firstOrNull { it.index == index }
    if (row != null) {
        val offset = row.offset.toFloat()
        return when {
            offset < 0f -> if (canScrollBackward) offset else 0f
            offset > 0f -> if (index > 0 && canScrollForward) offset else 0f
            else -> 0f
        }
    }
    val spacing = info.mainAxisItemSpacing.toFloat()
    val first = visible.first()
    val averageStride =
        when {
            hiddenStride != null -> hiddenStride
            // A reply can grow beyond the original screen of travel. Share one screen
            // across the rows from the target through the viewport so its full height
            // cannot also become the estimate for every unseen row.
            jumpRemaining != null && index < first.index ->
                info.viewportSize.height.toFloat() / (visible.last().index - index + 1)
            else -> visible.sumOf { it.size }.toFloat() / visible.size + spacing
        }
    if (index < first.index) {
        if (!canScrollBackward) return 0f
        var distance = first.offset.toFloat()
        for (item in index until first.index) {
            val height = itemHeight(item)
            if (height == null && jumpRemaining != null) {
                val projected = jumpRemaining.roundToInt().toFloat()
                // Trust the original distance only while it covers what we can already see.
                if (distance >= projected && projected < 0f) return projected
            }
            distance -= height?.let { it + spacing } ?: averageStride
        }
        return distance
    }
    val last = visible.last()
    if (index > last.index) {
        if (!canScrollForward) return 0f
        var distance = last.offset + last.size + spacing
        for (item in (last.index + 1) until index) {
            distance += itemHeight(item)?.let { it + spacing } ?: averageStride
        }
        return distance
    }
    return 0f
}

private fun progressStep(remaining: Float, previous: Float, current: Float): Float =
    when {
        current <= previous || remaining == 0f -> 0f
        current >= 1f -> remaining
        else -> remaining * ((current - previous) / (1f - previous))
    }
