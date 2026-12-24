package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Badge
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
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

/**
 * iOS `OkouUnreadBadge`: a quiet `running` dot on a glyph's top-end corner, as an iOS badged
 * symbol. The dot is Material's small [Badge]; a ring cut out of the glyph keeps a gap between
 * them, so the host surface shows through. Its centre sits 2 dp in from the glyph's top-end corner.
 * The control owns the accessible value (Unread).
 */
@Composable
fun OkouUnreadBadge(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier) {
        Box(Modifier.cornerCut(visible, UnreadCut)) { content() }
        if (visible) {
            Badge(
                Modifier.align(Alignment.TopEnd)
                    .offset(x = cornerInset(UnreadDot), y = -cornerInset(UnreadDot))
                    .clearAndSetSemantics {},
                containerColor = LocalOkouColors.current.running,
            )
        }
    }
}

/**
 * iOS `OkouRunningBadge`: a working chat inside a folded project, a 10 dp [OkouRunningSpinner] over
 * the folder's top-end corner, where [OkouUnreadBadge] puts its dot, with a 2 dp cut ring. The
 * project row shows one badge, and unread wins.
 */
@Composable
fun OkouRunningBadge(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val side = scaledWithBody(OkouIconSize.runningBadge)
    val cutRadius = side / 2 + CutGap
    val cutInset = side / 2 - OkouSpace.three
    Box(modifier) {
        Box(Modifier.cornerCut(visible, cutRadius, cutInset)) { content() }
        if (visible) {
            OkouRunningSpinner(
                Modifier.align(Alignment.TopEnd).offset(x = OkouSpace.three, y = -OkouSpace.three),
                size = OkouIconSize.runningBadge,
            )
        }
    }
}

/** How far a badge of [side] moves out so its centre sits 2 dp in from the corner. */
private fun cornerInset(side: Dp): Dp = side / 2 - OkouSpace.two

/** Clears a circle of [radius] centred [inset] in from the top-end corner, under the badge. */
private fun Modifier.cornerCut(visible: Boolean, radius: Dp, inset: Dp = OkouSpace.two): Modifier =
    if (!visible) this
    else
        drawWithCache {
            val layerPaint = Paint()
            val layerBounds = Rect(Offset.Zero, size)
            val offset = inset.toPx()
            val cutRadius = radius.toPx()
            onDrawWithContent {
                val centerX =
                    if (layoutDirection == LayoutDirection.Rtl) offset else size.width - offset
                drawIntoCanvas { it.saveLayer(layerBounds, layerPaint) }
                try {
                    drawContent()
                    drawCircle(
                        Color.Black,
                        radius = cutRadius,
                        center = Offset(centerX, offset),
                        blendMode = BlendMode.Clear,
                    )
                } finally {
                    drawIntoCanvas { it.restore() }
                }
            }
        }
