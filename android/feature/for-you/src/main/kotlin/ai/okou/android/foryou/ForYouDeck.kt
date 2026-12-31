package ai.okou.android.foryou

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.ForYouFeedbackRequestKind
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingCapsule
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.foryou.R
import ai.okou.android.rememberAnimationActive
import ai.okou.android.rememberReducedMotion
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * For You's presentation pieces, after iOS `ForYouCover`, `ForYouDeckLayers`, `ForYouCardLayout`
 * and the dock in `ForYouView`: a warm ground, one white card in front of the deck, the card's
 * directions as raised buttons, and the dock where a chat keeps its composer.
 */

/** The room between a card's edge and its content: more above the heading, where it curves. */
internal object ForYouCardInset {
    val top = OkouSpace.xxl
    val side = OkouSpace.xl
    /** Under the directions' own bordered rows, matching the sides. */
    val bottom = OkouSpace.xl
    /** Under a card that ends in text (a direction's context): as much as above. */
    val textBottom = top
}

/** The deck's layers peek this far below one another under the front card. */
internal val ForYouLayerDrop = 8.dp
internal const val ForYouLayerCount = 2
/** A layer is this much narrower than the card above it. */
internal const val ForYouLayerInset = 0.04f
/** Each deeper layer shows this much less of itself: the stack recedes, lighter not darker. */
private const val LayerFade = 0.14f
/** The dock's height: a 48 dp control with the iOS dock's breathing room. */
internal val ForYouDockHeight = OkouControl.minimumTarget + OkouSpace.sm

/**
 * iOS `ForYouView.dockMotion` (`OkouMotion.dock`): the one spring the page moves on (a card rising,
 * a panel arriving, the dock coming and going, the veil), with the visibility threshold an offset
 * or a size animation needs.
 */
internal fun <T> forYouDockSpring(visibilityThreshold: T? = null): SpringSpec<T> =
    if (visibilityThreshold == null) OkouMotion.dock()
    else
        spring(
            dampingRatio = OkouMotion.dockDampingRatio,
            stiffness = OkouMotion.dockStiffness,
            visibilityThreshold = visibilityThreshold,
        )

/** The big card's ground: white by day, a step darker than the directions at night. */
@Composable
@ReadOnlyComposable
internal fun forYouCardGround(): Color {
    val okou = LocalOkouColors.current
    return if (okou.dark) okou.tokens.background50 else okou.tokens.card
}

/** A direction's fill: a step back from the white card by day, a step up from it at night. */
@Composable
@ReadOnlyComposable
private fun forYouDirectionFill(): Color {
    val okou = LocalOkouColors.current
    return okou.fieldFill.compositeOver(forYouCardGround())
}

/**
 * The cards still to come, peeking under the card in front: the card's own fill, each a little
 * narrower, lower and fainter than the one above it. Flat: Android keeps elevation for layers that
 * float over content, so the stack casts no shadow (iOS draws a 6 % one). The stack fades with
 * [composing], as the direction input opens over the card's place.
 */
@Composable
internal fun ForYouDeckLayers(count: Int, composing: () -> Float, modifier: Modifier = Modifier) {
    val reduced = rememberReducedMotion()
    val ground = forYouCardGround()
    val density = LocalDensity.current
    val dropPx = with(density) { ForYouLayerDrop.toPx() }
    val radiusPx = with(density) { OkouRadius.sheet.toPx() }
    val shownStates =
        List(ForYouLayerCount) { index ->
            val layer = ForYouLayerCount - index
            animateFloatAsState(
                if (layer <= count) 1f else 0f,
                if (reduced) snap() else forYouDockSpring(),
                label = "for-you-layer-$layer",
            )
        }
    Box(
        modifier
            .graphicsLayer { alpha = 1f - composing() }
            .drawBehind {
                val corner = CornerRadius(radiusPx)
                for (index in shownStates.indices) {
                    val shown = shownStates[index].value
                    if (shown <= 0f) continue
                    val layer = ForYouLayerCount - index
                    val scaleX = 1f - layer * ForYouLayerInset
                    withTransform({
                        translate(top = layer * dropPx)
                        scale(
                            scaleX = scaleX,
                            scaleY = 1f,
                            pivot = Offset(size.width / 2f, size.height),
                        )
                    }) {
                        drawRoundRect(
                            color = ground,
                            cornerRadius = corner,
                            alpha = (shown * (1f - layer * LayerFade)).coerceIn(0f, 1f),
                        )
                    }
                }
            }
            .clearAndSetSemantics {},
    )
}

/** The card in front: white at sheet radius on the grouped ground, in flow and without a shadow. */
@Composable
internal fun ForYouCardSurface(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(OkouRadius.sheet)
    Box(
        modifier.clip(shape).background(forYouCardGround(), shape),
        content = content,
    )
}

/**
 * A card's heading over its actions, as iOS `ForYouCardLayout`. Given the deck's [height] (the
 * content room inside the insets), the actions stay at the card's foot and the heading takes what
 * is left, scrolling there when it is longer, out to the card's own edges and fading where more
 * lies. When the actions would leave the heading less than a third of the card (large text),
 * heading and actions scroll together.
 *
 * As [composing] goes from 0 to 1 the card becomes the context of the direction being written: the
 * actions fade out of it while it shrinks to its heading, at most [contextHeight] tall.
 */
@Composable
internal fun ForYouCardLayout(
    height: Dp,
    spacing: Dp,
    scroll: ScrollState,
    contextHeight: Dp = height,
    composing: () -> Float = { 0f },
    source: (@Composable ColumnScope.() -> Unit)? = null,
    heading: @Composable ColumnScope.() -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val fadeColor = forYouCardGround()
    var actionsHeight by remember { mutableIntStateOf(0) }
    var sourceHeight by remember { mutableIntStateOf(0) }
    var headingHeight by remember { mutableIntStateOf(-1) }
    val latestComposing by rememberUpdatedState(composing)
    val resting by remember { derivedStateOf { latestComposing() == 0f } }
    val showsActions by remember { derivedStateOf { latestComposing() < 1f } }
    val heightPx = with(density) { height.roundToPx() }
    val spacingPx = with(density) { spacing.roundToPx() }
    val fits = heightPx - actionsHeight - spacingPx >= heightPx / 3
    // The card grows back as the keyboard goes down. Judged on its first, short height the actions
    // would land under the heading and then drop to the foot, so they return to where they were
    // until the height agrees.
    val placement = remember { ActionsPlacement() }
    val pinsActions = if (resting) placement.returning ?: fits else placement.pinned
    SideEffect {
        if (!resting) placement.returning = placement.pinned
        else if (placement.returning == null || placement.returning == fits) {
            placement.returning = null
            placement.pinned = fits
        }
    }
    val leaving: @Composable (Modifier) -> Unit = { modifier ->
        if (showsActions) {
            Column(
                modifier
                    .leavesWith { latestComposing() }
                    .padding(top = spacing)
                    .onSizeChanged { actionsHeight = it.height },
                content = actions,
            )
        }
    }
    Layout(
        content = {
            ForYouScrollRegion(
                scroll,
                fadeColor,
                Modifier.fillMaxWidth(),
                PaddingValues(
                    start = ForYouCardInset.side,
                    end = ForYouCardInset.side,
                    top = ForYouCardInset.top,
                ),
            ) {
                if (source != null && showsActions) {
                    Column(
                        Modifier.leavesWith { latestComposing() }
                            .onSizeChanged { sourceHeight = it.height },
                        content = source,
                    )
                }
                Column(Modifier.onSizeChanged { headingHeight = it.height }, content = heading)
                if (!pinsActions) leaving(Modifier)
                // Under pinned actions the text scrolls away at their edge; without them it runs
                // out through the card's own foot.
                Spacer(
                    Modifier.layout { measurable, _ ->
                        val rest = if (pinsActions) 0.dp else ForYouCardInset.bottom
                        val room = lerp(rest, ForYouCardInset.textBottom, latestComposing())
                        val placeable = measurable.measure(Constraints())
                        layout(0, room.roundToPx()) { placeable.place(0, 0) }
                    },
                )
            }
            if (pinsActions) leaving(Modifier.padding(horizontal = ForYouCardInset.side))
        },
    ) { measurables, constraints ->
        val progress = latestComposing()
        val region = measurables.first()
        val foot =
            measurables
                .getOrNull(1)
                ?.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        val rest = (ForYouCardInset.top + height + ForYouCardInset.bottom).roundToPx()
        val total =
            if (progress == 0f) rest
            else {
                val most =
                    (ForYouCardInset.top + contextHeight + ForYouCardInset.textBottom).roundToPx()
                val natural =
                    if (headingHeight >= 0) {
                        val sourcePx =
                            if (source != null && showsActions) {
                                (sourceHeight * (1f - progress)).roundToInt()
                            } else 0
                        val inlineActionsPx =
                            if (!pinsActions && showsActions) {
                                ((actionsHeight + spacingPx) * (1f - progress)).roundToInt()
                            } else 0
                        val spacerRest = if (pinsActions) 0.dp else ForYouCardInset.bottom
                        val bottomSpacerPx =
                            lerp(spacerRest, ForYouCardInset.textBottom, progress).roundToPx()
                        ForYouCardInset.top.roundToPx() +
                            sourcePx +
                            headingHeight +
                            inlineActionsPx +
                            bottomSpacerPx
                    } else {
                        region.maxIntrinsicHeight(constraints.maxWidth)
                    }
                val context = minOf(most, natural)
                lerp(rest, context, progress)
            }
        val inset = if (foot == null) 0 else lerp(ForYouCardInset.bottom.roundToPx(), 0, progress)
        val room = (total - inset - (foot?.height ?: 0)).coerceAtLeast(0)
        val text = region.measure(constraints.copy(minHeight = room, maxHeight = room))
        layout(constraints.maxWidth, total) {
            text.place(0, 0)
            foot?.place(0, room)
        }
    }
}

/** Where a card's actions sit, kept while a direction is written so they come back there. */
private class ActionsPlacement {
    var pinned = true
    var returning: Boolean? = null
}

/** Fades content out as [progress] goes from 0 to 1, giving up its height with it. */
internal fun Modifier.leavesWith(progress: () -> Float): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val shown = 1f - progress()
        layout(placeable.width, (placeable.height * shown).roundToInt()) {
            placeable.placeWithLayer(0, 0) { alpha = shown }
        }
    }

/**
 * Scrolls within the card and fades out into opaque [fadeColor] at whichever end more lies beyond.
 * Drawing a ground-colored overlay avoids forcing the entire scrollable card into an offscreen
 * compositing layer and relies on [ForYouCardSurface] painting [fadeColor] beneath it.
 */
@Composable
private fun ForYouScrollRegion(
    state: ScrollState,
    fadeColor: Color,
    modifier: Modifier,
    padding: PaddingValues,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = rememberReducedMotion()
    val topEdge =
        remember(state) {
            Animatable(Snapshot.withoutReadObservation { if (state.canScrollBackward) 0f else 1f })
        }
    val bottomEdge =
        remember(state) {
            Animatable(
                Snapshot.withoutReadObservation {
                    if (state.maxValue != Int.MAX_VALUE && state.canScrollForward) 0f else 1f
                },
            )
        }
    // iOS `OkouMotion.transition`: ease-in-out over 250 ms.
    LaunchedEffect(state, reduced) {
        launch {
            snapshotFlow { state.canScrollBackward }
                .collectLatest { more ->
                    val target = if (more) 0f else 1f
                    if (topEdge.value == target) return@collectLatest
                    if (reduced) topEdge.snapTo(target)
                    else topEdge.animateTo(target, OkouMotion.transition())
                }
        }
        launch {
            snapshotFlow { state.maxValue != Int.MAX_VALUE && state.canScrollForward }
                .collectLatest { more ->
                    val target = if (more) 0f else 1f
                    if (bottomEdge.value == target) return@collectLatest
                    if (reduced) bottomEdge.snapTo(target)
                    else bottomEdge.animateTo(target, OkouMotion.transition())
                }
        }
    }
    val fade = with(LocalDensity.current) { OkouSpace.xxxl.toPx() }
    val topBrush =
        remember(fadeColor, fade) {
            Brush.verticalGradient(
                0f to fadeColor,
                1f to fadeColor.copy(alpha = 0f),
                startY = 0f,
                endY = fade,
            )
        }
    val bottomBrush =
        remember(fadeColor, fade) {
            Brush.verticalGradient(
                0f to fadeColor.copy(alpha = 0f),
                1f to fadeColor,
                startY = 0f,
                endY = fade,
            )
        }
    Column(
        modifier
            .drawWithContent {
                drawContent()
                val band = minOf(fade, size.height / 2f)
                if (band <= 0f) return@drawWithContent
                val topAlpha = (1f - topEdge.value).coerceIn(0f, 1f)
                if (topAlpha > 0f) {
                    drawScrollEdgeFade(topBrush, band, fade, topAlpha)
                }
                val bottomAlpha = (1f - bottomEdge.value).coerceIn(0f, 1f)
                if (bottomAlpha > 0f) {
                    translate(top = size.height - band) {
                        drawScrollEdgeFade(bottomBrush, band, fade, bottomAlpha)
                    }
                }
            }
            .verticalScroll(state)
            .padding(padding),
        content = content,
    )
}

private fun DrawScope.drawScrollEdgeFade(brush: Brush, band: Float, fade: Float, alpha: Float) {
    if (band == fade) {
        drawRect(brush, size = Size(size.width, band), alpha = alpha)
    } else {
        scale(1f, band / fade, pivot = Offset.Zero) {
            drawRect(brush, size = Size(size.width, fade), alpha = alpha)
        }
    }
}

/**
 * A direction's raised button, as the web draws its options: its label and description over a fill
 * a step off the card, with no line. The press is Material's ripple plus the iOS ease-in to 98 %;
 * while another choice is under way it fades, and the one being chosen shows its progress along its
 * foot.
 */
@Composable
internal fun ForYouOptionButton(
    label: String,
    description: String,
    sends: Boolean,
    pending: Boolean,
    enabled: Boolean,
    clickLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = rememberReducedMotion()
    val colors = MaterialTheme.colorScheme
    val tokens = LocalOkouColors.current.tokens
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            if (pressed && !reduced) 0.98f else 1f,
            // iOS `OkouMotion.press`: ease-out over 150 ms.
            if (reduced) snap() else OkouMotion.press(),
            label = "for-you-option-press",
        )
    val shape = RoundedCornerShape(OkouRadius.control)
    Box(
        modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled || pending) 1f else 0.5f
            }
            .clip(shape)
            .background(forYouDirectionFill(), shape)
            .updateFocusOutline(shape, colors.onSurface)
            .clickable(
                interactionSource = interaction,
                indication = ripple(),
                enabled = enabled,
                role = Role.Button,
                onClickLabel = clickLabel,
                onClick = onClick,
            )
            .heightIn(min = OkouControl.minimumTarget),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(OkouSpace.lg),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.six),
        ) {
            Text(
                label,
                color = colors.onSurface,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            )
            if (description.isNotBlank()) {
                // A long description keeps its first lines; TalkBack reads all of it.
                Text(
                    description,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (pending)
            ForYouOptionProgress(
                sends,
                Modifier.align(Alignment.BottomStart).testTag("for_you_option_progress"),
            )
    }
}

/** SwiftUI's `.easeInOut`, which the iOS progress line runs on. */
private val ProgressEasing = OkouMotion.transitionEasing
/** One run of the progress line along a chosen direction's foot, as on iOS. */
private const val ProgressMillis = 1100

/**
 * A 2 dp line that runs along a chosen direction's foot while its choice is under way: amber for
 * one that sends, the control border for one that drafts. Under reduced motion it holds still.
 */
@Composable
private fun ForYouOptionProgress(sends: Boolean, modifier: Modifier) {
    val okou = LocalOkouColors.current
    // The sending line shares the filled action color.
    val color = if (sends) okou.primaryAction else okou.tokens.controlBorder
    val line = Modifier.fillMaxWidth().height(OkouSpace.two).clearAndSetSemantics {}
    if (!rememberAnimationActive()) {
        Box(modifier.then(line).background(color.copy(alpha = 0.6f)))
        return
    }
    val travel by
        rememberInfiniteTransition(label = "for-you-option-progress")
            .animateFloat(
                0f,
                1f,
                infiniteRepeatable(
                    tween(ProgressMillis, easing = ProgressEasing),
                    RepeatMode.Restart,
                ),
                label = "for-you-option-travel",
            )
    Canvas(modifier.then(line)) {
        val width = size.width * 0.4f
        drawRoundRect(
            color,
            topLeft = Offset(-width + (size.width + width) * travel, 0f),
            size = Size(width, size.height),
            cornerRadius = CornerRadius(size.height / 2),
        )
    }
}

/**
 * The quiet chip that opens a suggestion's source chat, as iOS `ForYouChipButtonStyle`: Material's
 * assist chip on the neutral state layer (`8 dp` corners, `36 dp` tall within the `48 dp` target),
 * held by the `1 dp` edge of Android's neutral controls, the chat glyph, the chat's title in the
 * muted Subheadline and a quiet chevron. TalkBack hears [description] ("View source · <chat>"), as
 * the button it replaces read.
 */
@Composable
internal fun ForYouSourceChip(
    title: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val okou = LocalOkouColors.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    AssistChip(
        onClick = onClick,
        label = {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier =
            modifier.heightIn(min = OkouControl.inlineActionHeight).semantics {
                contentDescription = description
            },
        enabled = enabled,
        leadingIcon = {
            Icon(
                painterResource(UiR.drawable.okou_ic_chat),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.inline),
            )
        },
        trailingIcon = {
            Icon(
                painterResource(UiR.drawable.okou_ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.accessory),
            )
        },
        shape = RoundedCornerShape(OkouRadius.small),
        colors =
            AssistChipDefaults.assistChipColors(
                containerColor = okou.tokens.stateHover,
                labelColor = muted,
                leadingIconContentColor = muted,
                trailingIconContentColor = okou.quietMark,
                disabledContainerColor = okou.tokens.stateHover,
                disabledLabelColor = muted.copy(alpha = 0.5f),
                disabledLeadingIconContentColor = muted.copy(alpha = 0.5f),
                disabledTrailingIconContentColor = okou.quietMark.copy(alpha = 0.5f),
            ),
        border = null,
    )
}

/** The automation card's quiet label, in the source chip's shape: it says who speaks, no link. */
@Composable
internal fun ForYouSystemChip(modifier: Modifier = Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier
            .background(
                LocalOkouColors.current.tokens.stateHover,
                RoundedCornerShape(OkouRadius.small),
            )
            .heightIn(min = OkouControl.inlineActionHeight)
            .padding(horizontal = OkouSpace.ten),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(UiR.drawable.okou_ic_account_tree),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = muted,
        )
        Text(
            stringResource(R.string.for_you_automation_system),
            color = muted,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * The first load draws the card it stands for in skeleton grey, where the card will appear: two
 * lines of title, four of reason, and two directions at the foot.
 */
@Composable
internal fun ForYouLoadingCard(height: Dp, modifier: Modifier = Modifier) {
    val titleLine = 18.dp
    val textLine = 12.dp
    val shortEnd = 96.dp
    val content =
        Modifier.padding(
            start = ForYouCardInset.side,
            end = ForYouCardInset.side,
            top = ForYouCardInset.top,
            bottom = ForYouCardInset.bottom,
        )
    Column(
        modifier.then(content).height(height),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xl),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
            OkouSkeletonBlock(Modifier.fillMaxWidth().height(titleLine))
            OkouSkeletonBlock(Modifier.padding(end = shortEnd).fillMaxWidth().height(titleLine))
            Column(
                Modifier.padding(top = OkouSpace.sm),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.ten),
            ) {
                repeat(3) { OkouSkeletonBlock(Modifier.fillMaxWidth().height(textLine)) }
                OkouSkeletonBlock(
                    Modifier.padding(end = shortEnd * 1.5f).fillMaxWidth().height(textLine),
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            repeat(2) {
                val shape = RoundedCornerShape(OkouRadius.control)
                Column(
                    Modifier.fillMaxWidth()
                        .background(forYouDirectionFill(), shape)
                        .padding(OkouSpace.lg),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.ten),
                ) {
                    OkouSkeletonBlock(
                        Modifier.padding(end = shortEnd).fillMaxWidth().height(textLine),
                    )
                    OkouSkeletonBlock(
                        Modifier.padding(end = shortEnd / 2).fillMaxWidth().height(textLine),
                    )
                }
            }
        }
    }
}

/**
 * Below a suggestion, where a chat keeps its composer: the member's own direction as the inbox's
 * New Message capsule ("What do you have in mind?" in the placeholder grey), and a round ✕, as
 * search is, that opens the ways to turn the suggestion down in a menu at the button.
 */
@Composable
internal fun ForYouDock(
    enabled: Boolean,
    openDirection: () -> Unit,
    dismissOpen: Boolean,
    showDismiss: (Boolean) -> Unit,
    respond: (ForYouFeedbackRequestKind) -> Unit,
    directionFocus: FocusRequester,
    dismissFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    // TalkBack hears what the capsule does, as the iOS hint says it.
    val write = stringResource(R.string.for_you_write)
    Row(
        modifier.heightIn(min = ForYouDockHeight),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OkouFloatingCapsule(
            icon = UiR.drawable.okou_ic_edit_square,
            label = stringResource(R.string.for_you_note),
            onClick = openDirection,
            enabled = enabled,
            modifier =
                Modifier.weight(1f)
                    .focusRequester(directionFocus)
                    .testTag("for_you_direction")
                    .clickLabel(write, enabled, openDirection),
        )
        Box {
            OkouFloatingIconButton(
                icon = UiR.drawable.okou_ic_close,
                contentDescription = stringResource(R.string.for_you_dismiss),
                onClick = { showDismiss(true) },
                enabled = enabled,
                modifier = Modifier.focusRequester(dismissFocus).testTag("for_you_dismiss"),
            )
            ForYouDismissMenu(dismissOpen, { showDismiss(false) }, respond)
        }
    }
}

/** The web's four answers to "How is this suggestion?", then leaving without one, as on iOS. */
@Composable
private fun ForYouDismissMenu(
    open: Boolean,
    close: () -> Unit,
    respond: (ForYouFeedbackRequestKind) -> Unit,
) {
    val items = ForYouAnswers.map { answer ->
        WorkspaceMenuItem(stringResource(answer.label), answer.icon) { respond(answer.kind) }
    }
    WorkspaceMenu(
        expanded = open,
        items = items,
        close = close,
        heading = stringResource(R.string.for_you_feedback_title),
        separatorBefore = items.lastIndex,
    )
}

private class ForYouAnswer(
    val kind: ForYouFeedbackRequestKind,
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
)

private val ForYouAnswers =
    listOf(
        ForYouAnswer(
            ForYouFeedbackRequestKind.ALREADY_DONE,
            R.string.for_you_feedback_done,
            UiR.drawable.okou_ic_circle_check,
        ),
        ForYouAnswer(
            ForYouFeedbackRequestKind.NOT_PLANNED,
            R.string.for_you_feedback_not_planned,
            UiR.drawable.okou_ic_circle_minus,
        ),
        ForYouAnswer(
            ForYouFeedbackRequestKind.LATER,
            R.string.for_you_later,
            UiR.drawable.okou_ic_schedule,
        ),
        ForYouAnswer(
            ForYouFeedbackRequestKind.LESS_LIKE_THIS,
            R.string.for_you_feedback_less,
            UiR.drawable.okou_ic_visibility_off,
        ),
        ForYouAnswer(
            ForYouFeedbackRequestKind.DISMISSED,
            R.string.for_you_feedback_dismiss,
            UiR.drawable.okou_ic_close,
        ),
    )

/** Names a control's click for TalkBack; a disabled control keeps no action. */
private fun Modifier.clickLabel(label: String, enabled: Boolean, action: () -> Unit): Modifier =
    if (!enabled) this
    else
        semantics {
            onClick(label = label) {
                action()
                true
            }
        }

/** The dock's place, kept on a card without a dock so the deck's top edge never moves. */
@Composable
internal fun ForYouDockSpace(modifier: Modifier = Modifier) {
    Spacer(modifier.height(ForYouDockHeight).clearAndSetSemantics {})
}

/** Readable width for the card, the deck and the dock, as iOS `OkouControl.readableWidth`. */
internal fun Modifier.forYouReadableWidth(inset: Dp): Modifier =
    padding(horizontal = inset).widthIn(max = OkouControl.readableWidth).fillMaxWidth()
