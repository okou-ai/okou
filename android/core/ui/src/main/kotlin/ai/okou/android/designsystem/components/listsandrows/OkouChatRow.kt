package ai.okou.android.designsystem.components.listsandrows

import ai.okou.android.AnimatedTitleText
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp

/**
 * The one mark a chat row's trailing column draws, the first of its states in the Web's order:
 * working, muted, unread, draft, then the pin a pinned chat rests with. The row's state description
 * names every state, so a draft under a working chat is still announced.
 */
enum class OkouChatTrailing {
    None,
    Working,
    Muted,
    Unread,
    Draft,
    Pinned;

    companion object {
        fun of(
            working: Boolean,
            muted: Boolean,
            unread: Boolean,
            draft: Boolean,
            pinned: Boolean,
        ): OkouChatTrailing =
            when {
                working -> Working
                muted -> Muted
                unread -> Unread
                draft -> Draft
                pinned -> Pinned
                else -> None
            }
    }
}

/** Staggered swap timings inside [OkouMotion.pressMillis] (150 ms): 65 ms exit, 35 ms delay. */
private const val TrailingSwapExitMillis = 65f
private const val TrailingSwapEnterDelayMillis = 35f
private val TrailingSwapExitFraction = TrailingSwapExitMillis / OkouMotion.pressMillis
private val TrailingSwapEnterDelayFraction = TrailingSwapEnterDelayMillis / OkouMotion.pressMillis

private fun OkouChatTrailing.minScale(): Float =
    when (this) {
        OkouChatTrailing.Unread -> 0.4f
        OkouChatTrailing.Working -> 0.65f
        OkouChatTrailing.Muted,
        OkouChatTrailing.Draft,
        OkouChatTrailing.Pinned -> 0.78f
        OkouChatTrailing.None -> 1f
    }

private class TrailingMarkHolder(var committed: OkouChatTrailing) {
    var transition: TrailingMarkTransition? = null
}

private class TrailingMarkTransition(
    val departing: OkouChatTrailing,
    val entering: OkouChatTrailing,
    private val departingStartAlpha: Float,
    private val departingStartScale: Float,
    private val enteringStartAlpha: Float,
    private val enteringStartScale: Float,
) {
    val progress = Animatable(0f)
    var settled by mutableStateOf(false)

    private val hasDeparting = departing != OkouChatTrailing.None && departingStartAlpha > 0f
    private val hasEntering = entering != OkouChatTrailing.None
    private val exitEndFraction = if (hasEntering) TrailingSwapExitFraction else 1f
    private val enterDelayFraction =
        if (hasDeparting && enteringStartAlpha == 0f) TrailingSwapEnterDelayFraction else 0f

    val showDeparting by derivedStateOf { !settled && departingAlpha() > 0f }
    val showEntering by derivedStateOf { hasEntering && (settled || enteringAlpha() > 0f) }

    fun departingAlpha(): Float {
        if (!hasDeparting || settled) return 0f
        val fraction = (progress.value / exitEndFraction).coerceIn(0f, 1f)
        val eased = OkouMotion.pressEasing.transform(fraction)
        return lerp(departingStartAlpha, 0f, eased)
    }

    fun departingScale(): Float {
        if (!hasDeparting || settled) return departing.minScale()
        val fraction = (progress.value / exitEndFraction).coerceIn(0f, 1f)
        val eased = OkouMotion.pressEasing.transform(fraction)
        return lerp(departingStartScale, departing.minScale(), eased)
    }

    fun enteringAlpha(): Float {
        if (!hasEntering) return 0f
        if (settled) return 1f
        val span = 1f - enterDelayFraction
        val fraction = ((progress.value - enterDelayFraction) / span).coerceIn(0f, 1f)
        val eased = OkouMotion.pressEasing.transform(fraction)
        return lerp(enteringStartAlpha, 1f, eased)
    }

    fun enteringScale(): Float {
        if (!hasEntering) return 1f
        if (settled) return 1f
        val span = 1f - enterDelayFraction
        val fraction = ((progress.value - enterDelayFraction) / span).coerceIn(0f, 1f)
        val eased = OkouMotion.pressEasing.transform(fraction)
        return lerp(enteringStartScale, 1f, eased)
    }

    companion object {
        fun create(
            previous: OkouChatTrailing,
            previousTransition: TrailingMarkTransition?,
            next: OkouChatTrailing,
        ): TrailingMarkTransition {
            val active = previousTransition?.takeUnless { it.settled }
            if (active == null) {
                return TrailingMarkTransition(
                    departing = previous,
                    entering = next,
                    departingStartAlpha = if (previous == OkouChatTrailing.None) 0f else 1f,
                    departingStartScale = 1f,
                    enteringStartAlpha = 0f,
                    enteringStartScale = next.minScale(),
                )
            }
            val liveEnteringAlpha = active.enteringAlpha()
            val liveEnteringScale = active.enteringScale()
            val liveDepartingAlpha = active.departingAlpha()
            val liveDepartingScale = active.departingScale()

            val (nextEnterAlpha, nextEnterScale) =
                when {
                    next == active.departing && liveDepartingAlpha > 0f ->
                        liveDepartingAlpha to liveDepartingScale
                    next == active.entering && liveEnteringAlpha > 0f ->
                        liveEnteringAlpha to liveEnteringScale
                    else -> 0f to next.minScale()
                }
            val (nextDepart, nextDepartAlpha, nextDepartScale) =
                when {
                    active.entering != next && liveEnteringAlpha > 0f ->
                        Triple(active.entering, liveEnteringAlpha, liveEnteringScale)
                    active.departing != next && liveDepartingAlpha > 0f ->
                        Triple(active.departing, liveDepartingAlpha, liveDepartingScale)
                    else -> Triple(OkouChatTrailing.None, 0f, 1f)
                }

            return TrailingMarkTransition(
                departing = nextDepart,
                entering = next,
                departingStartAlpha = nextDepartAlpha,
                departingStartScale = nextDepartScale,
                enteringStartAlpha = nextEnterAlpha,
                enteringStartScale = nextEnterScale,
            )
        }
    }
}

/**
 * Every trailing mark centered in one standard-wide column, so spinners, dots, pencils and pins
 * line up down the list. Amber stays for a primary commit: unread is the Web's sky dot.
 *
 * Live state changes animate over [OkouMotion.pressMillis] (150 ms ease-out) with restrained
 * weight-based scale and staggered non-empty swaps (65 ms exit, 35 ms enter delay), keeping zero
 * idle animation state on resting rows and unmounting a departing [OkouRunningSpinner] as soon as
 * its exit alpha reaches zero. When settled at [OkouChatTrailing.None], it emits no layout node so
 * rows retain full title width.
 */
@Composable
fun OkouChatTrailingMark(
    trailing: OkouChatTrailing,
    modifier: Modifier = Modifier,
    tint: Color = LocalOkouColors.current.quietMark,
    animate: Boolean = true,
    transitionKey: Any? = null,
) {
    val reduced = rememberReducedMotion()
    val animateChanges = animate && !reduced
    val holder = remember(transitionKey, animateChanges) { TrailingMarkHolder(trailing) }
    val transition =
        remember(holder, trailing) {
            val previous = holder.committed
            if (!animateChanges || previous == trailing) {
                null
            } else {
                TrailingMarkTransition.create(
                    previous = previous,
                    previousTransition = holder.transition,
                    next = trailing,
                )
            }
        }
    SideEffect {
        holder.committed = trailing
        holder.transition = transition
    }
    val activeTransition = transition?.takeUnless { it.settled }
    if (activeTransition != null) {
        LaunchedEffect(activeTransition) {
            activeTransition.progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(OkouMotion.pressMillis, easing = LinearEasing),
            )
            activeTransition.settled = true
        }
    }
    val showDeparting = activeTransition?.showDeparting == true
    if (trailing == OkouChatTrailing.None && !showDeparting) return
    val showEntering =
        trailing != OkouChatTrailing.None &&
            (activeTransition == null || activeTransition.showEntering)

    Box(
        modifier.size(okouLeadingSize(OkouIconSize.standard)).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val layerCount = (if (showDeparting) 1 else 0) + (if (showEntering) 1 else 0)
        for (slot in 0 until layerCount) {
            val isDeparting = showDeparting && slot == 0
            val kind = if (isDeparting) checkNotNull(activeTransition).departing else trailing
            key(kind) {
                TrailingMarkLayer(
                    trailing = kind,
                    tint = tint,
                    transition = activeTransition,
                    departing = isDeparting,
                )
            }
        }
    }
}

@Composable
private fun TrailingMarkLayer(
    trailing: OkouChatTrailing,
    tint: Color,
    transition: TrailingMarkTransition?,
    departing: Boolean,
) {
    val layerModifier =
        if (transition != null) {
            Modifier.graphicsLayer {
                val factor =
                    if (departing) transition.departingScale() else transition.enteringScale()
                scaleX = factor
                scaleY = factor
                alpha = if (departing) transition.departingAlpha() else transition.enteringAlpha()
            }
        } else {
            Modifier
        }
    Box(layerModifier, contentAlignment = Alignment.Center) {
        when (trailing) {
            OkouChatTrailing.None -> Unit
            OkouChatTrailing.Working -> OkouRunningSpinner()
            OkouChatTrailing.Muted -> QuietIcon(R.drawable.okou_ic_bell_off, tint)
            OkouChatTrailing.Unread -> {
                val color = LocalOkouColors.current.running
                Canvas(Modifier.size(okouLeadingSize(OkouControl.unreadDot))) { drawCircle(color) }
            }
            OkouChatTrailing.Draft -> QuietIcon(R.drawable.okou_ic_pencil, tint)
            OkouChatTrailing.Pinned -> QuietIcon(R.drawable.okou_ic_pin, tint)
        }
    }
}

@Composable
private fun QuietIcon(@DrawableRes icon: Int, tint: Color) {
    Icon(
        painterResource(icon),
        null,
        Modifier.size(okouLeadingSize(OkouIconSize.standard)),
        tint = tint,
    )
}

/** iOS draws the status emoji at the body size, 17 pt. */
private val EmojiSize = 17.dp

/**
 * A chat's status column: its status emoji, or a quiet chat glyph when it has none, so every title
 * starts on one edge. The emoji, the glyph and the column grow together with the text up to 1.6
 * times ([okouLeadingSize]), so a large emoji is never cut by its column.
 *
 * The column is hidden from accessibility, so TalkBack does not read the emoji twice: the row that
 * shows it names the status in its own `stateDescription`, beside the trailing states, as iOS
 * VoiceOver reads it. A row that drops the emoji from its title must do so.
 */
@Composable
fun OkouChatStatusColumn(
    emoji: String?,
    modifier: Modifier = Modifier,
    width: Dp = OkouControl.statusColumn,
    tint: Color = LocalOkouColors.current.quietMark,
) {
    val side = okouLeadingSize(width)
    Box(modifier.size(side).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        if (emoji != null) {
            // Sized from the column rather than in sp, so the two stop growing at the same point.
            val emojiSize = okouLeadingSize(EmojiSize)
            val (fontSize, lineHeight) =
                with(LocalDensity.current) { emojiSize.toSp() to side.toSp() }
            Text(
                emoji,
                fontSize = fontSize,
                lineHeight = lineHeight,
                maxLines = 1,
                softWrap = false,
            )
        } else {
            Icon(
                painterResource(R.drawable.okou_ic_chat),
                null,
                Modifier.size(okouLeadingSize(OkouIconSize.standard)),
                tint = tint,
            )
        }
    }
}

/**
 * iOS `OkouChatRowLabel`: a chat in a list, 48 dp tall: the optional status column ([status], 22 dp
 * wide, 10 dp before the title), the title on one body line (medium while [unread], as on the Web,
 * so a finished chat reads before its dot), and the one [trailing] mark in its 20 dp column. The
 * mark is hidden from accessibility; [stateDescription] names every state the chat is in.
 *
 * A row whose own frame is already 48 dp tall passes a [minHeight] of 0. With a [titleKey], which
 * names the chat, a new title for the same chat fades in place.
 */
@Composable
fun OkouChatRowLabel(
    title: String,
    modifier: Modifier = Modifier,
    trailing: OkouChatTrailing = OkouChatTrailing.None,
    unread: Boolean = false,
    stateDescription: String? = null,
    minHeight: Dp = OkouControl.listRow,
    titleKey: Any? = null,
    trailingModifier: Modifier = Modifier,
    trailingTint: Color = LocalOkouColors.current.quietMark,
    animateTrailing: Boolean = true,
    status: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .then(
                if (stateDescription == null) Modifier
                else Modifier.semantics { this.stateDescription = stateDescription },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
    ) {
        if (status != null) {
            Box(
                Modifier.width(okouLeadingSize(OkouControl.statusColumn)),
                contentAlignment = Alignment.CenterStart,
            ) {
                status()
            }
        }
        AnimatedTitleText(
            title,
            transitionKey = titleKey,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (unread) FontWeight.Medium else FontWeight.Normal,
        )
        OkouChatTrailingMark(
            trailing = trailing,
            modifier = trailingModifier,
            tint = trailingTint,
            animate = animateTrailing,
            transitionKey = titleKey,
        )
    }
}

/** A hairline between list sections: the projects and the chats below them. */
@Composable
fun OkouListDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier,
        thickness = OkouSpace.hairline,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}
