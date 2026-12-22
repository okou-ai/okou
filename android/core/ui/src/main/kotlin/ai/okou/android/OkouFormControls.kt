package ai.okou.android

import ai.okou.android.core.ui.R
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.material3.TextFieldLabelScope
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlinx.coroutines.flow.filterNotNull

/** Content spacing shared by Okou's compact editing forms. */
object OkouFormLayout {
    val FieldPadding = PaddingValues(12.dp)
    val SupportingTextGap = 4.dp
    val GroupGap = 16.dp
    val ActionGap = 8.dp
}

suspend fun TextFieldState.collectFocusedSelection(
    isFocused: () -> Boolean,
    retain: (TextRange) -> Unit,
) {
    snapshotFlow { selection.takeIf { isFocused() } }.filterNotNull().collect { retain(it) }
}

fun TextFieldState.restoreFormSelection(range: TextRange) {
    val clamped =
        TextRange(range.start.coerceAtMost(text.length), range.end.coerceAtMost(text.length))
    if (selection != clamped) edit { selection = clamped }
}

class FormFieldValidation {
    private var editedSinceBlur = false
    var showError by mutableStateOf(false)
        private set

    // This runs after the form's input guard and only observes native user edits.
    val trackEdits = InputTransformation {
        if (
            !editedSinceBlur &&
                changes.changeCount != 0 &&
                !originalText.contentEquals(asCharSequence())
        ) {
            editedSinceBlur = true
        }
    }

    fun blur(isInvalid: () -> Boolean) {
        if (editedSinceBlur) showError = isInvalid()
        editedSinceBlur = false
    }

    fun confirm(invalid: Boolean) {
        showError = invalid
    }
}

@Composable fun okouFormInputStyle() = MaterialTheme.typography.bodyLarge

// Compose Material 3 adds 4 dp below and on either side of an above-field label.
val NativeAboveLabelPadding = 4.dp

@Composable
fun OkouOutlinedSelectionField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: Int = R.drawable.okou_ic_expand_more,
    isError: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(NativeAboveLabelPadding)) {
        OkouFormLabel(
            label,
            Modifier.padding(horizontal = NativeAboveLabelPadding),
            color =
                when {
                    !enabled -> colors.onSurface.copy(alpha = 0.38f)
                    isError -> colors.error
                    focused -> colors.primary
                    else -> colors.onSurfaceVariant
                },
        )
        // Field focus uses its 2dp primary/error outline border, matching OutlinedTextField.
        WithButtonFocusOutline(Color.Transparent) {
            OutlinedButton(
                onClick,
                modifier
                    .fillMaxWidth()
                    .heightIn(min = OutlinedTextFieldDefaults.MinHeight)
                    .onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = label },
                enabled = enabled,
                shape = OutlinedTextFieldDefaults.shape,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface),
                border =
                    when {
                        !enabled -> BorderStroke(1.dp, colors.onSurface.copy(alpha = 0.12f))
                        isError -> BorderStroke(if (focused) 2.dp else 1.dp, colors.error)
                        focused -> BorderStroke(2.dp, colors.primary)
                        else -> BorderStroke(1.dp, colors.outline)
                    },
                contentPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel(),
            ) {
                Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.size(8.dp))
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    tint = if (enabled) colors.onSurfaceVariant else LocalContentColor.current,
                )
            }
        }
    }
}

@Composable
fun OkouFormLabel(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    Text(label, modifier, color = color, style = MaterialTheme.typography.bodySmall)
}

@Composable
fun okouFormLabelHeight(label: String, fieldWidth: Int): Dp {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.bodySmall
    return with(LocalDensity.current) {
        val textConstraints =
            if (fieldWidth == Constraints.Infinity) Constraints()
            else {
                val textWidth =
                    (fieldWidth - NativeAboveLabelPadding.roundToPx() * 2).coerceAtLeast(1)
                Constraints(maxWidth = textWidth)
            }
        measurer.measure(label, style, constraints = textConstraints).size.height.toDp() +
            NativeAboveLabelPadding
    }
}

@Composable
fun okouFormSupportingTextHeight() =
    with(LocalDensity.current) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }

@Composable fun okouFormSupportingTextStyle() = MaterialTheme.typography.bodySmall

@Composable
fun okouFormSupportingLineHeight(vararg references: String): Dp {
    val style = okouFormSupportingTextStyle()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return with(density) {
        okouFormSupportingLinePixels(measurer, density, style, references.asList()).toDp()
    }
}

private fun okouFormSupportingLinePixels(
    measurer: TextMeasurer,
    density: Density,
    style: TextStyle,
    references: List<String>,
): Int =
    with(density) {
        var height = ceil(style.lineHeight.toPx()).toInt()
        for (reference in references) {
            val line = measurer.measure(reference, style, maxLines = 1)
            height = maxOf(height, line.size.height)
        }
        height
    }

@Composable
fun okouFormSupportingHeight(
    message: String?,
    fieldWidth: Int,
    references: List<String> = emptyList(),
    style: TextStyle = okouFormSupportingTextStyle(),
): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val reservedPixels =
        remember(measurer, density, style, references) {
            okouFormSupportingLinePixels(measurer, density, style, references)
        }
    val messagePixels =
        remember(measurer, density, style, fieldWidth, message) {
            message?.let {
                val textConstraints =
                    if (fieldWidth == Constraints.Infinity) Constraints()
                    else {
                        // Material 3 adds 16 dp of supporting-text padding on each side.
                        val textWidth =
                            with(density) { (fieldWidth - 2 * 16.dp.roundToPx()).coerceAtLeast(1) }
                        Constraints(maxWidth = textWidth)
                    }
                measurer.measure(it, style, constraints = textConstraints).size.height
            } ?: 0
        }
    val target = with(density) { maxOf(reservedPixels, messagePixels).toDp() }
    // The native outline's minimum includes its supporting slot. Keep both in sync while animating.
    if (rememberReducedMotion()) return target
    val animated =
        animateDpAsState(
            targetValue = target,
            animationSpec = tween(OkouMotion.Medium1, easing = OkouMotion.Standard),
        )
    return animated.value
}

@Composable
fun OkouFormFieldSupport(
    message: String?,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier.heightIn(min = okouFormSupportingTextHeight())) {
        if (message != null) {
            Text(
                message,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = color,
                style = okouFormSupportingTextStyle(),
            )
        }
    }
}

@Composable
private fun OkouOutlinedFieldFrame(
    label: String,
    showLabel: Boolean,
    supportingText: String?,
    reserveSupportingSpace: Boolean,
    supportingReferences: List<String>,
    isError: Boolean,
    minInputHeight: Dp,
    modifier: Modifier = Modifier,
    content:
        @Composable
        (
            fieldModifier: Modifier,
            labelContent: (@Composable TextFieldLabelScope.() -> Unit)?,
            supportingContent: (@Composable () -> Unit)?,
        ) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val hasSupportingSlot = reserveSupportingSpace || supportingText != null
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelHeight = if (showLabel) okouFormLabelHeight(label, constraints.maxWidth) else 0.dp
        val supportHeight =
            if (hasSupportingSlot) {
                okouFormSupportingHeight(supportingText, constraints.maxWidth, supportingReferences)
            } else 0.dp
        val supportReservation =
            if (hasSupportingSlot) OkouFormLayout.SupportingTextGap + supportHeight else 0.dp
        val fieldModifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = minInputHeight + labelHeight + supportReservation)
                .semantics {
                    contentDescription = label
                    if (isError && supportingText != null) error(supportingText)
                }
        val labelContent: (@Composable TextFieldLabelScope.() -> Unit)? =
            if (showLabel) ({ OkouFormLabel(label) }) else null
        val supportingContent: (@Composable () -> Unit)? =
            if (hasSupportingSlot) {
                {
                    Box(Modifier.fillMaxWidth().height(supportHeight).clipToBounds()) {
                        OkouFormFieldSupport(
                            supportingText,
                            if (isError) colors.error else colors.onSurfaceVariant,
                        )
                    }
                }
            } else null
        content(fieldModifier, labelContent, supportingContent)
    }
}

@Composable
fun OkouOutlinedTextField(
    state: TextFieldState,
    label: String,
    modifier: Modifier = Modifier,
    showLabel: Boolean = true,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = okouFormInputStyle(),
    placeholder: (@Composable () -> Unit)? = null,
    supportingText: String? = null,
    reserveSupportingSpace: Boolean = true,
    supportingReferences: List<String> = emptyList(),
    isError: Boolean = false,
    minInputHeight: Dp = OutlinedTextFieldDefaults.MinHeight,
    inputTransformation: InputTransformation? = null,
    outputTransformation: OutputTransformation? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.SingleLine,
    scrollState: ScrollState = rememberScrollState(),
    shape: Shape = OutlinedTextFieldDefaults.shape,
    contentPadding: PaddingValues = OutlinedTextFieldDefaults.contentPaddingWithoutLabel(),
) {
    OkouOutlinedFieldFrame(
        label = label,
        showLabel = showLabel,
        supportingText = supportingText,
        reserveSupportingSpace = reserveSupportingSpace,
        supportingReferences = supportingReferences,
        isError = isError,
        minInputHeight = minInputHeight,
        modifier = modifier,
    ) { fieldModifier, labelContent, supportingContent ->
        OutlinedTextField(
            state = state,
            modifier = fieldModifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            labelPosition = TextFieldLabelPosition.Above(),
            label = labelContent,
            placeholder = placeholder,
            supportingText = supportingContent,
            isError = isError,
            inputTransformation = inputTransformation,
            outputTransformation = outputTransformation,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
            lineLimits = lineLimits,
            scrollState = scrollState,
            shape = shape,
            contentPadding = contentPadding,
        )
    }
}

@Composable
fun OkouOutlinedSecureTextField(
    state: TextFieldState,
    label: String,
    modifier: Modifier = Modifier,
    showLabel: Boolean = true,
    enabled: Boolean = true,
    textStyle: TextStyle = okouFormInputStyle(),
    placeholder: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    supportingText: String? = null,
    reserveSupportingSpace: Boolean = true,
    supportingReferences: List<String> = emptyList(),
    isError: Boolean = false,
    inputTransformation: InputTransformation? = null,
    textObfuscationMode: TextObfuscationMode = TextObfuscationMode.RevealLastTyped,
    keyboardOptions: KeyboardOptions =
        KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
    onKeyboardAction: KeyboardActionHandler? = null,
) {
    OkouOutlinedFieldFrame(
        label = label,
        showLabel = showLabel,
        supportingText = supportingText,
        reserveSupportingSpace = reserveSupportingSpace,
        supportingReferences = supportingReferences,
        isError = isError,
        minInputHeight = OutlinedTextFieldDefaults.MinHeight,
        modifier = modifier,
    ) { fieldModifier, labelContent, supportingContent ->
        OutlinedSecureTextField(
            state = state,
            modifier = fieldModifier,
            enabled = enabled,
            textStyle = textStyle,
            labelPosition = TextFieldLabelPosition.Above(),
            label = labelContent,
            placeholder = placeholder,
            trailingIcon = trailingIcon,
            supportingText = supportingContent,
            isError = isError,
            inputTransformation = inputTransformation,
            textObfuscationMode = textObfuscationMode,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
        )
    }
}

enum class OkouActionTreatment {
    Primary,
    Outline,
    Text,
}

/** [interactive] blocks input during transitions. Only [enabled] changes the icon's appearance. */
@Composable
fun OkouIconButton(
    onClick: () -> Unit,
    interactive: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = IconButtonDefaults.iconButtonColors()
    IconButton(
        onClick = { if (interactive && enabled) onClick() },
        modifier = modifier,
        enabled = interactive && enabled,
        colors =
            if (!interactive && enabled)
                colors.copy(
                    disabledContainerColor = colors.containerColor,
                    disabledContentColor = colors.contentColor,
                )
            else colors,
        content = content,
    )
}

/** Use [interactive] for temporary input isolation and [enabled] for action availability. */
@Composable
fun OkouActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    treatment: OkouActionTreatment = OkouActionTreatment.Primary,
    layoutLabels: List<String> = emptyList(),
    pending: Boolean = false,
    announcePending: Boolean = pending,
    contentPadding: PaddingValues? = null,
    destructive: Boolean = false,
    labelLineBreak: LineBreak = MaterialTheme.typography.labelLarge.lineBreak,
    interactive: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val resolvedContentPadding =
        contentPadding
            ?: when {
                leadingIcon != null && treatment == OkouActionTreatment.Text ->
                    ButtonDefaults.TextButtonWithIconContentPadding
                leadingIcon != null -> ButtonDefaults.ButtonWithIconContentPadding
                treatment == OkouActionTreatment.Text -> ButtonDefaults.TextButtonContentPadding
                else -> ButtonDefaults.ContentPadding
            }
    val style = MaterialTheme.typography.labelLarge.copy(lineBreak = labelLineBreak)
    val text: @Composable () -> Unit = {
        if (layoutLabels.isEmpty()) Text(label, style = style, textAlign = TextAlign.Center)
        else
            Box(contentAlignment = Alignment.Center) {
                for (layoutLabel in layoutLabels) {
                    Text(
                        layoutLabel,
                        Modifier.clearAndSetSemantics {}.alpha(0f),
                        style = style,
                        textAlign = TextAlign.Center,
                    )
                }
                Text(label, style = style, textAlign = TextAlign.Center)
            }
    }
    OkouActionSurface(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        interactive = interactive,
        treatment = treatment,
        pending = pending,
        announcePending = announcePending,
        contentPadding = resolvedContentPadding,
        destructive = destructive,
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(Modifier.size(ButtonDefaults.IconSpacing))
        }
        text()
    }
}

/**
 * Shared Material 3 button pill surface that keeps its inset keyboard focus outline inside the
 * clipped pill while suppressing hover/press ripples during [pending] writes.
 */
@Composable
fun OkouActionSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    treatment: OkouActionTreatment = OkouActionTreatment.Primary,
    pending: Boolean = false,
    announcePending: Boolean = pending,
    contentPadding: PaddingValues =
        if (treatment == OkouActionTreatment.Text) ButtonDefaults.TextButtonContentPadding
        else ButtonDefaults.ContentPadding,
    destructive: Boolean = false,
    interactive: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val active = enabled && !pending
    val activate = { if (interactive && active) onClick() }
    val themeColors = MaterialTheme.colorScheme
    val shape =
        when (treatment) {
            OkouActionTreatment.Text -> ButtonDefaults.textShape
            OkouActionTreatment.Outline -> ButtonDefaults.outlinedShape
            OkouActionTreatment.Primary -> ButtonDefaults.shape
        }
    val colors =
        when (treatment) {
            OkouActionTreatment.Text ->
                if (destructive) ButtonDefaults.textButtonColors(contentColor = themeColors.error)
                else ButtonDefaults.textButtonColors()
            OkouActionTreatment.Outline ->
                if (destructive) {
                    ButtonDefaults.outlinedButtonColors(contentColor = themeColors.error)
                } else ButtonDefaults.outlinedButtonColors()
            OkouActionTreatment.Primary -> ButtonDefaults.buttonColors()
        }
    val containerColor = if (active) colors.containerColor else colors.disabledContainerColor
    val contentColor = if (active) colors.contentColor else colors.disabledContentColor
    val border =
        if (treatment == OkouActionTreatment.Outline) {
            ButtonDefaults.outlinedButtonBorder(enabled = active)
        } else null
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shadowElevation =
        if (active && treatment == OkouActionTreatment.Primary && hovered) 1.dp else 0.dp
    val focusOutlineColor =
        if (active && treatment == OkouActionTreatment.Primary) themeColors.onPrimary
        else themeColors.onSurface
    val stateLayerIndication = remember { ripple(enableFocusIndication = false) }
    val pendingSemantics =
        if (pending) {
            Modifier.semantics {
                disabled()
                if (announcePending) liveRegion = LiveRegionMode.Polite
            }
        } else Modifier
    CompositionLocalProvider(
        LocalContentColor provides contentColor,
        LocalTextStyle provides MaterialTheme.typography.labelLarge,
    ) {
        Row(
            modifier =
                modifier
                    .minimumInteractiveComponentSize()
                    .then(
                        if (shadowElevation > 0.dp) {
                            Modifier.shadow(shadowElevation, shape, clip = false)
                        } else Modifier,
                    )
                    .then(if (border != null) Modifier.border(border, shape) else Modifier)
                    .background(containerColor, shape)
                    .clip(shape)
                    .updateFocusOutline(shape, focusOutlineColor)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = if (pending) null else stateLayerIndication,
                        enabled = interactive && (active || pending),
                        role = Role.Button,
                        onClick = activate,
                    )
                    .then(pendingSemantics)
                    .defaultMinSize(
                        minWidth = ButtonDefaults.MinWidth,
                        minHeight = ButtonDefaults.MinHeight,
                    )
                    .padding(contentPadding),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
fun OkouFormActions(
    cancelLabel: String,
    confirmLabel: String?,
    cancel: () -> Unit,
    confirm: () -> Unit,
    confirmEnabled: Boolean,
    modifier: Modifier = Modifier,
    cancelEnabled: Boolean = true,
    confirmLayoutLabels: List<String> = emptyList(),
    confirmMinWidth: Dp = 0.dp,
    confirmPending: Boolean = false,
    secondaryAction: (@Composable () -> Unit)? = null,
) {
    FlowRow(
        Modifier.fillMaxWidth().then(modifier),
        horizontalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap),
    ) {
        OkouActionButton(
            cancelLabel,
            cancel,
            enabled = cancelEnabled,
            treatment = OkouActionTreatment.Text,
        )
        secondaryAction?.invoke()
        if (confirmLabel != null) {
            OkouActionButton(
                confirmLabel,
                confirm,
                modifier = Modifier.widthIn(min = confirmMinWidth),
                enabled = confirmEnabled,
                layoutLabels = confirmLayoutLabels,
                pending = confirmPending,
            )
        }
    }
}

@Composable
private fun okouFormFooterStatusHeight() =
    with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() * 2 } + 8.dp

@Composable fun okouFormFooterAllowance() = okouFormFooterStatusHeight() + OkouFormLayout.ActionGap

@Composable
fun OkouFormFooter(
    statusLabels: List<Int>,
    status: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    reserveStatusSpace: Boolean = false,
    actions: (@Composable () -> Unit)? = null,
) {
    val statusHeight = okouFormFooterStatusHeight()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Full-pane controls are measured in a scroll container even when pinned on screen.
        val pinned = constraints.hasBoundedHeight || reserveStatusSpace
        Column(verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap)) {
            Box(
                if (pinned) Modifier.fillMaxWidth().heightIn(max = statusHeight)
                else Modifier.fillMaxWidth(),
                contentAlignment = Alignment.BottomStart,
            ) {
                if (pinned && actions != null) {
                    for (label in statusLabels) {
                        Text(
                            stringResource(label),
                            Modifier.padding(top = 8.dp).clearAndSetSemantics {}.alpha(0f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Column(
                    if (pinned) Modifier.keyboardReadingScroll(rememberScrollState()) else Modifier,
                ) {
                    status()
                }
            }
            actions?.invoke()
        }
    }
}

@Composable
fun OkouFieldCheckbox(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    onChange: (Boolean) -> Unit,
) {
    OkouFieldChoiceRow(
        label = label,
        selected = checked,
        enabled = enabled,
        modifier = modifier,
        supportingText = supportingText,
        onChange = onChange,
    )
}

@Composable
fun OkouFieldRadio(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    select: () -> Unit,
) {
    OkouFieldChoiceRow(
        label = label,
        selected = selected,
        enabled = enabled,
        modifier = modifier,
        supportingText = supportingText,
        onChange = null,
        select = select,
    )
}

@Composable
private fun OkouFieldChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    onChange: ((Boolean) -> Unit)?,
    select: () -> Unit = {},
) {
    val shape = RoundedCornerShape(12.dp)
    val shapes =
        ListItemDefaults.shapes(
            shape = shape,
            selectedShape = shape,
            focusedShape = shape,
            pressedShape = shape,
            hoveredShape = shape,
            draggedShape = shape,
        )
    val colors = MaterialTheme.colorScheme
    val disabledColor = colors.onSurface.copy(alpha = 0.38f)
    val rowColors =
        ListItemDefaults.colors(
            containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            selectedContainerColor = Color.Transparent,
            selectedContentColor = colors.onSurface,
            selectedSupportingContentColor = colors.onSurfaceVariant,
            disabledContentColor = disabledColor,
            disabledSupportingContentColor = disabledColor,
        )
    val rowModifier = modifier.fillMaxWidth()
    if (onChange != null) {
        ListItem(
            checked = selected,
            onCheckedChange = onChange,
            modifier = rowModifier,
            enabled = enabled,
            shapes = shapes,
            colors = rowColors,
            leadingContent = { Checkbox(selected, onCheckedChange = null, enabled = enabled) },
            supportingContent = supportingText?.let { { Text(it) } },
        ) {
            Text(label)
        }
    } else {
        ListItem(
            selected = selected,
            onClick = select,
            modifier = rowModifier,
            enabled = enabled,
            shapes = shapes,
            colors = rowColors,
            leadingContent = { RadioButton(selected, onClick = null, enabled = enabled) },
            supportingContent = supportingText?.let { { Text(it) } },
        ) {
            Text(label)
        }
    }
}
