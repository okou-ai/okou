package ai.okou.android

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

internal enum class RenameFieldError {
    Required,
    TooLong,
}

internal data class RenameForm(val name: String, val error: RenameFieldError?, val canSave: Boolean)

internal class RenameDraft(
    initialName: String,
    val input: TextFieldState = TextFieldState(initialText = initialName),
) {
    private var confirmed by mutableStateOf(initialName)

    private val pristine: Boolean
        get() = canAdoptConfirmedForm(input.text.toString() != confirmed, input)

    fun receive(name: String, readOnly: Boolean = false): Boolean {
        if (name == confirmed) return false
        val replaceInput = !readOnly && pristine
        if (replaceInput) input.replaceTextPreservingSelection(name)
        confirmed = name
        return replaceInput
    }

    fun form(name: String?, enabled: Boolean, maxLength: Int?): RenameForm {
        val baseline = name ?: confirmed
        return renameForm(if (pristine) baseline else input.text, baseline, enabled, maxLength)
    }
}

internal fun renameForm(
    input: CharSequence,
    confirmedName: String,
    enabled: Boolean,
    maxLength: Int?,
): RenameForm {
    val name = normalizedRenameName(input)
    val changed = name != normalizedRenameName(confirmedName)
    val error =
        when {
            name.isEmpty() && changed -> RenameFieldError.Required
            maxLength != null && name.length > maxLength -> RenameFieldError.TooLong
            else -> null
        }
    return RenameForm(name, error, enabled && changed && error == null)
}

internal fun normalizedRenameName(input: CharSequence): String = input.toString().trim()

@Composable
internal fun RenameTextField(
    input: TextFieldState,
    label: String,
    retainedSelection: () -> TextRange,
    retainSelection: (TextRange) -> Unit,
    readOnly: Boolean,
    message: String?,
    hasError: Boolean,
    supportReferences: List<String>,
    modifier: Modifier = Modifier,
    showLabel: Boolean = false,
    submit: (() -> Unit)? = null,
    inputTransformation: InputTransformation? = null,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val supportingLineHeight = okouFormSupportingLineHeight(*supportReferences.toTypedArray())
    val inputStyle = okouFormInputStyle()
    val inputLineHeight = with(LocalDensity.current) { inputStyle.lineHeight.toDp() }
    val outlineMinHeight = OutlinedTextFieldDefaults.MinHeight
    // Material includes the supporting slot in its minimum height. Center the input in its own
    // outline.
    val inputVerticalPadding =
        maxOf(
            OkouFormLayout.FieldPadding.calculateTopPadding(),
            (outlineMinHeight - inputLineHeight) / 2,
        )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelHeight = if (showLabel) okouFormLabelHeight(label, constraints.maxWidth) else 0.dp
        OutlinedTextField(
            state = input,
            modifier =
                modifier
                    .fillMaxWidth()
                    .heightIn(
                        min =
                            outlineMinHeight +
                                labelHeight +
                                OkouFormLayout.SupportingTextGap +
                                supportingLineHeight,
                    )
                    .focusRequester(focus)
                    .onFocusChanged { focused = it.isFocused }
                    .semantics {
                        contentDescription = label
                        if (hasError && message != null) error(message)
                    },
            textStyle = inputStyle,
            readOnly = readOnly,
            labelPosition = TextFieldLabelPosition.Above(),
            label = if (showLabel) ({ OkouFormLabel(label) }) else null,
            supportingText = {
                OkouFormFieldSupport(
                    message,
                    if (hasError) colors.error else colors.onSurfaceVariant,
                    Modifier.fillMaxWidth()
                        .animateContentSize(
                            OkouMotion.ContentSize,
                        )
                        .heightIn(min = supportingLineHeight),
                )
            },
            isError = hasError,
            lineLimits = TextFieldLineLimits.SingleLine,
            inputTransformation = inputTransformation,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = submit?.let { action -> { action() } },
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = inputVerticalPadding),
        )
    }
    LaunchedEffect(input) {
        focus.requestFocus()
        // Window teardown can collapse a selection after the editor has lost focus.
        input.restoreFormSelection(retainedSelection())
        input.collectFocusedSelection({ focused }, retainSelection)
    }
}
