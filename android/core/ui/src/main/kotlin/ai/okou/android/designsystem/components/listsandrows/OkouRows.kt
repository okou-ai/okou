package ai.okou.android.designsystem.components.listsandrows

import ai.okou.android.OkouSwitch
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * iOS `OkouValueRow` on Material's ListItem: the title, then its current value in body
 * `trailingValue` at the trailing edge, as the system Settings app draws "Language English". With
 * [onClick] the row opens a page or a picker and ends in the chevron.
 */
@Composable
fun OkouValueRow(
    title: String,
    value: String?,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    showChevron: Boolean = onClick != null,
) {
    val disabled = OkouListDefaults.disabledContentColor()
    val foreground = if (enabled) MaterialTheme.colorScheme.onSurface else disabled
    val trailing = if (enabled) LocalOkouColors.current.trailingValue else disabled
    val action =
        when {
            onClick != null -> Modifier.okouRowClickable(enabled, onClick = onClick)
            !enabled -> Modifier.semantics(mergeDescendants = true) { disabled() }
            else -> Modifier.semantics(mergeDescendants = true) {}
        }
    OkouListItem(
        modifier = modifier.fillMaxWidth().then(action),
        leadingContent = leading,
        supportingContent = detail?.let { { Text(it) } },
        contentColor = foreground,
        supportingColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else foreground,
        trailingContent =
            if (value == null && !showChevron) null
            else {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                    ) {
                        if (value != null) OkouRowValue(value, color = trailing)
                        if (showChevron) OkouRowChevron(color = trailing)
                    }
                }
            },
    ) {
        Text(title)
    }
}

/** Material's switch track. */
private val SwitchWidth = 52.dp

/**
 * iOS `Toggle` in a grouped row, with Material's [Switch]: the whole row toggles with switch
 * semantics and owns the one ripple, while the switch keeps its thumb motion. A [checked] of null
 * is an unknown state: the row is disabled and keeps the switch's place empty, so the title does
 * not rewrap when the state arrives.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkouToggleRow(
    title: String,
    checked: Boolean?,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    detail: String? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val enabled = checked != null && onCheckedChange != null
    val action =
        if (checked == null) {
            Modifier.semantics(mergeDescendants = true) { disabled() }
        } else {
            Modifier.okouRowToggleable(checked, enabled, interactions) {
                onCheckedChange?.invoke(it)
            }
        }
    OkouToggleRowLayout(
        modifier = modifier.fillMaxWidth().then(action),
        leading = leading,
        enabled = enabled,
        detail = detail?.let { { Text(it) } },
        toggle = {
            if (checked != null) OkouSwitch(checked, enabled, interactions)
        },
    ) {
        Text(title)
    }
}

/** The switch slot keeps the same width for a placeholder, an unknown value and a live switch. */
@Composable
internal fun OkouToggleRowLayout(
    modifier: Modifier,
    leading: (@Composable () -> Unit)?,
    enabled: Boolean,
    detail: (@Composable () -> Unit)?,
    toggle: @Composable () -> Unit,
    title: @Composable () -> Unit,
) {
    val foreground =
        if (enabled) LocalContentColor.current else OkouListDefaults.disabledContentColor()
    OkouListItem(
        modifier = modifier,
        leadingContent = leading,
        supportingContent = detail,
        contentColor = foreground,
        supportingColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else foreground,
        trailingContent = { Box(Modifier.width(SwitchWidth)) { toggle() } },
        content = title,
    )
}

/**
 * One option of a single choice as iOS draws it: the title, an optional [detail] under it, then the
 * checkmark once chosen. No fill: the checkmark alone carries the state. The row is selectable as a
 * radio. Every single choice in a sheet, a card or Settings uses this row, never Material's
 * RadioButton.
 */
@Composable
fun OkouCheckRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    detail: String? = null,
    enabled: Boolean = true,
) {
    val disabled = OkouListDefaults.disabledContentColor()
    val foreground = if (enabled) MaterialTheme.colorScheme.onSurface else disabled
    OkouListItem(
        modifier = modifier.fillMaxWidth().okouRowSelectable(selected, enabled, onClick),
        leadingContent = leading?.let { { OkouRowLeading(content = it) } },
        supportingContent = detail?.let { { Text(it) } },
        contentColor = foreground,
        supportingColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else foreground,
        trailingContent = { OkouRowCheckmark(selected, color = foreground) },
    ) {
        Text(title)
    }
}

/**
 * iOS `OkouActionRow`: a row that does something in a plain sheet (Add to chat): its graphic in the
 * row slot and its title in body ([OkouRowLabel]), 48 dp tall with iOS's 16 dp side inset;
 * [destructive] turns it red. An optional [trailing] note sits at the row's end. Not a grouped card
 * row, so it is a foundation row rather than Material's 56 dp ListItem.
 */
@Composable
fun OkouActionRow(
    title: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = OkouListDefaults.RowEdge),
    trailing: (@Composable () -> Unit)? = null,
) {
    val color =
        when {
            !enabled -> OkouListDefaults.disabledContentColor()
            destructive -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurface
        }
    Row(
        modifier
            .fillMaxWidth()
            .okouRowClickable(enabled, onClick = onClick)
            .heightIn(min = OkouControl.listRow)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        CompositionLocalProvider(LocalContentColor provides color) {
            OkouRowLabel(title, Modifier.weight(1f)) {
                Icon(
                    painterResource(icon),
                    null,
                    Modifier.size(okouLeadingSize(OkouIconSize.standard)),
                )
            }
            if (trailing != null) {
                ProvideTextStyle(MaterialTheme.typography.bodyLarge, trailing)
            }
        }
    }
}

/**
 * iOS `OkouAccountRowLabel` as a row of a grouped card, on Material's ListItem with the card's row
 * paddings: the 40 dp mark in the leading slot, the name in body medium and the email under it in
 * footnote supporting text, read as one element. Workspace rows beside it use [OkouRowLabel] with
 * the same 40 dp slot, so both names share one edge.
 */
@Composable
fun OkouAccountRow(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    mark: @Composable () -> Unit,
) {
    OkouListItem(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        leadingContent = {
            OkouRowLeading(slot = OkouAvatarSize.account, content = mark)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.one)) {
            Text(title, fontWeight = FontWeight.Medium)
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
