package ai.okou.android

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

enum class RenameFieldError {
    Required,
    TooLong,
}

data class RenameForm(val name: String, val error: RenameFieldError?, val canSave: Boolean)

class RenameDraft(
    initialName: String,
    val input: TextFieldState = TextFieldState(initialText = initialName),
    private val normalize: (String) -> String = ::normalizedRenameName,
) {
    private var confirmed by mutableStateOf(initialName)

    val normalizedName: String
        get() = normalize(input.text.toString())

    // Save and IME Done can run after an edit but before the next composition.
    fun nameToSave(form: RenameForm): String? =
        form.name.takeIf { form.canSave && it == normalizedName }

    fun canAdopt(readOnly: Boolean = false): Boolean =
        !readOnly && canAdoptConfirmedForm(input.text.toString() != confirmed, input)

    fun receive(name: String, readOnly: Boolean = false): Boolean {
        if (name == confirmed) return false
        val replaceInput = canAdopt(readOnly)
        if (replaceInput) input.replaceTextPreservingSelection(name)
        confirmed = name
        return replaceInput
    }

    fun form(name: String?, enabled: Boolean, maxLength: Int?): RenameForm {
        val baseline = name ?: confirmed
        return renameForm(
            if (canAdopt()) baseline else input.text,
            baseline,
            enabled,
            maxLength,
            normalize,
        )
    }
}

fun renameForm(
    input: CharSequence,
    confirmedName: String,
    enabled: Boolean,
    maxLength: Int?,
    normalize: (String) -> String = ::normalizedRenameName,
): RenameForm {
    val name = normalize(input.toString())
    val changed = name != normalize(confirmedName)
    val error =
        when {
            !changed -> null
            name.isEmpty() -> RenameFieldError.Required
            maxLength != null &&
                name.length > maxLength &&
                name.codePointCount(0, name.length) > maxLength -> RenameFieldError.TooLong
            else -> null
        }
    return RenameForm(name, error, enabled && changed && error == null)
}

fun normalizedRenameName(input: CharSequence): String = input.toString().trim()

@Composable
fun RenameTextField(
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
    placeholder: String? = null,
    submit: (() -> Unit)? = null,
    inputTransformation: InputTransformation? = null,
    focusOnOpen: Boolean = true,
) {
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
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
    OkouOutlinedTextField(
        state = input,
        label = label,
        modifier = modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused },
        showLabel = showLabel,
        readOnly = readOnly,
        textStyle = inputStyle,
        placeholder = placeholder?.let { { Text(it) } },
        supportingText = message,
        supportingReferences = supportReferences,
        isError = hasError,
        inputTransformation = inputTransformation,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        onKeyboardAction = submit?.let { action -> { action() } },
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = inputVerticalPadding),
    )
    LaunchedEffect(input) {
        if (focusOnOpen) focus.requestFocus()
        // Window teardown can collapse a selection after the editor has lost focus.
        input.restoreFormSelection(retainedSelection())
        input.collectFocusedSelection({ focused }, retainSelection)
    }
}
