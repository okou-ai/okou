package ai.okou.android.designsystem.components.selectionandinput

import ai.okou.android.OkouSwitch
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxColors
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonColors
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/**
 * Material's Checkbox themed for Okou. Form checkboxes are ink ([MaterialTheme]'s `primary`) with a
 * page-coloured check; the unchecked box is the `outline` gray, the first that keeps 3:1 on the
 * page (iOS draws `control-border`, which does not).
 */
object OkouCheckboxDefaults {
    @Composable
    fun colors(): CheckboxColors {
        val scheme = MaterialTheme.colorScheme
        return CheckboxDefaults.colors(
            checkedColor = scheme.primary,
            uncheckedColor = scheme.outline,
            checkmarkColor = scheme.onPrimary,
        )
    }

    /**
     * iOS `OkouSelectionIndicator` / `OkouSelectionButton` (picking messages or items): Material's
     * checkbox in the iOS mark's colours, amber with an ink check, so a picked item reads the same
     * as on iOS while keeping Android's checkbox shape and motion. Use `TriStateCheckbox` for a
     * partially selected group (iOS `isIndeterminate`).
     */
    @Composable
    fun selectionColors(): CheckboxColors {
        val okou = LocalOkouColors.current
        return CheckboxDefaults.colors(
            checkedColor = okou.primaryAction,
            uncheckedColor = MaterialTheme.colorScheme.outline,
            checkmarkColor = okou.onPrimaryAction,
        )
    }
}

/** Material's RadioButton themed for Okou: ink when selected, the `outline` gray otherwise. */
object OkouRadioButtonDefaults {
    @Composable
    fun colors(): RadioButtonColors {
        val scheme = MaterialTheme.colorScheme
        return RadioButtonDefaults.colors(
            selectedColor = scheme.primary,
            unselectedColor = scheme.outline,
        )
    }
}

/**
 * Material's Switch themed for Okou: the brand amber track with a white thumb when on, as iOS tints
 * its `Toggle`; Material's outlined track when off. A disabled switch that is on keeps a faded
 * amber, so a row that is saving does not read as off.
 */
object OkouSwitchDefaults {
    @Composable
    fun colors(): SwitchColors {
        val amber = LocalOkouColors.current.primaryAction
        val surface = MaterialTheme.colorScheme.surface
        return SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = amber,
            disabledCheckedThumbColor =
                Color.White.copy(alpha = DISABLED_THUMB).compositeOver(surface),
            disabledCheckedTrackColor = amber.copy(alpha = DISABLED_TRACK).compositeOver(surface),
        )
    }

    private const val DISABLED_THUMB = 0.8f
    private const val DISABLED_TRACK = 0.4f
}

/** How an [OkouChoiceRow] marks its state. */
enum class OkouChoiceIndicator {
    /** Material Checkbox (multiple) or RadioButton (single) before the label. */
    Control,

    /**
     * The iOS checkmark row (Browser selects and radios, Banking accounts): the label alone, with a
     * trailing 16 dp Lucide check in the text colour once chosen. Material has no such control.
     */
    Checkmark,

    /** Material Switch after the label, where iOS draws a `Toggle`. Multiple choice only. */
    Switch,
}

/**
 * A form choice on Material's [ListItem]: a [multiple] row toggles (checkbox semantics, or switch
 * semantics with [OkouChoiceIndicator.Switch]); a single-choice row is selectable as a radio. The
 * row's container stays transparent: only the [indicator] shows the state.
 */
@Composable
fun OkouChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    multiple: Boolean = false,
    indicator: OkouChoiceIndicator = OkouChoiceIndicator.Checkmark,
) {
    val shape = RoundedCornerShape(12.dp)
    val interaction =
        if (multiple) {
            Modifier.toggleable(
                value = selected,
                enabled = enabled,
                role = if (indicator == OkouChoiceIndicator.Switch) Role.Switch else Role.Checkbox,
                onValueChange = { onClick() },
            )
        } else {
            Modifier.selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
        }
    val control: @Composable () -> Unit = {
        when {
            indicator == OkouChoiceIndicator.Switch ->
                OkouSwitch(selected, enabled, remember { MutableInteractionSource() })
            indicator == OkouChoiceIndicator.Checkmark -> OkouCheckmark(selected)
            multiple ->
                Checkbox(
                    selected,
                    onCheckedChange = null,
                    enabled = enabled,
                    colors = OkouCheckboxDefaults.colors(),
                )
            else ->
                RadioButton(
                    selected,
                    onClick = null,
                    enabled = enabled,
                    colors = OkouRadioButtonDefaults.colors(),
                )
        }
    }
    val leading = indicator == OkouChoiceIndicator.Control
    ListItem(
        modifier = modifier.fillMaxWidth().clip(shape).then(interaction),
        enabled = enabled,
        leadingContent = if (leading) control else null,
        trailingContent = if (leading) null else control,
        supportingContent =
            supportingText?.let {
                { Text(it, style = MaterialTheme.typography.bodySmall) }
            },
        colors = okouChoiceRowColors(),
    ) {
        Text(label)
    }
}

/** iOS checkmark: Lucide `check` at 16 dp in the text colour; its slot stays reserved. */
@Composable
fun OkouCheckmark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(OkouIconSize.inline), contentAlignment = Alignment.Center) {
        if (selected) {
            Icon(
                painterResource(R.drawable.okou_ic_check),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.inline),
            )
        }
    }
}

@Composable
private fun okouChoiceRowColors() =
    MaterialTheme.colorScheme.let { scheme ->
        val disabled = scheme.onSurface.copy(alpha = 0.38f)
        ListItemDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = scheme.onSurface,
            trailingContentColor = scheme.onSurface,
            supportingContentColor = scheme.onSurfaceVariant,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = disabled,
            disabledLeadingContentColor = disabled,
            disabledTrailingContentColor = disabled,
            disabledSupportingContentColor = disabled,
        )
    }
