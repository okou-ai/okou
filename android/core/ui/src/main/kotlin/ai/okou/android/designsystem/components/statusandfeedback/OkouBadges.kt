package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Badge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Material's small badge is 6 dp, the dot iOS leaves after cutting its 2 dp ring. */
private val UnreadDot = 6.dp
/** The transparent gap cut around a badge's outer edge. */
private val CutGap = OkouSpace.two
/** The cut around the dot: iOS strokes 2 dp centred on the 8 dp dot's edge, clearing to 5 dp. */
private val UnreadCut = UnreadDot / 2 + CutGap

/** Corner badge kinds rendered over a glyph's top-end corner by [OkouActivityBadge]. */
enum class OkouBadgeKind {
    None,
    Unread,
    Running,
}

/**
 * iOS `OkouUnreadBadge`: a quiet `running` dot on a glyph's top-end corner, as an iOS badged
 * symbol. The dot is Material's small [Badge]; a ring cut out of the glyph keeps a gap between
 * them, so the host surface shows through. Its centre sits 2 dp in from the glyph's top-end corner.
 * Visibility changes animate over [OkouMotion.press] unless reduced motion is active. The control
 * owns the accessible value (Unread).
 */
@Composable
fun OkouUnreadBadge(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    OkouActivityBadge(
        kind = if (visible) OkouBadgeKind.Unread else OkouBadgeKind.None,
        modifier = modifier,
        content = content,
    )
}

/**
 * Single-slot corner badge host for [OkouBadgeKind.Unread] (a 6 dp [Badge] dot) and
 * [OkouBadgeKind.Running] (a body-scaled 10 dp [OkouRunningSpinner]), replacing separate unread and
 * running wrappers so the wrapped glyph stays in one composition slot. Cuts a single transparent
 * gap beneath active overlays without allocating an offscreen layer, animates status changes with
 * [OkouMotion.press], multiplies them by [visibility], and unmounts [OkouRunningSpinner] as soon as
 * its effective progress reaches zero.
 */
@Composable
fun OkouActivityBadge(
    kind: OkouBadgeKind,
    modifier: Modifier = Modifier,
    visibility: () -> Float = { 1f },
    animate: Boolean = true,
    content: @Composable () -> Unit,
) {
    val reduced = rememberReducedMotion()
    // Retain a snap decision for the current kind across follow-up recompositions while still
    // snapping immediately if reduced motion turns on mid-transition.
    val animateKind = remember(kind) { animate }
    val animateChanges = animate && animateKind && !reduced
    val latestVisibility = rememberUpdatedState(visibility)
    val unreadProgress =
        rememberBadgeChannel(
            target = if (kind == OkouBadgeKind.Unread) 1f else 0f,
            animateChanges = animateChanges,
            visibility = latestVisibility,
        )
    val runningProgress =
        rememberBadgeChannel(
            target = if (kind == OkouBadgeKind.Running) 1f else 0f,
            animateChanges = animateChanges,
            visibility = latestVisibility,
        )
    val mountUnread by remember(unreadProgress) { derivedStateOf { unreadProgress() > 0f } }
    val mountRunning by remember(runningProgress) { derivedStateOf { runningProgress() > 0f } }
    val runningSide = scaledWithBody(OkouIconSize.runningBadge)
    val runningCutRadius = runningSide / 2 + CutGap
    val runningCutInset = runningSide / 2 - OkouSpace.three
    Box(modifier) {
        Box(
            Modifier.cornerCut(
                unreadProgress = unreadProgress,
                runningProgress = runningProgress,
                runningCutRadius = runningCutRadius,
                runningCutInset = runningCutInset,
            ),
        ) {
            content()
        }
        if (mountUnread) {
            Badge(
                Modifier.align(Alignment.TopEnd)
                    .offset(x = cornerInset(UnreadDot), y = -cornerInset(UnreadDot))
                    .graphicsLayer {
                        val progress = unreadProgress()
                        scaleX = progress
                        scaleY = progress
                        alpha = progress
                    }
                    .clearAndSetSemantics {},
                containerColor = LocalOkouColors.current.running,
            )
        }
        if (mountRunning) {
            OkouRunningSpinner(
                Modifier.align(Alignment.TopEnd)
                    .offset(x = OkouSpace.three, y = -OkouSpace.three)
                    .graphicsLayer {
                        val progress = runningProgress()
                        scaleX = progress
                        scaleY = progress
                        alpha = progress
                    },
                size = OkouIconSize.runningBadge,
            )
        }
    }
}

private class BadgeChannel(initial: Float) {
    val animatable = Animatable(initial)
    var committedTarget: Float = initial
}

@Composable
private fun rememberBadgeChannel(
    target: Float,
    animateChanges: Boolean,
    visibility: State<() -> Float>,
): () -> Float {
    val channel = remember { BadgeChannel(target) }
    val latestAnimate = rememberUpdatedState(animateChanges)
    val latestTarget = rememberUpdatedState(target)
    var needsSync by remember { mutableStateOf(false) }
    val targetChanged = channel.committedTarget != target
    SideEffect {
        if (channel.committedTarget != target) {
            channel.committedTarget = target
            needsSync = true
        } else if (!animateChanges && channel.animatable.value != target) {
            needsSync = true
        }
    }
    if (targetChanged || needsSync) {
        LaunchedEffect(target, animateChanges) {
            if (!animateChanges || visibility.value() <= 0f) {
                channel.animatable.snapTo(target)
            } else if (channel.animatable.value != target) {
                channel.animatable.animateTo(target, OkouMotion.press())
            }
            needsSync = false
        }
    }
    return remember(channel) {
        {
            val weight = if (latestAnimate.value) channel.animatable.value else latestTarget.value
            (visibility.value().coerceIn(0f, 1f) * weight).coerceIn(0f, 1f)
        }
    }
}

/** How far a badge of [side] moves out so its centre sits 2 dp in from the corner. */
private fun cornerInset(side: Dp): Dp = side / 2 - OkouSpace.two

/**
 * Clips scaled circles centred in from the top-end corner under active badges without allocating an
 * offscreen layer.
 */
private fun Modifier.cornerCut(
    unreadProgress: () -> Float,
    runningProgress: () -> Float,
    runningCutRadius: Dp,
    runningCutInset: Dp,
): Modifier =
    drawWithCache {
        val unreadInsetPx = OkouSpace.two.toPx()
        val unreadRadiusPx = UnreadCut.toPx()
        val runningInsetPx = runningCutInset.toPx()
        val runningRadiusPx = runningCutRadius.toPx()
        val cutout = Path()
        var cachedDirection: LayoutDirection? = null
        var cachedUnreadRadius = -1f
        var cachedRunningRadius = -1f
        onDrawWithContent {
            val uRadius = unreadRadiusPx * unreadProgress().coerceIn(0f, 1f)
            val rRadius = runningRadiusPx * runningProgress().coerceIn(0f, 1f)
            if (uRadius <= 0f && rRadius <= 0f) {
                drawContent()
                return@onDrawWithContent
            }
            if (
                cachedDirection != layoutDirection ||
                    cachedUnreadRadius != uRadius ||
                    cachedRunningRadius != rRadius
            ) {
                cachedDirection = layoutDirection
                cachedUnreadRadius = uRadius
                cachedRunningRadius = rRadius
                cutout.rewind()
                if (uRadius > 0f) {
                    val centerX =
                        if (layoutDirection == LayoutDirection.Rtl) unreadInsetPx
                        else size.width - unreadInsetPx
                    cutout.addOval(Rect(Offset(centerX, unreadInsetPx), uRadius))
                }
                if (rRadius > 0f) {
                    val centerX =
                        if (layoutDirection == LayoutDirection.Rtl) runningInsetPx
                        else size.width - runningInsetPx
                    cutout.addOval(Rect(Offset(centerX, runningInsetPx), rRadius))
                }
            }
            clipPath(cutout, clipOp = ClipOp.Difference) { this@onDrawWithContent.drawContent() }
        }
    }
