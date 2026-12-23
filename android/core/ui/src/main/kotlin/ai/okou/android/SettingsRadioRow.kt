package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** The earlier radio row. Screens still using it move to [SettingsChoiceRow]. */
@Composable
fun SettingsRadioRow(
    title: String,
    selected: Boolean,
    enabled: Boolean,
    supportingText: String?,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val radioColor = MaterialTheme.colorScheme.primary
    val disabledColor = OkouListDefaults.disabledContentColor()
    val baseForeground = if (selected) colors.onSecondaryContainer else colors.onSurface
    val foreground = if (enabled) baseForeground else disabledColor
    val supportingColor = if (enabled && !selected) colors.onSurfaceVariant else foreground
    CompositionLocalProvider(LocalContentColor provides foreground) {
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
                .clip(shape)
                .updateFocusOutline(shape, baseForeground)
                .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
                .selectable(
                    selected,
                    interactionSource = null,
                    indication = settingsRowRipple,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .padding(ListItemDefaults.ContentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (leading != null) {
                CompositionLocalProvider(LocalContentColor provides supportingColor) {
                    leading()
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                )
                supportingText?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = supportingColor,
                    )
                }
            }
            RadioButton(
                selected,
                onClick = null,
                enabled = enabled,
                colors =
                    RadioButtonDefaults.colors(
                        selectedColor = radioColor,
                        unselectedColor = colors.onSurfaceVariant,
                        disabledSelectedColor = disabledColor,
                        disabledUnselectedColor = disabledColor,
                    ),
            )
        }
    }
}
