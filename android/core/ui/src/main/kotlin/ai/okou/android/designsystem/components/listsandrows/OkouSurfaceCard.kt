package ai.okou.android.designsystem.components.listsandrows

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.ProvideDetailsCardWidth
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.designsystem.components.identity.OkouLogoTile
import ai.okou.android.designsystem.components.identity.OkouLogoTileCornerRatio
import ai.okou.android.designsystem.components.selectionandinput.OkouAddIndicator
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** iOS `OkouSurfaceStyle`'s default corner: a card standing on the page canvas. */
val OkouSurfaceCardShape: Shape = RoundedCornerShape(OkouRadius.card)

/**
 * Material 3 `Card` colours themed as iOS `OkouSurfaceStyle`: `cardFill` with no edge, kept when
 * the card is disabled (its content dims instead), or the neutral selected fill in a two-pane list.
 */
@Composable
fun okouSurfaceCardColors(selected: Boolean = false): CardColors {
    val container =
        if (selected) MaterialTheme.colorScheme.secondaryContainer
        else LocalOkouColors.current.cardFill
    return CardDefaults.cardColors(
        containerColor = container,
        contentColor = MaterialTheme.colorScheme.onSurface,
        disabledContainerColor = container,
        disabledContentColor = MaterialTheme.colorScheme.onSurface,
    )
}

/**
 * A card on the page canvas, iOS `OkouSurfaceStyle` on a flat Material 3 filled `Card`: the tonal
 * `cardFill`, no outline and 20 dp corners. On the grouped ground use [OkouInsetGroup] instead,
 * whose rows need no edge there.
 */
@Composable
fun OkouSurfaceCard(
    modifier: Modifier = Modifier,
    shape: Shape = OkouSurfaceCardShape,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier.fillMaxWidth(),
        shape = shape,
        colors = okouSurfaceCardColors(),
    ) {
        ProvideDetailsCardWidth { Column(Modifier.fillMaxWidth(), content = content) }
    }
}

/**
 * One lazy item's slice of an [OkouSurfaceCard], so a long card keeps each row its own list item:
 * the first slice carries the top corners, the last the bottom ones, and the edge runs unbroken
 * down the sides.
 */
@Composable
fun Modifier.okouSurfaceCardSlice(index: Int, count: Int): Modifier {
    val fill = LocalOkouColors.current.tokens.card
    val edge = LocalOkouColors.current.tokens.border
    return drawBehind {
        val radius = CornerRadius(OkouRadius.card.toPx())
        val stroke = OkouSpace.hairline.toPx()
        // The outline of the whole card reaches past this slice where a neighbour continues it.
        val above = if (index == 0) 0f else 2 * radius.y
        val below = if (index == count - 1) 0f else 2 * radius.y
        clipRect {
            drawRoundRect(
                fill,
                topLeft = Offset(0f, -above),
                size = Size(size.width, size.height + above + below),
                cornerRadius = radius,
            )
            drawRoundRect(
                edge,
                topLeft = Offset(stroke / 2, stroke / 2 - above),
                size = Size(size.width - stroke, size.height + above + below - stroke),
                cornerRadius = radius,
                style = Stroke(stroke),
            )
        }
    }
}

/**
 * An item of a catalog, as iOS `ComposerConnectorDirectory` draws its card: the 44 dp tile, the
 * name in body medium with footnote lines under it, and the trailing [OkouAddIndicator] ([isAdded]
 * false draws the "+"). The whole card opens the item. Cards stand 8 dp apart on the page's 16 dp
 * edge; [position] places a card in its group. In a two-pane layout the open item's card takes the
 * neutral selected fill.
 */
@Composable
fun OkouDirectoryCard(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    position: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    isAdded: Boolean = true,
    mark: @Composable () -> Unit,
    supportingContent: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    WithButtonFocusOutline(colors.onSurface) {
        Card(
            onClick = onClick,
            modifier =
                Modifier.okouDirectoryCardPlacement(position, topOffset)
                    .then(modifier)
                    .alpha(if (enabled) 1f else 0.5f)
                    .semantics { this.selected = selected },
            enabled = enabled,
            shape = OkouSurfaceCardShape,
            colors = okouSurfaceCardColors(selected),
        ) {
            OkouDirectoryCardRow {
                OkouLogoTile(OkouControl.logoTile) { mark() }
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
                ) {
                    Text(
                        title,
                        color = colors.onSurface,
                        style =
                            MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                        ProvideTextStyle(MaterialTheme.typography.bodySmall) {
                            supportingContent()
                        }
                    }
                }
                OkouAddIndicator(isAdded)
            }
        }
    }
}

/** Keep the workflow purpose above its status. Connector cards have one supporting line. */
@Composable
fun OkouDirectoryCardSkeleton(
    modifier: Modifier = Modifier,
    position: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    showDescription: Boolean = false,
) {
    val typography = MaterialTheme.typography
    OkouSurfaceCard(Modifier.okouDirectoryCardPlacement(position, topOffset).then(modifier)) {
        OkouDirectoryCardRow {
            OkouSkeletonBlock(
                Modifier.size(OkouControl.logoTile),
                cornerRadius = OkouControl.logoTile * OkouLogoTileCornerRatio,
            )
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
            ) {
                WorkspaceToolDirectorySkeletonLine(
                    typography.bodyLarge.lineHeight,
                    Modifier.fillMaxWidth(.4f),
                )
                if (showDescription) {
                    WorkspaceToolDirectorySkeletonLine(
                        typography.bodySmall.lineHeight,
                        Modifier.fillMaxWidth(.9f),
                    )
                }
                WorkspaceToolDirectorySkeletonLine(
                    typography.bodySmall.lineHeight,
                    Modifier.fillMaxWidth(.7f),
                )
            }
            Spacer(Modifier.size(OkouControl.minimumTarget))
        }
    }
}

@Composable
private fun OkouDirectoryCardRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .padding(
                start = OkouSpace.lg,
                end = OkouSpace.six,
                top = OkouSpace.md,
                bottom = OkouSpace.md,
            ),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

private fun Modifier.okouDirectoryCardPlacement(
    position: SegmentedRowPosition?,
    topOffset: Dp,
): Modifier {
    val first = position == null || position.index == 0
    val last = position == null || position.index == position.count - 1
    return fillMaxWidth()
        .padding(
            start = OkouControl.pageInset,
            end = OkouControl.pageInset,
            top = if (first) topOffset else 0.dp,
            bottom = if (last) 0.dp else OkouSpace.sm,
        )
}
