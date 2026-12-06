package ai.okou.android.connectors

import ai.okou.android.RenameDraft
import androidx.compose.ui.text.TextRange

internal class ConnectorRenameEditor(
    slug: String,
    val accountId: String,
    initialName: String,
) {
    val target = ConnectorAccountTarget(slug, accountId)
    val draft = RenameDraft(initialName)
    var focusedSelection: TextRange = draft.input.selection

    fun receive(name: String, readOnly: Boolean) {
        if (draft.receive(name, readOnly)) {
            focusedSelection = draft.input.selection
        }
    }
}
