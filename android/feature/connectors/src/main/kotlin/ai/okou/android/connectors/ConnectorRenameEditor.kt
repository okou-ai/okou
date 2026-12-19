package ai.okou.android.connectors

import ai.okou.android.RenameDraft
import ai.okou.android.normalizedRenameName
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange

class ConnectorRenameEditor(
    target: ConnectorTarget,
    val accountId: String,
    initialName: String,
    val postConnect: Boolean = false,
) {
    val target = ConnectorAccountTarget(target, accountId)
    val draft = RenameDraft(initialName)
    var focusedSelection: TextRange = draft.input.selection
    var submitted by mutableStateOf<String?>(null)

    val isPristine: Boolean
        get() = draft.isPristine

    val matchesSubmitted: Boolean
        get() = submitted == null || normalizedRenameName(draft.input.text) == submitted

    fun receive(name: String, readOnly: Boolean) {
        if (draft.receive(name, readOnly)) {
            focusedSelection = draft.input.selection
        }
    }

    fun applyPreset(label: String) {
        val next = if (normalizedRenameName(draft.input.text) == label) "" else label
        draft.input.setTextAndPlaceCursorAtEnd(next)
        focusedSelection = draft.input.selection
    }
}
