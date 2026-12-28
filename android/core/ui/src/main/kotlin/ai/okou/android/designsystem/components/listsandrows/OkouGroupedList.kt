package ai.okou.android.designsystem.components.listsandrows

import ai.okou.android.OkouMeasuredSkeletonLine
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.statusandfeedback.scaledWithBody
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The iOS inset-grouped list (Settings and every grouped sheet), a signature surface built from
 * Material parts: a [Card] on the grouped ground holds Material [ListItem] rows, separated by inset
 * [HorizontalDivider]s, with plain [Text] section headers and notes. The numbers are the iOS 26
 * grouped list's, measured on the iOS catalog: the card sits 16 dp from the screen edge, row
 * content 16 dp inside it, a leading graphic in the 28 dp `rowLeadingSlot`, the title 12 dp after
 * it, and 15 dp above and below a row's content (a row with a 28 dp graphic is 58 dp, as on iOS).
 */
object OkouListDefaults {
    /** iOS: a grouped row's content sits 16 pt inside its card on both sides. */
    val RowEdge: Dp = OkouSpace.lg

    /** iOS 26 grouped rows: 15 pt above and below the content (58 pt with a 28 pt graphic). */
    val RowVerticalPadding: Dp = 15.dp

    /** A grouped row's content padding: iOS's 16 pt edge and 15 pt above and below. */
    val RowContentPadding: PaddingValues =
        PaddingValues(horizontal = RowEdge, vertical = RowVerticalPadding)

    /**
     * iOS `OkouControl.rowLeadingSlot`: every leading graphic centres in it. It grows with the
     * text, as iOS scales it with the body style ([okouLeadingSize]).
     */
    val LeadingSlot: Dp
        @Composable get() = okouLeadingSize(OkouControl.rowLeadingSlot)

    /** iOS `OkouRowLabel` spacing between the graphic and the title; Material's is the same. */
    val LeadingGap: Dp = OkouSpace.md

    /** A separator under rows with a leading graphic starts on the titles' edge. */
    val DividerInsetWithLeading: Dp
        @Composable get() = RowEdge + LeadingSlot + LeadingGap

    /** The same edge in a card whose rows lead with a 40 dp account or workspace mark. */
    val DividerInsetWithAccount: Dp
        @Composable get() = RowEdge + okouRowSlot(OkouAvatarSize.account) + LeadingGap

    /** A separator under rows of text alone starts on the row edge. */
    val DividerInset: Dp = RowEdge

    /** The inset group's corner: iOS 26's grouped card radius, 26 dp. */
    val GroupShape = RoundedCornerShape(OkouRadius.groupedCard)

    /** A row's press, hover and focus shape inside its card. */
    val RowShape = RoundedCornerShape(12.dp)

    /** The row-owned ripple; the focus edge is drawn by the row, not by the ripple. */
    val RowIndication = ripple(enableFocusIndication = false)

    /** Header text to the card below it: iOS 15 pt header baseline about 14.5 pt above the card. */
    val HeaderSpacing: Dp = OkouSpace.ten

    /** The card to the footer note under it. */
    val NoteSpacing: Dp = OkouSpace.sm

    /** The disabled content colour every row slot shares. */
    @Composable
    fun disabledContentColor(): Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
}

/** How far a leading graphic follows the text: past this it would crowd the title out. */
private const val MaxLeadingScale = 1.6f

/**
 * A leading graphic's [size] at the current text size: it grows with the body style, as iOS's
 * `@ScaledMetric(relativeTo: .body)`, up to 1.6 times, and never shrinks below its drawn size.
 */
@Composable
fun okouLeadingSize(size: Dp): Dp = scaledWithBody(size).coerceIn(size, size * MaxLeadingScale)

/**
 * The width a row reserves for a leading graphic of [slot]: never less than the scaled 28 dp slot,
 * so at large text the rows led by an icon and those led by a 40 dp mark still share one edge.
 */
@Composable private fun okouRowSlot(slot: Dp): Dp = maxOf(slot, OkouListDefaults.LeadingSlot)

/**
 * iOS inset-grouped card (`Form`/`List` section): the white row surface on the grouped ground, with
 * iOS 26's 26 dp corners and no border or shadow, as a flat Material [Card]. On the page canvas
 * instead of the grouped ground, pass the tonal `cardFill` as [color] and [OkouRadius.card]
 * corners: white rows would melt into a white page.
 */
@Composable
fun OkouInsetGroup(
    modifier: Modifier = Modifier,
    color: Color = LocalOkouColors.current.groupedRow,
    shape: Shape = OkouListDefaults.GroupShape,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier.fillMaxWidth(),
        shape = shape,
        colors =
            CardDefaults.cardColors(
                containerColor = color,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        content = content,
    )
}

/**
 * One row's slice of an [OkouInsetGroup] in a lazy list, where a single card cannot wrap the rows:
 * the first row carries the card's top corners, the last its bottom ones, and every row but the
 * last ends in the [OkouInsetDivider] at [dividerInset]. The rows scroll with their card, as an iOS
 * grouped list does.
 */
@Composable
fun OkouGroupedItem(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    dividerInset: Dp = OkouListDefaults.DividerInset,
    color: Color = LocalOkouColors.current.groupedRow,
    content: @Composable () -> Unit,
) {
    val top = if (index == 0) OkouRadius.groupedCard else 0.dp
    val bottom = if (index == count - 1) OkouRadius.groupedCard else 0.dp
    val shape =
        RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
    Column(modifier.fillMaxWidth().clip(shape).background(color)) {
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
            content = content,
        )
        if (index < count - 1) OkouInsetDivider(startInset = dividerInset)
    }
}

/**
 * iOS `okouSectionHeader()`: subheadline medium (15 sp) in the text colour, sentence case. Over an
 * inset group it sits on the row text's 16 dp edge, as an iOS `List` places it; outside a list
 * ([inset] 0) it keeps its container's edge. A provider heading leads with its logo, which keeps
 * the muted colour. A null [text] reserves one title line without announcing a heading.
 */
@Composable
fun OkouSectionHeader(
    text: String?,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    inset: Dp = OkouListDefaults.RowEdge,
) {
    val edge = modifier.padding(horizontal = inset)
    val header =
        if (text == null) edge else edge.semantics(mergeDescendants = leading != null) { heading() }
    if (leading == null) {
        OkouSectionTitle(text, header)
    } else {
        Row(
            header,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            CompositionLocalProvider(
                LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                leading()
            }
            OkouSectionTitle(text)
        }
    }
}

@Composable
private fun OkouSectionTitle(text: String?, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.titleSmall
    if (text == null) {
        // At large font scales a rendered title can be taller than its nominal line height.
        ProvideTextStyle(style) {
            OkouMeasuredSkeletonLine(1f, rememberTextMeasurer(), modifier.width(96.dp))
        }
    } else {
        Text(text, modifier, color = MaterialTheme.colorScheme.onSurface, style = style)
    }
}

/**
 * iOS `okouSectionNote()`: the footer under a grouped card, footnote (13 sp) supporting text on the
 * row text's edge ([inset], 0 outside a list). A control's explanation goes here, never as a row
 * inside the card.
 */
@Composable
fun OkouSectionNote(
    text: String,
    modifier: Modifier = Modifier,
    inset: Dp = OkouListDefaults.RowEdge,
) {
    Text(
        text,
        modifier.padding(horizontal = inset),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

/**
 * The separator between rows in an inset group: Material's [HorizontalDivider] in the border
 * colour, starting on the titles' edge ([OkouListDefaults.DividerInsetWithLeading], or
 * [OkouListDefaults.DividerInset] for rows of text alone) and stopping 16 dp short of the card's
 * edge, as iOS 26 draws it. One card uses one inset.
 */
@Composable
fun OkouInsetDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = OkouListDefaults.DividerInsetWithLeading,
) {
    HorizontalDivider(
        modifier.padding(start = startInset, end = OkouListDefaults.RowEdge),
        thickness = DividerDefaults.Thickness,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/**
 * iOS `OkouRowLabel`'s leading slot: a row's graphic (icon, partner logo, avatar) centred in at
 * least 28 dp, more at large text, so every row's title starts on one edge. A larger mark keeps its
 * own size.
 */
@Composable
fun OkouRowLeading(
    modifier: Modifier = Modifier,
    slot: Dp = OkouControl.rowLeadingSlot,
    content: @Composable () -> Unit,
) {
    val side = okouRowSlot(slot)
    Box(modifier.sizeIn(minWidth = side, minHeight = side), contentAlignment = Alignment.Center) {
        content()
    }
}

/** A row's Lucide graphic at the standard 20 dp in its 28 dp slot, both following the text. */
@Composable
fun OkouRowIcon(@DrawableRes icon: Int, modifier: Modifier = Modifier) {
    OkouRowLeading(modifier) {
        Icon(painterResource(icon), null, Modifier.size(okouLeadingSize(OkouIconSize.standard)))
    }
}

/**
 * iOS `OkouRowLabel` on its own, for rows a container pads: the graphic centred in its [slot] (28
 * dp, or 40 dp for account and workspace marks), the title in body 12 dp after it and an optional
 * [detail] in footnote supporting text under the title.
 */
@Composable
fun OkouRowLabel(
    title: String,
    modifier: Modifier = Modifier,
    slot: Dp = OkouControl.rowLeadingSlot,
    detail: String? = null,
    leading: @Composable () -> Unit,
) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouListDefaults.LeadingGap),
    ) {
        OkouRowLeading(slot = slot, content = leading)
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.one)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(
                    detail,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/**
 * iOS `OkouValueRow`'s value: body (17 sp) in `trailingValue`, a step lighter than the title. One
 * line truncates in the middle, as iOS does.
 */
@Composable
fun OkouRowValue(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalOkouColors.current.trailingValue,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    maxLines: Int = 1,
    textAlign: TextAlign = TextAlign.End,
) {
    Text(
        text,
        modifier,
        color = color,
        style = style,
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = if (maxLines == 1) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
    )
}

/**
 * Turns a fold's chevron as its body unfolds, on the one disclosure spring: from `chevron-right` a
 * quarter turn to point down ([degrees] 90, mirrored in right-to-left), from `chevron-down` half a
 * turn. Reduced motion jumps.
 */
@Composable
fun Modifier.okouFoldTurn(expanded: Boolean, degrees: Float = 90f): Modifier {
    val reduced = rememberReducedMotion()
    val turn by
        animateFloatAsState(
            if (expanded) 1f else 0f,
            if (reduced) snap() else OkouMotion.disclosure(),
            label = "fold-turn",
        )
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    return graphicsLayer { rotationZ = degrees * turn * direction }
}

/**
 * The one chevron at the end of a row that opens a page: 16 dp, iOS's `inline` size, in
 * `trailingValue` like the value before it. Every list, card and sheet row ends in this one.
 */
@Composable
fun OkouRowChevron(
    modifier: Modifier = Modifier,
    color: Color = LocalOkouColors.current.trailingValue,
    @DrawableRes icon: Int = R.drawable.okou_ic_chevron_right,
) {
    Icon(painterResource(icon), null, modifier.size(OkouIconSize.inline), tint = color)
}

/**
 * The iOS checkmark of a chosen option: Lucide `check` at 20 dp in the text colour, in a reserved
 * 24 dp slot so the titles of chosen and other options keep one width.
 */
@Composable
fun OkouRowCheckmark(
    selected: Boolean,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
) {
    Box(modifier.size(24.dp), contentAlignment = Alignment.Center) {
        if (selected) {
            Icon(
                painterResource(R.drawable.okou_ic_check),
                null,
                Modifier.size(OkouIconSize.standard),
                tint = color,
            )
        }
    }
}

/**
 * Material's [ListItem] themed as an iOS grouped row: transparent on its card, centred slots, the
 * title in body (17 sp), supporting text in footnote (13 sp) muted, iOS paddings and Material's 12
 * dp between slots. Every slot gets an explicit content colour, so a row's state colours the whole
 * row at once. Interaction belongs to [modifier] ([okouRowClickable] and its siblings), so the row
 * keeps one ripple, one focus edge and one semantics node.
 */
@Composable
fun OkouListItem(
    modifier: Modifier = Modifier,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    supportingContent: (@Composable () -> Unit)? = null,
    contentColor: Color = LocalContentColor.current,
    leadingColor: Color = contentColor,
    supportingColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    contentPadding: PaddingValues = OkouListDefaults.RowContentPadding,
    content: @Composable () -> Unit,
) {
    val typography = MaterialTheme.typography
    ListItem(
        modifier = modifier,
        leadingContent =
            leadingContent?.let { slot ->
                { CompositionLocalProvider(LocalContentColor provides leadingColor, slot) }
            },
        trailingContent =
            trailingContent?.let { slot ->
                {
                    CompositionLocalProvider(LocalContentColor provides contentColor) {
                        ProvideTextStyle(typography.bodyLarge, slot)
                    }
                }
            },
        supportingContent =
            supportingContent?.let { slot ->
                {
                    CompositionLocalProvider(LocalContentColor provides supportingColor) {
                        ProvideTextStyle(typography.bodySmall, slot)
                    }
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        contentPadding = contentPadding,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            ProvideTextStyle(typography.bodyLarge, content)
        }
    }
}

/** A row that does one thing on tap: one ripple inside its rounded shape and one focus edge. */
@Composable
fun Modifier.okouRowClickable(
    enabled: Boolean,
    role: Role = Role.Button,
    interactionSource: MutableInteractionSource? = null,
    onClick: () -> Unit,
): Modifier {
    val shape = OkouListDefaults.RowShape
    return clip(shape)
        .updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface)
        .clickable(
            interactionSource = interactionSource,
            indication = OkouListDefaults.RowIndication,
            enabled = enabled,
            role = role,
            onClick = onClick,
        )
}

/** A row that is its switch: the whole row toggles, with switch semantics. */
@Composable
fun Modifier.okouRowToggleable(
    checked: Boolean,
    enabled: Boolean,
    interactionSource: MutableInteractionSource?,
    onCheckedChange: (Boolean) -> Unit,
): Modifier {
    val shape = OkouListDefaults.RowShape
    return clip(shape)
        .updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface)
        .toggleable(
            checked,
            interactionSource = interactionSource,
            indication = OkouListDefaults.RowIndication,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        )
}

/** A row that is one option of a single choice: the whole row selects, as a radio. */
@Composable
fun Modifier.okouRowSelectable(
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
): Modifier {
    val shape = OkouListDefaults.RowShape
    return clip(shape)
        .updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface)
        .selectable(
            selected,
            interactionSource = null,
            indication = OkouListDefaults.RowIndication,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onClick,
        )
}
