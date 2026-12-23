package ai.okou.android.designsystem.components.selectionandinput

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/**
 * iOS `OkouAddIndicator`, ported (Material has no counterpart): the trailing control on a catalog
 * card as the web draws it. "+" in a 32 dp outlined square (8 dp corner, `control-border` hairline)
 * adds straight from the list without opening the item, a 16 dp glyph in supporting text; once
 * added it is the row chevron ([OkouRowChevron]) and the whole card opens the item. Both are
 * centred in the 48 dp touch target. The card owns the click and the accessible name.
 */
@Composable
fun OkouAddIndicator(isAdded: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(OkouControl.minimumTarget), contentAlignment = Alignment.Center) {
        if (isAdded) {
            OkouRowChevron()
        } else {
            val okou = LocalOkouColors.current
            val shape = RoundedCornerShape(OkouRadius.small)
            Box(
                Modifier.size(OkouControl.addControl)
                    .border(OkouSpace.hairline, okou.tokens.controlBorder, shape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.okou_ic_add),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.inline),
                    tint = okou.tokens.mutedForeground,
                )
            }
        }
    }
}
