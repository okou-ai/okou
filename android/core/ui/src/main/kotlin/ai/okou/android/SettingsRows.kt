package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.state.rememberSettingsFlag
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun SettingsSection(
    title: String,
    leading: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val headingColor = MaterialTheme.colorScheme.onSurfaceVariant
        if (leading == null) {
            Text(
                title,
                Modifier.padding(horizontal = 8.dp).semantics { heading() },
                color = headingColor,
                style = MaterialTheme.typography.titleSmall,
            )
        } else {
            Row(
                Modifier.padding(horizontal = 8.dp).semantics(mergeDescendants = true) {
                    heading()
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides headingColor) {
                    leading()
                }
                Text(
                    title,
                    color = headingColor,
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
        content()
    }
}

private val LocalSettingsCardWidth = compositionLocalOf<Dp?> { null }

@Composable
fun ProvideDetailsCardWidth(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        ProvideDetailsCardWidth(maxWidth, content)
    }
}

@Composable
internal fun ProvideDetailsCardWidth(width: Dp, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSettingsCardWidth provides width, content = content)
}

@Composable
fun SettingsGroup(
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = color,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        ProvideDetailsCardWidth { Column(content = content) }
    }
}

@Composable
fun SettingsIcon(@DrawableRes icon: Int) {
    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
}

@Composable
fun settingsDetailsStacked(): Boolean {
    val cardWidth = LocalSettingsCardWidth.current
    val narrow = if (cardWidth != null) cardWidth < 312.dp else currentWindowSizeDp().width < 360
    return narrow || LocalDensity.current.fontScale > 1.3f
}

@Composable
fun SettingsDetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueFontFamily: FontFamily? = null,
) {
    val style = MaterialTheme.typography.bodyMedium
    val valueStyle =
        style.copy(fontFamily = valueFontFamily ?: style.fontFamily, fontFeatureSettings = "tnum")
    val row = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    if (settingsDetailsStacked()) {
        Column(row, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, Modifier.fillMaxWidth(), style = style)
            Text(value, Modifier.fillMaxWidth(), style = valueStyle)
        }
    } else {
        Row(row, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, Modifier.weight(1f), style = style)
            Text(value, Modifier.weight(1f), style = valueStyle, textAlign = TextAlign.End)
        }
    }
}

@Composable
fun SettingsRow(
    title: String,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    showChevron: Boolean = onClick != null,
    @DrawableRes trailingIcon: Int = R.drawable.okou_ic_chevron_right,
    valueMaxLines: Int = Int.MAX_VALUE,
    valueLeading: (@Composable () -> Unit)? = null,
    supportingText: String? = null,
    supportingTextStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    supportingTextColor: Color = Color.Unspecified,
    valueMaxWidth: Dp = 144.dp,
    reserveValueSpace: Boolean = false,
    valueBelowTitle: Boolean = settingsDetailsStacked(),
    contentPadding: PaddingValues = ListItemDefaults.ContentPadding,
) {
    val colors = MaterialTheme.colorScheme
    val foreground = if (enabled) LocalContentColor.current else disabledSettingsContentColor()
    val muted = if (enabled) colors.onSurfaceVariant else foreground
    val valueSemantics = if (value.isNullOrEmpty()) Modifier.clearAndSetSemantics {} else Modifier
    val action =
        when {
            onClick != null -> Modifier.settingsRowClickable(enabled, onClick)
            !enabled -> Modifier.semantics(mergeDescendants = true) { disabled() }
            else -> Modifier
        }
    CompositionLocalProvider(LocalContentColor provides foreground) {
        Row(
            modifier
                .fillMaxWidth()
                .then(action)
                .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
                .padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            leading()
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (supportingText != null) {
                    Text(
                        supportingText,
                        Modifier.padding(top = 2.dp),
                        color =
                            if (!enabled) foreground
                            else if (supportingTextColor != Color.Unspecified) supportingTextColor
                            else muted,
                        style = supportingTextStyle,
                    )
                }
                if (valueBelowTitle && (value != null || reserveValueSpace)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (value != null) valueLeading?.invoke()
                        Text(
                            value.orEmpty(),
                            modifier = valueSemantics,
                            color = muted,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = valueMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (!valueBelowTitle && (value != null || reserveValueSpace)) {
                Row(
                    modifier = if (reserveValueSpace) Modifier.weight(0.8f) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    if (value != null) {
                        valueLeading?.invoke()
                        Text(
                            value,
                            Modifier.widthIn(max = valueMaxWidth).then(valueSemantics),
                            color = muted,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.End,
                            maxLines = valueMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (showChevron)
                Icon(
                    painterResource(trailingIcon),
                    contentDescription = null,
                    tint = muted,
                )
        }
    }
}

@Composable
private fun disabledSettingsContentColor() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)

@Composable
fun SettingsSwitchRow(
    title: String,
    leading: @Composable () -> Unit,
    checked: Boolean?,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    val enabled = checked != null && onCheckedChange != null
    val foreground = if (enabled) LocalContentColor.current else disabledSettingsContentColor()
    val action =
        if (checked == null) {
            Modifier.semantics(mergeDescendants = true) { disabled() }
        } else {
            Modifier.clip(shape)
                .updateFocusOutline(
                    shape,
                    MaterialTheme.colorScheme.onSurface,
                )
                .toggleable(
                    checked,
                    interactionSource = interactions,
                    indication = settingsRowRipple,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = { onCheckedChange?.invoke(it) },
                )
        }
    CompositionLocalProvider(LocalContentColor provides foreground) {
        Row(
            modifier
                .fillMaxWidth()
                .then(action)
                .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
                .padding(ListItemDefaults.ContentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            leading()
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (supportingText != null) {
                    Text(
                        supportingText,
                        style = MaterialTheme.typography.bodyMedium,
                        color =
                            if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else foreground,
                    )
                }
            }
            Box(Modifier.width(52.dp)) {
                if (checked != null) {
                    OkouSwitch(
                        checked,
                        enabled = enabled,
                        interactionSource = interactions,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkouSwitch(
    checked: Boolean,
    enabled: Boolean,
    interactionSource: MutableInteractionSource,
) {
    // The owning row supplies the single press/hover ripple while Switch keeps thumb press motion.
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = null,
            interactionSource = interactionSource,
        )
    }
}

@Composable
fun SettingsPickerRow(
    title: String,
    value: String?,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
    sheet: @Composable (dismiss: () -> Unit) -> Unit,
) {
    SettingsTrigger(
        enabled = enabled,
        visible = visible,
        fallbackFocus = fallbackFocus,
        awaitFallbackFocus = awaitFallbackFocus,
        content = sheet,
    ) { triggerModifier, open ->
        SettingsRow(
            title,
            leading,
            modifier.then(triggerModifier),
            value,
            onClick = open,
            enabled = enabled,
        )
    }
}

private class PendingFallbackFocus(var inputMode: InputMode? = null)

@Composable
fun SettingsTrigger(
    enabled: Boolean = true,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
    keepOpenWhenHidden: Boolean = false,
    dismissToken: Int = 0,
    content: @Composable (dismiss: () -> Unit) -> Unit,
    trigger: @Composable (Modifier, open: () -> Unit) -> Unit,
) {
    SettingsMenuTrigger(
        enabled = enabled,
        visible = visible,
        fallbackFocus = fallbackFocus,
        awaitFallbackFocus = awaitFallbackFocus,
        keepOpenWhenHidden = keepOpenWhenHidden,
        dismissToken = dismissToken,
        menu = { expanded, dismiss -> if (expanded) content(dismiss) },
        trigger = trigger,
    )
}

@Composable
fun SettingsMenuTrigger(
    enabled: Boolean = true,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
    keepOpenWhenHidden: Boolean = false,
    dismissToken: Int = 0,
    holdFocusReturn: Boolean = false,
    menu: @Composable (expanded: Boolean, dismiss: () -> Unit) -> Unit,
    trigger: @Composable (Modifier, open: () -> Unit) -> Unit,
) {
    var open by rememberSettingsFlag()
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by rememberSettingsFlag()
    val pendingFallback = remember { PendingFallbackFocus() }
    val restoreInputMode = remember { PendingFallbackFocus() }
    val focus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(dismissToken) {
        if (dismissToken > 0) {
            open = false
            restoreFocus = false
            pendingFallback.inputMode = null
            restoreInputMode.inputMode = null
        }
    }
    val showContent = open && enabled && (visible || keepOpenWhenHidden)
    // Latch return focus before Compose removes the trigger from focus traversal.
    val triggerUnavailable = !visible || (!enabled && (fallbackFocus != null || awaitFallbackFocus))
    val triggerHadFocus = triggerUnavailable && (focused || restoreFocus)
    SideEffect {
        if (
            (pendingFallback.inputMode != null && pendingFallback.inputMode != inputMode) ||
                (triggerUnavailable && !showContent && fallbackFocus == null && !awaitFallbackFocus)
        ) {
            pendingFallback.inputMode = null
        } else if (
            triggerUnavailable &&
                !showContent &&
                triggerHadFocus &&
                pendingFallback.inputMode == null
        ) {
            pendingFallback.inputMode = inputMode
        }
    }
    if (visible) {
        trigger(Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }) {
            if (enabled) {
                restoreFocus = focused
                restoreInputMode.inputMode = if (focused) inputMode else null
                open = true
            }
        }
    }
    val activated = rememberDestinationActivated(showContent)
    menu(showContent && LocalDestinationInteractive.current && activated) { open = false }
    LaunchedWhenInteractive(
        open,
        enabled,
        visible,
        showContent,
        fallbackFocus,
        awaitFallbackFocus,
        inputMode,
        restoreFocus,
        holdFocusReturn,
    ) {
        if (triggerUnavailable && !showContent) {
            open = false
            restoreFocus = false
            restoreInputMode.inputMode = null
            val waitingMode = pendingFallback.inputMode ?: inputMode.takeIf { triggerHadFocus }
            if (waitingMode == null) return@LaunchedWhenInteractive
            if (waitingMode != inputMode) {
                pendingFallback.inputMode = null
            } else if (fallbackFocus != null) {
                pendingFallback.inputMode = null
                fallbackFocus.requestFocus()
            } else {
                pendingFallback.inputMode = if (awaitFallbackFocus) waitingMode else null
            }
        } else if (visible) {
            if (open && !enabled) {
                open = false
            }
            val resumeOrigin = pendingFallback.inputMode == inputMode
            pendingFallback.inputMode = null
            val shouldRestore = restoreFocus || resumeOrigin
            if (holdFocusReturn) {
                if (resumeOrigin) {
                    restoreFocus = true
                    restoreInputMode.inputMode = inputMode
                }
            } else if (!open && enabled && shouldRestore) {
                val expectedMode = restoreInputMode.inputMode
                restoreFocus = false
                restoreInputMode.inputMode = null
                if (expectedMode == null || expectedMode == inputMode) focus.requestFocus()
            } else if (resumeOrigin) {
                restoreFocus = true
                restoreInputMode.inputMode = inputMode
            }
        }
    }
}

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
    val disabledColor = disabledSettingsContentColor()
    val baseForeground = if (selected) colors.onSecondaryContainer else colors.onSurface
    val foreground = if (enabled) baseForeground else disabledColor
    val supportingColor = if (enabled && !selected) colors.onSurfaceVariant else foreground
    CompositionLocalProvider(LocalContentColor provides foreground) {
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
                .clip(shape)
                .updateFocusOutline(
                    shape,
                    if (selected) colors.onSecondaryContainer else colors.onSurface,
                )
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

val settingsRowRipple = ripple(enableFocusIndication = false)

@Composable
fun Modifier.settingsRowClickable(enabled: Boolean, onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(12.dp)
    return clip(shape)
        .updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface)
        .clickable(
            interactionSource = null,
            indication = settingsRowRipple,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
}

@Composable
fun SettingsChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable (Color) -> Unit)? = null,
    selectionIndicator: (@Composable (Color) -> Unit)? = null,
    selectable: Boolean = true,
    destructive: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val baseForeground =
        when {
            destructive -> colors.error
            selected -> colors.onSecondaryContainer
            else -> colors.onSurface
        }
    val foreground = if (enabled) baseForeground else disabledSettingsContentColor()
    val leadingColor =
        if (enabled && !selected && !destructive) colors.onSurfaceVariant else foreground
    val shape = RoundedCornerShape(12.dp)
    val interaction =
        if (selectable) {
            Modifier.selectable(
                selected,
                interactionSource = null,
                indication = settingsRowRipple,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
        } else {
            Modifier.clickable(
                interactionSource = null,
                indication = settingsRowRipple,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
        }
    CompositionLocalProvider(LocalContentColor provides foreground) {
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(shape)
                .updateFocusOutline(shape, baseForeground)
                .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
                .then(interaction)
                .padding(ListItemDefaults.ContentPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) {
                CompositionLocalProvider(LocalContentColor provides leadingColor) {
                    leading()
                }
            }
            Text(
                label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            trailing?.invoke(foreground)
            if (selectable || selectionIndicator != null) {
                Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    if (selectionIndicator != null) selectionIndicator(foreground)
                    else if (selected)
                        Icon(
                            painterResource(R.drawable.okou_ic_check),
                            contentDescription = null,
                            tint = foreground,
                        )
                }
            }
        }
    }
}
