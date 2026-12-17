package ai.okou.android

import ai.okou.android.core.ui.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
        val textWidth = (fieldWidth - NativeAboveLabelPadding.roundToPx() * 2).coerceAtLeast(1)
        measurer
            .measure(label, style, constraints = Constraints(maxWidth = textWidth))
            .size
            .height
            .toDp() + NativeAboveLabelPadding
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
    return with(LocalDensity.current) {
        references.fold(style.lineHeight.toDp()) { height, reference ->
            val line =
                measurer.measure(AnnotatedString(reference), style, softWrap = false, maxLines = 1)
            maxOf(height, line.size.height.toDp())
        }
    }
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

enum class OkouActionTreatment {
    Primary,
    Outline,
    Text,
}

@Composable
fun OkouActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    treatment: OkouActionTreatment = OkouActionTreatment.Primary,
    layoutLabels: List<String> = emptyList(),
    retainDisabledFocus: Boolean = false,
    contentPadding: PaddingValues =
        if (treatment == OkouActionTreatment.Text) {
            ButtonDefaults.TextButtonContentPadding
        } else ButtonDefaults.ContentPadding,
    destructive: Boolean = false,
) {
    val pending = !enabled && retainDisabledFocus
    val availability =
        if (pending)
            modifier.semantics {
                disabled()
                liveRegion = LiveRegionMode.Polite
            }
        else modifier
    val activate = { if (enabled) onClick() }
    val style = MaterialTheme.typography.labelLarge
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
    when (treatment) {
        OkouActionTreatment.Text -> {
            val colors =
                if (destructive) {
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                } else ButtonDefaults.textButtonColors()
            TextButton(
                activate,
                availability,
                enabled = enabled || pending,
                colors =
                    if (pending) colors.copy(contentColor = colors.disabledContentColor)
                    else colors,
                contentPadding = contentPadding,
                content = { text() },
            )
        }
        OkouActionTreatment.Outline -> {
            val colors =
                if (destructive) {
                    ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    )
                } else ButtonDefaults.outlinedButtonColors()
            OutlinedButton(
                onClick = activate,
                modifier = availability,
                enabled = enabled || pending,
                colors =
                    if (pending)
                        colors.copy(
                            containerColor = colors.disabledContainerColor,
                            contentColor = colors.disabledContentColor,
                        )
                    else colors,
                border = ButtonDefaults.outlinedButtonBorder(enabled = enabled),
                contentPadding = contentPadding,
                content = { text() },
            )
        }
        OkouActionTreatment.Primary -> {
            val defaults = ButtonDefaults.buttonColors()
            Button(
                onClick = activate,
                modifier = availability,
                enabled = enabled || pending,
                colors =
                    if (pending)
                        defaults.copy(
                            containerColor = defaults.disabledContainerColor,
                            contentColor = defaults.disabledContentColor,
                        )
                    else defaults,
                contentPadding = contentPadding,
                content = { text() },
            )
        }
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
    keepConfirmFocusWhilePending: Boolean = false,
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
                retainDisabledFocus = keepConfirmFocusWhilePending,
            )
        }
    }
}
