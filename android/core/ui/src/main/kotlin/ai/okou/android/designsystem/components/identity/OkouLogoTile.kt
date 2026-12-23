package ai.okou.android.designsystem.components.identity

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp

/**
 * iOS `OkouLogoTile`: a partner or connector mark on a quiet square tile, as app catalogs show
 * apps. The tile, not the mark, sets the size (44 dp on a card, 64 dp on a detail page), so logos
 * of any shape line up; its corner is 27 % of the side, like an app icon's, on the `state-hover`
 * fill with a hairline edge. Decorative: the row around it names the partner.
 */
@Composable
fun OkouLogoTile(
    size: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val okou = LocalOkouColors.current
    val shape = RoundedCornerShape(size * OkouLogoTileCornerRatio)
    Box(
        modifier
            .size(size)
            .background(okou.fillHover, shape)
            .border(OkouSpace.hairline, okou.tokens.border, shape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** iOS `size * 0.27`, the tile's continuous corner. */
const val OkouLogoTileCornerRatio = 0.27f
