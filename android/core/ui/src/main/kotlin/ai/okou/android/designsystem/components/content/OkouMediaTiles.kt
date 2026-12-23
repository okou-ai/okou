package ai.okou.android.designsystem.components.content

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * iOS `OkouActionTile`: the square at the head of a sideways media strip (Camera) — its 20 dp glyph
 * over a short Subheadline label on the neutral `state-hover` fill, 88 dp with the chat corner, the
 * size of the photo thumbnails beside it.
 */
@Composable
fun OkouActionTile(
    title: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val okou = LocalOkouColors.current
    val shape = RoundedCornerShape(OkouRadius.chat)
    Column(
        modifier
            .size(OkouControl.mediaTile)
            .clip(shape)
            .background(okou.fillHover)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = OkouSpace.xs),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.six, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.standard),
            tint = okou.tokens.foreground,
        )
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            color = okou.tokens.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * iOS `OkouMediaThumbnail`: a photo in a sideways media strip — the image filling the 88 dp square,
 * a hairline edge so light photos keep their shape on white, and the pick mark in the corner.
 */
@Composable
fun OkouMediaThumbnail(image: Painter?, isSelected: Boolean, modifier: Modifier = Modifier) {
    val okou = LocalOkouColors.current
    val shape = RoundedCornerShape(OkouRadius.chat)
    Box(
        modifier
            .size(OkouControl.mediaTile)
            .clip(shape)
            .background(okou.fillHover)
            .border(OkouSpace.hairline, okou.tokens.border, shape),
    ) {
        if (image != null) {
            Image(
                image,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        OkouSelectionMark(isSelected, Modifier.align(Alignment.TopEnd).padding(OkouSpace.six))
    }
}

/**
 * iOS `OkouSelectionMark`: an open white ring over a 20 % scrim until the photo is picked, then the
 * web checkbox's checked state — an amber fill with an ink check. Decorative: the tile names its
 * own state.
 */
@Composable
fun OkouSelectionMark(isSelected: Boolean, modifier: Modifier = Modifier) {
    val okou = LocalOkouColors.current
    Box(
        modifier
            .size(OkouControl.selectionMark)
            .clip(CircleShape)
            .clearAndSetSemantics {}
            .then(
                if (isSelected) Modifier.background(okou.primaryAction)
                else
                    Modifier.background(okou.mediaScrim.copy(alpha = SelectionMarkScrim))
                        .border(SelectionMarkStroke, okou.mediaForeground, CircleShape),
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (isSelected) {
            Icon(
                painterResource(R.drawable.okou_ic_check),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.badge),
                tint = okou.onPrimaryAction,
            )
        }
    }
}

/**
 * iOS `OkouImageStack`: reserves the whole stack before thumbnails arrive. Only the front three
 * tiles are drawn, each 6 dp further right and up than the one in front; the front tile carries the
 * count on a 75 % scrim capsule. The caller names the stack for accessibility services.
 */
@Composable
fun OkouImageStack(
    count: Int,
    modifier: Modifier = Modifier,
    tile: @Composable BoxScope.(Int) -> Unit,
) {
    val okou = LocalOkouColors.current
    val shape = RoundedCornerShape(OkouRadius.chat)
    Box(modifier.clearAndSetSemantics {}, contentAlignment = Alignment.BottomStart) {
        for (index in (0 until minOf(count, 3)).reversed()) {
            Box(Modifier.padding(start = OkouSpace.six * index, bottom = OkouSpace.six * index)) {
                Box(Modifier.background(okou.tokens.background, shape)) { tile(index) }
                if (index == 0) {
                    Row(
                        Modifier.align(Alignment.BottomEnd)
                            .padding(OkouSpace.sm)
                            .background(okou.mediaScrim.copy(alpha = ImageStackScrim), CircleShape)
                            .padding(horizontal = OkouSpace.sm, vertical = OkouSpace.xs),
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painterResource(R.drawable.okou_ic_layers),
                            contentDescription = null,
                            modifier = Modifier.size(OkouIconSize.accessory),
                            tint = okou.mediaForeground,
                        )
                        Text(
                            count.toString(),
                            style =
                                MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                ),
                            color = okou.mediaForeground,
                        )
                    }
                }
            }
        }
    }
}

private const val SelectionMarkScrim = 0.2f
private val SelectionMarkStroke = 1.5.dp
private const val ImageStackScrim = 0.75f
