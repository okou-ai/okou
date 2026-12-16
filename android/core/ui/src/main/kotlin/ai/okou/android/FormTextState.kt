package ai.okou.android

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange

fun canAdoptConfirmedForm(
    hasLocalEdits: Boolean,
    vararg fields: TextFieldState,
): Boolean = !hasLocalEdits && fields.none { it.composition != null }

fun TextFieldState.replaceTextPreservingSelection(value: String) {
    if (text.contentEquals(value)) return
    val previousSelection = selection
    edit {
        replace(0, length, value)
        selection =
            TextRange(
                previousSelection.start.coerceAtMost(length),
                previousSelection.end.coerceAtMost(length),
            )
    }
}
