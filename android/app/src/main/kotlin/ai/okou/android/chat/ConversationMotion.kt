package ai.okou.android.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

private const val EntranceMillis = 150
private const val PlacementMillis = 200
private val EnterEasing = CubicBezierEasing(0f, 0f, 0f, 1f)
internal val ConversationJumpEnter = tween<Float>(EntranceMillis, easing = EnterEasing)
internal val ConversationJumpExit =
    tween<Float>(EntranceMillis, easing = CubicBezierEasing(0.3f, 0f, 1f, 1f))
private val RoomForArrival =
    tween<IntOffset>(PlacementMillis, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))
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

internal data class ConversationArrivals(
    val rows: Map<String, ConversationRowArrival>,
    val followupKey: String?,
) {
    val movesRows = rows.values.any { it.entrance != ConversationEntrance.LatestBody }
}

internal data class ConversationMotionFrame(
    val timeline: List<ConversationTimelineRow>,
    val transcript: HistoryTranscript?,
    val liveHistoryAfter: Long?,
    val output: RunOutputState,
    val previewId: String?,
    val followupKey: String?,
    val hasFollowup: Boolean,
) {
    fun arrivalsAfter(
        previous: ConversationMotionFrame,
        optimisticIds: Set<String>,
    ): ConversationArrivals? {
        val liveAfter = liveHistoryAfter.takeIf { transcript !== previous.transcript }
        val sent = previewId.takeUnless { it == previous.previewId }
        val starts =
            if (output.phase == RunOutputPhase.Live && output.messages !== previous.output.messages)
                output.messages.mapNotNullTo(hashSetOf()) {
                    it.id.takeUnless(optimisticIds::contains)
                }
            else emptySet()
        val lateFollowup = followupKey.takeIf {
            it == previous.followupKey && hasFollowup && !previous.hasFollowup
        }
        val newRows =
            if (liveAfter != null || sent != null || starts.isNotEmpty())
                rowArrivals(previous, liveAfter, sent, starts, optimisticIds)
            else emptyMap()
        return if (newRows.isEmpty() && lateFollowup == null) null
        else ConversationArrivals(newRows, lateFollowup)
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
                            ConversationRowArrival(ConversationEntrance.Row).takeIf { old == null }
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

internal class ConversationArrivalAnimation(
    val arrivals: ConversationArrivals,
    val placementTimeline: List<ConversationTimelineRow>?,
    val hasFollowup: Boolean,
) {
    private val progress = Animatable(0f)
    private val duration = if (placementTimeline != null) PlacementMillis else EntranceMillis

    suspend fun play() {
        progress.animateTo(1f, tween(duration, easing = LinearEasing))
    }

    val entered: Float
        get() = EnterEasing.transform((progress.value * duration / EntranceMillis).coerceAtMost(1f))
}

internal fun Modifier.conversationEntrance(
    animation: ConversationArrivalAnimation?,
    lift: Boolean = true,
): Modifier =
    if (animation == null) this
    else
        graphicsLayer {
            val entered = animation.entered
            compositingStrategy = CompositingStrategy.ModulateAlpha
            alpha = entered
            if (lift) translationY = (1f - entered) * 10.dp.toPx()
        }

internal class ConversationMotion(
    private val playing: List<ConversationArrivalAnimation>,
    val placement: FiniteAnimationSpec<IntOffset>?,
) {
    fun entrance(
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

    fun followup(key: String?): ConversationArrivalAnimation? = key?.let {
        playing.lastOrNull { animation -> animation.arrivals.followupKey == key }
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
internal fun rememberConversationMotion(
    frame: ConversationMotionFrame,
    following: Boolean,
): ConversationMotion {
    val presented = remember { PresentedConversation() }
    val playing = remember { mutableStateListOf<ConversationArrivalAnimation>() }
    val trackPlacement = frame.output.messages.isEmpty()
    val starting =
        if (following) {
            presented.arrivals(frame)?.let { arrivals ->
                ConversationArrivalAnimation(
                    arrivals,
                    frame.timeline.takeIf { trackPlacement && arrivals.movesRows },
                    frame.hasFollowup,
                )
            }
        } else null
    SideEffect {
        presented.record(frame)
        if (!following) playing.clear() else if (starting != null) playing.add(starting)
    }
    if (!following) return ConversationMotion.Immediate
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
    if (!trackPlacement) return ConversationMotion(visible, null)
    val lastPlacement = visible.lastOrNull { it.placementTimeline != null }
    val arrivalLayout =
        lastPlacement != null &&
            lastPlacement.placementTimeline === frame.timeline &&
            lastPlacement.hasFollowup == frame.hasFollowup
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
    return ConversationMotion(visible, placement)
}
