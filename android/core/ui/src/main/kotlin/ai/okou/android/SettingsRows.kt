package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowCheckmark
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.OkouRowIcon
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.components.listsandrows.OkouRowValue
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.components.listsandrows.OkouToggleRow
import ai.okou.android.designsystem.components.listsandrows.OkouToggleRowLayout
import ai.okou.android.designsystem.components.listsandrows.okouLeadingSize
import ai.okou.android.designsystem.components.listsandrows.okouRowClickable
import ai.okou.android.designsystem.components.listsandrows.okouRowSelectable
import ai.okou.android.designsystem.components.selectionandinput.OkouSwitchDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.state.rememberSavedBoolean
import androidx.annotation.DrawableRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A titled block of grouped cards, as an iOS `Section`: the header (`okouSectionHeader`, 15 sp
 * medium in the text colour on the row text's edge), its cards, and an optional [footer] note
 * (`okouSectionNote`, 13 sp supporting text) under them. A pending [title] reserves its line.
 */
@Composable
fun SettingsSection(
    title: String?,
    leading: (@Composable () -> Unit)? = null,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(OkouListDefaults.NoteSpacing)) {
        OkouSectionHeader(
            title,
            Modifier.padding(
                bottom = OkouListDefaults.HeaderSpacing - OkouListDefaults.NoteSpacing,
            ),
            leading,
        )
        content()
        if (footer != null) OkouSectionNote(footer)
    }
}

private val LocalSettingsCardWidth = compositionLocalOf<Dp?> { null }

@Composable
fun ProvideDetailsCardWidth(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        ProvideDetailsCardWidth(maxWidth, content)
    }
}

/**
 * A grouped card, as iOS draws an inset-grouped section: the white row surface on the grouped
 * ground at the card radius, with no border ([OkouInsetGroup]). Separate its rows with
 * [SettingsDivider].
 */
@Composable
internal fun ProvideDetailsCardWidth(width: Dp, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSettingsCardWidth provides width, content = content)
}

private val PlaceholderIcon: @Composable () -> Unit = {
    OkouRowLeading {
        OkouSkeletonBlock(Modifier.size(okouLeadingSize(OkouIconSize.standard)))
    }
}

/** Keep the value beside or below the supporting line just as [SettingsRow] does. */
@Composable
fun SettingsRowPlaceholder(
    modifier: Modifier = Modifier,
    leading: Boolean = false,
    value: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val stacked = value != null && settingsDetailsStacked()
    OkouListItem(
        modifier = modifier.fillMaxWidth(),
        leadingContent = PlaceholderIcon.takeIf { leading },
        supportingContent = {
            Column {
                OkouSkeletonLine(
                    MaterialTheme.typography.bodySmall.lineHeight,
                    Modifier.padding(top = OkouSpace.one),
                    Modifier.width(164.dp),
                )
                if (stacked) value()
            }
        },
        trailingContent =
            if (value == null || stacked) trailing
            else {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                    ) {
                        value()
                        trailing?.invoke()
                    }
                }
            },
    ) {
        OkouSkeletonLine(
            MaterialTheme.typography.bodyLarge.lineHeight,
            barModifier = Modifier.width(112.dp),
        )
    }
}

@Composable
fun SettingsGroup(
    color: Color = LocalOkouColors.current.groupedRow,
    content: @Composable ColumnScope.() -> Unit,
) {
    OkouInsetGroup(color = color) { ProvideDetailsCardWidth { Column(content = content) } }
}

/**
 * The separator between the rows of a [SettingsGroup]: a hairline starting on the titles' edge
 * (rows led by a [SettingsIcon]) or, with [OkouListDefaults.DividerInset], on the row edge for rows
 * of text alone, and stopping short of the card's trailing edge, as iOS 26 draws it.
 */
@Composable
fun SettingsDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = OkouListDefaults.DividerInsetWithLeading,
) {
    OkouInsetDivider(modifier, startInset)
}

/** A row's Lucide graphic at 20 dp, centred in iOS's 28 dp row slot: every title shares an edge. */
@Composable
fun SettingsIcon(@DrawableRes icon: Int) {
    OkouRowIcon(icon)
}

@Composable
fun settingsDetailsStacked(): Boolean {
    val cardWidth = LocalSettingsCardWidth.current
    val narrow = if (cardWidth != null) cardWidth < 312.dp else currentWindowSizeDp().width < 360
    return narrow || LocalDensity.current.fontScale > 1.3f
}

/**
 * iOS `OkouValueRow`'s two lines without a row: the label in body text on the leading edge and its
 * value at the trailing edge in body `trailingValue`, a step lighter, with tabular figures. At
 * narrow widths and large text ([settingsDetailsStacked]) the value moves under the label on the
 * same edge. Long labels and values wrap rather than truncate: they carry facts.
 */
@Composable
fun SettingsDetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueFontFamily: FontFamily? = null,
) {
    val style = MaterialTheme.typography.bodyLarge
    val valueStyle =
        style.copy(fontFamily = valueFontFamily ?: style.fontFamily, fontFeatureSettings = "tnum")
    val labelColor = MaterialTheme.colorScheme.onSurface
    val valueColor = LocalOkouColors.current.trailingValue
    val row = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    if (settingsDetailsStacked()) {
        Column(row, verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
            Text(label, Modifier.fillMaxWidth(), color = labelColor, style = style)
            Text(value, Modifier.fillMaxWidth(), color = valueColor, style = valueStyle)
        }
    } else {
        Row(
            row,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            Text(label, Modifier.weight(1f), color = labelColor, style = style)
            Text(
                value,
                Modifier.weight(1f),
                color = valueColor,
                style = valueStyle,
                textAlign = TextAlign.End,
            )
        }
    }
}

/**
 * A grouped row (iOS `OkouRowLabel` + `OkouValueRow`) on Material's ListItem: the [leading]
 * graphic, the title in body, an optional [supportingText] in footnote, and the current [value] in
 * body `trailingValue` before the chevron, a step lighter than the title. A narrow card or large
 * text moves the value under the title.
 */
@Composable
fun SettingsRow(
    title: String,
    /**
     * The row's 28 dp leading graphic; null for a text-only row, whose title starts at the inset.
     */
    leading: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    showChevron: Boolean = onClick != null,
    @DrawableRes trailingIcon: Int = R.drawable.okou_ic_chevron_right,
    valueMaxLines: Int = Int.MAX_VALUE,
    valueLeading: (@Composable () -> Unit)? = null,
    supportingText: String? = null,
    supportingTextStyle: TextStyle = MaterialTheme.typography.bodySmall,
    supportingTextColor: Color = Color.Unspecified,
    valueMaxWidth: Dp = 144.dp,
    reserveValueSpace: Boolean = false,
    valueBelowTitle: Boolean = settingsDetailsStacked(),
    contentPadding: PaddingValues = OkouListDefaults.RowContentPadding,
) {
    val colors = MaterialTheme.colorScheme
    val foreground = if (enabled) LocalContentColor.current else disabledSettingsContentColor()
    val muted = if (enabled) colors.onSurfaceVariant else foreground
    // The value and chevron are a step lighter than the label, as iOS okouValuePicker draws them.
    val trailing = if (enabled) LocalOkouColors.current.trailingValue else foreground
    val supportingColor =
        when {
            !enabled -> foreground
            supportingTextColor != Color.Unspecified -> supportingTextColor
            else -> muted
        }
    val valueSemantics = if (value.isNullOrEmpty()) Modifier.clearAndSetSemantics {} else Modifier
    val action =
        when {
            onClick != null -> Modifier.settingsRowClickable(enabled, onClick)
            !enabled -> Modifier.semantics(mergeDescendants = true) { disabled() }
            else -> Modifier
        }
    val hasValue = value != null || reserveValueSpace
    val valueBelow = valueBelowTitle && hasValue
    val valueBeside = !valueBelowTitle && hasValue
    OkouListItem(
        modifier = modifier.fillMaxWidth().then(action),
        leadingContent = leading,
        contentColor = foreground,
        supportingColor = supportingColor,
        contentPadding = contentPadding,
        supportingContent =
            if (supportingText == null && !valueBelow) null
            else {
                {
                    Column {
                        if (supportingText != null) {
                            Text(
                                supportingText,
                                Modifier.padding(top = OkouSpace.one),
                                style = supportingTextStyle,
                            )
                        }
                        if (valueBelow) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (value != null) valueLeading?.invoke()
                                OkouRowValue(
                                    value.orEmpty(),
                                    valueSemantics,
                                    color = trailing,
                                    maxLines = valueMaxLines,
                                    textAlign = TextAlign.Start,
                                )
                            }
                        }
                    }
                }
            },
        trailingContent =
            if (!valueBeside && !showChevron) null
            else {
                {
                    Row(
                        if (reserveValueSpace && valueBeside) Modifier.fillMaxWidth(0.45f)
                        else Modifier,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs, Alignment.End),
                    ) {
                        if (valueBeside && value != null) {
                            Row(
                                Modifier.weight(1f, fill = false),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                valueLeading?.invoke()
                                OkouRowValue(
                                    value,
                                    Modifier.widthIn(max = valueMaxWidth).then(valueSemantics),
                                    color = trailing,
                                    maxLines = valueMaxLines,
                                )
                            }
                        }
                        if (showChevron) OkouRowChevron(color = trailing, icon = trailingIcon)
                    }
                }
            },
    ) {
        Text(title)
    }
}

@Composable private fun disabledSettingsContentColor() = OkouListDefaults.disabledContentColor()

/**
 * An iOS `Toggle` row with Material's [Switch]: the whole row toggles with switch semantics and
 * owns the one ripple. A [checked] of null is not known yet: the row is disabled and keeps the
 * switch's place empty. A null [leading] is a text-only row, whose title starts at the inset.
 */
@Composable
fun SettingsSwitchRow(
    title: String,
    leading: (@Composable () -> Unit)?,
    checked: Boolean?,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
) {
    OkouToggleRow(
        title,
        checked,
        onCheckedChange,
        modifier,
        leading = leading,
        detail = supportingText,
    )
}

/** Reserve one line in each of the actual switch row's text styles, without a toggle action. */
@Composable
fun SettingsSwitchRowPlaceholder(modifier: Modifier = Modifier, leading: Boolean) {
    val measurer = rememberTextMeasurer()
    OkouToggleRowLayout(
        modifier = modifier.fillMaxWidth(),
        leading = PlaceholderIcon.takeIf { leading },
        enabled = false,
        detail = { OkouMeasuredSkeletonLine(1f, measurer, Modifier.width(164.dp)) },
        toggle = {
            OkouSkeletonBlock(Modifier.fillMaxWidth().height(32.dp), cornerRadius = 16.dp)
        },
    ) {
        OkouMeasuredSkeletonLine(1f, measurer, Modifier.width(112.dp))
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
            colors = OkouSwitchDefaults.colors(),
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
    valueBelowTitle: Boolean = settingsDetailsStacked(),
    sheet: @Composable (dismiss: () -> Unit) -> Unit,
) {
    SettingsTrigger(
        enabled = enabled,
        visible = visible,
        fallbackFocus = fallbackFocus,
        awaitFallbackFocus = awaitFallbackFocus,
        content = { dismiss -> sheet(dismiss) },
    ) { triggerModifier, open ->
        SettingsRow(
            title,
            leading,
            modifier.then(triggerModifier),
            value,
            onClick = open,
            enabled = enabled,
            valueBelowTitle = valueBelowTitle,
        )
    }
}

private class PendingFallbackFocus(var inputMode: InputMode? = null)

@Stable
class SettingsTriggerDismiss internal constructor(private val close: (Boolean) -> Unit) :
    () -> Unit {
    override fun invoke() = close(true)

    fun withoutFocusReturn() = close(false)
}

@Composable
fun SettingsTrigger(
    enabled: Boolean = true,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
    keepOpenWhenHidden: Boolean = false,
    dismissToken: Int = 0,
    content: @Composable (dismiss: SettingsTriggerDismiss) -> Unit,
    trigger: @Composable (Modifier, open: () -> Unit) -> Unit,
) {
    SettingsMenuTrigger(
        enabled = enabled,
        visible = visible,
        fallbackFocus = fallbackFocus,
        awaitFallbackFocus = awaitFallbackFocus,
        keepOpenWhenHidden = keepOpenWhenHidden,
        dismissToken = dismissToken,
        menu = { expanded, dismiss ->
            if (expanded) {
                // Only the trigger owns the section's restore marker. Closing a menu inside
                // the sheet must leave that marker intact until the sheet itself closes.
                CompositionLocalProvider(LocalSettingsRowPin provides null) { content(dismiss) }
            }
        },
        trigger = trigger,
    )
}

@Stable
class SettingsMenuFocus internal constructor(internal val pendingReturn: MutableState<Boolean>) {
    internal val focused = mutableStateOf(false)
}

@Composable
fun rememberSettingsMenuFocus(): SettingsMenuFocus {
    val pendingReturn = rememberSavedBoolean()
    return remember { SettingsMenuFocus(pendingReturn) }
}

/** Hoist above a conditional trigger to keep its focus return when the entire picker goes away. */
@Composable
fun rememberSettingsMenuFocus(
    visible: Boolean,
    target: FocusRequester,
    fallback: FocusRequester,
): SettingsMenuFocus {
    val state = rememberSettingsMenuFocus()
    val input = LocalInputModeManager.current
    // Capture ownership before detachment. Opening the menu has already cleared row focus.
    val restore =
        remember(visible) { !visible && (state.focused.value || state.pendingReturn.value) }
    LaunchedWhenInteractive(visible, enabled = restore && LocalWindowInfo.current.isWindowFocused) {
        state.focused.value = false
        state.pendingReturn.value = false
        if (!target.restoreFocusIfKeyboard(input)) fallback.restoreFocusIfKeyboard(input)
    }
    return state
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
    focusState: SettingsMenuFocus = rememberSettingsMenuFocus(),
    menu: @Composable (expanded: Boolean, dismiss: SettingsTriggerDismiss) -> Unit,
    trigger: @Composable (Modifier, open: () -> Unit) -> Unit,
) {
    var open by rememberSavedBoolean()
    var focused by focusState.focused
    var restoreFocus by focusState.pendingReturn
    val pendingFallback = remember { PendingFallbackFocus() }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val dismissPending =
        if (dismissToken > 0) {
            var handled by remember(dismissToken) { mutableStateOf(false) }
            LaunchedEffect(dismissToken) {
                handled = true
                open = false
                restoreFocus = false
                pendingFallback.inputMode = null
            }
            !handled
        } else false
    val showContent = open && enabled && (visible || keepOpenWhenHidden)
    // Latch return focus before Compose removes the trigger from focus traversal.
    val triggerUnavailable = !visible || (!enabled && (fallbackFocus != null || awaitFallbackFocus))
    val lostRowFocus = triggerUnavailable && focused
    if (visible) {
        trigger(Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }) {
            if (enabled) {
                if (focused) focusManager.clearFocus()
                restoreFocus = true
                open = true
            }
        }
    }
    val dismiss =
        remember(focusState) {
            SettingsTriggerDismiss { restore ->
                open = false
                if (!restore) {
                    restoreFocus = false
                    pendingFallback.inputMode = null
                }
            }
        }
    if (showContent || restoreFocus) PinSettingsRow()
    val activated = showContent && rememberDestinationActivated()
    menu(activated && LocalDestinationInteractive.current, dismiss)

    // A closed menu still renders its exit, but an idle row has no focus work to schedule.
    if (!open && !restoreFocus && !lostRowFocus && pendingFallback.inputMode == null) return
    val inputModeManager = LocalInputModeManager.current
    val inputMode = inputModeManager.inputMode
    val triggerHadFocus =
        lostRowFocus || (triggerUnavailable && restoreFocus && inputMode == InputMode.Keyboard)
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
                inputMode == InputMode.Keyboard &&
                pendingFallback.inputMode == null
        ) {
            pendingFallback.inputMode = inputMode
        }
    }
    val canReturnFocus = !holdFocusReturn && LocalWindowInfo.current.isWindowFocused
    if (restoreFocus && !open && canReturnFocus && !enabled) {
        YieldToFocusMove { restoreFocus = false }
    }
    LaunchedWhenInteractive(
        open,
        enabled,
        visible,
        showContent,
        fallbackFocus,
        awaitFallbackFocus,
        inputMode,
        restoreFocus,
        canReturnFocus,
        dismissPending,
    ) {
        if (dismissPending) return@LaunchedWhenInteractive
        // Close an unavailable picker immediately. Both return paths need the host window.
        if (open && !showContent) open = false
        if (!canReturnFocus) return@LaunchedWhenInteractive
        if (triggerUnavailable && !showContent) {
            restoreFocus = false
            val waitingMode =
                pendingFallback.inputMode
                    ?: inputMode.takeIf { triggerHadFocus && it == InputMode.Keyboard }
            if (waitingMode == null) return@LaunchedWhenInteractive
            if (waitingMode != inputMode) {
                pendingFallback.inputMode = null
            } else if (fallbackFocus != null) {
                pendingFallback.inputMode = null
                fallbackFocus.restoreFocusIfKeyboard(inputModeManager)
            } else {
                pendingFallback.inputMode = if (awaitFallbackFocus) waitingMode else null
            }
        } else if (visible) {
            val resumeOrigin = pendingFallback.inputMode == inputMode
            pendingFallback.inputMode = null
            if (!open && enabled && (restoreFocus || resumeOrigin)) {
                restoreFocus = false
                focus.restoreOrClearFocus(inputModeManager, focusManager, focused)
            } else if (resumeOrigin) {
                restoreFocus = true
            }
        }
    }
}

/** Lets a lazy Settings page remember which section owns an overlay or its focus return. */
val LocalSettingsRowPin = compositionLocalOf<((Boolean) -> Unit)?> { null }

// A resize can scroll the trigger offscreen while its sheet still owns the window.
@Composable
internal fun PinSettingsRow() {
    val container = LocalPinnableContainer.current ?: return
    val onPin = LocalSettingsRowPin.current
    DisposableEffect(container, onPin) {
        val pin = container.pin()
        onPin?.invoke(true)
        onDispose {
            pin.release()
            onPin?.invoke(false)
        }
    }
}

val settingsRowRipple = OkouListDefaults.RowIndication

@Composable
fun Modifier.settingsRowClickable(enabled: Boolean, onClick: () -> Unit): Modifier =
    okouRowClickable(enabled, onClick = onClick)

/**
 * One option in a list of choices, as iOS draws it: the optional graphic in the row slot, the
 * label, an optional [trailing] detail, and the checkmark once chosen (or a custom
 * [selectionIndicator]). No fill: the checkmark alone carries the choice. A [selectable] row is a
 * radio; otherwise the row is a button (a destination, an action).
 */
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
    val foreground =
        when {
            !enabled -> disabledSettingsContentColor()
            destructive -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurface
        }
    val interaction =
        if (selectable) {
            Modifier.okouRowSelectable(selected, enabled, onClick)
        } else {
            Modifier.okouRowClickable(enabled, onClick = onClick)
        }
    val showIndicator = selectable || selectionIndicator != null
    OkouListItem(
        modifier = modifier.fillMaxWidth().then(interaction),
        leadingContent = leading?.let { { OkouRowLeading(content = it) } },
        contentColor = foreground,
        trailingContent =
            if (trailing == null && !showIndicator) null
            else {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                    ) {
                        trailing?.invoke(foreground)
                        if (selectionIndicator != null) {
                            Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
                                selectionIndicator(foreground)
                            }
                        } else if (selectable) {
                            OkouRowCheckmark(selected, color = foreground)
                        }
                    }
                }
            },
    ) {
        // The label takes the row's width, so a long name wraps up to the trailing slot.
        Text(label, Modifier.fillMaxWidth())
    }
}
