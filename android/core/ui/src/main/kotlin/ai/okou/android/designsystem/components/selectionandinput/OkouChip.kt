package ai.okou.android.designsystem.components.selectionandinput

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp

/**
 * Material's [FilterChip] themed as iOS `OkouChip` (web directory colours): a 36 dp capsule on
 * `gray-50` with a `gray-400` hairline and supporting text; the selected chip takes the
 * `state-selected` layer and the text colour at the same weight, so selecting a chip never widens
 * it. The label is iOS Subheadline medium (Material `labelLarge`, 15 sp) 16 dp from each end; a
 * leading icon starts 8 dp in, Material's chip rule, with 8 dp to the label. Flat in every state:
 * no elevation or shadow.
 */
object OkouChipDefaults {
    /** iOS `OkouControl.chipHeight`. Material still extends the touch target to 48 dp. */
    val Height: Dp = OkouControl.chipHeight
    val Shape: Shape = CircleShape
    /** Material's chip icon slot (18 dp), for a leading icon or a multi-select check. */
    val IconSize: Dp = FilterChipDefaults.IconSize
    /** iOS `OkouSpace.lg`: label to capsule end. */
    val LabelInset: Dp = OkouSpace.lg
    /** Material's chip rule: a leading icon sits 8 dp from the capsule start. */
    val IconInset: Dp = OkouSpace.sm
    val Spacing: Dp = OkouSpace.sm

    fun contentPadding(hasLeadingIcon: Boolean): PaddingValues =
        PaddingValues(start = if (hasLeadingIcon) IconInset else LabelInset, end = LabelInset)

    @Composable fun labelStyle(): TextStyle = MaterialTheme.typography.labelLarge

    /**
     * On the page canvas, iOS `OkouChip`'s web colours. On the [grouped] ground `gray-50` and the
     * selected layer both disappear into the ground, so a chip there is the white row surface and
     * the selected one is a step darker than the ground.
     */
    @Composable
    fun colors(grouped: Boolean = false): SelectableChipColors {
        val okou = LocalOkouColors.current
        val tokens = okou.tokens
        val disabledLabel = tokens.mutedForeground.copy(alpha = DisabledContentAlpha)
        val container = if (grouped) okou.groupedRow else tokens.gray50
        val selectedContainer = if (grouped) okou.groupedSelected else okou.fillSelected
        return FilterChipDefaults.filterChipColors(
            containerColor = container,
            labelColor = tokens.mutedForeground,
            iconColor = tokens.mutedForeground,
            disabledContainerColor = container,
            disabledLabelColor = disabledLabel,
            disabledLeadingIconColor = disabledLabel,
            disabledTrailingIconColor = disabledLabel,
            selectedContainerColor = selectedContainer,
            disabledSelectedContainerColor = selectedContainer,
            selectedLabelColor = tokens.foreground,
            selectedLeadingIconColor = tokens.foreground,
            selectedTrailingIconColor = tokens.foreground,
        )
    }

    /** A `gray-400` hairline; on the [grouped] ground the selected chip's edge is ink. */
    @Composable
    fun border(enabled: Boolean, selected: Boolean, grouped: Boolean = false): BorderStroke {
        val tokens = LocalOkouColors.current.tokens
        val edge = tokens.gray400
        val selectedEdge = if (grouped) tokens.foreground else edge
        return FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = selected,
            borderColor = edge,
            selectedBorderColor = selectedEdge,
            disabledBorderColor = edge.copy(alpha = DisabledContentAlpha),
            disabledSelectedBorderColor = selectedEdge.copy(alpha = DisabledContentAlpha),
            borderWidth = OkouSpace.hairline,
            selectedBorderWidth = OkouSpace.hairline,
        )
    }
}

/** Material's disabled content emphasis. */
private const val DisabledContentAlpha = 0.38f

/**
 * iOS `OkouChip` on Material's [FilterChip]. [leadingIcon] is Material's 18 dp icon slot (a
 * multi-select check reserves it so selecting does not shift the label). Pass [grouped] where the
 * chip stands on the grouped ground (Settings and grouped sheets) rather than on the page canvas.
 */
@Composable
fun OkouChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    interactionSource: MutableInteractionSource? = null,
    grouped: Boolean = false,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier.heightIn(min = OkouChipDefaults.Height),
        enabled = enabled,
        // The icon carries the gap to the label: an arrangement would also space Material's empty
        // icon slots and widen every text-only chip.
        leadingIcon =
            leadingIcon?.let { icon ->
                { Box(Modifier.padding(end = OkouChipDefaults.Spacing)) { icon() } }
            },
        shape = OkouChipDefaults.Shape,
        colors = OkouChipDefaults.colors(grouped),
        // Flat, as on iOS: chips cast no shadow in any state.
        elevation = null,
        border = OkouChipDefaults.border(enabled, selected, grouped),
        horizontalArrangement = Arrangement.Center,
        contentPadding = OkouChipDefaults.contentPadding(hasLeadingIcon = leadingIcon != null),
        interactionSource = interactionSource,
    )
}

/**
 * A text chip, with an optional Lucide [icon] and a [count] after the title. The count is a step
 * lighter than the title (`trailingValue`) in tabular figures, so a changing count keeps its width.
 */
@Composable
fun OkouChip(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    count: Int? = null,
) {
    OkouChip(
        selected = selected,
        onClick = onClick,
        label = { OkouChipLabel(title, count) },
        modifier = modifier,
        enabled = enabled,
        leadingIcon =
            icon?.let {
                {
                    Icon(
                        painterResource(it),
                        contentDescription = null,
                        modifier = Modifier.size(OkouChipDefaults.IconSize),
                    )
                }
            },
    )
}

/** A chip's title and optional count, as [OkouChip] lays them out. */
@Composable
fun OkouChipLabel(title: String, count: Int? = null) {
    if (count == null) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            count.toString(),
            color = LocalOkouColors.current.trailingValue,
            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
    }
}
