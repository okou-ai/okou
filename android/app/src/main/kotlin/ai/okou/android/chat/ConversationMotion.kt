package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import android.icu.text.BreakIterator
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private val RoomForArrival = tween<IntOffset>(OkouMotion.chromeMillis, easing = OkouMotion.standard)
private val ImmediatePlacement = snap<IntOffset>()

internal enum class ConversationEntrance {
    Row,
    ReplyBelowHeader,
    LatestBody,
}

internal data class ConversationRowArrival(
    val entrance: ConversationEntrance,
    val messageId: String? = null,
    val terminalSequence: Long? = null,
)

internal data class ConversationArrivals(val rows: Map<String, ConversationRowArrival>) {
    val movesRows = rows.values.any { it.entrance != ConversationEntrance.LatestBody }
}

internal data class ConversationMotionFrame(
    val timeline: List<ConversationTimelineRow>,
    val transcript: HistoryTranscript?,
    val liveHistoryAfter: Long?,
    val output: RunOutputState,
    val previewId: String?,
    /** [SendMotion] brings the sent message in, and the activity line after it. */
    val sendCarried: Boolean = false,
) {
    fun arrivalsAfter(
        previous: ConversationMotionFrame,
        optimisticIds: Set<String>,
    ): ConversationArrivals? {
        val liveAfter = liveHistoryAfter.takeIf { transcript !== previous.transcript }
        val sent = previewId.takeUnless { sendCarried || it == previous.previewId }
        val starts =
            if (output.phase == RunOutputPhase.Live && output.messages !== previous.output.messages)
                output.messages.mapNotNullTo(hashSetOf()) {
                    it.id.takeUnless(optimisticIds::contains)
                }
            else emptySet()
        if (liveAfter == null && sent == null && starts.isEmpty()) return null
        return rowArrivals(previous, liveAfter, sent, starts, optimisticIds)
            .takeIf { it.isNotEmpty() }
            ?.let(::ConversationArrivals)
    }

    private fun rowArrivals(
        previous: ConversationMotionFrame,
        liveAfter: Long?,
        sent: String?,
        starts: Set<String>,
        optimisticIds: Set<String>,
    ): Map<String, ConversationRowArrival> {
        val oldByKey = previous.timeline.associateBy { it.key }
        val oldActivity = previous.timeline.firstNotNullOfOrNull { it as? ConversationActivityRow }
        val activity = timeline.firstNotNullOfOrNull { it as? ConversationActivityRow }
        return buildMap {
            for (row in timeline) {
                val old = oldByKey[row.key]
                val arrival =
                    when (row) {
                        is ConversationMessage ->
                            row.arrival(
                                old as? ConversationMessage,
                                oldActivity,
                                activity,
                                liveAfter,
                                sent,
                                starts,
                                optimisticIds,
                                previous.transcript?.persistedIds.orEmpty(),
                            )
                        is ConversationActivityRow ->
                            ConversationRowArrival(ConversationEntrance.Row).takeIf {
                                old == null && !sendCarried
                            }
                        is ConversationCompletion ->
                            ConversationRowArrival(
                                    ConversationEntrance.Row,
                                    terminalSequence = row.terminalSequence,
                                )
                                .takeIf {
                                    row.terminalSequence.unseenAfter(liveAfter) &&
                                        row.terminalSequence !=
                                            (old as? ConversationCompletion)?.terminalSequence
                                }
                    }
                if (arrival != null) put(row.key, arrival)
            }
        }
    }
}

private fun Long?.unseenAfter(boundary: Long?): Boolean =
    this != null && boundary != null && this > boundary

private fun ConversationMessage.arrival(
    old: ConversationMessage?,
    oldActivity: ConversationActivityRow?,
    activity: ConversationActivityRow?,
    liveAfter: Long?,
    sent: String?,
    starts: Set<String>,
    optimisticIds: Set<String>,
    knownHistory: Set<String>,
): ConversationRowArrival? {
    val id = message.id
    val reply = message.hasReplyBody()
    val live =
        message.sourceSeqId.unseenAfter(liveAfter) && (reply || message.role == HistoryRole.User)
    val localSend = preview != null && id == sent
    val streamStart = message.streaming && id in starts
    if (!live && !localSend && !streamStart) return null
    // Persistence and optimistic removal may reach composition in different frames.
    if (old?.includes(id) == true || id in optimisticIds) return null
    val origin = message.inputOriginId
    if (origin != null && (origin in optimisticIds || origin in knownHistory)) return null
    val entrance =
        when {
            old != null && reply && old.message.hasReplyBody() -> ConversationEntrance.LatestBody
            old != null -> return null
            reply &&
                oldActivity?.showHeader == true &&
                (oldActivity.runId == message.runId ||
                    oldActivity.runId == null && activity?.showHeader != true) ->
                ConversationEntrance.ReplyBelowHeader
            else -> ConversationEntrance.Row
        }
    return ConversationRowArrival(entrance, id)
}

/** The identity a sent message keeps from the tap until its confirmed copy replaces it. */
internal val HistoryMessage.sendIdentity: String
    get() = inputOriginId ?: id

internal class ConversationArrivalAnimation(
    val arrivals: ConversationArrivals,
    val placementTimeline: List<ConversationTimelineRow>?,
) : RowEntrance {
    private val progress = Animatable(0f)
    private val duration =
        if (placementTimeline != null) OkouMotion.chromeMillis else OkouMotion.pressMillis

    suspend fun play() {
        progress.animateTo(1f, tween(duration, easing = LinearEasing))
    }

    override val entered: Float
        get() =
            OkouMotion.decelerate.transform(
                (progress.value * duration / OkouMotion.pressMillis).coerceAtMost(1f),
            )
}

internal fun Modifier.conversationEntrance(
    animation: RowEntrance?,
    lift: Boolean = true,
): Modifier =
    if (animation == null) this
    else
        graphicsLayer {
            val entered = animation.entered
            compositingStrategy = CompositingStrategy.ModulateAlpha
            alpha = entered
            // A sent message moves with the transcript, so only a live arrival lifts.
            if (lift && animation is ConversationArrivalAnimation)
                translationY = (1f - entered) * 10.dp.toPx()
        }

internal class ConversationMotion(
    private val playing: List<ConversationArrivalAnimation>,
    val placement: FiniteAnimationSpec<IntOffset>?,
    private val send: SendMotion? = null,
) {
    fun forRow(row: ConversationTimelineRow): ConversationMotion =
        if (playing.any { row.key in it.arrivals.rows }) this else Immediate

    fun entrance(row: ConversationTimelineRow, part: ConversationEntrance): RowEntrance? =
        arrival(row, part)
            ?: when {
                send == null || part != ConversationEntrance.Row -> null
                row is ConversationActivityRow -> send.activityRow
                row is ConversationMessage -> send.entrance(row.message.sendIdentity)
                else -> null
            }

    private fun arrival(
        row: ConversationTimelineRow,
        part: ConversationEntrance,
    ): ConversationArrivalAnimation? {
        for (animation in playing.asReversed()) {
            val arrival = animation.arrivals.rows[row.key] ?: continue
            if (arrival.entrance != part) return null
            if (
                row is ConversationMessage &&
                    arrival.messageId != row.message.id &&
                    arrival.messageId != row.message.inputOriginId
            )
                return null
            if (row is ConversationCompletion && row.terminalSequence != arrival.terminalSequence)
                return null
            return animation
        }
        return null
    }

    companion object {
        val Immediate = ConversationMotion(emptyList(), null)
    }
}

internal class PresentedConversation {
    private var previous: ConversationMotionFrame? = null
    private val optimisticIds = mutableSetOf<String>()

    fun arrivals(frame: ConversationMotionFrame): ConversationArrivals? = previous?.let {
        frame.arrivalsAfter(it, optimisticIds)
    }

    fun record(frame: ConversationMotionFrame) {
        previous = frame
        frame.previewId?.let(optimisticIds::add)
        for (message in frame.output.messages) optimisticIds.add(message.id)
        val confirmed = frame.transcript?.persistedIds.orEmpty()
        optimisticIds.removeAll { it in confirmed }
    }
}

@Composable
internal fun rememberIdleConversationMotion(send: SendMotion? = null): ConversationMotion =
    remember(send) {
        if (send == null) ConversationMotion.Immediate
        else ConversationMotion(emptyList(), null, send)
    }

@Composable
internal fun rememberConversationMotion(
    frame: ConversationMotionFrame,
    following: Boolean,
    send: SendMotion? = null,
): ConversationMotion {
    val presented = remember { PresentedConversation() }
    val playing = remember { mutableStateListOf<ConversationArrivalAnimation>() }
    val idleNone = rememberIdleConversationMotion(send)
    val idleImmediate = remember(send) { ConversationMotion(emptyList(), ImmediatePlacement, send) }
    val trackPlacement = frame.output.messages.isEmpty()
    val starting =
        if (following) {
            presented.arrivals(frame)?.let { arrivals ->
                ConversationArrivalAnimation(
                    arrivals,
                    frame.timeline.takeIf { trackPlacement && arrivals.movesRows },
                )
            }
        } else null
    SideEffect {
        presented.record(frame)
        if (!following) playing.clear() else if (starting != null) playing.add(starting)
    }
    if (!following) return idleNone
    val visible = if (starting == null) playing.toList() else playing.toList() + starting
    for (animation in visible) {
        key(animation) {
            LaunchedEffect(animation) {
                animation.play()
                playing.remove(animation)
            }
        }
    }
    // Even snap placement keeps the previous offset until a frame arrives. In a reverse
    // list that offset combines with the new height and briefly shifts the growing reply.
    // A send scrolls the list itself while the composer folds under it.
    if (!trackPlacement || frame.sendCarried) {
        return if (visible.isEmpty()) idleNone else ConversationMotion(visible, null, send)
    }
    val lastPlacement = visible.lastOrNull { it.placementTimeline != null }
    val arrivalLayout = lastPlacement != null && lastPlacement.placementTimeline === frame.timeline
    var clearedPlacement by remember(lastPlacement) { mutableStateOf(false) }
    val interrupt = lastPlacement != null && !arrivalLayout && !clearedPlacement
    LaunchedEffect(lastPlacement, interrupt) {
        if (interrupt) {
            // Drop the old placement before registering the new positions. Compose retargets a
            // running placement with a spring even when its replacement spec is snap.
            withFrameNanos {}
            clearedPlacement = true
        }
    }
    val placement =
        when {
            arrivalLayout -> RoomForArrival
            interrupt -> null
            // Register positions for the next arrival without moving rows on ordinary layouts.
            else -> ImmediatePlacement
        }
    if (visible.isEmpty()) {
        return if (placement === ImmediatePlacement) idleImmediate else idleNone
    }
    return ConversationMotion(visible, placement, send)
}

// iOS `OkouThinkingMark`, from Web's textured thinking mark: the brand mark cycles through four
// grounds (each holds 1.44 s, then blends into the next over 0.56 s), breathes 6 % every 2.8 s and
// takes a light sweep every 5.6 s.
private val ThinkingPalette =
    listOf(
        Color(0xFFFFA500) to Color(0xFFFF602F),
        Color(0xFFFF602F) to Color(0xFFFFC6E2),
        Color(0xFF3363D3) to Color(0xFFB4DEF5),
        Color(0xFF008D76) to Color(0xFFBFE123),
    )
private val ThinkingInkFilters = ThinkingPalette.map { (_, ink) -> ColorFilter.tint(ink) }
private val ThinkingCurve = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)
/** The common period of the palette (8 s), breath (2.8 s) and sweep (5.6 s) cycles. */
private const val THINKING_LOOP_NANOS = 56_000_000_000L
private const val THINKING_SWEEP_PAD_PX = 1

private class ThinkingMarkAssets(
    val width: Float,
    val height: Float,
    val markPath: Path,
    val maskedTexture: ImageBitmap,
    val sweepBitmap: ImageBitmap,
    val sweepOffsetX: Float,
)

/**
 * Caches the scaled four-petal path, pre-masked brush texture, and pre-rasterized sweep highlight
 * by pixel size so scrolling or switching chats reuses one rasterization without per-frame
 * offscreen layers or runtime gradient shaders.
 */
private object ThinkingMarkCache {
    private var cached: ThinkingMarkAssets? = null

    fun obtain(
        width: Float,
        height: Float,
        logo: ImageVector,
        texture: Painter,
        density: Density,
        layoutDirection: LayoutDirection,
    ): ThinkingMarkAssets =
        synchronized(this) {
            val current = cached
            if (current != null && current.width == width && current.height == height) {
                return current
            }
            val markPath = buildThinkingMarkPath(logo, width, height)
            val widthPx = ceil(width).toInt().coerceAtLeast(1)
            val heightPx = ceil(height).toInt().coerceAtLeast(1)
            val markSize = Size(width, height)
            val rawTexture = ImageBitmap(widthPx, heightPx)
            CanvasDrawScope().draw(density, layoutDirection, Canvas(rawTexture), markSize) {
                with(texture) { draw(markSize) }
            }
            val maskedTexture = ImageBitmap(widthPx, heightPx)
            CanvasDrawScope().draw(density, layoutDirection, Canvas(maskedTexture), markSize) {
                drawPath(markPath, Color.White)
                drawImage(rawTexture, blendMode = BlendMode.SrcIn)
            }
            val sweepPadY = THINKING_SWEEP_PAD_PX.toFloat()
            val sweepOffsetX = ceil(width * 0.15f)
            val sweepWidthPx = ceil(width + sweepOffsetX).toInt().coerceAtLeast(1)
            val sweepHeightPx = heightPx + THINKING_SWEEP_PAD_PX * 2
            val sweepSize = Size(sweepWidthPx.toFloat(), sweepHeightPx.toFloat())
            val sweepBitmap = ImageBitmap(sweepWidthPx, sweepHeightPx)
            CanvasDrawScope().draw(density, layoutDirection, Canvas(sweepBitmap), sweepSize) {
                translate(sweepOffsetX, sweepPadY) {
                    drawRect(
                        Brush.linearGradient(
                            0.24f to Color.White.copy(alpha = 0f),
                            0.48f to Color.White.copy(alpha = 0.72f),
                            0.52f to Color.White.copy(alpha = 0.9f),
                            0.76f to Color.White.copy(alpha = 0f),
                            start = Offset.Zero,
                            end = Offset(width, height * 0.36f),
                        ),
                        topLeft = Offset(-sweepOffsetX, -sweepPadY),
                        size = sweepSize,
                    )
                }
            }
            val assets =
                ThinkingMarkAssets(
                    width,
                    height,
                    markPath,
                    maskedTexture,
                    sweepBitmap,
                    sweepOffsetX,
                )
            cached = assets
            assets
        }
}

private fun buildThinkingMarkPath(logo: ImageVector, width: Float, height: Float): Path {
    val path = Path()
    fun appendGroup(group: VectorGroup) {
        for (node in group) {
            when (node) {
                is VectorPath -> {
                    path.fillType = node.pathFillType
                    path.addPath(PathParser().addPathNodes(node.pathData).toPath())
                }
                is VectorGroup -> appendGroup(node)
            }
        }
    }
    appendGroup(logo.root)
    val matrix = Matrix()
    matrix.scale(width / logo.viewportWidth, height / logo.viewportHeight)
    path.transform(matrix)
    return path
}

/**
 * The transcript's current activity, as iOS draws it. [frame] is the running clock; a missing or
 * static frame (reduced motion, or the row off screen) holds the orange mark still.
 */
@Composable
internal fun ConversationThinkingMark(frame: LongState?, modifier: Modifier = Modifier) {
    val logo = ImageVector.vectorResource(UiR.drawable.okou_logomark)
    val texture = painterResource(R.drawable.thinking_texture)
    Spacer(
        modifier.size(OkouIconSize.inline).drawWithCache {
            if (size.minDimension <= 0f) return@drawWithCache onDrawBehind {}
            // Web centers a 17-unit canvas in the 16-unit slot; the mark spans 39 of its 48
            // units.
            val canvas = size.width * 17f / 16f
            val width = canvas * 39f / 48f
            val height = width * 803f / 800f
            val topLeft =
                Offset((size.width - width) / 2f + canvas / 96f, (size.height - height) / 2f)
            val assets =
                ThinkingMarkCache.obtain(width, height, logo, texture, this, layoutDirection)
            onDrawBehind {
                val nanos = frame?.longValue ?: STATIC_RUNNING_FRAME
                val still = nanos == STATIC_RUNNING_FRAME
                val seconds =
                    if (still) 0.0 else Math.floorMod(nanos, THINKING_LOOP_NANOS).toDouble() / 1e9
                val phase = (seconds % 8.0) / 2.0
                val index = phase.toInt().coerceIn(0, ThinkingPalette.lastIndex)
                val blend = ((phase - index - 0.72) / 0.28).coerceIn(0.0, 1.0).toFloat()
                val halfCycles = ((seconds / 1.4) % 2.0).toFloat()
                val breath = if (still) 0f else ThinkingCurve.transform(1f - abs(1f - halfCycles))
                val sweep = ((seconds / 5.6) % 1.0).toFloat()
                val groundColor: Color
                val inkFilter: ColorFilter
                if (blend == 0f) {
                    groundColor = ThinkingPalette[index].first
                    inkFilter = ThinkingInkFilters[index]
                } else {
                    val from = ThinkingPalette[index]
                    val to = ThinkingPalette[(index + 1) % ThinkingPalette.size]
                    groundColor = lerp(from.first, to.first, blend)
                    inkFilter = ColorFilter.tint(lerp(from.second, to.second, blend))
                }
                val inkOpacity = if (still) 0.7f else 0.18f + 0.82f * breath

                scale(1f + 0.06f * breath) {
                    translate(topLeft.x, topLeft.y) {
                        drawPath(assets.markPath, groundColor)
                        drawImage(
                            assets.maskedTexture,
                            alpha = inkOpacity,
                            colorFilter = inkFilter,
                        )
                        if (!still && sweep > 0.12f && sweep < 0.44f) {
                            val position = ThinkingCurve.transform((sweep - 0.12f) / 0.32f)
                            val fade = minOf(1f, (sweep - 0.12f) / 0.06f, (0.44f - sweep) / 0.06f)
                            val shift = width * (2.4f * position - 1.2f)
                            val alpha = 0.65f * ThinkingCurve.transform(fade.coerceIn(0f, 1f))
                            val sweepTopLeft =
                                Offset(
                                    shift - assets.sweepOffsetX,
                                    -THINKING_SWEEP_PAD_PX.toFloat(),
                                )
                            clipPath(assets.markPath) {
                                drawImage(
                                    assets.sweepBitmap,
                                    topLeft = sweepTopLeft,
                                    alpha = alpha,
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}

// iOS `NewChatGreeting` and Web's greeting words: opacity, an 8dp blur and a 14dp rise over 720 ms
// (cubic-bezier 0.22, 1, 0.36, 1), each word 70 ms after the one before (stagger span capped at
// 560 ms so long CJK/Japanese sentences settle promptly).
private const val GREETING_BLUR_STEP_DP = 0.5f
private const val GREETING_MAX_STAGGER_SPAN_MILLIS = 560
private const val GREETING_GLYPH_MARGIN_DP = 4f
private val GreetingBlurSteps = ceil(OkouMotion.greetingBlur.value / GREETING_BLUR_STEP_DP).toInt()

/**
 * Lossless word-level slice of a greeting tagline used solely for per-word entrance timing. Native
 * typography lays out the full sentence in one `TextMeasurer` pass; [drawnEnd] omits trailing
 * whitespace so recorded segment layers stay tight around visible glyphs.
 */
internal data class GreetingSegment(val start: Int, val end: Int, val drawnEnd: Int)

internal fun greetingStepMillis(segmentCount: Int): Int {
    if (segmentCount <= 0) return OkouMotion.greetingWordStepMillis
    val defaultSpan = segmentCount * OkouMotion.greetingWordStepMillis
    return if (defaultSpan <= GREETING_MAX_STAGGER_SPAN_MILLIS) {
        OkouMotion.greetingWordStepMillis
    } else {
        (GREETING_MAX_STAGGER_SPAN_MILLIS / segmentCount).coerceAtLeast(1)
    }
}

internal fun segmentGreeting(text: String, locale: Locale): List<GreetingSegment> {
    if (text.isEmpty()) return emptyList()
    val breaks = BreakIterator.getWordInstance(locale)
    breaks.setText(text)
    val wordRanges = ArrayList<IntRange>()
    var start = breaks.first()
    var end = breaks.next()
    while (end != BreakIterator.DONE) {
        if (breaks.ruleStatus >= BreakIterator.WORD_NONE_LIMIT) {
            wordRanges.add(start until end)
        }
        start = end
        end = breaks.next()
    }
    if (wordRanges.isEmpty()) {
        return listOf(GreetingSegment(0, text.length, trimTrailingWhitespace(text, 0, text.length)))
    }
    val segments = ArrayList<GreetingSegment>(wordRanges.size)
    var segmentStart = 0
    for (index in wordRanges.indices) {
        if (index == wordRanges.lastIndex) {
            segments.add(
                GreetingSegment(
                    segmentStart,
                    text.length,
                    trimTrailingWhitespace(text, segmentStart, text.length),
                ),
            )
        } else {
            val gapStart = wordRanges[index].last + 1
            val gapEnd = wordRanges[index + 1].first
            if (isCompoundHyphenGap(text, gapStart, gapEnd)) continue
            var split = gapEnd
            while (split > gapStart) {
                val codePoint = Character.codePointBefore(text, split)
                if (isOpeningPunctuation(codePoint)) {
                    split -= Character.charCount(codePoint)
                } else {
                    break
                }
            }
            segments.add(
                GreetingSegment(
                    segmentStart,
                    split,
                    trimTrailingWhitespace(text, segmentStart, split),
                ),
            )
            segmentStart = split
        }
    }
    return segments
}

private fun isCompoundHyphenGap(text: String, gapStart: Int, gapEnd: Int): Boolean =
    gapEnd - gapStart == 1 &&
        when (text[gapStart]) {
            '-',
            '\u2010',
            '\u2011' -> true
            else -> false
        }

private fun isOpeningPunctuation(codePoint: Int): Boolean {
    if (codePoint == '¿'.code || codePoint == '¡'.code) return true
    val type = Character.getType(codePoint)
    return type == Character.START_PUNCTUATION.toInt() ||
        type == Character.INITIAL_QUOTE_PUNCTUATION.toInt()
}

private fun trimTrailingWhitespace(text: String, start: Int, end: Int): Int {
    var result = end
    while (result > start) {
        val codePoint = Character.codePointBefore(text, result)
        if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
            result -= Character.charCount(codePoint)
        } else {
            break
        }
    }
    return result
}

private class GreetingLayoutHolder(var layout: TextLayoutResult? = null)

private class GreetingLayerPiece(
    val layer: GraphicsLayer,
    val segmentIndex: Int,
    val drawX: Float,
    val drawY: Float,
)

/**
 * The new-chat greeting, stacked and centred: Okou's avatar over [text], laid out as one native
 * centered heading paragraph whose locale-segmented words arrive one by one. Reduced motion and
 * settled greetings skip segmentation and layers, drawing [text] directly. TalkBack reads [text] as
 * one sentence.
 */
@Composable
internal fun ConversationGreeting(text: String, modifier: Modifier = Modifier) {
    val reduced = rememberReducedMotion()
    val locale = LocalConfiguration.current.locales[0]
    var finished by remember { mutableStateOf(reduced) }
    val segments =
        remember(text, locale, reduced, finished) {
            if (reduced || finished) emptyList() else segmentGreeting(text, locale)
        }
    val stepMillis = greetingStepMillis(segments.size)
    val totalMillis = OkouMotion.greetingWordMillis + segments.size * stepMillis
    val elapsed = remember { Animatable(if (reduced) totalMillis.toFloat() else 0f) }
    LaunchedEffect(reduced, totalMillis) {
        if (reduced) {
            finished = true
            elapsed.snapTo(totalMillis.toFloat())
        } else if (!finished) {
            val remaining = (totalMillis - elapsed.value).roundToInt().coerceAtLeast(0)
            if (remaining > 0) {
                elapsed.animateTo(totalMillis.toFloat(), tween(remaining, easing = LinearEasing))
            }
            finished = true
        }
    }
    val density = LocalDensity.current
    val blurEffects =
        remember(density) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOfNulls<BlurEffect>(GreetingBlurSteps)
            } else {
                emptyArray()
            }
        }
    val baseStyle = MaterialTheme.typography.titleLarge
    val greetingStyle =
        remember(baseStyle) {
            baseStyle.copy(
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                lineBreak = LineBreak.Heading,
            )
        }
    val inkColor = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer(cacheSize = 1)
    val layoutHolder = remember { GreetingLayoutHolder() }
    val playback = if (reduced) null else rememberReplyAvatarPlayback()
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        OkouAvatar(
            OkouAvatarSize.greeting,
            Modifier.greetingEntrance(elapsed, 0, finished, blurEffects),
            playback = playback,
        )
        Layout(
            modifier =
                Modifier.fillMaxWidth()
                    .clearAndSetSemantics { this.text = AnnotatedString(text) }
                    .drawWithCache {
                        val layout = layoutHolder.layout
                        if (layout == null || text.isEmpty()) {
                            return@drawWithCache onDrawBehind {}
                        }
                        if (finished || reduced || segments.isEmpty()) {
                            return@drawWithCache onDrawBehind { drawText(layout, color = inkColor) }
                        }
                        val blurPadPx =
                            if (blurEffects.isNotEmpty()) {
                                ceil(OkouMotion.greetingBlur.toPx() * 1.5f).toInt()
                            } else {
                                0
                            }
                        val verticalMarginPx = GREETING_GLYPH_MARGIN_DP.dp.toPx()
                        val risePx = OkouMotion.greetingRise.toPx()
                        val pieces = ArrayList<GreetingLayerPiece>(segments.size)
                        for (segmentIndex in segments.indices) {
                            val segment = segments[segmentIndex]
                            if (segment.drawnEnd <= segment.start) continue
                            val firstLine = layout.getLineForOffset(segment.start)
                            val lastLine = layout.getLineForOffset(segment.drawnEnd - 1)
                            for (line in firstLine..lastLine) {
                                val pieceStart = maxOf(segment.start, layout.getLineStart(line))
                                val lineEnd = layout.getLineEnd(line, visibleEnd = true)
                                val pieceEnd =
                                    trimTrailingWhitespace(
                                        text,
                                        pieceStart,
                                        minOf(segment.drawnEnd, lineEnd),
                                    )
                                if (pieceEnd <= pieceStart) continue
                                val clipPath = layout.getPathForRange(pieceStart, pieceEnd)
                                val bounds = clipPath.getBounds()
                                if (bounds.width <= 0f || bounds.height <= 0f) continue
                                val clipTop =
                                    if (line == 0) bounds.top - verticalMarginPx else bounds.top
                                val clipBottom =
                                    if (line == layout.lineCount - 1) {
                                        bounds.bottom + verticalMarginPx
                                    } else {
                                        bounds.bottom
                                    }
                                if (clipTop < bounds.top) {
                                    clipPath.addRect(
                                        Rect(bounds.left, clipTop, bounds.right, bounds.top),
                                    )
                                }
                                if (clipBottom > bounds.bottom) {
                                    clipPath.addRect(
                                        Rect(bounds.left, bounds.bottom, bounds.right, clipBottom),
                                    )
                                }
                                val layerLeft = floor(bounds.left) - blurPadPx
                                val layerTop = floor(clipTop) - blurPadPx
                                val layerRight = ceil(bounds.right) + blurPadPx
                                val layerBottom = ceil(clipBottom) + blurPadPx
                                val layerWidth = (layerRight - layerLeft).toInt().coerceAtLeast(1)
                                val layerHeight = (layerBottom - layerTop).toInt().coerceAtLeast(1)
                                val layer = obtainGraphicsLayer()
                                layer.record(size = IntSize(layerWidth, layerHeight)) {
                                    translate(-layerLeft, -layerTop) {
                                        clipPath(clipPath) { drawText(layout, color = inkColor) }
                                    }
                                }
                                pieces.add(
                                    GreetingLayerPiece(
                                        layer = layer,
                                        segmentIndex = segmentIndex,
                                        drawX = layerLeft,
                                        drawY = layerTop,
                                    ),
                                )
                            }
                        }
                        onDrawBehind {
                            val now = elapsed.value
                            for (i in pieces.indices) {
                                val piece = pieces[i]
                                val delayMillis = (piece.segmentIndex + 1) * stepMillis
                                val raw =
                                    ((now - delayMillis) / OkouMotion.greetingWordMillis).coerceIn(
                                        0f,
                                        1f,
                                    )
                                val entered = OkouMotion.greetingWordEasing.transform(raw)
                                if (entered <= 0f) continue
                                val layer = piece.layer
                                layer.alpha = entered
                                layer.translationY = (1f - entered) * risePx
                                layer.renderEffect = greetingBlurEffect(entered, blurEffects)
                                translate(piece.drawX, piece.drawY) { drawLayer(layer) }
                            }
                        }
                    },
        ) { _, constraints ->
            val measureConstraints =
                if (constraints.hasBoundedWidth) {
                    Constraints(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth)
                } else {
                    Constraints(maxWidth = constraints.maxWidth)
                }
            val measured =
                measurer.measure(
                    text = text,
                    style = greetingStyle,
                    constraints = measureConstraints,
                )
            layoutHolder.layout = measured
            val width =
                if (constraints.hasBoundedWidth) constraints.maxWidth else measured.size.width
            layout(
                width = constraints.constrainWidth(width),
                height = constraints.constrainHeight(measured.size.height),
            ) {}
        }
    }
}

private fun Density.greetingBlurEffect(
    entered: Float,
    blurEffects: Array<BlurEffect?>,
): BlurEffect? {
    if (blurEffects.isEmpty() || entered <= 0f) return null
    val blurDp = (1f - entered) * OkouMotion.greetingBlur.value
    if (blurDp < GREETING_BLUR_STEP_DP) return null
    val bucket =
        ((blurDp / GREETING_BLUR_STEP_DP).roundToInt() - 1).coerceIn(0, blurEffects.lastIndex)
    return blurEffects[bucket]
        ?: run {
            val radiusPx = ((bucket + 1) * GREETING_BLUR_STEP_DP).dp.toPx()
            BlurEffect(radiusPx, radiusPx, TileMode.Decal).also { blurEffects[bucket] = it }
        }
}

private fun Modifier.greetingEntrance(
    elapsed: Animatable<Float, *>,
    delayMillis: Int,
    finished: Boolean,
    blurEffects: Array<BlurEffect?>,
): Modifier {
    if (finished) return this
    return graphicsLayer {
        val raw = ((elapsed.value - delayMillis) / OkouMotion.greetingWordMillis).coerceIn(0f, 1f)
        val entered = OkouMotion.greetingWordEasing.transform(raw)
        alpha = entered
        translationY = (1f - entered) * OkouMotion.greetingRise.toPx()
        renderEffect = greetingBlurEffect(entered, blurEffects)
    }
}
