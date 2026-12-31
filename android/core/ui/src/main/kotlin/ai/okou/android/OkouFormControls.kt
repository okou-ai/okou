package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.actions.OkouButtonFrame
import ai.okou.android.designsystem.components.actions.OkouButtonKind
import ai.okou.android.designsystem.components.content.ChatCardButtonDefaults
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.components.selectionandinput.OkouCheckboxDefaults
import ai.okou.android.designsystem.components.selectionandinput.OkouRadioButtonDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.material3.TextFieldLabelScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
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

/**
 * A Material outlined field with 14 dp corners, a tonal fill, muted hints and an ink cursor. Its 2
 * dp focus border uses the workspace accent. The label sits above the 56 dp field.
 */
object OkouTextFieldDefaults {
    val shape: Shape = RoundedCornerShape(OkouRadius.control)

    @Composable
    fun colors(): TextFieldColors {
        val okou = LocalOkouColors.current
        val fill = okou.fieldFill
        return OutlinedTextFieldDefaults.colors(
            focusedContainerColor = fill,
            unfocusedContainerColor = fill,
            disabledContainerColor = fill,
            errorContainerColor = fill,
            // The fill is the field; a line marks only focus and an error.
            unfocusedBorderColor = Color.Transparent,
            disabledBorderColor = Color.Transparent,
            cursorColor = okou.tokens.foreground,
            focusedPlaceholderColor = okou.placeholder,
            unfocusedPlaceholderColor = okou.placeholder,
            errorPlaceholderColor = okou.placeholder,
        )
    }
}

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
    singleLine: Boolean = false,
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
                shape = OkouTextFieldDefaults.shape,
                colors =
                    ButtonDefaults.outlinedButtonColors(
                        containerColor = LocalOkouColors.current.fieldFill,
                        contentColor = colors.onSurface,
                        disabledContainerColor = LocalOkouColors.current.fieldFill,
                    ),
                border =
                    when {
                        !enabled -> null
                        isError -> BorderStroke(if (focused) 2.dp else 1.dp, colors.error)
                        focused -> BorderStroke(2.dp, colors.primary)
                        else -> null
                    },
                contentPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel(),
            ) {
                Text(
                    value,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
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
    val density = LocalDensity.current
    return remember(measurer, density, style, fieldWidth, label) {
        with(density) {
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
): Dp = rememberOkouFormSupportingHeightState(message, fieldWidth, references, style).value

@Composable
private fun rememberOkouFormSupportingHeightState(
    message: String?,
    fieldWidth: Int,
    references: List<String> = emptyList(),
    style: TextStyle = okouFormSupportingTextStyle(),
): State<Dp> {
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
    if (rememberReducedMotion()) return rememberUpdatedState(target)
    return animateDpAsState(targetValue = target, animationSpec = OkouMotion.disclosure())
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
internal fun OkouOutlinedFieldFrame(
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
        val supportHeightState =
            if (hasSupportingSlot) {
                rememberOkouFormSupportingHeightState(
                    supportingText,
                    constraints.maxWidth,
                    supportingReferences,
                )
            } else null
        val baseMinHeight =
            minInputHeight +
                labelHeight +
                if (hasSupportingSlot) OkouFormLayout.SupportingTextGap else 0.dp
        val fieldModifier =
            modifier
                .fillMaxWidth()
                .then(
                    if (supportHeightState != null) {
                        Modifier.layout { measurable, constraints ->
                            val minHeight =
                                constraints.constrainHeight(
                                    (baseMinHeight + supportHeightState.value).roundToPx(),
                                )
                            val placeable =
                                measurable.measure(constraints.copy(minHeight = minHeight))
                            layout(placeable.width, placeable.height) {
                                placeable.placeRelative(0, 0)
                            }
                        }
                    } else {
                        Modifier.heightIn(min = baseMinHeight)
                    },
                )
                .semantics {
                    contentDescription = label
                    if (isError && supportingText != null) error(supportingText)
                }
        val labelContent: (@Composable TextFieldLabelScope.() -> Unit)? =
            if (showLabel) ({ OkouFormLabel(label) }) else null
        val supportingContent: (@Composable () -> Unit)? =
            if (supportHeightState != null) {
                {
                    Box(
                        Modifier.fillMaxWidth()
                            .layout { measurable, constraints ->
                                val height =
                                    constraints.constrainHeight(
                                        supportHeightState.value.roundToPx(),
                                    )
                                val placeable =
                                    measurable.measure(
                                        constraints.copy(minHeight = height, maxHeight = height),
                                    )
                                layout(placeable.width, height) { placeable.placeRelative(0, 0) }
                            }
                            .clipToBounds(),
                    ) {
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
    shape: Shape = OkouTextFieldDefaults.shape,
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
            colors = OkouTextFieldDefaults.colors(),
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
            shape = OkouTextFieldDefaults.shape,
            colors = OkouTextFieldDefaults.colors(),
        )
    }
}

enum class OkouActionTreatment {
    Primary,
    Outline,
    Text,
}

private val OkouActionTreatment.kind: OkouButtonKind
    get() =
        when (this) {
            OkouActionTreatment.Primary -> OkouButtonKind.Primary
            OkouActionTreatment.Outline -> OkouButtonKind.Tonal
            OkouActionTreatment.Text -> OkouButtonKind.Text
        }

/**
 * An [OkouActionButton]'s default padding, from iOS `OkouButtonStyle`: 12 × 8 dp compact, 20 × 12
 * dp full size. A capsule keeps 20 dp sideways so its title clears the rounded ends.
 */
fun okouActionContentPadding(
    treatment: OkouActionTreatment,
    isCompact: Boolean = true,
    isCapsule: Boolean = true,
): PaddingValues =
    when {
        !isCompact -> OkouButtonDefaults.ContentPadding
        isCapsule && treatment != OkouActionTreatment.Text ->
            PaddingValues(
                horizontal = OkouButtonDefaults.CapsuleSidePadding,
                vertical = OkouSpace.sm,
            )
        else -> OkouButtonDefaults.CompactContentPadding
    }

/**
 * The app's action button: Material's Button, FilledTonalButton or TextButton themed as iOS
 * `OkouButtonStyle` (see [OkouButtonDefaults]). [OkouActionTreatment.Primary] uses the action fill,
 * [OkouActionTreatment.Outline] is a neutral tonal button, and [OkouActionTreatment.Text] uses the
 * workspace accent. A disabled button is drawn at half opacity. It is iOS's compact size by default
 * (15 sp semibold, 48 dp tall, a leading glyph 6 dp before the title) on a capsule; [isCompact] =
 * false gives the full-size 52 dp, 17 sp action and [isCapsule] = false the 14 dp corner. Inside a
 * card's action row ([LocalChatCardActions]) it takes iOS `ChatCardButtonStyle`'s metrics instead
 * (see [OkouActionSurface]).
 */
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
    labelLineBreak: LineBreak = LineBreak.Unspecified,
    isCompact: Boolean = true,
    isCapsule: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val text: @Composable () -> Unit = {
        val style = LocalTextStyle.current.merge(lineBreak = labelLineBreak)
        if (layoutLabels.isEmpty()) Text(label, textAlign = TextAlign.Center, style = style)
        else
            Box(contentAlignment = Alignment.Center) {
                for (layoutLabel in layoutLabels) {
                    Text(
                        layoutLabel,
                        Modifier.clearAndSetSemantics {}.alpha(0f),
                        textAlign = TextAlign.Center,
                        style = style,
                    )
                }
                Text(label, textAlign = TextAlign.Center, style = style)
            }
    }
    OkouActionSurface(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        treatment = treatment,
        pending = pending,
        announcePending = announcePending,
        contentPadding =
            contentPadding ?: okouActionDefaultPadding(treatment, isCompact, isCapsule),
        destructive = destructive,
        isCompact = isCompact,
        isCapsule = isCapsule,
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(Modifier.size(OkouButtonDefaults.IconSpacing))
        }
        text()
    }
}

@Composable
private fun okouActionDefaultPadding(
    treatment: OkouActionTreatment,
    isCompact: Boolean,
    isCapsule: Boolean,
): PaddingValues =
    if (LocalChatCardActions.current) ChatCardButtonDefaults.contentPadding
    else okouActionContentPadding(treatment, isCompact, isCapsule)

/**
 * The Material button behind [OkouActionButton], for callers that draw their own label. While
 * [pending] it keeps keyboard focus and its inset focus ring, reads as disabled, ignores clicks and
 * draws no hover or press ripple. Inside a card's action row ([LocalChatCardActions]) it draws iOS
 * `ChatCardButtonStyle` ([ChatCardButtonDefaults]): 8 dp corners, 12 × 8 dp padding, a 44 dp
 * control in a 48 dp target, a medium 15 sp label, and the outline on the page fill, with the same
 * pending, focus and semantics behavior.
 */
@Composable
fun OkouActionSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    treatment: OkouActionTreatment = OkouActionTreatment.Primary,
    pending: Boolean = false,
    announcePending: Boolean = pending,
    contentPadding: PaddingValues = okouActionDefaultPadding(treatment, true, true),
    destructive: Boolean = false,
    isCompact: Boolean = true,
    isCapsule: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    // Directory actions, including empty-state recovery, can take focus inside a lazy list.
    val actionModifier = modifier.then(LocalListPaneFocusObserver.current)
    if (LocalChatCardActions.current) {
        OkouButtonFrame(
            kind = treatment.kind,
            onClick = onClick,
            modifier = actionModifier,
            enabled = enabled,
            pending = pending,
            announcePending = announcePending,
            destructive = destructive,
            isCompact = true,
            shape = ChatCardButtonDefaults.shape,
            contentPadding = contentPadding,
            minHeight = ChatCardButtonDefaults.minHeight,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            content = content,
        )
        return
    }
    OkouButtonFrame(
        kind = treatment.kind,
        onClick = onClick,
        modifier = actionModifier,
        enabled = enabled,
        pending = pending,
        announcePending = announcePending,
        destructive = destructive,
        isCompact = isCompact,
        shape = if (isCapsule) OkouButtonDefaults.capsuleShape else OkouButtonDefaults.shape,
        contentPadding = contentPadding,
        content = content,
    )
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
    cancelModifier: Modifier = Modifier,
    confirmModifier: Modifier = Modifier,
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
            modifier = cancelModifier,
            enabled = cancelEnabled,
            treatment = OkouActionTreatment.Text,
        )
        secondaryAction?.invoke()
        if (confirmLabel != null) {
            OkouActionButton(
                confirmLabel,
                confirm,
                modifier = Modifier.widthIn(min = confirmMinWidth).then(confirmModifier),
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
            leadingContent = {
                Checkbox(
                    selected,
                    onCheckedChange = null,
                    enabled = enabled,
                    colors = OkouCheckboxDefaults.colors(),
                )
            },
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
            leadingContent = {
                RadioButton(
                    selected,
                    onClick = null,
                    enabled = enabled,
                    colors = OkouRadioButtonDefaults.colors(),
                )
            },
            supportingContent = supportingText?.let { { Text(it) } },
        ) {
            Text(label)
        }
    }
}
